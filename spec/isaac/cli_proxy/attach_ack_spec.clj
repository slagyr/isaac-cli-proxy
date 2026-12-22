(ns isaac.cli-proxy.attach-ack-spec
  "The socket drops while the server stays alive (no restart): `isaac remote`
   reattaches to the same stream inside cli-server's grace window. A line the
   client wrote during the drop is held by the proxy; it must reach the command
   as soon as the attach is known to have worked, not when the command next
   happens to print. cli-server confirms an attach with an attach-ack frame;
   servers that predate it confirm nothing, so a quiet attach (no frame, no
   error) counts as success after *attach-quiet-ms*."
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

;; Older proxies have no *attach-quiet-ms*; the compat examples run on them too.
(def ^:private quiet-var (resolve 'isaac.cli-proxy.proxy/*attach-quiet-ms*))

(defn- dead-socket-ws [inner dead?]
  (reify ws/WsConnection
    (ws-send! [_ message]
      (if @dead?
        (throw (IOException. "Output closed"))
        (ws/ws-send! inner message)))
    (ws-receive! [_] (ws/ws-receive! inner))
    (ws-receive! [_ timeout-ms] (ws/ws-receive! inner timeout-ms))
    (ws-close! [_] (ws/ws-close! inner))))

(defn- fake-server []
  (let [transport (ws/reconnectable-transport)
        sockets   (atom [])]
    {:transport transport
     :factory   (fn [url opts]
                  (let [dead? (atom false)
                        conn  (dead-socket-ws (ws/connect-loopback! transport url opts) dead?)]
                    (swap! sockets conj dead?)
                    conn))
     :sockets   sockets}))

(defn- drop-socket!
  "The TCP connection is cut. The server process lives on and keeps the stream
   in its grace window; new connects are refused until the network is back."
  [{:keys [transport sockets]}]
  (doseq [dead? @sockets] (reset! dead? true))
  (ws/drop-loopback! transport))

(defn- network-back! [{:keys [transport]}] (ws/restore-loopback! transport))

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

(defn- type-line! [{:keys [chunks]} m] (.put chunks (str (json/generate-string m) "\n")))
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

(defn- send! [server m] (ws/ws-send! server (protocol/encode-frame m)))

(defn- reply! [server m]
  (send! server {:type "stdout" :data (protocol/b64-encode (str (json/generate-string m) "\n"))}))

(defn- answer-handshake! [server]
  (let [init (stdin-json! server)
        sess (stdin-json! server)]
    (reply! server {:jsonrpc "2.0" :id (:id init) :result {}})
    (reply! server {:jsonrpc "2.0" :id (:id sess) :result {:sessionId "S"}})))

(defn- prompt [id text]
  {:jsonrpc "2.0" :id id :method "session/prompt"
   :params  {:sessionId "S" :prompt [{:type "text" :text text}]}})

(defn- answer [id] {:jsonrpc "2.0" :id id :result {:stopReason "end_turn" :note "real"}})

(defn- stdout-messages [out*]
  (keep #(try (json/parse-string % true) (catch Exception _ ::unparseable))
        (remove str/blank? (str/split-lines (str out*)))))

(defn- responses-for [out* id]
  (filter #(and (map? %) (= id (:id %)) (not (:method %))) (stdout-messages out*)))

(defn- run-remote! [srv stdin]
  (let [quiet-ms (when quiet-var (var-get quiet-var))]
    (future
      (with-bindings (cond-> {#'*in* (:reader stdin)} quiet-var (assoc quiet-var quiet-ms))
        (sut/run-proxy! {:url "ws://stub/cli" :argv ["acp"] :connection-factory (:factory srv)})))))

(defn- first-connection! [srv stdin]
  (let [server (accept! srv)]
    (should= "start" (:type (frame! server)))
    (send! server {:type "start-ack" :stream-id "s-1"})
    (type-line! stdin {:jsonrpc "2.0" :id 1 :method "initialize" :params {}})
    (type-line! stdin {:jsonrpc "2.0" :id 2 :method "session/new" :params {}})
    (answer-handshake! server)
    (should (await-reads stdin 3))
    server))

(defn- drop-and-type!
  "Cut the socket, wait until the proxy is between reconnect attempts, type
   prompt 3, bring the network back, and return the reattach socket after the
   attach frame."
  [srv stdin in-reconnect release]
  (drop-socket! srv)
  (should= true (deref in-reconnect wait-ms false))
  (type-line! stdin (prompt 3 "during the drop"))
  (should (await-reads stdin 4))
  (network-back! srv)
  (deliver release true)
  (let [attach (accept! srv)]
    (should= {:type "attach" :stream-id "s-1"} (select-keys (frame! attach) [:type :stream-id]))
    attach))

(defn- finish! [server stdin code]
  (close-stdin! stdin)
  (should= "stdin-close" (:type (frame! server)))
  (send! server {:type "exit" :code 0})
  (should= 0 (deref code wait-ms :hung)))

(describe "isaac remote acp across a dropped socket while the server stays alive"

  (with out* (StringWriter.))
  (with err* (StringWriter.))
  (with srv (fake-server))
  (with stdin (scripted-stdin))
  (with in-reconnect (promise))
  (with release (promise))
  (with stopping (atom false))

  (around [it]
    (with-bindings (cond-> {#'*out*          @out*
                            #'*err*          @err*
                            #'sut/*sleep-fn* (fn [_ms]
                                               (when @@stopping (throw (InterruptedException. "spec over")))
                                               (deliver @in-reconnect true)
                                               (deref @release wait-ms nil))}
                     quiet-var (assoc quiet-var 300))
      (try
        (it)
        (finally
          (reset! @stopping true)
          (deliver @release true)
          (close-stdin! @stdin)
          (ws/drop-loopback-permanently! (:transport @srv))))))

  (it "sends a prompt held during the drop as soon as the server acks the attach, before the command prints anything"
    (let [code   (with-bindings (if quiet-var {quiet-var 60000} {}) (run-remote! @srv @stdin))
          _      (first-connection! @srv @stdin)
          attach (drop-and-type! @srv @stdin @in-reconnect @release)]
      (send! attach {:type "attach-ack" :stream-id "s-1"})
      (let [p3 (stdin-json! attach)]
        (should= 3 (:id p3))
        (should= "session/prompt" (:method p3)))
      (reply! attach (answer 3))
      (finish! attach @stdin code)
      (should= [(answer 3)] (responses-for @out* 3))
      (should-contain "reattached" (str @err*))))

  (it "sends the held prompt after a quiet attach to a server that predates attach-ack"
    (let [code   (run-remote! @srv @stdin)
          _      (first-connection! @srv @stdin)
          attach (drop-and-type! @srv @stdin @in-reconnect @release)
          p3     (stdin-json! attach)]
      (should= 3 (:id p3))
      (reply! attach (answer 3))
      (finish! attach @stdin code)
      (should= [(answer 3)] (responses-for @out* 3))))

  (it "fails a prompt flushed after a quiet attach loudly when the unknown-stream error arrives late"
    (let [code   (run-remote! @srv @stdin)
          _      (first-connection! @srv @stdin)
          attach (drop-and-type! @srv @stdin @in-reconnect @release)]
      (should= 3 (:id (stdin-json! attach)))
      (send! attach {:type "error" :message "unknown stream-id: s-1"})
      (let [server (accept! @srv)]
        (should= "start" (:type (frame! server)))
        (send! server {:type "start-ack" :stream-id "s-2"})
        (answer-handshake! server)
        (reply! server {:jsonrpc "2.0" :id "marker" :result {}})
        (finish! server @stdin code))
      (let [[r :as rs] (responses-for @out* 3)]
        (should= 1 (count rs))
        (should-be-nil (:result r))
        (should= -32603 (get-in r [:error :code])))))

  (it "COMPAT never shows an attach-ack to the client and passes the replayed buffer after it in order"
    (let [code   (run-remote! @srv @stdin)
          _      (first-connection! @srv @stdin)
          _      (drop-socket! @srv)
          _      (should= true (deref @in-reconnect wait-ms false))
          _      (network-back! @srv)
          _      (deliver @release true)
          attach (accept! @srv)
          note   {:jsonrpc "2.0" :method "session/update" :params {:sessionId "S" :n "buffered"}}]
      (should= "attach" (:type (frame! attach)))
      (send! attach {:type "attach-ack" :stream-id "s-1"})
      (reply! attach note)
      (type-line! @stdin (prompt 3 "after the reattach"))
      (should= 3 (:id (stdin-json! attach)))
      (reply! attach (answer 3))
      (finish! attach @stdin code)
      (should= [{:jsonrpc "2.0" :id 1 :result {}}
                {:jsonrpc "2.0" :id 2 :result {:sessionId "S"}}
                note
                (answer 3)]
               (stdout-messages @out*))
      (should-not-contain "attach-ack" (str @err*))))

  (it "COMPAT a server without attach-ack that replays a buffer still gets the held prompt, and the client the buffer once"
    (let [code   (run-remote! @srv @stdin)
          _      (first-connection! @srv @stdin)
          attach (drop-and-type! @srv @stdin @in-reconnect @release)
          note   {:jsonrpc "2.0" :method "session/update" :params {:sessionId "S" :n "buffered"}}]
      (reply! attach note)
      (should= 3 (:id (stdin-json! attach)))
      (reply! attach (answer 3))
      (finish! attach @stdin code)
      (should= [note] (filter :method (stdout-messages @out*)))
      (should= [(answer 3)] (responses-for @out* 3)))))

(describe "isaac remote acp giving up on the reconnect"

  (with out* (StringWriter.))
  (with err* (StringWriter.))
  (with srv (fake-server))
  (with stdin (scripted-stdin))
  (with in-reconnect (promise))
  (with release (promise))
  (with clock (atom 0))

  (around [it]
    (binding [*out*          @out*
              *err*          @err*
              sut/*now-ms*   (fn [] @@clock)
              sut/*sleep-fn* (fn [_ms]
                               (deliver @in-reconnect true)
                               (deref @release wait-ms nil)
                               (swap! @clock + (* 10 60 60 1000)))]
      (try
        (it)
        (finally
          (deliver @release true)
          (close-stdin! @stdin)
          (ws/drop-loopback-permanently! (:transport @srv))))))

  (it "answers every held and every unanswered request with an error before it exits, and nothing else"
    (let [code   (run-remote! @srv @stdin)
          server (first-connection! @srv @stdin)]
      (type-line! @stdin (prompt 3 "taken, never answered"))
      (should= 3 (:id (stdin-json! server)))
      (drop-socket! @srv)
      (should= true (deref @in-reconnect wait-ms false))
      (type-line! @stdin (prompt 4 "held"))
      (type-line! @stdin {:jsonrpc "2.0" :method "session/cancel" :params {:sessionId "S"}})
      (type-line! @stdin {:jsonrpc "2.0" :id "srv-1" :result {:outcome "allowed"}})
      (should (await-reads @stdin 7))
      (deliver @release true)
      (should= 1 (deref code wait-ms :hung))
      (should-contain "could not reconnect" (str @err*))
      (doseq [id [3 4]
              :let [[r :as rs] (responses-for @out* id)]]
        (should= 1 (count rs))
        (should-be-nil (:result r))
        (should= -32603 (get-in r [:error :code]))
        (should-contain "could not reconnect" (get-in r [:error :message])))
      (should= [1 2 3 4] (keep #(when (and (map? %) (not (:method %))) (:id %)) (stdout-messages @out*)))
      (should-not-contain ::unparseable (stdout-messages @out*))))

  (it "answers the unanswered prompt with an error when the fresh start after an unknown-stream error fails"
    (let [code   (run-remote! @srv @stdin)
          server (first-connection! @srv @stdin)]
      (type-line! @stdin (prompt 3 "taken, never answered"))
      (should= 3 (:id (stdin-json! server)))
      (reset! (:dropped? (:transport @srv)) true)
      (send! server {:type "error" :message "unknown stream-id: s-1"})
      (should= 1 (deref code wait-ms :hung))
      (let [[r :as rs] (responses-for @out* 3)]
        (should= 1 (count rs))
        (should= -32603 (get-in r [:error :code]))))))
