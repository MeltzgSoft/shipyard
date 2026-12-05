(ns shipyard.stand.geometry
  "Pure original-based stand subtraction and physical variant registration."
  (:require [digest]
            [shipyard.mesh.stl :as stl]
            [shipyard.mesh.source-alignment :as alignment]
            [shipyard.pitting.geometry :as geometry]))

(defn- original-pitted? [reference reference-hash target-hash mounts variant]
  (let [pitting (filterv :mount/cut mounts)]
    (and (= :unsupported-pitted variant) (seq pitting)
         (every? #(= reference-hash (get-in % [:mount/cut :mesh-key])) pitting)
         (= target-hash (digest/sha-256 (geometry/binary-stl (geometry/subtract reference pitting)))))))

(defn resize-bytes
  "Replay recognized generated pitting and stand sizing in one Boolean pass from
  the original. Exact reproduction of the pitted bytes is required: arbitrary
  imported variants still require safe alignment and closed-solid validation."
  [reference-bytes target-bytes mounts cuts variant]
  (let [reference (stl/parse-bytes reference-bytes)
        target (stl/parse-bytes target-bytes)
        reference-hash (digest/sha-256 reference-bytes)
        target-hash (digest/sha-256 target-bytes)
        generated? (original-pitted? reference reference-hash target-hash mounts variant)
        pose (cond
               (or generated? (= reference-hash target-hash)) {:status :aligned :matrix alignment/identity-matrix}
               :else (alignment/resolve-transform reference target))]
    (when-not (= :aligned (:status pose))
      (throw (ex-info "Cannot establish a safe source alignment for this variant. Original files and saved sizing were not changed."
                      {:alignment (dissoc pose :matrix)})))
    (let [cuts (mapv #(alignment/transfer-mount (:matrix pose) %) cuts)
          triangles (if generated?
                      (geometry/subtract reference (into (filterv :mount/cut mounts) cuts))
                      (geometry/subtract target cuts))]
      (when (empty? triangles) (throw (ex-info "Stand sizing removes the entire variant. Reduce its dimensions." {})))
      (geometry/binary-stl triangles))))
