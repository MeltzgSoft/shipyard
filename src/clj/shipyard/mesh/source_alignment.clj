(ns shipyard.mesh.source-alignment
  "Rigid source-frame registration with independent whole-model surface admission."
  (:require [shipyard.geom :as geom]
            [shipyard.math :as math]
            [shipyard.triangle :as triangle]))

(def defaults {:samples 2048 :signature-mm 0.01 :tolerance-mm 0.02 :candidates 24 :minimum-inliers 6})

(defn triangle [{:keys [^floats positions]} i]
  (mapv (fn [corner]
          (mapv #(double (aget positions (+ (* i 9) (* corner 3) %))) (range 3))) (range 3)))

(defn canonical-triangle
  "Order vertices by opposite edge length; skip degenerate/near-isosceles faces."
  [points quantum]
  (let [[a b c] points
        lengths [(math/length (math/subtract b c))
                 (math/length (math/subtract a c))
                 (math/length (math/subtract a b))]
        ordered (sort-by first (map vector lengths points))
        [u v w] (map first ordered)
        area (math/length (math/cross (math/subtract b a) (math/subtract c a)))]
    (when (and (> (- v u) (* 2 quantum)) (> (- w v) (* 2 quantum)) (> area 1.0e-5))
      {:key (mapv #(Math/round (/ (double %) quantum)) [u v w])
       :points (mapv second ordered) :area area})))

(defn- basis [[a b c]]
  (let [x (math/normalize (math/subtract b a))
        z (math/normalize (math/cross x (math/subtract c a)))]
    [x (math/cross z x) z]))

(defn rigid-transform
  "Source points -> target points, no scale or reflection."
  [source target]
  (let [from (basis source) to (basis target)
        rotate (fn [point]
                 (reduce math/add [0.0 0.0 0.0]
                         (map (fn [a b] (math/scale (math/dot a point) b)) from to)))
        translation (math/subtract (first target) (rotate (first source)))]
    (vec (concat (mapcat #(conj (rotate %) 0.0) [[1.0 0.0 0.0] [0.0 1.0 0.0] [0.0 0.0 1.0]])
                 translation [1.0]))))

(defn- apply-point [matrix [x y z]]
  ;; Matrices here are generated internally, not admitted as external domain data.
  (mapv (fn [row] (+ (* (nth matrix row) x) (* (nth matrix (+ row 4)) y)
                     (* (nth matrix (+ row 8)) z) (nth matrix (+ row 12)))) (range 3)))

(defn- pair-error [matrix [source target]]
  (reduce max (map #(math/length (math/subtract (apply-point matrix %1) %2)) source target)))

(defn- bucket [index item]
  (if item
    ;; Only unique signatures will be used; retain at most two faces per bucket.
    (update index (:key item) #(vec (take 2 (conj (or % []) item)))) index))

(defn correspondences [source target {:keys [samples signature-mm]}]
  (let [n (:triangle-count source) k (min n samples)
        source-index (reduce (fn [index i]
                               (bucket index (canonical-triangle (triangle source (quot (* i n) k)) signature-mm)))
                             {} (range k))
        wanted (set (keys source-index))
        target-index (reduce (fn [index i]
                               (let [item (canonical-triangle (triangle target i) signature-mm)]
                                 (if (wanted (:key item)) (bucket index item) index)))
                             {} (range (:triangle-count target)))]
    (->> source-index
         (keep (fn [[key entries]]
                 (let [matches (get target-index key)]
                   (when (and (= 1 (count entries)) (= 1 (count matches)))
                     {:source (:points (first entries)) :target (:points (first matches)) :area (:area (first entries))}))))
         (sort-by :area >)
         (vec))))

(defn align
  ([source target] (align source target defaults))
  ([source target options]
   (let [{:keys [candidates tolerance-mm minimum-inliers] :as options} (merge defaults options)
         matches (correspondences source target options)
         pairs (mapv (juxt :source :target) matches)
         evidence {:matches (count matches) :source-triangles (:triangle-count source)
                   :supported-triangles (:triangle-count target)}]
     (if (< (count matches) minimum-inliers)
       (assoc evidence :status :insufficient-evidence)
       (let [scored (mapv (fn [[source target]]
                            (let [matrix (rigid-transform source target)
                                  errors (mapv #(pair-error matrix %) pairs)
                                  inliers (filter #(<= % tolerance-mm) errors)]
                              {:matrix matrix :inliers (count inliers)
                               :max-inlier-error-mm (reduce max 0.0 inliers)}))
                          (take candidates pairs))
             best (first (sort-by (juxt (comp - :inliers) :max-inlier-error-mm) scored))
             ratio (/ (:inliers best) (double (count pairs)))
             anchors (mapcat :source (take 12 matches))
             distinct? (fn [candidate]
                         (some #(> (math/length (math/subtract (apply-point (:matrix best) %)
                                                               (apply-point (:matrix candidate) %))) (* 4 tolerance-mm)) anchors))
             ambiguous? (some #(and (>= (:inliers %) (* 0.95 (:inliers best))) (distinct? %)) scored)]
         (merge evidence best {:inlier-ratio ratio
                               :status (cond (< (:inliers best) minimum-inliers) :no-consensus
                                             (< ratio 0.8) :no-consensus
                                             ambiguous? :ambiguous
                                             :else :candidate)}))))))

(defn transfer-mount
  "Transform transient physical geometry only; never transfer facet indices or authoring identity."
  [matrix mount]
  (let [direction (fn [v] (math/subtract (geom/transform-point matrix v)
                                         (geom/transform-point matrix [0.0 0.0 0.0])))
        result (-> (select-keys mount [:mount/id :mount/kind :mount/capacity :mount/split :mount/cut])
                   (assoc :mount/pos (geom/transform-point matrix (:mount/pos mount))
                          :mount/axis (direction (:mount/axis mount))
                          :mount/roll (direction (:mount/roll mount))))]
    (cond-> result
      (:mount/cut result) (update :mount/cut dissoc :mesh-key)
      (:mount/outline mount) (assoc :mount/outline (mapv #(mapv (partial geom/transform-point matrix) %) (:mount/outline mount))))))

(def identity-matrix [1.0 0.0 0.0 0.0 0.0 1.0 0.0 0.0 0.0 0.0 1.0 0.0 0.0 0.0 0.0 1.0])

(def admission-defaults
  {:validation-samples 512 :surface-tolerance-mm 0.03 :minimum-coverage 0.98})

(defn- triangle-data [mesh i]
  (let [points (triangle mesh i)
        lo (apply mapv min points) hi (apply mapv max points)
        area (* 0.5 (math/length (math/cross (math/subtract (second points) (first points))
                                             (math/subtract (last points) (first points)))))]
    {:points points :lo lo :hi hi :center (mapv #(* 0.5 (+ %1 %2)) lo hi) :area area}))

(defn- surface-tree [items]
  (when (seq items)
    (let [lo (reduce #(mapv min %1 (:lo %2)) (:lo (first items)) (rest items)) hi (reduce #(mapv max %1 (:hi %2)) (:hi (first items)) (rest items))
          axis (apply max-key #(nth (mapv - hi lo) %) (range 3))]
      (if (<= (count items) 12)
        {:lo lo :hi hi :items items}
        (let [ordered (vec (sort-by #(nth (:center %) axis) items)) mid (quot (count items) 2)]
          {:lo lo :hi hi :children [(surface-tree (subvec ordered 0 mid))
                                    (surface-tree (subvec ordered mid))]})))))

(defn- squared-distance [a b]
  (reduce + (map #(let [d (- %1 %2)] (* d d)) a b)))

(defn- box-distance [point {:keys [lo hi]}]
  (squared-distance point (mapv #(max %2 (min %3 %1)) point lo hi)))

(defn- near-surface? [tree point squared-tolerance]
  (and tree (<= (box-distance point tree) squared-tolerance)
       (if-let [items (:items tree)]
         (boolean (some (fn [{:keys [points]}]
                          (<= (squared-distance point (apply triangle/closest-point-on-triangle point points)) squared-tolerance)) items))
         (boolean (some #(near-surface? % point squared-tolerance)
                        (sort-by #(box-distance point %) (:children tree)))))))

(defn- validation-points [items samples]
  (let [items (filterv #(pos? (:area %)) items)
        area (reduce + (map :area items))]
    (when (pos? area)
      ;; Area-weighted samples cover the whole source, independently of the
      ;; distinctive triangles used to propose a transform. Interior barycentric
      ;; points avoid admitting a large face from shared boundary vertices alone.
      (loop [n 0 index 0 boundary (:area (first items)) result []]
        (if (= n samples) result
            (let [distance (* area (/ (+ n 0.5) samples))]
              (if (> distance boundary)
                (let [next-index (inc index)]
                  (recur n next-index (+ boundary (:area (nth items next-index))) result))
                (let [[a b c] (:points (nth items index))
                      weights (nth [[0.2 0.3 0.5] [0.5 0.2 0.3] [0.3 0.5 0.2]] (mod n 3))]
                  (recur (inc n) index boundary
                         (conj result (reduce math/add [0.0 0.0 0.0] (map math/scale weights [a b c]))))))))))))

(defn resolve-transform
  "Admit only a rigid pose with broad area-weighted source surface coverage.
  Extra target support geometry is allowed. Missing/changed source surfaces may
  cause conservative rejection; no identity fallback is made after failure.
  Matrices transform original source coordinates into target variant coordinates."
  ([source target] (resolve-transform source target {}))
  ([source target options]
   (let [{:keys [validation-samples surface-tolerance-mm minimum-coverage] :as options}
         (merge defaults admission-defaults options)]
     (when-not (and (pos-int? validation-samples) (<= validation-samples 8192)
                    (math/finite-number? surface-tolerance-mm) (< 0 surface-tolerance-mm 1)
                    (math/finite-number? minimum-coverage) (<= 0.95 minimum-coverage 1))
       (throw (ex-info "Invalid source alignment admission options." {})))
     (let [source-items (mapv #(triangle-data source %) (range (:triangle-count source)))
           target-items (mapv #(triangle-data target %) (range (:triangle-count target)))
           valid? #(and (seq %) (every? (fn [item] (and (pos? (:area item))
                                                        (every? math/finite-number? (mapcat identity (:points item))))) %))]
       (if-not (and (valid? source-items) (valid? target-items))
         {:status :invalid-geometry}
         (let [tree (surface-tree target-items)
               points (validation-points source-items validation-samples)
               vertices (mapcat :points source-items)
               extremes (mapcat (fn [axis] [(apply min-key #(nth % axis) vertices)
                                            (apply max-key #(nth % axis) vertices)]) (range 3))
               extremes-covered? (fn [matrix]
                                   (every? #(near-surface? tree (apply-point matrix %) (* surface-tolerance-mm surface-tolerance-mm)) extremes))
               coverage (fn [matrix]
                          (/ (count (filter #(near-surface? tree (apply-point matrix %) (* surface-tolerance-mm surface-tolerance-mm)) points))
                             (double (count points))))
               identity-coverage (coverage identity-matrix)]
           (if (and (>= identity-coverage minimum-coverage) (extremes-covered? identity-matrix))
             {:status :aligned :method :shared-coordinates :matrix identity-matrix :coverage identity-coverage :extremes-covered? true}
             (let [proposal (align source target (assoc options :minimum-inliers (min (:minimum-inliers options) (:triangle-count source))))
                   proposal (if (and (not= :candidate (:status proposal)) (< (:samples options) 8192))
                              (align source target (assoc options :samples 8192 :minimum-inliers (min (:minimum-inliers options) (:triangle-count source)))) proposal)]
               (if-not (= :candidate (:status proposal))
                 (assoc proposal :identity-coverage identity-coverage)
                 (let [matched-coverage (coverage (:matrix proposal))
                       extremes? (extremes-covered? (:matrix proposal))]
                   (assoc proposal :status (if (and (>= matched-coverage minimum-coverage) extremes?) :aligned :insufficient-coverage)
                          :method :rigid-correspondence :coverage matched-coverage :extremes-covered? extremes?
                          :identity-coverage identity-coverage)))))))))))
