(ns isaac.cli-proxy.proxy
  (:require
    [c3kit.apron.env :as c3env]
    [cheshire.core :as json]
    [clojure.string :as str]
    [isaac.foundation.cli.host :as host]
    [isaac.cli-proxy.protocol :as protocol]
    [isaac.cli-proxy.ws :as ws]
    [isaac.foundation.logger :as log])
  (:import
    (java.io BufferedReader)))

(def ^:dynamic *connection-factory* ws/connect!)
(def ^:dynamic *sleep-fn* (fn [ms] (Thread/sleep (long ms))))
(def ^:dynamic *now-ms* (fn [] (System/currentTimeMillis)))
(def ^:dynamic *stdout-tty?* host/tty?)

(def DEFAULT-RECONNECT-WINDOW-SECS 120)
(def RECONNECT-INITIAL-DELAY-MS 250)
(def RECONNECT-MAX-DELAY-MS 5000)
(def FAST-RETRY-MS
  "While the server still holds the detached stream, retry this often, so a
   reattach lands within this long of the link coming back."
  250)
(def DEFAULT-SERVER-GRACE-MS
  "The grace window of a cli-server that does not advertise one in start-ack
   (129e4dc and earlier hardcode 2000)."
  2000)

(def RECONNECT-LOG-INTERVAL-MS
  "After the first attempt, print at most one reconnecting line this often; a
   250 ms fast retry against a down server would otherwise print four a second."
  2000)

(def ^:dynamic *attach-quiet-ms*
  "How long a reattach waits for the server's first frame. cli-server answers an
   attach at once: attach-ack (or the replayed buffer) on success, an
   unknown-stream error otherwise. A server that predates attach-ack sends
   nothing on success when nothing was buffered, so silence this long means the
   attach worked and held lines can go."
  1000)

(defn- bearer-headers [token]
  (when (seq token)
    {"Authorization" (str "Bearer " token)}))

(defn- render-frame! [frame]
  (when (= "stderr" (:type frame))
    (binding [*out* *err*]
      (print (protocol/b64-decode (:data frame)))
      (flush))))

(defn- status-line! [text]
  (binding [*out* *err*]
    (println text)
    (flush)))

(defn- parse-json-line [text]
  (try
    (json/parse-string text true)
    (catch Exception _ nil)))

(defn- acp-command? [argv]
  (= "acp" (first argv)))

(defn- acp-method [parsed]
  (when (map? parsed)
    (:method parsed)))

(defn- acp-id [parsed]
  (when (map? parsed)
    (:id parsed)))

(defn- session-id-from [parsed]
  (or (get-in parsed [:params :sessionId])
      (get-in parsed [:params :session-id])
      (get-in parsed [:result :sessionId])
      (get-in parsed [:result :session-id])))

(defn- record-acp-outbound! [acp* text]
  (when-let [parsed (parse-json-line text)]
    (let [method (acp-method parsed)]
      (cond
        (= "initialize" method)
        (swap! acp* assoc :initialize text :initialize-id (acp-id parsed))

        (or (= "session/new" method) (= "session/load" method))
        (swap! acp* assoc
               :session-handshake text
               :session-handshake-id (acp-id parsed)
               :session-id (or (session-id-from parsed) (:session-id @acp*)))

        (= "session/prompt" method)
        (swap! acp* update :in-flight-prompt-ids (fnil conj #{}) (acp-id parsed))))))

(defn- forget-outbound-prompt! [acp* text]
  (when-let [id (acp-id (parse-json-line text))]
    (swap! acp* update :in-flight-prompt-ids disj id)))

(defn- record-acp-inbound! [acp* text]
  (doseq [line (str/split-lines text)
          :let [parsed (parse-json-line line)]
          :when (map? parsed)]
    (when-let [sid (session-id-from parsed)]
      (swap! acp* assoc :session-id sid))
    (when (and (contains? parsed :id) (not (:method parsed)))
      (swap! acp* update :in-flight-prompt-ids disj (:id parsed)))))

(defn- response-id [line]
  (let [parsed (parse-json-line line)]
    (when (and (map? parsed) (contains? parsed :id) (not (:method parsed)))
      (:id parsed))))

(defn- strip-replayed-output
  "After a fresh start the proxy replays initialize + session/load. Until their
   responses arrive, every stdout line is replay output (the load streams the
   whole transcript first), so drop whole lines up to and including the last
   replayed response. Frames are byte chunks: hold a partial line until it ends.
   Returns the text to pass on, or nil."
  [acp* text]
  (if (empty? (:replay-ids @acp*))
    text
    (loop [buf (str (:replay-buffer @acp*) text)]
      (let [nl   (str/index-of buf "\n")
            line (if nl (subs buf 0 nl) (when (map? (parse-json-line buf)) buf))]
        (cond
          (empty? (:replay-ids @acp*)) (do (swap! acp* assoc :replay-buffer "") (not-empty buf))
          (nil? line)                  (do (swap! acp* assoc :replay-buffer buf) nil)
          :else                        (do (swap! acp* update :replay-ids disj (response-id line))
                                           (recur (if nl (subs buf (inc nl)) ""))))))))

(defn- send-stdin! [conn acp* entry]
  (if (= :close entry)
    (ws/ws-send! conn (protocol/encode-frame protocol/stdin-close-frame))
    (let [line (str/trim-newline entry)]
      (record-acp-outbound! acp* line)
      (try
        (ws/ws-send! conn (protocol/encode-frame (protocol/stdin-frame entry)))
        (catch Exception e
          (forget-outbound-prompt! acp* line)
          (throw e))))))

(defn- send-or-hold!
  "Send `entries` in order on `conn`. On the first failure the rest are held
   and the outbox is marked down; they go out when the connection is back."
  [outbox* conn acp* entries]
  (loop [[entry & more :as entries] entries]
    (if (empty? entries)
      (swap! outbox* assoc :down? false :held [])
      (if (try (send-stdin! conn acp* entry) true
               (catch Exception e
                 (log/warn :stdin-pump/send-failed :error (.getMessage e))
                 false))
        (recur more)
        (swap! outbox* assoc :down? true :held (vec entries))))))

(defn- offer-stdin! [conn* outbox* acp* entry]
  (locking outbox*
    (if (:down? @outbox*)
      (swap! outbox* update :held conj entry)
      (send-or-hold! outbox* @conn* acp* [entry]))))

(defn- connection-lost! [outbox*]
  (locking outbox*
    (swap! outbox* assoc :down? true)))

(defn- connection-restored! [conn* outbox* acp* conn]
  (locking outbox*
    (reset! conn* conn)
    (send-or-hold! outbox* conn acp* (:held @outbox*))))

(defn- pump-stdin! [conn* outbox* acp*]
  (future
    (try
      (let [in     (host/in)
            reader (if (instance? BufferedReader in)
                     in
                     (BufferedReader. in))]
        (loop []
          (when-let [line (.readLine reader)]
            (offer-stdin! conn* outbox* acp* (str line "\n"))
            (recur))))
      (offer-stdin! conn* outbox* acp* :close)
      (catch Exception e
        (when-not (instance? InterruptedException e)
          (log/error :stdin-pump/error :throwable e))))))

(defn- authentication-error? [error]
  (let [cause  (loop [e error]
                 (if-let [c (ex-cause e)]
                   (recur c)
                   e))
        class-name (.getName (class cause))
        message    (or (.getMessage cause) "")]
    (or (= "java.net.http.WebSocketHandshakeException" class-name)
        (re-find #"(?i)401|unauthorized|authentication failed" message))))

(defn- connect-error [error url]
  (let [message (or (.getMessage error) "connection failed")]
    (if (authentication-error? error)
      {:code 77 :message (str url " token rejected")}
      {:code 69 :message (str url " is not reachable: " message)})))

(defn- print-connect-error! [error url]
  (let [{:keys [message]} (connect-error error url)]
    (binding [*out* *err*]
      (println message))))

(defn- connect! [factory url token]
  (factory url {:headers (bearer-headers token)}))

(defn- first-frame!
  ([conn] (some-> (ws/ws-receive! conn) protocol/parse-frame))
  ([conn timeout-ms] (some-> (ws/ws-receive! conn timeout-ms) protocol/parse-frame)))

(defn- send-start! [conn argv cwd]
  (let [stdout-tty (boolean (*stdout-tty?*))]
    (ws/ws-send! conn (protocol/encode-frame (apply protocol/start-frame argv
                                                    (concat (when cwd [:cwd cwd])
                                                            (when stdout-tty [:stdout-tty true])))))))

(defn- start-connection! [factory url argv token cwd]
  (let [conn        (connect! factory url token)
        _           (send-start! conn argv cwd)
        first-frame (first-frame! conn)]
    {:conn          conn
     :initial-frame (when-not (= "start-ack" (:type first-frame)) first-frame)
     :stream-id     (:stream-id first-frame)
     :grace-ms      (:grace-ms first-frame)}))

(defn- attach-connection! [factory url token stream-id]
  (let [conn (connect! factory url token)]
    (when (seq stream-id)
      (ws/ws-send! conn (protocol/encode-frame (protocol/attach-frame stream-id))))
    conn))

(defn -reconnect-window-ms []
  (let [raw  (c3env/env "ISAAC_REMOTE_RECONNECT_SECS")
        secs (or (some-> raw str parse-long) DEFAULT-RECONNECT-WINDOW-SECS)]
    (* 1000 (max 0 secs))))

(defn -next-delay-ms [attempt]
  (min RECONNECT-MAX-DELAY-MS
       (long (* RECONNECT-INITIAL-DELAY-MS (Math/pow 2 (dec attempt))))))

(defn- grace-left? [elapsed-ms grace-ms]
  (< elapsed-ms (or grace-ms DEFAULT-SERVER-GRACE-MS)))

(defn- unknown-stream-error? [frame]
  (and (= "error" (:type frame))
       (let [message (or (:message frame) "")]
         (or (str/includes? (str/lower-case message) "unknown stream")
             (str/includes? (str/lower-case message) "unknown-stream")))))

(defn- replay-acp-handshake! [conn acp*]
  (let [{:keys [initialize session-handshake session-id session-handshake-id]} @acp*
        load-line (when (or session-handshake session-id)
                    (if (and session-id session-handshake)
                      (let [parsed (or (parse-json-line session-handshake) {})]
                        (json/generate-string
                          (-> parsed
                              (assoc :method "session/load")
                              (assoc-in [:params :sessionId] session-id)
                              (cond-> session-handshake-id (assoc :id session-handshake-id)))))
                      session-handshake))
        lines     (cond-> []
                    initialize (conj initialize)
                    load-line (conj load-line))]
    (doseq [line lines]
      (ws/ws-send! conn (protocol/encode-frame (protocol/stdin-frame (str (str/trim-newline line) "\n")))))
    (swap! acp* assoc :replay-ids (set (keep (comp acp-id parse-json-line) lines)) :replay-buffer "")))

(def LOST-PROMPT-MESSAGE
  "isaac remote: the server restarted before answering this prompt; it was not completed")

(defn- fail-in-flight-prompts! [acp*]
  (doseq [prompt-id (sort-by str (:in-flight-prompt-ids @acp*))]
    (println (json/generate-string {:jsonrpc "2.0"
                                    :id      prompt-id
                                    :error   {:code -32603 :message LOST-PROMPT-MESSAGE}})))
  (flush)
  (swap! acp* dissoc :in-flight-prompt-ids))

(def GAVE-UP-MESSAGE
  "isaac remote: could not reconnect to the server; this request was not completed")

(defn- held-request-ids [held]
  (keep #(when (string? %)
           (let [parsed (parse-json-line (str/trim-newline %))]
             (when (and (map? parsed) (:method parsed) (contains? parsed :id))
               (:id parsed))))
        held))

(defn- fail-pending-requests!
  "The proxy is giving up. Every request the server took but never answered and
   every request still held gets a JSON-RPC error, one per line, so the client
   does not have to infer failure from EOF. Notifications get nothing."
  [outbox* acp*]
  (locking outbox*
    (doseq [id (distinct (concat (sort-by str (:in-flight-prompt-ids @acp*))
                                 (held-request-ids (:held @outbox*))))]
      (println (json/generate-string {:jsonrpc "2.0"
                                      :id      id
                                      :error   {:code -32603 :message GAVE-UP-MESSAGE}})))
    (flush)
    (swap! outbox* assoc :held [])
    (swap! acp* dissoc :in-flight-prompt-ids)))

(defn- start-fresh! [factory url argv token cwd acp*]
  (let [{:keys [conn] :as started} (start-connection! factory url argv token cwd)]
    (when (acp-command? argv)
      (replay-acp-handshake! conn acp*)
      (fail-in-flight-prompts! acp*))
    (status-line! "isaac remote: restarted")
    started))

(defn- try-reconnect-once! [factory url token stream-id argv cwd acp*]
  (try
    (if (seq stream-id)
      (let [conn  (attach-connection! factory url token stream-id)
            frame (first-frame! conn *attach-quiet-ms*)]
        (cond
          (unknown-stream-error? frame)
          (do
            (ws/ws-close! conn)
            (assoc (start-fresh! factory url argv token cwd acp*) :status :restarted))

          :else
          (do
            (status-line! "isaac remote: reattached")
            {:conn          conn
             :initial-frame (when-not (= "start-ack" (:type frame)) frame)
             :stream-id     stream-id
             :grace-ms      (when (= "attach-ack" (:type frame)) (:grace-ms frame))
             :status        :reattached})))
      (assoc (start-fresh! factory url argv token cwd acp*) :status :restarted))
    (catch Exception _
      nil)))

(defn- reconnect-give-up! [attempts]
  (status-line! (str "isaac remote: could not reconnect within "
                     (long (/ (-reconnect-window-ms) 1000)) "s (" attempts " attempts)"))
  nil)

(defn- reconnected! [attempts elapsed-ms]
  (when (> attempts 1)
    (status-line! (format "isaac remote: reconnected after %d attempts in %.1f s" attempts (/ elapsed-ms 1000.0)))))

(defn- log-attempt? [attempt logged-at now]
  (or (= 1 attempt) (>= (- now logged-at) RECONNECT-LOG-INTERVAL-MS)))

(defn- reconnect!
  "Retry every FAST-RETRY-MS while the server's grace window (from start-ack)
   lasts, so a reattach is never late; after it, back off from the start."
  [factory url token stream-id grace-ms argv cwd acp*]
  (let [window-ms (-reconnect-window-ms)
        started   (*now-ms*)]
    (loop [attempt   1
           backoff   0
           logged-at started]
      (if (>= (- (*now-ms*) started) window-ms)
        (reconnect-give-up! (dec attempt))
        (let [now       (*now-ms*)
              log?      (log-attempt? attempt logged-at now)
              logged-at (if log? now logged-at)]
          (when log?
            (status-line! (str "isaac remote: reconnecting (attempt " attempt ")…")))
          (if-let [result (try-reconnect-once! factory url token stream-id argv cwd acp*)]
            (do (reconnected! attempt (- (*now-ms*) started))
                result)
            (let [elapsed   (- (*now-ms*) started)
                  remaining (max 0 (- window-ms elapsed))
                  fast?     (grace-left? elapsed grace-ms)
                  backoff   (if fast? backoff (inc backoff))
                  delay-ms  (if fast? FAST-RETRY-MS (-next-delay-ms backoff))
                  sleep-ms  (min delay-ms remaining)]
              (when (pos? sleep-ms)
                (*sleep-fn* sleep-ms))
              (if (>= (- (*now-ms*) started) window-ms)
                (reconnect-give-up! attempt)
                (recur (inc attempt) backoff logged-at)))))))))

(defn- handle-frame! [frame stdin-fut acp*]
  (cond
    (= "error" (:type frame))
    (if (unknown-stream-error? frame)
      {:done? false :unknown-stream? true}
      (do
        (future-cancel stdin-fut)
        (binding [*out* *err*] (println (:message frame)))
        {:done? true :code 1}))

    (= "exit" (:type frame))
    (do
      (future-cancel stdin-fut)
      {:done? true :code (long (or (:code frame) 0))})

    (= "stdout" (:type frame))
    (do
      (when-let [text (strip-replayed-output acp* (protocol/b64-decode (:data frame)))]
        (record-acp-inbound! acp* text)
        (print text)
        (flush))
      {:done? false})

    :else
    (do
      (render-frame! frame)
      {:done? false})))

(defn- apply-fresh-start! [factory conn* outbox* url argv token cwd acp* stdin-fut]
  (connection-lost! outbox*)
  (if-let [fresh (try
                   (start-fresh! factory url argv token cwd acp*)
                   (catch Exception _ nil))]
    (do
      (connection-restored! conn* outbox* acp* (:conn fresh))
      {:pending (:initial-frame fresh) :stream-id (:stream-id fresh) :grace-ms (:grace-ms fresh)})
    (do
      (fail-pending-requests! outbox* acp*)
      (future-cancel stdin-fut)
      {:code 1})))

(defn- await-exit-code! [factory {:keys [conn* outbox* initial-frame url token stream-id grace-ms argv cwd acp*]} stdin-fut]
  (loop [pending-frame initial-frame
         stream-id     stream-id
         grace-ms      grace-ms]
    (if pending-frame
      (let [{:keys [done? code unknown-stream?]} (handle-frame! pending-frame stdin-fut acp*)]
        (cond
          done?           code
          unknown-stream? (let [next (apply-fresh-start! factory conn* outbox* url argv token cwd acp* stdin-fut)]
                            (if (:code next)
                              (:code next)
                              (recur (:pending next) (:stream-id next) (:grace-ms next))))
          :else           (recur nil stream-id grace-ms)))
      (let [raw   (ws/ws-receive! @conn*)
            frame (some-> raw protocol/parse-frame)]
        (cond
          frame
          (let [{:keys [done? code unknown-stream?]} (handle-frame! frame stdin-fut acp*)]
            (cond
              done?           code
              unknown-stream? (let [next (apply-fresh-start! factory conn* outbox* url argv token cwd acp* stdin-fut)]
                                (if (:code next)
                                  (:code next)
                                  (recur (:pending next) (:stream-id next) (:grace-ms next))))
              :else           (recur nil stream-id grace-ms)))

          :else
          (if-let [result (do (connection-lost! outbox*)
                              (reconnect! factory url token stream-id grace-ms argv cwd acp*))]
            (do
              (connection-restored! conn* outbox* acp* (:conn result))
              (recur (:initial-frame result)
                     (or (:stream-id result) stream-id)
                     (if (= :restarted (:status result)) (:grace-ms result) (or (:grace-ms result) grace-ms))))
            (do
              (fail-pending-requests! outbox* acp*)
              (future-cancel stdin-fut)
              1)))))))

(defn run-proxy!
  "Open a WebSocket to `url`, ship `argv`, relay local stdio, and return the
   server's exit code."
  [{:keys [url argv token cwd connection-factory]
    :or   {argv []}}]
  (try
    (let [factory   (or connection-factory *connection-factory* ws/connect!)
          started   (start-connection! factory url argv token cwd)
          conn*     (atom (:conn started))
          outbox*   (atom {:down? false :held []})
          acp*      (atom {})
          stdin-fut (pump-stdin! conn* outbox* acp*)]
      (try
        (await-exit-code! factory {:conn*         conn*
                                   :outbox*       outbox*
                                   :initial-frame (:initial-frame started)
                                   :stream-id     (:stream-id started)
                                   :grace-ms      (:grace-ms started)
                                   :token         token
                                   :url           url
                                   :argv          argv
                                   :cwd           cwd
                                   :acp*          acp*}
                          stdin-fut)
        (finally
          (some-> @conn* ws/ws-close!))))
    (catch Exception e
      (print-connect-error! e url)
      (:code (connect-error e url)))))
