(ns shipyard.integration.authored-stand-test
  (:require [babashka.fs :as fs]
            [ring.mock.request :as mock]
            [shipyard.http.urls :as urls]
            [shipyard.preparation :as preparation]
            [clojure.test :refer [deftest is testing]]
            [shipyard.assembly-fixture :as fixture]
            [shipyard.catalog.db :as catalog]
            [shipyard.library.index :as index]
            [shipyard.library.scan :as scan]
            [shipyard.loadout-fixture :as lf]
            [shipyard.mesh.stl :as stl]
            [shipyard.mesh.volume :as volume]
            [shipyard.part-browser.variants :as variants]
            [shipyard.part-browser.variant-preview :as variant-preview]
            [shipyard.mesh.cache :as cache]
            [digest]
            [clojure.string :as str]
            [shipyard.pitting.db :as pitting]
            [shipyard.stand.db :as stand]
            [shipyard.stand-fixture :as parts])
  (:import [java.nio.file Files]))

(defn- model-volume [bytes]
  (let [mesh (stl/parse-bytes bytes)] (volume/signed (:positions mesh) (:triangle-count mesh))))

(defn- originals [root]
  (into {} (for [file (fs/list-dir (fs/path root parts/id)) :when (fs/regular-file? file)]
             [(str (fs/file-name file)) (seq (Files/readAllBytes file))])))

(defn- artifacts [deps]
  (let [directory (fs/path (fs/parent (get-in deps [:catalog :store :directory])) "stand-variants")]
    (into {} (for [file (fs/glob directory "**/*.stl")]
               [(str file) (seq (Files/readAllBytes file))]))))

(deftest saved-sizing-uses-every-original-in-its-own-pose-and-override-is-transient
  (let [started (fixture/start! false parts/build! (fn [_])) deps (lf/deps started)
        cat (:catalog deps) root (index/root! (:library deps))
        part #(-> (catalog/part-context! cat parts/id) :part)
        save! #(pitting/save! deps parts/id % (:part/revision (part)))
        files #(variants/files! cat) before (originals root)]
    (try
      (save! [parts/mount])
      (is (= 0.5 (get-in (part) [:part/mounts 0 :mount/stand-diameter])))
      (is (re-matches #"[0-9a-f]{64}" (get-in (part) [:part/mounts 0 :mount/stand-source-hash])))
      (is (= 2 (count (artifacts deps))) "Identical original variants share one immutable artifact")
      (let [removed (for [entry (files)]
                      (- (model-volume (byte-array (get before (str (name (:variant entry)) ".stl"))))
                         (model-volume (stand/export-bytes! deps parts/id entry nil))))]
        (is (every? pos? removed))
        (is (< (- (apply max removed) (apply min removed)) 0.0001)
            "All variants lose the same physical socket volume despite arbitrary supported pose"))
      (let [entry (first (filter #(= :unsupported (:variant %)) (files)))
            large (model-volume (stand/export-bytes! deps parts/id entry nil))]
        (save! [(assoc parts/mount :mount/stand-diameter 0.3)])
        (let [saved (stand/export-bytes! deps parts/id entry nil)
              override (stand/export-bytes! deps parts/id entry 0.2)]
          (is (> (model-volume saved) large) "Editing smaller regenerates from original, not the earlier larger hole")
          (is (> (model-volume override) (model-volume saved)))
          (is (= (seq saved) (seq (stand/export-bytes! deps parts/id entry nil))))
          (is (= 0.3 (get-in (part) [:part/mounts 0 :mount/stand-diameter])))))
      (is (= before (originals root)))
      (save! [(dissoc parts/mount :mount/stand-diameter)])
      (is (empty? (artifacts deps)))
      (doseq [entry (files)]
        (is (= (get before (str (name (:variant entry)) ".stl")) (seq (stand/export-bytes! deps parts/id entry nil)))))
      (is (= before (originals root)))
      (finally (fixture/stop! started)))))

(deftest failed-generation-and-real-revision-conflict-preserve-all-saved-state
  (let [started (fixture/start! false parts/build! (fn [_])) deps (lf/deps started)
        cat (:catalog deps) root (index/root! (:library deps))
        part #(-> (catalog/part-context! cat parts/id) :part)]
    (try
      (pitting/save! deps parts/id [parts/mount] (:part/revision (part)))
      (let [saved (part) before (originals root) files (artifacts deps)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"part changed"
                              (pitting/save! deps parts/id [(assoc parts/mount :mount/stand-diameter 0.7)] -1)))
        (is (= saved (part)))
        (is (= files (artifacts deps)))
        (is (= before (originals root)))
        (testing "one invalid variant prevents the entire save, including cleanup of newly prepared artifacts"
          (parts/write! root :supported [[[-1.0 -1.0 0.0] [1.0 -1.0 0.0] [0.0 1.0 0.0]]])
          (catalog/reingest! cat (scan/scan! root) root)
          (let [current (part) before-sources (originals root)]
            (is (thrown? clojure.lang.ExceptionInfo
                         (pitting/save! deps parts/id [(assoc parts/mount :mount/stand-diameter 0.9)] (:part/revision current))))
            (is (= current (part)))
            (is (= files (artifacts deps)))
            (is (= before-sources (originals root))))))
      (finally (fixture/stop! started)))))

(deftest saved-variant-previews-deliver-a-distinct-resized-mesh
  (let [started (fixture/start! false parts/build! (fn [_])) deps (lf/deps started)
        cat (:catalog deps) entry (first (variants/files! cat))]
    (try
      (pitting/save! deps parts/id [parts/mount] (:part/revision (:part (catalog/part-context! cat parts/id))))
      (let [deadline (+ (System/currentTimeMillis) 15000)
            response (loop []
                       (let [result (variant-preview/current! deps (:key entry))]
                         (if (and (str/includes? (:body result) "data-viewport-pending") (< (System/currentTimeMillis) deadline))
                           (do (Thread/sleep 25) (recur)) result)))
            derived-id (str "library-file-" (:key entry) "-sized")
            key (index/mesh-key! (:library deps) derived-id)]
        (is (str/includes? (:body response) "data-stand-sized"))
        (is (not (str/includes? (:body response) "detail__error")) (:body response))
        (is (some? (get-in response [:headers "HX-Trigger-After-Swap"])) (pr-str response))
        (is (some? key))
        (is (fs/regular-file? (cache/tier-file (:cache deps) key 0))))
      (finally (fixture/stop! started)))))

(deftest stand-sizing-and-regenerated-pitting-publish-together
  (let [started (fixture/start! false parts/build! (fn [_])) deps (lf/deps started)
        cat (:catalog deps) library (:library deps) root (index/root! library)
        part #(-> (catalog/part-context! cat parts/id) :part)
        original (Files/readAllBytes (fs/path root parts/id "unsupported.stl"))
        key (digest/sha-256 original)
        pit (-> parts/mount
                (dissoc :mount/stand-diameter :mount/stand-depth)
                (assoc :mount/id :pit :mount/kind :socket :mount/accepts #{:weapon}
                       :mount/pos [3.0 0.4 0.0] :mount/capacity 1
                       :mount/outline [[[0.0 0.0 0.0] [0.0 3.0 0.0] [5.0 0.0 0.0]]]
                       :mount/cut {:kind :pit :diameter 0.15 :depth 0.1 :mesh-key key}))]
    (try
      (index/record-mesh-key! library parts/id key 4)
      (pitting/save! deps parts/id [parts/mount pit] (:part/revision (part)))
      (let [entry (first (filter #(= :unsupported-pitted (:variant %)) (variants/files! cat)))
            pitted (Files/readAllBytes (fs/path root (:path entry)))]
        (is (< (model-volume pitted) (model-volume original)))
        (let [resized (stand/export-bytes! deps parts/id entry nil)]
          (is (< (model-volume resized) (model-volume pitted)))
          (doseq [file (keys (artifacts deps))] (fs/delete file))
          (is (= (seq resized) (seq (stand/export-bytes! deps parts/id entry nil)))
              "Missing artifacts replay recognized generated pitting and stand sizing from originals"))
        (let [saved (part) files (artifacts deps)]
          (is (thrown? clojure.lang.ExceptionInfo
                       (pitting/save! deps parts/id [(assoc parts/mount :mount/stand-diameter 0.8) pit] -1)))
          (is (= saved (part)))
          (is (= files (artifacts deps)))
          (is (= (seq pitted) (seq (Files/readAllBytes (fs/path root (:path entry))))))))
      (is (= (seq original) (seq (Files/readAllBytes (fs/path root parts/id "unsupported.stl")))))
      (finally (fixture/stop! started)))))

(deftest stand-save-returns-while-worker-is-busy-and-late-results-cannot-replace-another-workspace
  (let [started (fixture/start! false parts/build! (fn [_])) deps (lf/deps started)
        handler (:handler started) library (:library deps) cat (:catalog deps)
        source (index/fresh-source-file! library parts/id)
        prepared (cache/ensure! (:cache deps) source)
        _ (index/record-mesh-key! library parts/id (:mesh-key prepared) (:tris prepared))
        entered (java.util.concurrent.CountDownLatch. 1)
        release (java.util.concurrent.CountDownLatch. 1)
        original-save pitting/save!]
    (try
      (handler (mock/request :get (urls/part-url parts/id)))
      (with-redefs [pitting/save! (fn [& args]
                                    (.countDown entered)
                                    (.await release 20 java.util.concurrent.TimeUnit/SECONDS)
                                    (apply original-save args))]
        (let [response (handler (mock/request :post "/mounts"
                                              {:part-id parts/id :mount-id "stand-1" :kind "stand" :action "create"
                                               :stand-depth "0.2" :stand-diameter "0.5" :frame (pr-str parts/mount)}))
              resource (second (re-find #"resource=([0-9a-f-]{36})" (:body response)))
              path (str "/mounts/save/status?part-id=" (urls/encode-id parts/id) "&resource=" resource)]
          (is (= 200 (:status response)))
          (is (str/includes? (:body response) "data-stand-saving"))
          (is (.await entered 5 java.util.concurrent.TimeUnit/SECONDS))
          (is (empty? (:part/mounts (:part (catalog/part-context! cat parts/id)))))
          (handler (-> (mock/request :get "/workspace/settings") (mock/header "hx-request" "true")))
          (.countDown release)
          (let [deadline (+ (System/currentTimeMillis) 15000)]
            (loop []
              (when (and (< (System/currentTimeMillis) deadline)
                         (not= :ready (:state (preparation/status! (:preparation deps) resource))))
                (Thread/sleep 25) (recur))))
          (is (= 0.5 (get-in (:part (catalog/part-context! cat parts/id)) [:part/mounts 0 :mount/stand-diameter])))
          (is (= 204 (:status (handler (-> (mock/request :get path)
                                           (mock/header "x-shipyard-workspace" "browse")
                                           (mock/header "x-shipyard-activation" "0"))))))))
      (finally (.countDown release) (fixture/stop! started)))))
