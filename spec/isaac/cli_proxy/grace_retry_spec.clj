(ns isaac.cli-proxy.grace-retry-spec
  "While cli-server still holds the detached stream (the grace-ms it advertised
   in start-ack, 2000 when it advertised none), isaac remote retries every
   250 ms, so a reattach lands within 250 ms of the link coming back. After the
   grace window the stream is gone anyway, and the proxy backs off from the
   start of its schedule."
  (:require
    [isaac.cli-proxy.protocol :as protocol]
    [isaac.cli-proxy.proxy :as sut]
    [isaac.cli-proxy.ws :as ws]
    [speclj.core :refer :all])
  (:import
    (java.io StringReader)
    (java.net ConnectException)))

(defn- send-frames! [conn frames]
  (doseq [frame frames]
    (ws/ws-send! conn (protocol/encode-frame frame))))

(defn- run-against
  "Run `isaac remote acp` against `server-fn`, which gets the loopback transport
   and `drop!`: (drop! ms) refuses connects for ms of the fake clock that the
   proxy's sleeps advance. Returns {:sleeps [...] :code n :err text}."
  [server-fn]
  (let [transport (ws/loopback-transport)
        clock     (atom 0)
        up-at     (atom 0)
        sleeps    (atom [])
        err*      (java.io.StringWriter.)
        factory   (fn [url opts]
                    (when (< @clock @up-at)
                      (throw (ConnectException. "Connection refused")))
                    (ws/connect-loopback! transport url opts))]
    (future (server-fn transport #(reset! up-at (+ @clock %))))
    (let [code (binding [*out*          (java.io.StringWriter.)
                         *err*          err*
                         *in*           (java.io.BufferedReader. (StringReader. ""))
                         sut/*now-ms*   (fn [] @clock)
                         sut/*sleep-fn* (fn [ms] (swap! sleeps conj ms) (swap! clock + ms))]
                 (sut/run-proxy! {:url                "ws://stub/cli"
                                  :argv               ["acp"]
                                  :connection-factory factory}))]
      {:sleeps @sleeps :code code :err (str err*)})))

(defn- start! [transport drop! start-ack-extra drop-ms]
  (let [server (ws/accept-loopback! transport)]
    (ws/ws-receive! server)
    (send-frames! server [(merge {:type "start-ack" :stream-id "s-1"} start-ack-extra)])
    (drop! drop-ms)
    (ws/ws-close! server)))

(defn- reattach! [transport attach]
  (let [server (ws/accept-loopback! transport)]
    (deliver attach (protocol/parse-frame (ws/ws-receive! server)))
    (send-frames! server [{:type "attach-ack" :stream-id "s-1"}
                          {:type "exit" :code 0}])))

(defn- drop-and-retry
  "start-ack carries `start-ack-extra`; the socket drops at t=0 and connects are
   refused until `link-back-ms`; then the attach is acked and the command exits."
  [start-ack-extra link-back-ms]
  (let [attach (promise)
        result (run-against (fn [transport drop!]
                              (start! transport drop! start-ack-extra link-back-ms)
                              (reattach! transport attach)))]
    (assoc result :attach (deref attach 1000 nil))))

(describe "isaac remote retries fast while the server's grace window lasts"

  (it "retries every 250 ms through the advertised grace window, then backs off from 250 ms"
    (let [{:keys [sleeps code err attach]} (drop-and-retry {:grace-ms 3000} 6000)]
      (should= (concat (repeat 12 250) [250 500 1000 2000]) sleeps)
      (should= {:type "attach" :stream-id "s-1"} attach)
      (should-contain "reattached" err)
      (should= 0 code)))

  (it "reattaches within 250 ms of the link coming back during a 10 s drop under a 30 s grace"
    (let [{:keys [sleeps err]} (drop-and-retry {:grace-ms 30000} 10000)]
      (should= (repeat 40 250) sleeps)
      (should-contain "reattached" err)))

  (it "assumes the old 2 s grace when start-ack advertises none"
    (let [{:keys [sleeps err]} (drop-and-retry {} 3500)]
      (should= (concat (repeat 8 250) [250 500 1000]) sleeps)
      (should-contain "reattached" err)))

  (it "takes the grace window from the new start-ack after a fresh start"
    ;; grace 1000 lapses (link back at 1500), the attach is unknown, the fresh
    ;; start advertises 5000; the next drop retries fast for 5000 ms
    (let [attach (promise)
          {:keys [sleeps err code]}
          (run-against (fn [transport drop!]
                         (start! transport drop! {:grace-ms 1000} 1500)
                         (let [server (ws/accept-loopback! transport)]
                           (ws/ws-receive! server)
                           (send-frames! server [{:type "error" :message "unknown stream-id: s-1"}]))
                         (start! transport drop! {:grace-ms 5000} 6000)
                         (reattach! transport attach)))]
      (should= (concat (repeat 4 250) [250 500]
                       (repeat 20 250) [250 500 1000])
               sleeps)
      (should-contain "restarted" err)
      (should-contain "reattached" err)
      (should= 0 code))))
