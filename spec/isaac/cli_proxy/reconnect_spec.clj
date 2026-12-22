(ns isaac.cli-proxy.reconnect-spec
  "An ACP client keeps writing stdin while `isaac remote` reconnects after a
   server restart. Every line must reach the new server (or fail loudly), the
   stdin pump must survive a failed send, and no prompt the server never
   answered may be reported as a successful end_turn."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [isaac.cli-proxy.protocol :as protocol]
    [isaac.cli-proxy.proxy :as sut]
    [isaac.cli-proxy.ws :as ws]
    [speclj.core :refer :all])
  (:import
    (java.io IOException StringWriter)
    (java.util.concurrent LinkedBlockingQueue)))

(def ^:private wait-ms 3000)

;; A socket whose server died. :throws is ws/RealWs after the peer is gone
;; (java.net.http fails sendText with IOException "Output closed"; checked
;; against a killed server). :drops is a half-open socket: the bytes vanish
;; and nothing says so. LoopbackWs drops silently, so the old specs never threw.
(defn- dead-socket-ws [inner dead? mode]
  (reify ws/WsConnection
    (ws-send! [_ message]
      (if @dead?
        (when (= :throws mode) (throw (IOException. "Output closed")))
        (ws/ws-send! inner message)))
    (ws-receive! [_] (ws/ws-receive! inner))
    (ws-receive! [_ timeout-ms] (ws/ws-receive! inner timeout-ms))
    (ws-close! [_] (ws/ws-close! inner))))

(defn- fake-server [mode]
  (let [transport (ws/reconnectable-transport)
        sockets   (atom [])
        on-connect (atom nil)]
    {:transport  transport
     :sockets    sockets
     :on-connect on-connect
     :factory    (fn [url opts]
                  (some-> @on-connect (apply [(count @sockets)]))
                  (let [dead? (atom false)
                        conn  (dead-socket-ws (ws/connect-loopback! transport url opts) dead? mode)]
                    (swap! sockets conj dead?)
                    conn))}))

(defn- kill-sockets!
  "The server process dies: its sockets are dead, but the proxy's reader has
   not seen the close yet."
  [{:keys [sockets]}]
  (doseq [dead? @sockets] (reset! dead? true)))

(defn- kill-server!
  "The server process dies: every socket is dead and connects are refused."
  [{:keys [transport] :as srv}]
  (kill-sockets! srv)
  (ws/drop-loopback! transport))

(defn- new-server! [servers mode]
  (let [srv (fake-server mode)]
    (swap! servers conj srv)
    srv))

(defn- revive-server! [{:keys [transport]}]
  (ws/restore-loopback! transport))

;; stdin the test writes line by line. `reads` counts read calls: the pump only
;; asks for more input after it has finished handling the previous line, so
;; reads = lines handled + 1 is a deterministic "the pump is done with it".
(defn- scripted-stdin []
  (let [chunks (LinkedBlockingQueue.)
        reads  (atom 0)]
    {:chunks chunks
     :reads  reads
     :reader (proxy [java.io.Reader] []
               (read
                 ([] (throw (UnsupportedOperationException.)))
                 ([cbuf off len]
                  (swap! reads inc)
                  (let [chunk (.take chunks)]
                    (if (= ::eof chunk)
                      -1
                      (let [chars (.toCharArray ^String chunk)
                            n     (alength chars)]
                        (assert (<= n len))
                        (System/arraycopy chars 0 cbuf off n)
                        n)))))
               (close []))}))

(defn- type-line! [{:keys [chunks]} m]
  (.put chunks (str (json/generate-string m) "\n")))

(defn- close-stdin! [{:keys [chunks]}] (.put chunks ::eof))

(defn- await-reads [{:keys [reads]} n]
  (let [deadline (+ (System/currentTimeMillis) wait-ms)]
    (loop []
      (cond
        (>= @reads n) true
        (> (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 5) (recur))))))

(defn- accept! [{:keys [transport]}]
  (loop [n 0]
    (or (ws/accept-loopback! transport)
        (when (< n 3) (recur (inc n))))))

(defn- frame! [server]
  (some-> (ws/ws-receive! server wait-ms) (#(when (string? %) %)) protocol/parse-frame))

(defn- stdin-json! [server]
  (let [frame (frame! server)]
    (when (= "stdin" (:type frame))
      (json/parse-string (protocol/b64-decode (:data frame)) true))))

(defn- reply-lines!
  "One stdout frame carrying several JSON-RPC lines (frames are byte chunks, not lines)."
  [server ms]
  (ws/ws-send! server (protocol/encode-frame {:type "stdout" :data (protocol/b64-encode (apply str (map #(str (json/generate-string %) "\n") ms)))})))

(defn- reply! [server m] (reply-lines! server [m]))

(defn- answer-handshake! [server]
  (let [init (stdin-json! server)
        sess (stdin-json! server)]
    (reply! server {:jsonrpc "2.0" :id (:id init) :result {}})
    (reply! server {:jsonrpc "2.0" :id (:id sess) :result {:sessionId "S"}})
    [init sess]))

(defn- prompt [id text]
  {:jsonrpc "2.0" :id id :method "session/prompt"
   :params  {:sessionId "S" :prompt [{:type "text" :text text}]}})

(defn- stdout-messages [out*]
  (keep #(try (json/parse-string % true) (catch Exception _ ::unparseable))
        (remove str/blank? (str/split-lines (str out*)))))

(defn- responses-for [out* id]
  (filter #(and (map? %) (= id (:id %))) (stdout-messages out*)))

(defn- await-response [out* id]
  (let [deadline (+ (System/currentTimeMillis) wait-ms)]
    (loop []
      (cond
        (seq (responses-for out* id)) true
        (> (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 5) (recur))))))

(defn- flush-marker!
  "stdout renders in order: once this notification shows, everything the proxy
   printed before reading it (such as a synthesized response) is visible too."
  [server out*]
  (reply! server {:jsonrpc "2.0" :id "marker" :method "session/update" :params {}})
  (await-response out* "marker"))

(defn- fresh-start-after-restart!
  "The reconnect attaches, the restarted server has no such stream, the proxy
   starts fresh: answer the replayed initialize + session/load."
  [srv]
  (let [attach (accept! srv)]
    (should= "attach" (:type (frame! attach)))
    (ws/ws-send! attach (protocol/encode-frame {:type "error" :message "unknown stream s-1"}))
    (let [server (accept! srv)]
      (should= "start" (:type (frame! server)))
      (ws/ws-send! server (protocol/encode-frame {:type "start-ack" :stream-id "s-2"}))
      (let [[init load] (answer-handshake! server)]
        (should= "initialize" (:method init))
        (should= "session/load" (:method load)))
      server)))

(defn- run-remote! [srv stdin]
  (future
    (binding [*in* (:reader stdin)]
      (sut/run-proxy! {:url "ws://stub/cli" :argv ["acp"] :connection-factory (:factory srv)}))))

(defn- first-connection! [srv stdin]
  (let [server (accept! srv)]
    (should= "start" (:type (frame! server)))
    (ws/ws-send! server (protocol/encode-frame {:type "start-ack" :stream-id "s-1"}))
    (type-line! stdin {:jsonrpc "2.0" :id 1 :method "initialize" :params {}})
    (type-line! stdin {:jsonrpc "2.0" :id 2 :method "session/new" :params {}})
    (answer-handshake! server)
    server))

(defn- prompt-during-reconnect!
  "The server dies, a prompt is typed while the proxy is reconnecting, the
   server comes back with no memory of the stream. The prompt must reach the
   restarted server once, its real answer must be the only answer, and a later
   prompt must still be pumped."
  [srv stdin in-reconnect release out* typed]
  (let [code (run-remote! srv stdin)]
    (first-connection! srv stdin)
    (should (await-reads stdin 3))
    (if (= :before-the-drop-is-seen typed)
      (do (kill-sockets! srv)
          (type-line! stdin (prompt 3 "into the dead socket"))
          (should (await-reads stdin 4))
          (kill-server! srv)
          (should= true (deref in-reconnect wait-ms false)))
      (do (kill-server! srv)
          (should= true (deref in-reconnect wait-ms false))
          (type-line! stdin (prompt 3 "during"))))
    (let [pump-alive? (await-reads stdin 4)]
      (revive-server! srv)
      (deliver release true)
      (let [server (fresh-start-after-restart! srv)
            p3     (stdin-json! server)]
        (should= 3 (:id p3))
        (should= "session/prompt" (:method p3))
        (reply! server {:jsonrpc "2.0" :id 3 :result {:stopReason "end_turn" :note "real"}})
        (type-line! stdin (prompt 4 "after"))
        (let [p4 (stdin-json! server)]
          (should= 4 (:id p4))
          (reply! server {:jsonrpc "2.0" :id 4 :result {:stopReason "end_turn" :note "real"}}))
        (close-stdin! stdin)
        (should= "stdin-close" (:type (frame! server)))
        (ws/ws-send! server (protocol/encode-frame {:type "exit" :code 0})))
      (should= 0 (deref code wait-ms :hung))
      (should pump-alive?)
      (should= [{:jsonrpc "2.0" :id 3 :result {:stopReason "end_turn" :note "real"}}] (responses-for out* 3))
      (should= [{:jsonrpc "2.0" :id 4 :result {:stopReason "end_turn" :note "real"}}] (responses-for out* 4))
      (should-not-contain ::unparseable (stdout-messages out*)))))

(describe "isaac remote acp across a server restart"

  (with out* (StringWriter.))
  (with err* (StringWriter.))
  (with servers (atom []))
  (with srv (new-server! @servers :throws))
  (with stdin (scripted-stdin))
  (with in-reconnect (promise))
  (with release (promise))
  (with stopping (atom false))

  (around [it]
    (binding [*out*          @out*
              *err*          @err*
              sut/*sleep-fn* (fn [_ms]
                               (when @@stopping (throw (InterruptedException. "spec over")))
                               (deliver @in-reconnect true)
                               (deref @release wait-ms nil))]
      (try
        (it)
        (finally
          (reset! @stopping true)
          (deliver @release true)
          (close-stdin! @stdin)
          (doseq [srv @@servers] (ws/drop-loopback-permanently! (:transport srv)))))))

  (it "delivers a prompt typed during the reconnect to the restarted server, and keeps pumping"
    (prompt-during-reconnect! @srv @stdin @in-reconnect @release @out* :during-the-reconnect))

  (it "holds that prompt too when the dead socket swallows sends instead of failing"
    (prompt-during-reconnect! (new-server! @servers :drops) @stdin @in-reconnect @release @out* :during-the-reconnect))

  (it "survives a send that fails on the dead socket before the drop is seen, and delivers that prompt"
    (prompt-during-reconnect! @srv @stdin @in-reconnect @release @out* :before-the-drop-is-seen))

  (it "holds a prompt typed while it starts fresh after an unknown-stream error on a live socket"
    (let [code        (run-remote! @srv @stdin)
          old-server  (first-connection! @srv @stdin)
          connecting  (promise)
          may-connect (promise)]
      (should (await-reads @stdin 3))
      (reset! (:on-connect @srv) (fn [n] (when (= 1 n) (deliver connecting true) (deref may-connect wait-ms nil))))
      (ws/ws-send! old-server (protocol/encode-frame {:type "error" :message "unknown stream s-1"}))
      (should= true (deref connecting wait-ms false))
      (type-line! @stdin (prompt 3 "while starting fresh"))
      (should (await-reads @stdin 4))
      (deliver may-connect true)
      (let [server (accept! @srv)]
        (should= "start" (:type (frame! server)))
        (ws/ws-send! server (protocol/encode-frame {:type "start-ack" :stream-id "s-2"}))
        (answer-handshake! server)
        (let [p3 (stdin-json! server)]
          (should= 3 (:id p3))
          (reply! server {:jsonrpc "2.0" :id 3 :result {:stopReason "end_turn" :note "real"}}))
        (close-stdin! @stdin)
        (should= "stdin-close" (:type (frame! server)))
        (ws/ws-send! server (protocol/encode-frame {:type "exit" :code 0})))
      (should= 0 (deref code wait-ms :hung))
      (should= [{:jsonrpc "2.0" :id 3 :result {:stopReason "end_turn" :note "real"}}] (responses-for @out* 3))))

  (it "keeps the replayed session/load history away from the client, however the frames are cut"
    (let [code   (run-remote! @srv @stdin)
          _      (first-connection! @srv @stdin)
          _      (should (await-reads @stdin 3))
          _      (kill-server! @srv)
          _      (should= true (deref @in-reconnect wait-ms false))
          _      (type-line! @stdin (prompt 3 "during"))
          _      (revive-server! @srv)
          _      (deliver @release true)
          attach (accept! @srv)]
      (should= "attach" (:type (frame! attach)))
      (ws/ws-send! attach (protocol/encode-frame {:type "error" :message "unknown stream s-1"}))
      (let [server  (accept! @srv)
            _       (should= "start" (:type (frame! server)))
            _       (ws/ws-send! server (protocol/encode-frame {:type "start-ack" :stream-id "s-2"}))
            init    (stdin-json! server)
            load    (stdin-json! server)
            history (fn [text] {:jsonrpc "2.0" :method "session/update"
                                :params  {:sessionId "S" :update {:sessionUpdate "agent_message_chunk"
                                                                  :content {:type "text" :text text}}}})
            replay  (apply str (map #(str (json/generate-string %) "\n")
                                    [{:jsonrpc "2.0" :id (:id init) :result {}}
                                     (history "old question") (history "old answer") (history "older answer")
                                     {:jsonrpc "2.0" :id (:id load) :result nil}]))]
        (should= "session/load" (:method load))
        ;; cli-server sends one frame per write: cut the replay at arbitrary byte offsets
        (doseq [chunk (map #(apply str %) (partition-all 37 replay))]
          (ws/ws-send! server (protocol/encode-frame {:type "stdout" :data (protocol/b64-encode chunk)})))
        (should= 3 (:id (stdin-json! server)))
        (reply-lines! server [(history "aftersbx1")
                              {:jsonrpc "2.0" :id 3 :result {:stopReason "end_turn" :note "real"}}])
        (should (await-response @out* 3))
        (close-stdin! @stdin)
        (should= "stdin-close" (:type (frame! server)))
        (ws/ws-send! server (protocol/encode-frame {:type "exit" :code 0})))
      (should= 0 (deref code wait-ms :hung))
      (let [texts (keep #(get-in % [:params :update :content :text]) (stdout-messages @out*))]
        (should= ["aftersbx1"] texts))
      (should= [{:jsonrpc "2.0" :id 3 :result {:stopReason "end_turn" :note "real"}}] (responses-for @out* 3))
      (should= [1 2 3] (keep #(when (and (map? %) (not (:method %))) (:id %)) (stdout-messages @out*)))
      (should-not-contain ::unparseable (stdout-messages @out*))))

  (it "answers every prompt the old server took but never finished with an error, not end_turn"
    (let [code   (run-remote! @srv @stdin)
          server (first-connection! @srv @stdin)]
      (type-line! @stdin (prompt 3 "lost"))
      (type-line! @stdin (assoc-in (prompt 5 "lost too") [:params :sessionId] "T"))
      (should= 3 (:id (stdin-json! server)))
      (should= 5 (:id (stdin-json! server)))
      (should (await-reads @stdin 5))
      (kill-server! @srv)
      (should= true (deref @in-reconnect wait-ms false))
      (revive-server! @srv)
      (deliver @release true)
      (let [server (fresh-start-after-restart! @srv)]
        (flush-marker! server @out*)
        (close-stdin! @stdin)
        (should= "stdin-close" (:type (frame! server)))
        (ws/ws-send! server (protocol/encode-frame {:type "exit" :code 0}))
        (should= 0 (deref code wait-ms :hung))
        (doseq [id [3 5]
                :let [[r :as rs] (responses-for @out* id)]]
          (should= 1 (count rs))
          (should-be-nil (:result r))
          (should (re-find #"restart" (str (get-in r [:error :message])))))
        (should= 1 (count (responses-for @out* "marker"))))))

  (it "does not answer a finished prompt a second time after a restart"
    (let [code   (run-remote! @srv @stdin)
          server (first-connection! @srv @stdin)]
      (type-line! @stdin (prompt 3 "done"))
      (should= 3 (:id (stdin-json! server)))
      (reply-lines! server [{:jsonrpc "2.0" :method "session/update" :params {:sessionId "S"}}
                            {:jsonrpc "2.0" :id 3 :result {:stopReason "end_turn" :note "real"}}])
      (should (await-response @out* 3))
      (kill-server! @srv)
      (should= true (deref @in-reconnect wait-ms false))
      (revive-server! @srv)
      (deliver @release true)
      (let [server (fresh-start-after-restart! @srv)]
        (flush-marker! server @out*)
        (close-stdin! @stdin)
        (should= "stdin-close" (:type (frame! server)))
        (ws/ws-send! server (protocol/encode-frame {:type "exit" :code 0}))
        (should= 0 (deref code wait-ms :hung))
        (should= [{:jsonrpc "2.0" :id 3 :result {:stopReason "end_turn" :note "real"}}] (responses-for @out* 3))
        (should= 1 (count (responses-for @out* "marker")))))))
