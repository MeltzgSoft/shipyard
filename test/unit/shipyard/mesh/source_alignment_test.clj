(ns shipyard.mesh.source-alignment-test
  (:require [clojure.test :refer [deftest is testing]]
            [shipyard.mesh.source-alignment :as alignment]
            [shipyard.geom :as geom]
            [shipyard.fixtures :as fixtures]
            [shipyard.math :as math]
            [shipyard.part.orientation :as orientation]))

(def tetra
  (let [a [0.0 0.0 0.0] b [5.0 0.0 0.0] c [0.0 3.0 0.0] d [0.0 0.0 4.0]]
    [[a c b] [a b d] [a d c] [b c d]]))

(defn mesh [triangles]
  {:positions (float-array (mapcat #(apply concat %) triangles)) :triangle-count (count triangles)})

(def pose (assoc (geom/orientation-matrix (orientation/from-euler-degrees 29.0 -37.0 61.0))
                 12 5.0 13 -7.0 14 11.0))

(defn posed [triangles] (mapv #(mapv (partial geom/transform-point pose) %) triangles))

(deftest resolve-transform
  (testing "shared coordinates are independently checked, including simple symmetric models"
    (let [cube (fixtures/cube 2.0)
          supported (into cube (mapv #(mapv (partial math/add [10.0 11.0 12.0]) %) (fixtures/cube 0.2)))
          result (alignment/resolve-transform (mesh cube) (mesh supported))]
      (is (= :aligned (:status result)))
      (is (= :shared-coordinates (:method result)))
      (is (= 1.0 (:coverage result)))
      (is (= alignment/identity-matrix (:matrix result)))))
  (testing "arbitrary rigid pose with added support material"
    (let [supported (into tetra (mapv #(mapv (partial math/add [8.0 8.0 -3.0]) %) (fixtures/cube 1.0)))
          result (alignment/resolve-transform (mesh tetra) (mesh (posed supported)))]
      (is (= :aligned (:status result)) (pr-str result))
      (is (= :rigid-correspondence (:method result)))
      (is (= 1.0 (:coverage result)))
      (is (every? #(< (abs %) 1.0e-4) (map - pose (:matrix result))))))
  (testing "a convincing local correspondence cannot authorize an incomplete whole model"
    (let [missing (mapv #(mapv (partial math/add [50.0 50.0 50.0]) %) (fixtures/cube 4.0))
          result (alignment/resolve-transform (mesh (into tetra missing)) (mesh (posed tetra)) {:minimum-inliers 3})]
      (is (= :insufficient-coverage (:status result)))
      (is (< (:coverage result) 0.98))))
  (testing "scaling, unrelated geometry, empty and degenerate sources fail admission"
    (doseq [target [(mapv #(mapv (partial math/scale 1.3) %) tetra) (fixtures/cube 100.0) []]]
      (is (not= :aligned (:status (alignment/resolve-transform (mesh tetra) (mesh target))))))
    (is (= :invalid-geometry (:status (alignment/resolve-transform (mesh []) (mesh tetra)))))
    (is (= :invalid-geometry (:status (alignment/resolve-transform (mesh [[[0 0 0] [0 0 0] [0 0 0]]]) (mesh tetra))))))
  (testing "admission thresholds cannot be weakened through invalid options"
    (doseq [options [{:minimum-coverage 0.5} {:surface-tolerance-mm ##NaN} {:validation-samples 0}]]
      (is (thrown? clojure.lang.ExceptionInfo (alignment/resolve-transform (mesh tetra) (mesh tetra) options))))))
