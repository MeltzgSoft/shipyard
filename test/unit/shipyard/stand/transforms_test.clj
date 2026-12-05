(ns shipyard.stand.transforms-test
  (:require [clojure.test :refer [deftest is testing]]
            [shipyard.stand.transforms :as t]))

(def stand {:mount/id :stand :mount/kind :stand :mount/pos [0.0 0.0 1.0]
            :mount/axis [0.0 0.0 1.0] :mount/roll [1.0 0.0 0.0]
            :mount/stand-depth 3.0 :mount/stand-diameter 2.0})

(deftest dimension?
  (doseq [value [0.1 1.0 100]] (is (t/dimension? value)))
  (doseq [value [nil "3" 0 -1 101 ##NaN ##Inf]] (is (not (t/dimension? value)))))

(deftest cuts
  (testing "saved diameters, per-mount differences and temporary override precedence"
    (is (= [2.0 3.0] (mapv #(get-in % [:mount/cut :diameter]) (t/cuts [stand (assoc stand :mount/id :other :mount/stand-diameter 3.0)] nil))))
    (is (= [1.0 1.0] (mapv #(get-in % [:mount/cut :diameter]) (t/cuts [stand stand] 1.0))))
    (is (= 2.0 (:mount/stand-diameter stand))))
  (testing "legacy stands are unchanged without an override; sockets never become stand cuts"
    (is (empty? (t/cuts [(dissoc stand :mount/stand-diameter) (assoc stand :mount/kind :socket)] nil)))
    (is (= 1 (count (t/cuts [(dissoc stand :mount/stand-diameter)] 3.0)))))
  (testing "bad dimensions and frames are rejected before publication"
    (doseq [mount [(assoc stand :mount/stand-depth 0) (assoc stand :mount/axis [0 0 0]) (assoc stand :mount/stand-diameter ##NaN)]]
      (is (thrown? clojure.lang.ExceptionInfo (t/cuts [mount] nil))))
    (is (thrown? clojure.lang.ExceptionInfo (t/cuts [stand] -1)))))

(deftest sized?
  (is (t/sized? [stand]))
  (is (not (t/sized? [])))
  (is (not (t/sized? [(dissoc stand :mount/stand-diameter)])))
  (is (not (t/sized? [(assoc stand :mount/kind :socket)]))))
