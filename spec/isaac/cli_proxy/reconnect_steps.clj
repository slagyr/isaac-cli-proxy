(ns isaac.cli-proxy.reconnect-steps
  "Steps for features/reconnect.feature: an acp remote across a server restart.
   The same deterministic stub as spec/isaac/cli_proxy/reconnect_spec.clj: a
   loopback transport whose sockets can die before the proxy notices, scripted
   stdin that counts reads, and a reconnect held open through proxy/*sleep-fn*."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [gherclj.core :as g :refer [defgiven defwhen defthen helper!]]
    [isaac.cli-proxy.protocol :as protocol]
    [isaac.cli-proxy.proxy :as proxy]
    [isaac.cli-proxy.ws :as ws]
    [speclj.core :refer [should should=]])
  (:import
    (java.io IOException StringWriter)
    (java.util.concurrent LinkedBlockingQueue)))

(helper! isaac.cli-proxy.reconnect-steps)

(def ^:private wait-ms 3000)

(defn- await-true [f]
  (let [deadline (+ (System/currentTimeMillis) wait-ms)]
    (loop []
      (cond
        (f) true
        (> (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 5) (recur))))))

;; --- the stub server --------------------------------------------------------

(defn- dead-socket-ws
  "A socket whose server died. :throws is ws/RealWs after the peer is gone
   (sendText fails with \"Output closed\"); :drops is a half-open socket that
   swallows the bytes and says nothing."
  [inner dead? mode]
  (reify ws/WsConnection
    (ws-send! [_ message]
      (if @dead?
        (when (= :throws @mode) (throw (IOException. "Output closed")))
        (ws/ws-send! inner message)))
    (ws-receive! [_] (ws/ws-receive! inner))
    (ws-receive! [_ timeout-ms] (ws/ws-receive! inner timeout-ms))
    (ws-close! [_] (ws/ws-close! inner))))

(defn- stub [] (g/get :reconnect-stub))

(defn- accept! []
  (let [transport (:transport (stub))]
    (loop [n 0]
      (or (ws/accept-loopback! transport)
          (when (< n 3) (recur (inc n)))))))

(defn- frame! [server]
  (some-> (ws/ws-receive! server wait-ms) (#(when (string? %) %)) protocol/parse-frame))

(defn- send-frame! [server frame] (ws/ws-send! server (protocol/encode-frame frame)))

(defn- stdin-json! [server]
  (let [frame (frame! server)]
    (when (= "stdin" (:type frame))
      (json/parse-string (protocol/b64-decode (:data frame)) true))))

(defn- reply-lines!
  "One stdout frame carrying several JSON-RPC lines (frames are byte chunks, not lines)."
  [server ms]
  (send-frame! server {:type "stdout" :data (protocol/b64-encode (apply str (map #(str (json/generate-string %) "\n") ms)))}))

(defn- reply! [server m] (reply-lines! server [m]))

;; --- the acp client side ----------------------------------------------------

(defn- type-line! [m] (.put ^LinkedBlockingQueue (:chunks (stub)) (str (json/generate-string m) "\n")))

(defn- await-reads [n] (await-true #(>= @(:reads (stub)) n)))

(defn- client-messages []
  (keep #(try (json/parse-string % true) (catch Exception _ ::unparseable))
        (remove str/blank? (str/split-lines (str (:out (stub)))))))

(defn- responses-for [id] (filter #(and (map? %) (= id (:id %))) (client-messages)))

(defn- prompt [id session text]
  {:jsonrpc "2.0" :id id :method "session/prompt"
   :params  {:sessionId session :prompt [{:type "text" :text text}]}})

(defn- scripted-reader [chunks reads]
  (proxy [java.io.Reader] []
    (read
      ([] (throw (UnsupportedOperationException.)))
      ([cbuf off _len]
       (swap! reads inc)
       (let [chunk (.take ^LinkedBlockingQueue chunks)]
         (if (= ::eof chunk)
           -1
           (let [chars (.toCharArray ^String chunk)]
             (System/arraycopy chars 0 cbuf off (alength chars))
             (alength chars))))))
    (close [])))

;; --- steps --------------------------------------------------------------------

(defn restartable-stub [stream-id]
  (let [transport  (ws/reconnectable-transport)
        sockets    (atom [])
        mode       (atom :throws)
        on-connect (atom nil)]
    (g/assoc! :reconnect-stub
              {:transport    transport
               :sockets      sockets
               :mode         mode
               :on-connect   on-connect
               :stream-id    stream-id
               :factory      (fn [url opts]
                               (some-> @on-connect (apply [(count @sockets)]))
                               (let [dead? (atom false)]
                                 (swap! sockets conj dead?)
                                 (dead-socket-ws (ws/connect-loopback! transport url opts) dead? mode)))
               :chunks       (LinkedBlockingQueue.)
               :reads        (atom 0)
               :out          (StringWriter.)
               :err          (StringWriter.)
               :in-reconnect (promise)
               :release      (promise)
               :stopping     (atom false)
               :clock        (atom 0)})))

(defn remote-running []
  (let [{:keys [chunks reads out err in-reconnect release stopping factory clock]} (stub)
        exit (binding [*in*            (scripted-reader chunks reads)
                       *out*           out
                       *err*           err
                       proxy/*now-ms*   (fn [] @clock)
                       proxy/*sleep-fn* (fn [_ms]
                                          (when @stopping (throw (InterruptedException. "scenario over")))
                                          (deliver in-reconnect true)
                                          (deref release wait-ms nil))]
               (future (proxy/run-proxy! {:url "ws://stub/cli" :argv ["acp"] :connection-factory factory})))]
    (g/update! :reconnect-stub assoc :exit exit)))

(defn handshake-completed [session]
  (let [server (accept!)]
    (should= "start" (:type (frame! server)))
    (send-frame! server {:type "start-ack" :stream-id (:stream-id (stub))})
    (type-line! {:jsonrpc "2.0" :id 1 :method "initialize" :params {}})
    (type-line! {:jsonrpc "2.0" :id 2 :method "session/new" :params {}})
    (let [init (stdin-json! server)
          sess (stdin-json! server)]
      (reply! server {:jsonrpc "2.0" :id (:id init) :result {}})
      (reply! server {:jsonrpc "2.0" :id (:id sess) :result {:sessionId session}}))
    (should (await-reads 3))
    (g/update! :reconnect-stub assoc :server server)))

(defn sockets-die-unseen []
  (doseq [dead? @(:sockets (stub))] (reset! dead? true)))

(defn stub-dies []
  (sockets-die-unseen)
  (ws/drop-loopback! (:transport (stub)))
  (g/update! :reconnect-stub assoc :dropped? true))

(defn proxy-logs [text]
  (should= true (deref (:in-reconnect (stub)) wait-ms false))
  (should (await-true #(str/includes? (str (:err (stub))) text))))

(defn client-writes-prompt [id session]
  (let [before @(:reads (stub))]
    (type-line! (prompt id session (str "prompt " id)))
    (should (await-reads (inc before)))))

(defn stub-comes-back-without [stream-id]
  (when-not (:dropped? (stub))   ; the sockets died unseen: now the proxy sees the close
    (stub-dies))
  (should= true (deref (:in-reconnect (stub)) wait-ms false))
  (g/update! :reconnect-stub assoc :replayed? false)
  (ws/restore-loopback! (:transport (stub)))
  (deliver (:release (stub)) true)
  (let [attach (accept!)]
    (should= {:type "attach" :stream-id stream-id} (select-keys (frame! attach) [:type :stream-id]))
    (send-frame! attach {:type "error" :message (str "unknown stream " stream-id)})
    (let [server (accept!)]
      (should= "start" (:type (frame! server)))
      (send-frame! server {:type "start-ack" :stream-id (str stream-id "-new")})
      (g/update! :reconnect-stub assoc :server server))))

(defn restarted-stub-receives [session id]
  (let [server (:server (stub))
        init   (stdin-json! server)
        load   (stdin-json! server)]
    (should= "initialize" (:method init))
    (should= ["session/load" session] [(:method load) (get-in load [:params :sessionId])])
    (reply! server {:jsonrpc "2.0" :id (:id init) :result {}})
    (reply! server {:jsonrpc "2.0" :id (:id load) :result nil})
    (let [p (stdin-json! server)]
      (should= [id "session/prompt"] [(:id p) (:method p)])
      (reply! server {:jsonrpc "2.0" :id id :result {:stopReason "end_turn" :note "from the restarted server"}}))))

(defn one-real-response [id]
  (let [server (:server (stub))]
    ;; stdout is rendered in order: once this marker shows, anything printed before it is visible
    (reply! server {:jsonrpc "2.0" :id "marker" :method "session/update" :params {}})
    (should (await-true #(seq (responses-for "marker"))))
    (should= [{:jsonrpc "2.0" :id id :result {:stopReason "end_turn" :note "from the restarted server"}}]
             (responses-for id))
    (should= [] (filter #(= ::unparseable %) (client-messages)))))

(def ^:private ack-latency-ms
  "An acked attach must release the held prompt well inside the quiet interval
   (proxy/*attach-quiet-ms*, 1000 ms by default), so the ack is what released it."
  500)

(defn- network-back-attach! [stream-id ack?]
  (ws/restore-loopback! (:transport (stub)))
  (deliver (:release (stub)) true)
  (let [attach (accept!)]
    (should= {:type "attach" :stream-id stream-id} (select-keys (frame! attach) [:type :stream-id]))
    (when ack? (send-frame! attach {:type "attach-ack" :stream-id stream-id}))
    (g/update! :reconnect-stub assoc :server attach :acked-at (when ack? (System/currentTimeMillis)))))

(defn network-back-acked [stream-id] (network-back-attach! stream-id true))

(def ^:private buffered-note {:jsonrpc "2.0" :method "session/update" :params {:sessionId "S" :n "buffered"}})

(defn network-back-acked-with-buffer [stream-id]
  (network-back-attach! stream-id true)
  (reply! (:server (stub)) buffered-note))

(defn network-back-buffer-without-ack [stream-id]
  (network-back-attach! stream-id false)
  (reply! (:server (stub)) buffered-note))

(defn buffered-update-once-no-ack [id]
  (should (await-true #(seq (responses-for id))))
  (let [msgs (client-messages)]
    (should= [buffered-note] (filter :method msgs))
    (should (< (.indexOf ^java.util.List msgs buffered-note)
               (.indexOf ^java.util.List msgs (first (responses-for id)))))
    (should (not (str/includes? (str (:out (stub))) "attach-ack")))
    (should (not (str/includes? (str (:err (stub))) "attach-ack")))))

(defn stub-forgets-and-starts-new [message]
  (let [server (:server (stub))]
    (send-frame! server {:type "error" :message message})
    (let [fresh (accept!)]
      (should= "start" (:type (frame! fresh)))
      (send-frame! fresh {:type "start-ack" :stream-id (str (:stream-id (stub)) "-new")})
      (g/update! :reconnect-stub assoc :server fresh :replayed? false))))

(defn stub-refuses-and-forgets [message]
  (reset! (:dropped? (:transport (stub))) true)
  (send-frame! (:server (stub)) {:type "error" :message message}))
(defn network-back-quiet [stream-id] (network-back-attach! stream-id false))

(defn live-stub-receives [id]
  (let [{:keys [server acked-at]} (stub)
        p (stdin-json! server)]
    (should= [id "session/prompt"] [(:id p) (:method p)])
    (when acked-at (should (< (- (System/currentTimeMillis) acked-at) ack-latency-ms)))
    (reply! server {:jsonrpc "2.0" :id id :result {:stopReason "end_turn" :note "from the restarted server"}})))

(defn stub-receives-prompt [id]
  (should= id (:id (stdin-json! (:server (stub))))))

(defn reconnect-window-runs-out []
  (swap! (:clock (stub)) + (* 10 60 60 1000))
  (deliver (:release (stub)) true))

(defn remote-exits-with [code]
  (should= code (deref (:exit (stub)) wait-ms :hung)))

(defn one-error-response [id text]
  (should (await-true #(seq (responses-for id))))
  (let [[r :as rs] (responses-for id)]
    (should= 1 (count rs))
    (should= -32603 (get-in r [:error :code]))
    (should (str/includes? (str (get-in r [:error :message])) text))))

;; --- the four restart scenarios that were @wip ---------------------------------

(defn half-open-sockets [] (reset! (:mode (stub)) :drops))

(defn- answer-replayed-handshake! []
  (when-not (:replayed? (stub))
    (let [server (:server (stub))
          init   (stdin-json! server)
          load   (stdin-json! server)]
      (should= ["initialize" "session/load"] [(:method init) (:method load)])
      (reply! server {:jsonrpc "2.0" :id (:id init) :result {}})
      (reply! server {:jsonrpc "2.0" :id (:id load) :result nil})
      (g/update! :reconnect-stub assoc :replayed? true))))

(defn restarted-stub-receives-prompt [id]
  (answer-replayed-handshake!)
  (let [p (stdin-json! (:server (stub)))]
    (should= [id "session/prompt"] [(:id p) (:method p)])
    (reply! (:server (stub)) {:jsonrpc "2.0" :id id :result {:stopReason "end_turn" :note "real"}})))

(defn stub-sends-error-on-live-socket [message]
  (let [connecting (promise) may-connect (promise)]
    (reset! (:on-connect (stub)) (fn [_] (deliver connecting true) (deref may-connect wait-ms nil)))
    (g/update! :reconnect-stub assoc :connecting connecting :may-connect may-connect)
    (send-frame! (:server (stub)) {:type "error" :message message})))

(defn client-writes-prompt-while-opening [id]
  (should= true (deref (:connecting (stub)) wait-ms false))
  (client-writes-prompt id "S")
  (reset! (:on-connect (stub)) nil)
  (deliver (:may-connect (stub)) true))

(defn new-stream-receives-after-handshake [id]
  (let [server (accept!)]
    (should= "start" (:type (frame! server)))
    (send-frame! server {:type "start-ack" :stream-id (str (:stream-id (stub)) "-new")})
    (g/update! :reconnect-stub assoc :server server :replayed? false)
    (restarted-stub-receives-prompt id)
    (should (await-true #(seq (responses-for id))))))

(defn stub-takes-both-and-dies []
  (let [server (:server (stub))]
    (should= [3 5] [(:id (stdin-json! server)) (:id (stdin-json! server))])
    (stub-dies)))

(defn- settle!
  "Answer the replayed handshake, then flush: once the marker shows, everything
   the proxy printed before it is visible."
  []
  (answer-replayed-handshake!)
  (let [marker (str "marker-" (System/nanoTime))]
    (reply! (:server (stub)) {:jsonrpc "2.0" :id marker :method "session/update" :params {}})
    (should (await-true #(seq (responses-for marker))))))

(defn restart-error-response [id text]
  (settle!)
  (one-error-response id text))

(defn no-end-turn-for [a b]
  (settle!)
  (should= [] (filter #(= "end_turn" (get-in % [:result :stopReason])) (concat (responses-for a) (responses-for b)))))

(defn every-response-own-line []
  (should= [] (filter #(= ::unparseable %) (client-messages))))

(defn stub-answers-with-update-in-same-frame [id]
  (let [server (:server (stub))]
    (should= id (:id (stdin-json! server)))
    (reply-lines! server [{:jsonrpc "2.0" :method "session/update" :params {:sessionId "S"}}
                          {:jsonrpc "2.0" :id id :result {:stopReason "end_turn" :note "real"}}])
    (should (await-true #(seq (responses-for id))))))

(defn stub-dies-and-comes-back-without [stream-id]
  (stub-dies)
  (stub-comes-back-without stream-id))

(defn exactly-one-response [id]
  (settle!)
  (should= [{:jsonrpc "2.0" :id id :result {:stopReason "end_turn" :note "real"}}] (responses-for id)))

(defn- history [session text]
  {:jsonrpc "2.0" :method "session/update"
   :params  {:sessionId session :update {:sessionUpdate "agent_message_chunk" :content {:type "text" :text text}}}})

(defn restarted-stub-replays-history [n session k]
  (let [server (:server (stub))
        init   (stdin-json! server)
        load   (stdin-json! server)
        replay (apply str (map #(str (json/generate-string %) "\n")
                               (concat [{:jsonrpc "2.0" :id (:id init) :result {}}]
                                       (map #(history session (str "old answer " %)) (range n))
                                       [{:jsonrpc "2.0" :id (:id load) :result nil}])))]
    (should= ["initialize" "session/load" session] [(:method init) (:method load) (get-in load [:params :sessionId])])
    ;; cli-server sends one frame per write: cut the replay at arbitrary byte offsets
    (doseq [chunk (map #(apply str %) (partition-all k replay))]
      (send-frame! server {:type "stdout" :data (protocol/b64-encode chunk)}))
    (g/update! :reconnect-stub assoc :replayed? true)))

(defn restarted-stub-answers-with-update [id text]
  (let [server (:server (stub))]
    (should= id (:id (stdin-json! server)))
    (reply-lines! server [(history "S" text) {:jsonrpc "2.0" :id id :result {:stopReason "end_turn" :note "real"}}])
    (should (await-true #(seq (responses-for id))))))

(defn only-update-text [text]
  (should= [text] (keep #(get-in % [:params :update :content :text]) (client-messages))))

(defn no-replayed-responses []
  (should= [1 2 3] (keep #(when (and (map? %) (not (:method %))) (:id %)) (client-messages))))

(defn- stop-stub! []
  (when-let [{:keys [stopping release chunks transport exit]} (stub)]
    (reset! stopping true)
    (deliver release true)
    (.put ^LinkedBlockingQueue chunks ::eof)
    (ws/drop-loopback-permanently! transport)
    (when exit (deref exit wait-ms nil) (future-cancel exit))
    (g/dissoc! :reconnect-stub)))

(g/after-scenario stop-stub!)

(defgiven "a restartable stub /cli server that assigns stream-id {stream-id:string}" isaac.cli-proxy.reconnect-steps/restartable-stub)
(defgiven "an acp remote is running against the restartable stub" isaac.cli-proxy.reconnect-steps/remote-running)
(defgiven "the acp handshake has completed for session {session:string}" isaac.cli-proxy.reconnect-steps/handshake-completed)
(defwhen "the stub server dies" isaac.cli-proxy.reconnect-steps/stub-dies)
(defwhen "the proxy logs {text:string}" isaac.cli-proxy.reconnect-steps/proxy-logs)
(defwhen "the client writes prompt {id:int} on session {session:string}" isaac.cli-proxy.reconnect-steps/client-writes-prompt)
(defwhen "the stub server comes back without stream {stream-id:string}" isaac.cli-proxy.reconnect-steps/stub-comes-back-without)
(defwhen "the network between the proxy and the stub drops" isaac.cli-proxy.reconnect-steps/stub-dies)
(defwhen "the network comes back and the stub acks the attach to {stream-id:string}" isaac.cli-proxy.reconnect-steps/network-back-acked)
(defwhen "the network comes back and the stub accepts the attach to {stream-id:string} without a word" isaac.cli-proxy.reconnect-steps/network-back-quiet)
(defthen "the live stub receives prompt {id:int} before the command prints anything" isaac.cli-proxy.reconnect-steps/live-stub-receives)
(defwhen "the stub receives prompt {id:int}" isaac.cli-proxy.reconnect-steps/stub-receives-prompt)
(defwhen "the reconnect window runs out" isaac.cli-proxy.reconnect-steps/reconnect-window-runs-out)
(defthen "the remote exits with code {code:int}" isaac.cli-proxy.reconnect-steps/remote-exits-with)
(defthen "the client receives one error response for prompt {id:int} mentioning {text:string}" isaac.cli-proxy.reconnect-steps/one-error-response)
(defthen "the restarted stub receives initialize, session/load {session:string}, then prompt {id:int}" isaac.cli-proxy.reconnect-steps/restarted-stub-receives)
(defthen "the client receives exactly one response for prompt {id:int}, the server's own" isaac.cli-proxy.reconnect-steps/one-real-response)

(defgiven "the stub's dead sockets swallow sends without an error" isaac.cli-proxy.reconnect-steps/half-open-sockets)
(defwhen "the stub server's sockets die before the proxy sees the close" isaac.cli-proxy.reconnect-steps/sockets-die-unseen)
(defthen "the restarted stub receives prompt {id:int}" isaac.cli-proxy.reconnect-steps/restarted-stub-receives-prompt)
(defwhen "the stub sends an {message:string} error on the live socket" isaac.cli-proxy.reconnect-steps/stub-sends-error-on-live-socket)
(defwhen "the client writes prompt {id:int} while the proxy is opening the new socket" isaac.cli-proxy.reconnect-steps/client-writes-prompt-while-opening)
(defthen "the new stub stream receives prompt {id:int} after the replayed handshake" isaac.cli-proxy.reconnect-steps/new-stream-receives-after-handshake)
(defwhen "the stub receives both prompts and dies without answering" isaac.cli-proxy.reconnect-steps/stub-takes-both-and-dies)
(defthen "the client receives an error response for prompt {id:int} mentioning {text:string}" isaac.cli-proxy.reconnect-steps/restart-error-response)
(defthen "no response for prompt {a:int} or {b:int} is an end_turn" isaac.cli-proxy.reconnect-steps/no-end-turn-for)
(defthen "every response is on its own line" isaac.cli-proxy.reconnect-steps/every-response-own-line)
(defwhen "the stub answers prompt {id:int} with end_turn in the same frame as a session/update" isaac.cli-proxy.reconnect-steps/stub-answers-with-update-in-same-frame)
(defwhen "the stub server dies and comes back without stream {stream-id:string}" isaac.cli-proxy.reconnect-steps/stub-dies-and-comes-back-without)
(defthen "the client has received exactly one response for prompt {id:int}" isaac.cli-proxy.reconnect-steps/exactly-one-response)
(defwhen "the restarted stub answers initialize, replays {n:int} transcript updates for {session:string}, then answers session/load, cut into {k:int}-byte frames"
  isaac.cli-proxy.reconnect-steps/restarted-stub-replays-history)
(defwhen "the restarted stub answers prompt {id:int} with the update {text:string} and end_turn" isaac.cli-proxy.reconnect-steps/restarted-stub-answers-with-update)
(defthen "the only session/update text the client receives after the restart is {text:string}" isaac.cli-proxy.reconnect-steps/only-update-text)
(defthen "the client receives no response to the replayed initialize or session/load" isaac.cli-proxy.reconnect-steps/no-replayed-responses)
(defwhen "the network comes back, the stub acks the attach to {stream-id:string} and replays a buffered update" isaac.cli-proxy.reconnect-steps/network-back-acked-with-buffer)
(defwhen "the network comes back, the stub replays a buffered update on the attach to {stream-id:string} without an ack" isaac.cli-proxy.reconnect-steps/network-back-buffer-without-ack)
(defthen "the client sees the buffered update once, before the answer to prompt {id:int}, and never an attach-ack" isaac.cli-proxy.reconnect-steps/buffered-update-once-no-ack)
(defwhen "the stub then says {message:string} and starts a new stream" isaac.cli-proxy.reconnect-steps/stub-forgets-and-starts-new)
(defwhen "the stub refuses new connections and says {message:string} on the live socket" isaac.cli-proxy.reconnect-steps/stub-refuses-and-forgets)
