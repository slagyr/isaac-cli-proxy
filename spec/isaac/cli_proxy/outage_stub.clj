(ns isaac.cli-proxy.outage-stub
  "A loopback /cli stub for reconnect timing: connects are refused while a fake
   clock, advanced only by the proxy's sleeps, is inside an outage. Used by
   reconnect_polish_spec and grace_retry_steps."
  (:require
    [isaac.cli-proxy.protocol :as protocol]
    [isaac.cli-proxy.proxy :as proxy]
    [isaac.cli-proxy.ws :as ws])
  (:import
    (java.io BufferedReader StringReader StringWriter)
    (java.net ConnectException)))

(defn- send-frames! [conn frames]
  (doseq [frame frames]
    (ws/ws-send! conn (protocol/encode-frame frame))))

(defn run-outages
  "The stub starts the command with `start-ack`, then drops the link for each
   outage's :down-ms in turn. Each reattach is answered with the outage's
   :attach-ack; after the last one the command exits 0. Returns the proxy's exit
   code, every sleep, stderr and stdout."
  [start-ack outages]
  (let [transport (ws/loopback-transport)
        clock     (atom 0)
        up-at     (atom 0)
        sleeps    (atom [])
        err       (StringWriter.)
        out       (StringWriter.)
        factory   (fn [url opts]
                    (when (< @clock @up-at)
                      (throw (ConnectException. "Connection refused")))
                    (ws/connect-loopback! transport url opts))]
    (future
      (let [server (ws/accept-loopback! transport)]
        (ws/ws-receive! server)
        (send-frames! server [start-ack])
        (reset! up-at (+ @clock (:down-ms (first outages))))
        (ws/ws-close! server))
      (loop [[{:keys [attach-ack]} & more] outages]
        (let [server (ws/accept-loopback! transport)]
          (ws/ws-receive! server)
          (send-frames! server [attach-ack])
          (if-let [next-outage (first more)]
            (do (reset! up-at (+ @clock (:down-ms next-outage)))
                (ws/ws-close! server)
                (recur more))
            (send-frames! server [{:type "exit" :code 0}])))))
    (let [code (binding [*out*          out
                         *err*          err
                         *in*           (BufferedReader. (StringReader. ""))
                         proxy/*now-ms*   (fn [] @clock)
                         proxy/*sleep-fn* (fn [d] (swap! sleeps conj d) (swap! clock + d))]
                 (proxy/run-proxy! {:url "ws://stub/cli" :argv ["acp"] :connection-factory factory}))]
      {:code code :sleeps @sleeps :err (str err) :out (str out)})))
