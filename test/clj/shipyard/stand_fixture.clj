(ns shipyard.stand-fixture
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [shipyard.fixtures :as fixtures]
            [shipyard.geom :as geom]
            [shipyard.math :as math]
            [shipyard.part.orientation :as orientation]))

(def id "Fleet/Cruiser/Stand Hull")
(def tetra
  (let [a [0.0 0.0 0.0] b [5.0 0.0 0.0] c [0.0 3.0 0.0] d [0.0 0.0 4.0]]
    [[a c b] [a b d] [a d c] [b c d]]))
(def pose (assoc (geom/orientation-matrix (orientation/from-euler-degrees 29.0 -37.0 61.0))
                 12 5.0 13 -7.0 14 11.0))
(def supported (mapv #(mapv (partial geom/transform-point pose) %)
                     (into tetra (mapv #(mapv (partial math/add [8.0 8.0 -3.0]) %) (fixtures/cube 1.0)))))
(def mount {:mount/id :stand-1 :mount/kind :stand :mount/pos [1.0 1.0 0.0]
            :mount/axis [0.0 0.0 -1.0] :mount/roll [1.0 0.0 0.0]
            :mount/stand-depth 0.2 :mount/stand-diameter 0.5 :mount/origin :picked})

(defn write! [root variant triangles]
  (let [file (fs/file root id (str (name variant) ".stl"))]
    (fs/create-dirs (.getParentFile file))
    (with-open [out (io/output-stream file)] (.write out ^bytes (fixtures/->binary-stl triangles)))))

(defn build! [root]
  (doseq [[variant triangles] [[:unsupported tetra] [:unsupported-pitted tetra] [:supported supported]]]
    (write! root variant triangles))
  root)
