(ns shipyard.stand.transforms
  "Pure authored stand sizing and export override decisions."
  (:require [shipyard.math :as math]))

(defn dimension? [value]
  (and (math/finite-number? value) (<= 0.1 value 100)))

(defn cuts
  "An export override replaces each saved diameter; blank/nil uses saved sizing.
  A legacy unsized stand contributes no cut unless an override is present."
  [mounts override]
  (when (and (some? override) (not (dimension? override)))
    (throw (ex-info "Stand socket diameter must be between 0.1 and 100 mm." {})))
  (into []
        (keep (fn [mount]
                (when (= :stand (:mount/kind mount))
                  (when-let [diameter (or override (:mount/stand-diameter mount))]
                    (when-not (and (dimension? diameter) (dimension? (:mount/stand-depth mount))
                                   (every? #(and (vector? %) (= 3 (count %)) (every? math/finite-number? %))
                                           ((juxt :mount/pos :mount/axis :mount/roll) mount))
                                   (< (abs (- 1.0 (math/length (:mount/axis mount)))) 1.0e-6)
                                   (< (abs (- 1.0 (math/length (:mount/roll mount)))) 1.0e-6)
                                   (< (abs (math/dot (:mount/axis mount) (:mount/roll mount))) 1.0e-6))
                      (throw (ex-info "Reauthor the stand with a valid frame, diameter and socket depth." {})))
                    (assoc (select-keys mount [:mount/id :mount/kind :mount/pos :mount/axis :mount/roll])
                           :mount/cut {:kind :cylinder :diameter diameter :depth (:mount/stand-depth mount)}))))) mounts))

(defn sized? [mounts] (boolean (some #(and (= :stand (:mount/kind %)) (some? (:mount/stand-diameter %))) mounts)))
