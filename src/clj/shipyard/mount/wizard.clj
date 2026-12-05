(ns shipyard.mount.wizard
  "Pure parsing and validation for the M2 mount wizard."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [shipyard.geom :as geom]
            [shipyard.mount.alignment :as alignment]
            [shipyard.domain.schemas :as schemas]
            [shipyard.math :as math]
            [shipyard.mount.split :as split]
            [shipyard.mount.facet-input :as facet-input]
            [shipyard.mount.cut :as cut]
            [shipyard.part.orientation :as orientation]
            [shipyard.vocabulary.transforms :as vocabulary]))

(def role-options vocabulary/roles)

(def kind-options [:plug :socket :stand])
(def symmetry-plane-options [:x :y :z])

(def ^:private id-re #"[A-Za-z][A-Za-z0-9_-]*")
(def ^:private centerline-epsilon 1e-6)

(defn- many [x]
  (cond
    (nil? x) []
    (sequential? x) x
    :else [x]))

(defn- parse-keyword [s allowed]
  (when-let [s (some-> s (str) (str/trim) (not-empty))]
    (let [k (keyword s)]
      (when (contains? (set allowed) k) k))))

(defn acceptance-profiles
  "The one choice a socket author makes. Hulls may expose the single shared
  hardpoint profile; weapons are deliberately limited to turret pits."
  ([part-role] (acceptance-profiles part-role role-options))
  ([part-role roles]
   (let [singleton-profiles (mapv (fn [role] {:id role :label (name role) :accepts #{role}})
                                  roles)]
     (cond
       (= :weapon part-role)
       [{:id :turret :label "Turret pit" :accepts #{:turret}}]

       (#{:hull :hull-section} part-role)
       (conj singleton-profiles {:id :turret-or-antenna
                                 :label "Turret or antenna hardpoint"
                                 :accepts #{:turret :antenna}})

       :else singleton-profiles))))

(defn acceptance-profile
  "The named profile matching a durable accepts set, if this host permits it."
  [part-role accepts]
  (some #(when (= accepts (:accepts %)) %) (acceptance-profiles part-role)))

(defn- accepted-roles [params part-role]
  (let [values (many (get params "accepts"))
        profiles (into {} (map (juxt :id identity) (acceptance-profiles part-role)))]
    (if (and (= 1 (count values)) (string? (first values)))
      (or (:accepts (get profiles (keyword (first values))))
          (when-let [role (vocabulary/role (first values))] #{role})
          #{})
      (set (keep #(vocabulary/role (if (keyword? %) (name %) %)) values)))))

(defn- accepted-by-host? [part-role accepts]
  (or (contains? (set (map :accepts (acceptance-profiles part-role))) accepts)
      (and (not= :weapon part-role) (= 1 (count accepts))
           (vocabulary/role (name (first accepts))))))

(defn- acceptance-error [part-role]
  (case part-role
    :weapon "Weapon sockets can accept only turrets."
    (:hull :hull-section) "Choose one role or the Turret or antenna hardpoint profile."
    "Choose exactly one role this socket accepts."))

(defn- parse-mount-id [s]
  (when-let [s (some-> s (str) (str/trim) (not-empty))]
    (when (re-matches id-re s)
      (keyword s))))

(defn- parse-positive-long [s]
  (try
    (let [n (Long/parseLong (str/trim (str s)))]
      (when (pos? n) n))
    (catch Exception _ nil)))

(defn- checked? [x]
  (contains? #{"true" "on" "yes" "1"} (str/lower-case (str x))))

(defn- parse-edn [s]
  (try
    (edn/read-string s)
    (catch Exception _ nil)))

(def ^:private vec3? schemas/valid-vec3?)

(defn- fallback-roll [axis]
  (some #(math/normalize (math/project-onto-plane axis %) 1e-12)
        [[1.0 0.0 0.0] [0.0 1.0 0.0] [0.0 0.0 1.0]]))

(defn- normalize-frame [{:mount/keys [pos axis roll] :as frame}]
  (when (and (vec3? pos) (vec3? axis))
    (when-let [axis (math/normalize axis 1e-12)]
      (when-let [roll (or (when (vec3? roll)
                            (math/normalize
                             (math/project-onto-plane axis roll)
                             1e-12))
                          (fallback-roll axis))]
        (assoc frame :mount/axis axis :mount/roll roll)))))

(defn valid-frame? [mount]
  (and (geom/valid-frame? mount) (alignment/valid? mount)))

(defn rotate-roll
  "Rotate `roll` around unit `axis` by `degrees`, then remove numerical drift
  along the axis and renormalize."
  [axis roll degrees]
  (let [radians (Math/toRadians (double degrees))
        c (Math/cos radians)
        s (Math/sin radians)
        rotated (math/add (math/scale c roll)
                          (math/scale s (math/cross axis roll)))
        without-axis (math/project-onto-plane axis rotated)]
    (math/normalize without-axis 1e-12)))

(defn adjusted-frame [frame roll-deg]
  (when-let [frame (normalize-frame frame)]
    (let [roll (rotate-roll (:mount/axis frame) (:mount/roll frame) roll-deg)]
      (when roll
        (assoc frame :mount/roll roll)))))

(defn mount-by-id [mounts id]
  (first (filter #(= id (:mount/id %)) mounts)))

(defn plug-exists? [mounts]
  (boolean (some #(= :plug (:mount/kind %)) mounts)))

(defn replace-mount [mounts mount]
  (conj (vec (remove #(= (:mount/id mount) (:mount/id %)) mounts)) mount))

(defn replace-mount-by-id [mounts old-id mount]
  (conj (vec (remove #(= old-id (:mount/id %)) mounts)) mount))

(defn suggest-mirror-id [id]
  (keyword (str (name id) "-mirror")))

(defn linked-mount
  "The other member of a durable mirrored pair, if this mount belongs to one.
  The relation is bidirectional so either visible side can open the same pair
  editor or remove the whole pair."
  [mounts mount]
  (when mount
    (or (mount-by-id mounts (:mount/mirror-id mount))
        (first (filter #(= (:mount/id mount) (:mount/mirror-id %)) mounts)))))

(defn suggest-mount-id
  "The first free, role-prefixed id for a new mount."
  [profile-id mounts]
  (let [prefix (str (name profile-id) "-")
        used (set (map :mount/id mounts))]
    (first (remove used (map #(keyword (str prefix %)) (iterate inc 1))))))

(defn mirror-frame
  ([frame plane offset]
   (mirror-frame frame plane offset orientation/identity-quaternion))
  ([frame plane offset part-orientation]
   (let [mirrored (cond-> {:mount/pos (orientation/reflect-position
                                       part-orientation plane offset (:mount/pos frame))
                           :mount/axis (orientation/reflect-direction
                                        part-orientation plane (:mount/axis frame))
                           :mount/roll (orientation/reflect-direction
                                        part-orientation plane (:mount/roll frame))}
                    (:mount/alignment-axis frame)
                    (assoc :mount/alignment-axis (alignment/mirrored-axis (:mount/alignment-axis frame))))]
     (when (valid-frame? mirrored)
       mirrored))))

(defn centerline?
  ([frame plane offset]
   (centerline? frame plane offset orientation/identity-quaternion))
  ([frame plane offset part-orientation]
   (when-let [distance (orientation/plane-distance
                        part-orientation plane offset (:mount/pos frame))]
     (<= (Math/abs (double distance)) centerline-epsilon))))

(defn mirror-mount
  ([mount plane offset mirror-id]
   (mirror-mount mount plane offset mirror-id orientation/identity-quaternion))
  ([mount plane offset mirror-id part-orientation]
   (when-let [frame (mirror-frame
                     mount
                     plane offset part-orientation)]
     (cond-> (merge (dissoc mount :mount/facet)
                    frame
                    {:mount/id mirror-id
                     :mount/origin :mirrored
                     :mount/mirror-id (:mount/id mount)
                     :mount/mirror-plane plane
                     :mount/mirror-offset offset})
       (:mount/split mount)
       (update-in [:mount/split :bounds]
                  (fn [[[xmin ymin] [xmax ymax]]]
                    ;; Reflection preserves X; reconstructing right-handed Y reverses it.
                    [[xmin (- ymax)] [xmax (- ymin)]]))
       (:mount/outline mount)
       (update :mount/outline
               (fn [loops] (mapv (fn [ring]
                                   (mapv #(orientation/reflect-position part-orientation plane offset %)
                                         (reverse ring))) loops)))))))

(defn preview-values
  ([params] (preview-values params nil))
  ([params part-role]
   (let [mount-id (parse-mount-id (get params "mount-id"))
         kind (parse-keyword (get params "kind") kind-options)
         accepts (accepted-roles params part-role)
         capacity (parse-positive-long (get params "capacity"))
         twist-deg (or (get params "twist-deg") (get params "roll-deg"))
         mirror? (checked? (get params "mirror"))]
     (cond-> {}
       mount-id (assoc :mount-id (name mount-id))
       kind (assoc :kind kind)
       (get params "stand-depth") (assoc :stand-depth (get params "stand-depth"))
       (contains? params "stand-diameter") (assoc :stand-diameter (get params "stand-diameter"))
       capacity (assoc :capacity capacity)
       (get params "split-direction") (assoc :split-direction (keyword (get params "split-direction")))
       twist-deg (assoc :twist-deg twist-deg)
       (contains? params "alignment-axis") (assoc :alignment-axis (keyword (get params "alignment-axis")))
       (get params "cut-kind") (assoc :cut-kind (keyword (get params "cut-kind"))
                                      :cut-depth (get params "cut-depth")
                                      :cut-diameter (get params "cut-diameter")
                                      :cut-border (get params "cut-border"))
       (seq accepts) (assoc :accepts accepts)
       mirror? (assoc :mirror? true
                      :mirror-id (get params "mirror-id")
                      :mirror-plane (parse-keyword (get params "mirror-plane") symmetry-plane-options)
                      :mirror-offset (or (math/parse-finite-double (get params "mirror-offset")) 0.0))))))

(defn mount-values [mount]
  (cond-> {:mount-id (some-> (:mount/id mount) (name))
           :kind (:mount/kind mount)}
    (:mount/stand-depth mount) (assoc :stand-depth (:mount/stand-depth mount))
    (:mount/stand-diameter mount) (assoc :stand-diameter (:mount/stand-diameter mount))
    (:mount/cut mount) (assoc :cut-kind (get-in mount [:mount/cut :kind])
                              :cut-depth (get-in mount [:mount/cut :depth])
                              :cut-diameter (get-in mount [:mount/cut :diameter])
                              :cut-border (get-in mount [:mount/cut :border]))
    (seq (:mount/accepts mount)) (assoc :accepts (set (:mount/accepts mount)))
    (:mount/capacity mount) (assoc :capacity (:mount/capacity mount))
    (:mount/split mount) (assoc :split-direction (get-in mount [:mount/split :direction]))
    (:mount/alignment-axis mount) (assoc :alignment-axis (:mount/alignment-axis mount))
    (:mount/mirror-id mount) (assoc :mirror? true
                                    :mirror-id (name (:mount/mirror-id mount))
                                    :mirror-plane (:mount/mirror-plane mount)
                                    :mirror-offset (:mount/mirror-offset mount))))

(defn mount-frame [mount]
  (normalize-frame (select-keys mount [:mount/pos :mount/axis :mount/roll :mount/split :mount/outline])))

(defn edit-request [params existing-mounts]
  (let [mount-id (parse-mount-id (get params "mount-id"))
        selected (mount-by-id existing-mounts mount-id)
        linked (linked-mount existing-mounts selected)
        mount (if (and linked (= :mirrored (:mount/origin selected))) linked selected)
        partner (when (not= mount selected) selected)
        partner (or partner linked)
        frame (mount-frame mount)]
    (cond
      (nil? mount-id)
      {:error "Choose a mount to edit."}

      (nil? mount)
      {:error "No mount with that id exists."}

      (nil? frame)
      {:error "That mount no longer has a valid frame. Pick the face again."}

      :else
      {:mount mount
       :original-mount-id (:mount/id mount)
       :frame frame
       :values (cond-> (mount-values mount)
                 partner (assoc :mirror? true
                                :mirror-id (name (:mount/id partner))
                                :mirror-plane (:mount/mirror-plane mount)
                                :mirror-offset (:mount/mirror-offset mount)
                                :mirror-locked? true))})))

(defn error-preview [part params error]
  (let [frame (normalize-frame (parse-edn (get params "frame")))
        original-mount-id (parse-mount-id (get params "original-mount-id"))]
    (cond-> {:part part
             :values (preview-values params (:part/role-hint part))
             :draft? true
             :error error
             :mesh-key (get params "mesh-key")
             :facet-indices (facet-input/parse-indices (get params "facet-indices"))
             :face-rule (get params "face-rule") :face-seam (get params "face-seam") :face-angle (get params "face-angle") :face-seed (some-> (get params "face-seed") (parse-long))}
      frame (assoc :frame frame)
      original-mount-id (assoc :mode :edit
                               :original-mount-id original-mount-id))))

(defn save-request
  ([params existing-mounts]
   (save-request params existing-mounts orientation/identity-quaternion nil))
  ([params existing-mounts part-orientation]
   (save-request params existing-mounts part-orientation nil))
  ([params existing-mounts part-orientation part-role]
   (let [mount-id (parse-mount-id (get params "mount-id"))
         original-mount-id (parse-mount-id (get params "original-mount-id"))
         kind (parse-keyword (get params "kind") kind-options)
         action (parse-keyword (get params "action") [:create :replace :update])
         cutting (if (= :stand kind) {} (cut/request params kind))
         accepts (accepted-roles params part-role)
         capacity (or (parse-positive-long (get params "capacity")) 1)
         twist-deg (or (math/parse-finite-double (or (get params "twist-deg")
                                                     (get params "roll-deg")))
                       0.0)
         source-frame (parse-edn (get params "frame"))
         frame (adjusted-frame source-frame twist-deg)
         split-direction (parse-keyword (or (get params "split-direction")
                                            (some-> source-frame :mount/split :direction name)
                                            "horizontal") [:vertical :horizontal])
         split-data (when frame (split/metadata-for source-frame frame split-direction))
         update? (= :update action)
         base-id (when update? original-mount-id)
         existing-base (when base-id (mount-by-id existing-mounts base-id))
         alignment-axis (parse-keyword (get params "alignment-axis"
                                            (some-> (:mount/alignment-axis existing-base) (name)))
                                       [:none :horizontal :horizontal-negative :vertical :vertical-negative])
         existing-mirror (linked-mount existing-mounts existing-base)
         replaced-ids (cond-> (if base-id #{base-id} #{})
                        existing-mirror (conj (:mount/id existing-mirror)))
         other-mounts (remove #(contains? replaced-ids (:mount/id %)) existing-mounts)
         mirror? (checked? (get params "mirror"))
         mirror-plane (parse-keyword (get params "mirror-plane") symmetry-plane-options)
         mirror-offset (or (math/parse-finite-double (get params "mirror-offset")) 0.0)
         mirror-id (or (parse-mount-id (get params "mirror-id"))
                       (some-> mount-id (suggest-mirror-id)))]
     (cond
       (nil? mount-id)
       {:error "Mount ids must start with a letter and contain only letters, numbers, dashes and underscores."}

       (nil? kind)
       {:error "Choose plug, socket or stand."}

       (nil? action)
       {:error "Choose whether to save, replace, or update this mount."}

       (nil? frame)
       {:error "The selected face no longer has a valid frame. Pick it again."}

       (and (= :stand kind)
            (not (let [depth (math/parse-finite-double (get params "stand-depth"))]
                   (and depth (<= 0.1 depth 100)))))
       {:error "Stand socket depth must be between 0.1 and 100 mm."}

       (and (= :stand kind) (not (str/blank? (get params "stand-diameter")))
            (not (let [diameter (math/parse-finite-double (get params "stand-diameter"))]
                   (and diameter (<= 0.1 diameter 100)))))
       {:error "Stand socket diameter must be between 0.1 and 100 mm, or blank to preserve the original geometry."}

       (:error cutting) cutting

       (and (contains? params "alignment-axis") (nil? alignment-axis))
       {:error "Choose None or a signed Horizontal/Vertical direction for mount alignment."}

       (and update? (nil? original-mount-id))
       {:error "Choose a mount to edit."}

       (and update? (nil? existing-base))
       {:error "No mount with that id exists."}

       (and update? existing-mirror (not mirror?))
       {:error "Mirrored sockets are configured as a pair. Delete the pair to remove it."}

       (and (= :socket kind) (not (accepted-by-host? part-role accepts)))
       {:error (acceptance-error part-role)}

       (and (= :socket kind) (contains? params "capacity") (nil? (parse-positive-long (get params "capacity"))))
       {:error "Capacity must be a whole number of at least 1."}

       (and (= :socket kind) (> capacity 256))
       {:error "Capacity cannot exceed 256 sections."}

       (and (= :socket kind) (> capacity 1) (nil? split-data))
       {:error "Pick the socket face again and choose a vertical or horizontal split."}

       (and (= :create action) (mount-by-id existing-mounts mount-id))
       {:error "A mount with that id already exists. Use replace when you mean to overwrite it."}

       (and update? (mount-by-id other-mounts mount-id))
       {:error "A mount with that id already exists. Rename it or use replace deliberately."}

       (and (= :plug kind) (plug-exists? other-mounts))
       {:error "This part already has a plug. Delete it first, or replace the existing plug id."}

       (and mirror? (not= :socket kind))
       {:error "Only sockets can be mirrored."}

       (and mirror? (nil? mirror-plane))
       {:error "Choose the symmetry plane for the mirrored socket."}

       (and mirror? (nil? mirror-id))
       {:error "Choose a valid id for the mirrored socket."}

       (and mirror? (= mirror-id mount-id))
       {:error "The mirrored socket needs a different id."}

       (and mirror? (centerline? frame mirror-plane mirror-offset part-orientation))
       {:error "That socket is on the symmetry plane, so it has no mirrored counterpart."}

       (and mirror? (mount-by-id other-mounts mirror-id))
       {:error "A mount with the mirrored id already exists. Rename it or use replace deliberately."}

       :else
       (let [mount (cond-> {:mount/id mount-id
                            :mount/kind kind
                            :mount/pos (:mount/pos frame)
                            :mount/axis (:mount/axis frame)
                            :mount/roll (:mount/roll frame)
                            :mount/origin (or (:mount/origin existing-base) :picked)}
                     (contains? alignment/axes alignment-axis) (assoc :mount/alignment-axis alignment-axis)
                     (:mount/facet existing-base) (assoc :mount/facet (:mount/facet existing-base))
                     (or (:mount/outline source-frame) (:mount/outline existing-base))
                     (assoc :mount/outline (or (:mount/outline source-frame) (:mount/outline existing-base)))
                     (and (not= :stand kind) (:cut cutting)) (assoc :mount/cut (:cut cutting))
                     (= :stand kind) (assoc :mount/stand-depth (math/parse-finite-double (get params "stand-depth")))
                     (and (= :stand kind) (not (str/blank? (get params "stand-diameter"))))
                     (assoc :mount/stand-diameter (math/parse-finite-double (get params "stand-diameter")))
                     (= :socket kind) (assoc :mount/accepts accepts
                                             :mount/capacity capacity)
                     (and (= :socket kind) (> capacity 1)) (assoc :mount/split split-data)
                     mirror? (assoc :mount/mirror-id mirror-id
                                    :mount/mirror-plane mirror-plane
                                    :mount/mirror-offset mirror-offset))]
         (if mirror?
           (if-let [mirrored (mirror-mount mount mirror-plane mirror-offset mirror-id
                                           part-orientation)]
             (let [mounts (-> other-mounts
                              (replace-mount mount)
                              (replace-mount mirrored))]
               {:mount mount
                :mirrored-mount mirrored
                :mounts mounts})
             {:error "The mirrored socket frame is invalid. Pick the face again."})
           (let [mounts (if base-id
                          (replace-mount-by-id existing-mounts base-id mount)
                          (replace-mount existing-mounts mount))]
             {:mount mount
              :mounts mounts})))))))

(defn delete-request [params existing-mounts]
  (if-let [mount-id (parse-mount-id (get params "mount-id"))]
    (let [mount (mount-by-id existing-mounts mount-id)
          partner (linked-mount existing-mounts mount)
          ids (cond-> #{mount-id}
                partner (conj (:mount/id partner)))]
      {:mount-id mount-id
       :mount-ids ids
       :mounts (vec (remove #(contains? ids (:mount/id %)) existing-mounts))})
    {:error "Choose a mount to delete."}))
