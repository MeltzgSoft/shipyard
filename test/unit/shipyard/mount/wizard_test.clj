(ns shipyard.mount.wizard-test
  (:require [clojure.test :refer [deftest is testing]]
            [shipyard.mount.wizard :as wizard]
            [shipyard.mount.alignment :as alignment]
            [shipyard.part.orientation :as orientation]))

(def ^:private frame
  {:mount/pos [2.0 1.0 0.0]
   :mount/axis [0.0 0.0 1.0]
   :mount/roll [1.0 0.0 0.0]})

(def ^:private socket
  {:mount/id :port-1
   :mount/kind :socket
   :mount/accepts #{:weapon}
   :mount/pos [0.0 0.0 0.0]
   :mount/axis [0.0 0.0 1.0]
   :mount/roll [1.0 0.0 0.0]
   :mount/origin :picked})

(defn- params [overrides]
  (merge {"mount-id" "port-1"
          "kind" "socket"
          "accepts" "weapon"
          "capacity" "1"
          "frame" (pr-str (assoc frame :face-points [[0.0 0.0 0.0] [4.0 2.0 0.0]]))
          "roll-deg" "0"
          "action" "create"}
         overrides))

(defn- close? [a b]
  (< (Math/abs (- (double a) (double b))) 1.0e-6))

(defn- vec-close? [a b]
  (every? (fn [[x y]] (close? x y)) (map vector a b)))

(deftest valid-frame?-test
  (testing "accepts finite orthonormal frames"
    (is (true? (wizard/valid-frame? frame))))
  (testing "rejects malformed or non-orthogonal frames"
    (is (false? (wizard/valid-frame? {:mount/pos [0 0] :mount/axis [0 0 1] :mount/roll [1 0 0]})))
    (is (false? (wizard/valid-frame? (assoc frame :mount/roll [0 0 1]))))))

(deftest acceptance-profiles-test
  (testing "normal sockets offer singleton role profiles"
    (is (= #{#{:prow} #{:weapon} #{:turret}}
           (set (map :accepts (filter #(contains? #{:prow :weapon :turret} (:id %))
                                      (wizard/acceptance-profiles nil)))))))
  (testing "hulls expose the one shared hardpoint profile"
    (is (some #(= {:id :turret-or-antenna
                   :label "Turret or antenna hardpoint"
                   :accepts #{:turret :antenna}}
                  %)
              (wizard/acceptance-profiles :hull))))
  (testing "weapon sockets are turret pits"
    (is (= [{:id :turret :label "Turret pit" :accepts #{:turret}}]
           (wizard/acceptance-profiles :weapon)))))

(deftest acceptance-profile-test
  (is (= :turret-or-antenna
         (:id (wizard/acceptance-profile :hull #{:turret :antenna}))))
  (is (nil? (wizard/acceptance-profile :weapon #{:weapon}))))

(deftest suggest-mount-id-test
  (is (= :weapon-2 (wizard/suggest-mount-id :weapon [{:mount/id :weapon-1}])))
  (is (= :bridge-1 (wizard/suggest-mount-id :bridge [{:mount/id :weapon-1}])))
  (is (= :plug-1 (wizard/suggest-mount-id :plug [{:mount/id :weapon-1}]))))

(deftest rotate-roll-test
  (testing "rotates around the mount axis"
    (is (vec-close? [0.0 1.0 0.0]
                    (wizard/rotate-roll [0 0 1] [1 0 0] 90))))
  (testing "keeps the result normalized"
    (is (< (Math/abs (- 1.0 (Math/sqrt (reduce + (map #(* % %) (wizard/rotate-roll [0 0 1] [1 0 0] 33))))))
           1.0e-9))))

(deftest replace-mount-by-id-test
  (testing "replaces the original id when an edited mount is renamed"
    (let [renamed (assoc socket :mount/id :prow-socket)]
      (is (= [renamed]
             (wizard/replace-mount-by-id [socket] :port-1 renamed)))))
  (testing "keeps unrelated mounts"
    (let [other (assoc socket :mount/id :starboard-1)
          renamed (assoc socket :mount/id :prow-socket)]
      (is (= #{:starboard-1 :prow-socket}
             (set (map :mount/id
                       (wizard/replace-mount-by-id [socket other] :port-1 renamed))))))))

(deftest mount-values-test
  (testing "returns editable socket fields"
    (is (= {:mount-id "port-1"
            :kind :socket
            :accepts #{:weapon}
            :capacity 2}
           (wizard/mount-values (assoc socket :mount/capacity 2)))))
  (testing "keeps legacy cardinality-many data available for its matching profile"
    (is (= #{:weapon :turret}
           (:accepts (wizard/mount-values
                      (assoc socket :mount/accepts [:weapon :turret]))))))
  (testing "omits socket-only fields from a plug"
    (is (= {:mount-id "plug" :kind :plug}
           (wizard/mount-values {:mount/id :plug :mount/kind :plug})))))

(deftest mount-frame-test
  (testing "normalizes a saved frame"
    (is (wizard/valid-frame?
         (wizard/mount-frame (assoc socket :mount/axis [0.0 0.0 0.999998])))))
  (testing "rejects a mount without a position and axis"
    (is (nil? (wizard/mount-frame {:mount/id :broken})))))

(deftest edit-request-test
  (testing "loads a saved mount into an edit form"
    (let [result (wizard/edit-request {"mount-id" "port-1"} [socket])]
      (is (= socket (:mount result)))
      (is (= :port-1 (:original-mount-id result)))
      (is (= "port-1" (get-in result [:values :mount-id])))
      (is (wizard/valid-frame? (:frame result)))))
  (testing "rejects missing, unknown, and invalid mounts"
    (is (:error (wizard/edit-request {} [socket])))
    (is (:error (wizard/edit-request {"mount-id" "missing"} [socket])))
    (is (:error (wizard/edit-request {"mount-id" "broken"}
                                     [{:mount/id :broken :mount/kind :socket}])))))

(deftest mirrored-pair-edit-request-test
  (let [base (assoc socket
                    :mount/mirror-id :starboard-1
                    :mount/mirror-plane :x
                    :mount/mirror-offset 0.0)
        mirrored (wizard/mirror-mount base :x 0.0 :starboard-1)
        result (wizard/edit-request {"mount-id" "starboard-1"} [base mirrored])]
    (testing "opening either side edits the picked member and keeps the pair linked"
      (is (= base (:mount result)))
      (is (= :port-1 (:original-mount-id result)))
      (is (= "starboard-1" (get-in result [:values :mirror-id])))
      (is (= :x (get-in result [:values :mirror-plane])))
      (is (true? (get-in result [:values :mirror-locked?]))))))

(deftest save-request-test
  (testing "creates a durable socket without facet indices"
    (let [{:keys [mount mounts]} (wizard/save-request (params {}) [])]
      (is (= [mount] mounts))
      (is (= #{:weapon} (:mount/accepts mount)))
      (is (= 1 (:mount/capacity mount)))
      (is (nil? (:facet-indices mount)))))
  (testing "records socket capacity when one face holds multiple parts"
    (let [{:keys [mount]} (wizard/save-request (params {"capacity" "2"}) [])]
      (is (= 2 (:mount/capacity mount)))))
  (testing "normalizes finite geometry frames before saving"
    (let [drifty-frame (assoc frame
                              :mount/axis [0.0 0.0 0.999998]
                              :mount/roll [1.0 0.0 1.0e-5])
          {:keys [mount]} (wizard/save-request (params {"frame" (pr-str drifty-frame)}) [])]
      (is (wizard/valid-frame? (select-keys mount [:mount/pos :mount/axis :mount/roll])))
      (is (vec-close? [0.0 0.0 1.0] (:mount/axis mount)))
      (is (vec-close? [1.0 0.0 0.0] (:mount/roll mount)))))
  (testing "derives a fallback roll from older preview forms"
    (let [stale-frame (dissoc frame :mount/roll)
          {:keys [mount]} (wizard/save-request (params {"frame" (pr-str stale-frame)}) [])]
      (is (wizard/valid-frame? (select-keys mount [:mount/pos :mount/axis :mount/roll])))
      (is (vec-close? [1.0 0.0 0.0] (:mount/roll mount)))))
  (testing "rejects invalid socket capacities"
    (is (:error (wizard/save-request (params {"capacity" "0"}) [])))
    (is (:error (wizard/save-request (params {"capacity" "1.5"}) []))))
  (testing "rejects forged multi-role socket submissions"
    (is (= "Choose exactly one role this socket accepts."
           (:error (wizard/save-request (params {"accepts" ["weapon" "turret"]}) [])))))
  (testing "permits the named shared profile only on hulls"
    (let [result (wizard/save-request (params {"accepts" "turret-or-antenna"}) []
                                      [0.0 0.0 0.0 1.0]
                                      :hull)]
      (is (= #{:turret :antenna} (get-in result [:mount :mount/accepts]))))
    (is (= "Weapon sockets can accept only turrets."
           (:error (wizard/save-request (params {"accepts" "weapon"}) []
                                        [0.0 0.0 0.0 1.0]
                                        :weapon)))))
  (testing "ignores capacity on plugs"
    (let [{:keys [mount]} (wizard/save-request (params {"mount-id" "plug"
                                                        "kind" "plug"
                                                        "capacity" "2"})
                                               [])]
      (is (= :plug (:mount/kind mount)))
      (is (nil? (:mount/capacity mount)))))
  (testing "requires replace for duplicate ids"
    (is (:error (wizard/save-request (params {}) [socket])))
    (is (= 1 (count (:mounts (wizard/save-request (params {"action" "replace"})
                                                  [socket]))))))
  (testing "updates and renames the selected mount"
    (let [other (assoc socket :mount/id :starboard-1)
          result (wizard/save-request
                  (params {"original-mount-id" "port-1"
                           "mount-id" "prow-socket"
                           "accepts" "prow"
                           "action" "update"})
                  [socket other])]
      (is (= #{:prow-socket :starboard-1}
             (set (map :mount/id (:mounts result)))))
      (is (= #{:prow} (:mount/accepts (:mount result))))))
  (testing "does not rename an edited mount over another id"
    (let [other (assoc socket :mount/id :starboard-1)]
      (is (:error (wizard/save-request
                   (params {"original-mount-id" "port-1"
                            "mount-id" "starboard-1"
                            "action" "update"})
                   [socket other])))))
  (testing "allows only one plug at a time"
    (let [plug (assoc socket :mount/id :plug :mount/kind :plug)]
      (is (:error (wizard/save-request (params {"mount-id" "second" "kind" "plug"})
                                       [plug])))))
  (testing "rejects bad ids and malformed frames"
    (is (:error (wizard/save-request (params {"mount-id" "1 bad"}) [])))
    (is (:error (wizard/save-request (params {"frame" "{:not :a-frame}"}) [])))))

(deftest error-preview-test
  (testing "preserves the selected face and valid form choices after a save error"
    (let [preview (wizard/error-preview {:part/id "part-1"}
                                        (params {"capacity" "2"
                                                 "roll-deg" "90"})
                                        "Already exists")]
      (is (= "Already exists" (:error preview)))
      (is (= "port-1" (get-in preview [:values :mount-id])))
      (is (= 2 (get-in preview [:values :capacity])))
      (is (vec-close? [1.0 0.0 0.0] (get-in preview [:frame :mount/roll])))))
  (testing "still returns the form values when the frame itself is invalid"
    (let [preview (wizard/error-preview {:part/id "part-1"}
                                        (params {"frame" "{:not :a-frame}"})
                                        "Pick it again")]
      (is (= "Pick it again" (:error preview)))
      (is (= "port-1" (get-in preview [:values :mount-id])))
      (is (nil? (:frame preview)))))
  (testing "keeps update mode after a validation error"
    (let [preview (wizard/error-preview {:part/id "part-1"}
                                        (params {"original-mount-id" "port-1"
                                                 "action" "update"})
                                        "Already exists")]
      (is (= :edit (:mode preview)))
      (is (= :port-1 (:original-mount-id preview))))))

(deftest suggest-mirror-id-test
  (testing "uses the original mount id as the mirror prefix"
    (is (= :port-1-mirror (wizard/suggest-mirror-id :port-1)))
    (is (= :starboard-2-mirror (wizard/suggest-mirror-id :starboard-2)))
    (is (= :prow-mirror (wizard/suggest-mirror-id :prow)))))

(deftest mirror-frame-test
  (testing "mirrors all supported coordinate planes"
    (is (= {:mount/pos [-2.0 1.0 0.0]
            :mount/axis [-0.0 0.0 1.0]
            :mount/roll [-1.0 0.0 0.0]}
           (wizard/mirror-frame frame :x 0.0)))
    (is (= {:mount/pos [2.0 -1.0 0.0]
            :mount/axis [0.0 -0.0 1.0]
            :mount/roll [1.0 -0.0 0.0]}
           (wizard/mirror-frame frame :y 0.0)))
    (is (= {:mount/pos [2.0 1.0 4.0]
            :mount/axis [0.0 0.0 -1.0]
            :mount/roll [1.0 0.0 -0.0]}
           (wizard/mirror-frame frame :z 2.0))))
  (testing "off-origin planes and orientation validity"
    (let [mirrored (wizard/mirror-frame frame :x 1.0)]
      (is (= [0.0 1.0 0.0] (:mount/pos mirrored)))
      (is (true? (wizard/valid-frame? mirrored))))))

(deftest mirrored-save-request-test
  (testing "creates picked and mirrored sockets"
    (let [{:keys [mount mirrored-mount mounts]}
          (wizard/save-request (params {"mount-id" "port-1"
                                        "mirror" "true"
                                        "mirror-plane" "x"
                                        "mirror-offset" "0"
                                        "mirror-id" "starboard-1"})
                               [])]
      (is (= :picked (:mount/origin mount)))
      (is (= :mirrored (:mount/origin mirrored-mount)))
      (is (= :starboard-1 (:mount/mirror-id mount)))
      (is (= :port-1 (:mount/mirror-id mirrored-mount)))
      (is (= [:port-1 :starboard-1] (mapv :mount/id mounts)))
      (is (= [1 1] (mapv :mount/capacity mounts)))))
  (testing "mirrors capacity"
    (let [{:keys [mounts]}
          (wizard/save-request (params {"capacity" "2"
                                        "mirror" "true"
                                        "mirror-plane" "x"
                                        "mirror-id" "starboard-1"})
                               [])]
      (is (= [2 2] (mapv :mount/capacity mounts)))))
  (testing "rejects centerline mounts and id conflicts"
    (is (:error (wizard/save-request (params {"mount-id" "port-1"
                                              "mirror" "true"
                                              "mirror-plane" "x"
                                              "mirror-offset" "2"
                                              "mirror-id" "starboard-1"})
                                     [])))
    (is (:error (wizard/save-request (params {"mount-id" "port-1"
                                              "mirror" "true"
                                              "mirror-plane" "x"
                                              "mirror-id" "starboard-1"})
                                     [(assoc socket :mount/id :starboard-1)])))))

(deftest mirrored-pair-save-request-test
  (let [base (assoc socket
                    :mount/mirror-id :starboard-1
                    :mount/mirror-plane :x
                    :mount/mirror-offset 0.0
                    :mount/facet {:mesh-key "plate" :indices [0 1]})
        mirrored (wizard/mirror-mount base :x 0.0 :starboard-1)
        {:keys [mount mirrored-mount mounts]}
        (wizard/save-request
         (params {"mount-id" "port-2"
                  "original-mount-id" "port-1"
                  "mirror" "true"
                  "mirror-plane" "x"
                  "mirror-offset" "0"
                  "mirror-id" "starboard-2"
                  "action" "update"})
         [base mirrored])]
    (testing "updating either member replaces both and retains the picked face cache"
      (is (= :port-2 (:mount/id mount)))
      (is (= :starboard-2 (:mount/id mirrored-mount)))
      (is (= {:mesh-key "plate" :indices [0 1]} (:mount/facet mount)))
      (is (nil? (:mount/facet mirrored-mount)))
      (is (= #{:port-2 :starboard-2} (set (map :mount/id mounts))))
      (is (= :starboard-2 (:mount/mirror-id mount)))
      (is (= :port-2 (:mount/mirror-id mirrored-mount))))))

(deftest delete-request-test
  (testing "removes the named mount"
    (is (= [] (:mounts (wizard/delete-request {"mount-id" "port-1"} [socket])))))
  (testing "removes both members of a mirrored pair"
    (let [base (assoc socket
                      :mount/mirror-id :starboard-1
                      :mount/mirror-plane :x
                      :mount/mirror-offset 0.0)
          mirrored (wizard/mirror-mount base :x 0.0 :starboard-1)]
      (is (= [] (:mounts (wizard/delete-request {"mount-id" "starboard-1"} [base mirrored]))))))
  (testing "validates the id"
    (is (:error (wizard/delete-request {"mount-id" ""} [socket])))))

(deftest alignment-axis-authoring-test
  (testing "create, preview, mirror and edit carry the authored axis"
    (doseq [axis [:horizontal :horizontal-negative :vertical :vertical-negative]]
      (let [request (params {"alignment-axis" (name axis) "mirror" "true" "mirror-plane" "x" "mirror-offset" "0"})
            saved (wizard/save-request request [])
            mount (:mount saved)]
        (is (nil? (:error saved)))
        (is (= axis (:mount/alignment-axis mount)))
        (is (= (alignment/mirrored-axis axis)
               (get-in saved [:mirrored-mount :mount/alignment-axis])))
        (is (= axis (:alignment-axis (wizard/preview-values request))))
        (is (= axis (:alignment-axis (wizard/mount-values mount)))))))
  (testing "omitted fields preserve an existing axis while explicit None clears it"
    (let [existing (assoc socket :mount/alignment-axis :vertical)
          request (params {"action" "update" "original-mount-id" "port-1"})]
      (is (= :vertical (get-in (wizard/save-request request [existing]) [:mount :mount/alignment-axis])))
      (is (not (contains? (:mount (wizard/save-request (assoc request "alignment-axis" "none") [existing])) :mount/alignment-axis)))))
  (testing "invalid values cannot silently save or clear alignment"
    (doseq [value ["" "diagonal" "HORIZONTAL"]]
      (is (:error (wizard/save-request (params {"alignment-axis" value}) [])))))
  (testing "malformed durable alignment excludes a mount from assembly"
    (is (false? (wizard/valid-frame? (assoc socket :mount/alignment-axis :bad))))))

(deftest mirrored-alignment-reflects-the-arrow
  (doseq [axis alignment/axes]
    (let [mount (assoc socket :mount/alignment-axis axis)
          mirrored (wizard/mirror-mount mount :x 0.0 :mirror)]
      (is (= (orientation/reflect-direction orientation/identity-quaternion :x (alignment/direction mount))
             (alignment/direction mirrored))))))

(deftest capacity-default-and-saved-direction-test
  (let [source (assoc frame :face-points [[-4 -2 0] [4 -2 0] [-4 2 0] [4 2 0]])
        request (params {"capacity" "3" "frame" (pr-str source)})
        new-mount (:mount (wizard/save-request request []))
        saved-source (assoc source :mount/split {:direction :vertical :bounds [[-4 -2] [4 2]]})
        saved-mount (:mount (wizard/save-request (assoc request "frame" (pr-str saved-source)) []))]
    (is (= :horizontal (get-in new-mount [:mount/split :direction])))
    (is (= :vertical (get-in saved-mount [:mount/split :direction])))))

(deftest stand-mounts
  (let [request (params {"mount-id" "stand" "kind" "stand" "stand-depth" "3.5"})
        result (wizard/save-request request [])]
    (is (= :stand (get-in result [:mount :mount/kind])))
    (is (= 3.5 (get-in result [:mount :mount/stand-depth])))
    (is (not (contains? (:mount result) :mount/accepts)))
    (is (= 3.5 (:stand-depth (wizard/mount-values (:mount result)))))
    (doseq [depth [nil "0" "-1" "NaN" "101"]]
      (is (:error (wizard/save-request (assoc request "stand-depth" depth) []))))))

(deftest stand-diameter-is-optional-bounded-and-round-trips
  (let [request (params {"mount-id" "stand" "kind" "stand" "stand-depth" "3.5"})]
    (doseq [blank [nil "" " "]]
      (is (nil? (get-in (wizard/save-request (assoc request "stand-diameter" blank) []) [:mount :mount/stand-diameter]))))
    (doseq [width ["0.1" "4.25" "100"]]
      (let [mount (:mount (wizard/save-request (assoc request "stand-diameter" width) []))]
        (is (= (parse-double width) (:mount/stand-diameter mount)))
        (is (= (:mount/stand-diameter mount) (:stand-diameter (wizard/mount-values mount))))))
    (doseq [width ["0" "-1" "NaN" "Infinity" "101" "bad"]]
      (is (:error (wizard/save-request (assoc request "stand-diameter" width) []))))))
