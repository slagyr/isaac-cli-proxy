(ns isaac.cli-proxy.grace-retry-steps
  "Steps for features/grace_retry.feature. A loopback stub /cli server whose
   start-ack advertises (or omits) grace-ms; connects are refused while a fake
   clock, advanced only by the proxy's sleeps, is inside the outage."
  (:require
    [clojure.string :as str]
    [gherclj.core :as g :refer [defgiven defwhen defthen helper!]]
    [isaac.cli-proxy.outage-stub :as outage]
    [isaac.cli-proxy.protocol :as protocol]
    [isaac.cli-proxy.proxy :as proxy]
    [isaac.cli-proxy.ws :as ws]
    [speclj.core :refer [should should=]])
  (:import
    (java.io StringReader StringWriter)
    (java.net ConnectException)))

(helper! isaac.cli-proxy.grace-retry-steps)

(defn- send-frames! [conn frames]
  (doseq [frame frames]
    (ws/ws-send! conn (protocol/encode-frame frame))))

(defn stub-advertising [grace-ms]
  (g/assoc! :grace-start-ack (cond-> {:type "start-ack" :stream-id "s-1"}
                               grace-ms (assoc :grace-ms grace-ms))))

(defn stub-advertising-ms [grace-ms] (stub-advertising grace-ms))
(defn stub-advertising-none [] (stub-advertising nil))

(defn network-down-for [ms]
  (let [transport (ws/loopback-transport)
        clock     (atom 0)
        up-at     (atom 0)
        sleeps    (atom [])
        attach    (promise)
        err       (StringWriter.)
        factory   (fn [url opts]
                    (when (< @clock @up-at)
                      (throw (ConnectException. "Connection refused")))
                    (ws/connect-loopback! transport url opts))]
    (future
      (let [server-1 (ws/accept-loopback! transport)]
        (ws/ws-receive! server-1)
        (send-frames! server-1 [(g/get :grace-start-ack)])
        (reset! up-at ms)
        (ws/ws-close! server-1))
      (let [server-2 (ws/accept-loopback! transport)]
        (deliver attach (protocol/parse-frame (ws/ws-receive! server-2)))
        (send-frames! server-2 [{:type "attach-ack" :stream-id "s-1"} {:type "exit" :code 0}])))
    (let [code (binding [*out*            (StringWriter.)
                         *err*            err
                         *in*             (java.io.BufferedReader. (StringReader. ""))
                         proxy/*now-ms*   (fn [] @clock)
                         proxy/*sleep-fn* (fn [d] (swap! sleeps conj d) (swap! clock + d))]
                 (proxy/run-proxy! {:url "ws://stub/cli" :argv ["acp"] :connection-factory factory}))]
      (g/assoc! :grace-result {:code code :sleeps @sleeps :err (str err) :attach (deref attach 1000 nil)}))))

(declare parse-ms)

(defn network-down-fresh-start-then-down [ms1 grace2 ms2]
  ;; the first window lapses (link back at ms1), the attach is unknown, the fresh
  ;; start advertises grace2; the next drop lasts ms2 on the same clock
  (let [transport (ws/loopback-transport)
        clock     (atom 0)
        up-at     (atom 0)
        sleeps    (atom [])
        attach    (promise)
        err       (StringWriter.)
        factory   (fn [url opts]
                    (when (< @clock @up-at)
                      (throw (ConnectException. "Connection refused")))
                    (ws/connect-loopback! transport url opts))
        start!    (fn [ack drop-ms]
                    (let [server (ws/accept-loopback! transport)]
                      (ws/ws-receive! server)
                      (send-frames! server [ack])
                      (reset! up-at (+ @clock drop-ms))
                      (ws/ws-close! server)))]
    (future
      (start! (g/get :grace-start-ack) ms1)
      (let [server (ws/accept-loopback! transport)]
        (ws/ws-receive! server)
        (send-frames! server [{:type "error" :message "unknown stream-id: s-1"}]))
      (start! {:type "start-ack" :stream-id "s-1" :grace-ms grace2} ms2)
      (let [server (ws/accept-loopback! transport)]
        (deliver attach (protocol/parse-frame (ws/ws-receive! server)))
        (send-frames! server [{:type "attach-ack" :stream-id "s-1"} {:type "exit" :code 0}])))
    (let [code (binding [*out*            (StringWriter.)
                         *err*            err
                         *in*             (java.io.BufferedReader. (StringReader. ""))
                         proxy/*now-ms*   (fn [] @clock)
                         proxy/*sleep-fn* (fn [d] (swap! sleeps conj d) (swap! clock + d))]
                 (proxy/run-proxy! {:url "ws://stub/cli" :argv ["acp"] :connection-factory factory}))]
      (g/assoc! :grace-result {:code code :sleeps @sleeps :err (str err) :attach (deref attach 1000 nil)}))))

(defn waited-two-windows [n1 then1 n2 then2]
  (should= (concat (repeat (Long/parseLong (str n1)) 250) (parse-ms then1)
                   (repeat (Long/parseLong (str n2)) 250) (parse-ms then2))
           (:sleeps (g/get :grace-result))))

(defn restarted-then-reattached [stream-id]
  (let [{:keys [code err attach]} (g/get :grace-result)]
    (should= {:type "attach" :stream-id stream-id} attach)
    (should (str/includes? err "restarted"))
    (should (str/includes? err "reattached"))
    (should= 0 code)))

(defn waited-fast-throughout []
  (let [{:keys [sleeps]} (g/get :grace-result)]
    (should (seq sleeps))
    (should= #{250} (set sleeps))))

(defn- parse-ms [text] (mapv #(Long/parseLong (str/trim %)) (str/split text #",")))

(defn waited-fast-then [n then]
  (should= (concat (repeat (Long/parseLong (str n)) 250) (parse-ms then)) (:sleeps (g/get :grace-result))))

(defn reattached-no-fresh-start [stream-id]
  (let [{:keys [code err attach]} (g/get :grace-result)]
    (should= {:type "attach" :stream-id stream-id} attach)
    (should (str/includes? err "reattached"))
    (should (not (str/includes? err "restarted")))
    (should= 0 code)))

(defn attach-ack-then-down [ms1 grace ms2]
  (let [start-ack (g/get :grace-start-ack)
        ack       {:type "attach-ack" :stream-id "s-1"}]
    (g/assoc! :grace-result (outage/run-outages start-ack [{:down-ms ms1 :attach-ack (cond-> ack grace (assoc :grace-ms grace))}
                                                           {:down-ms ms2 :attach-ack ack}]))))

(defn attach-ack-grace-then-down [ms1 grace ms2] (attach-ack-then-down ms1 grace ms2))
(defn attach-ack-no-grace-then-down [ms1 ms2] (attach-ack-then-down ms1 nil ms2))

(defn logged-attempts [attempts]
  (should= (parse-ms attempts)
           (mapv #(Long/parseLong (second %)) (re-seq #"reconnecting \(attempt (\d+)\)" (:err (g/get :grace-result))))))

(defn logged-line [text]
  (should (str/includes? (:err (g/get :grace-result)) text)))

(defgiven "a stub /cli server whose start-ack advertises grace-ms {ms:int}" isaac.cli-proxy.grace-retry-steps/stub-advertising-ms)
(defgiven "a stub /cli server whose start-ack advertises no grace" isaac.cli-proxy.grace-retry-steps/stub-advertising-none)
(defwhen "the network between the remote and the stub is down for {ms:int} ms" isaac.cli-proxy.grace-retry-steps/network-down-for)
(defthen "the remote waited 250 ms between every attempt" isaac.cli-proxy.grace-retry-steps/waited-fast-throughout)
(defthen #"^the remote waited 250 ms (\d+) times, then ([\d, ]+) ms$" isaac.cli-proxy.grace-retry-steps/waited-fast-then)
(defthen "the remote reattached to stream {stream-id:string} with no fresh start" isaac.cli-proxy.grace-retry-steps/reattached-no-fresh-start)
(defwhen "the network is down for {ms1:int} ms, the stub forgets the stream and its fresh start-ack advertises grace-ms {grace:int}, then the network is down for {ms2:int} ms"
  isaac.cli-proxy.grace-retry-steps/network-down-fresh-start-then-down)
(defthen #"^the remote waited 250 ms (\d+) times, then ([\d, ]+) ms; then 250 ms (\d+) times, then ([\d, ]+) ms$" isaac.cli-proxy.grace-retry-steps/waited-two-windows)
(defthen "the remote started fresh once, then reattached to stream {stream-id:string}" isaac.cli-proxy.grace-retry-steps/restarted-then-reattached)
(defwhen "the network is down for {ms1:int} ms, the stub's attach-ack advertises grace-ms {grace:int}, then the network is down for {ms2:int} ms"
  isaac.cli-proxy.grace-retry-steps/attach-ack-grace-then-down)
(defwhen "the network is down for {ms1:int} ms, the stub's attach-ack advertises no grace, then the network is down for {ms2:int} ms"
  isaac.cli-proxy.grace-retry-steps/attach-ack-no-grace-then-down)
(defthen #"^the remote logged reconnecting for attempts ([\d, ]+)$" isaac.cli-proxy.grace-retry-steps/logged-attempts)
(defthen "the remote printed the status line {text:string}" isaac.cli-proxy.grace-retry-steps/logged-line)
