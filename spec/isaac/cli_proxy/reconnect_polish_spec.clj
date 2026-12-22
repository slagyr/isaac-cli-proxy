(ns isaac.cli-proxy.reconnect-polish-spec
  "Reconnect status lines are rate-limited (first attempt, then at most one per
   RECONNECT-LOG-INTERVAL-MS, then a summary), and an attach-ack that carries
   grace-ms replaces the proxy's retry window. Stub: isaac.cli-proxy.outage-stub."
  (:require
    [clojure.string :as str]
    [isaac.cli-proxy.outage-stub :refer [run-outages]]
    [isaac.cli-proxy.proxy :as sut]
    [speclj.core :refer :all]))

(defn- attempt-lines [err]
  (mapv #(parse-long (second %)) (re-seq #"reconnecting \(attempt (\d+)\)" err)))

(def ack {:type "attach-ack" :stream-id "s-1"})
(defn- start-ack [grace-ms] {:type "start-ack" :stream-id "s-1" :grace-ms grace-ms})

(describe "isaac remote reconnect polish"

  (context "status lines"

    (it "logs the first attempt, then at most one reconnecting line every 2 s"
      (let [{:keys [err code]} (run-outages (start-ack 30000) [{:down-ms 13000 :attach-ack ack}])]
        (should= 0 code)
        (should= [1 9 17 25 33 41 49] (attempt-lines err))))

    (it "ends a multi-attempt reconnect with one summary line"
      (let [{:keys [err]} (run-outages (start-ack 30000) [{:down-ms 13000 :attach-ack ack}])]
        (should-contain "isaac remote: reconnected after 53 attempts in 13.0 s" err)))

    (it "prints no summary when the first attempt lands"
      (let [{:keys [err]} (run-outages (start-ack 30000) [{:down-ms 0 :attach-ack ack}])]
        (should= [1] (attempt-lines err))
        (should-not (str/includes? err "reconnected after"))))

    (it "says how many attempts it made when it gives up"
      (with-redefs [sut/-reconnect-window-ms (constantly 5000)]
        (let [{:keys [err code]} (run-outages (start-ack 30000) [{:down-ms 60000 :attach-ack ack}])]
          (should= 1 code)
          (should= [1 9 17] (attempt-lines err))
          (should-contain "isaac remote: could not reconnect within 5s (20 attempts)" err)))))

  (context "grace window from attach-ack"

    (it "replaces the retry window with the grace-ms an attach-ack carries"
      (let [{:keys [sleeps code]} (run-outages (start-ack 1000)
                                               [{:down-ms 500 :attach-ack (assoc ack :grace-ms 5000)}
                                                {:down-ms 6000 :attach-ack ack}])]
        (should= 0 code)
        (should= (concat [250 250] (repeat 20 250) [250 500 1000]) sleeps)))

    (it "COMPAT keeps the window it has when an attach-ack carries no grace-ms"
      (let [{:keys [sleeps code]} (run-outages (start-ack 1000)
                                               [{:down-ms 500 :attach-ack ack}
                                                {:down-ms 3000 :attach-ack ack}])]
        (should= 0 code)
        (should= (concat [250 250] (repeat 4 250) [250 500 1000 2000]) sleeps)))

    (it "COMPAT never shows an attach-ack carrying grace-ms to the client"
      (let [{:keys [out code]} (run-outages (start-ack 1000) [{:down-ms 500 :attach-ack (assoc ack :grace-ms 5000)}])]
        (should= 0 code)
        (should= "" out)))))
