(ns shipyard.http.routes
  "The route table and its handlers (TECHNICAL.md §7).

  Every handler is a function of `deps` and a request, closed over by `partial`
  at router build time. `deps` is the component map integrant assembled, so the
  handler tree is a pure function of its dependencies and can be exercised
  without a socket."
  (:require [shipyard.mesh.edges :as mesh-edges]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [integrant.core :as ig]
            [reitit.coercion.malli :as malli-coercion]
            [reitit.ring :as ring]
            [reitit.ring.coercion :as coercion]
            [ring.middleware.params :as params]
            [shipyard.assembly.routes :as assembly-routes]
            [shipyard.export.routes :as export-routes]
            [shipyard.workspace.db :as workspace]
            [shipyard.workspace.transforms :as workspace-transforms]
            [shipyard.workspace.views :as workspace-views]
            [shipyard.workspace.routes :as workspace-routes]
            [shipyard.bulk-orientation.routes :as bulk-routes]
            [shipyard.bulk-orientation.handlers :as bulk]
            [shipyard.paint.preparation :as paint-preparation]
            [shipyard.preparation.routes :as preparation-routes]
            [shipyard.preparation :as preparation]
            [shipyard.stand.transforms :as stand]
            [shipyard.part-browser.variants :as part-variants]
            [shipyard.preparation.transport :as preparation-transport]
            [shipyard.part-browser.navigation :as navigation]
            [shipyard.catalog.db :as db]
            [shipyard.catalog.part :as catalog-part]
            [shipyard.regions.handlers :as regions]
            [shipyard.regions.surface-preparation :as surface-preparation]
            [shipyard.regions.mirror-preparation :as mirror-preparation]
            [shipyard.regions.transport :as region-transport]
            [shipyard.http.contracts :as contracts]
            [shipyard.file-picker.routes :as file-picker]
            [shipyard.http.htmx :as htmx]
            [shipyard.http.jobs :as jobs]
            [shipyard.http.settings :as settings]
            [shipyard.settings.db :as settings-db]
            [shipyard.settings.routes :as settings-routes]
            [shipyard.http.urls :as urls]
            [shipyard.http.validation :as validation]
            [shipyard.http.views :as views]
            [shipyard.vocabulary.routes :as vocabulary-routes]
            [shipyard.vocabulary.db :as vocabulary]
            [shipyard.vocabulary.views :as vocabulary-views]
            [shipyard.part-browser.transforms :as metadata]
            [shipyard.thumbnail.routes :as thumbnail-routes]
            [shipyard.library.index :as index]
            [shipyard.importer.routes :as import-routes]
            [shipyard.mesh.cache :as cache]
            [shipyard.mesh.facet :as facet]
            [shipyard.mount.facet-input :as facet-input]
            [shipyard.mount.preview-routes :as mount-preview-routes]
            [shipyard.mount.facet-recovery :as facet-recovery]
            [shipyard.mount.wizard :as wizard]
            [shipyard.mount.split :as split]
            [shipyard.pitting.geometry :as pitting-geometry]
            [shipyard.pitting.db :as pitting]
            [shipyard.part.orientation :as orientation]
            [shipyard.wire :as wire])
  (:import [java.nio.file Files]))

(defn- healthz [_]
  {:status  200
   :headers {"content-type" "application/json"
             "cache-control" htmx/fragment-cache-control}
   :body    "{\"status\":\"ok\"}"})

;; --- shell ------------------------------------------------------------------

(defn- facets!
  "The filter menus. Read from one db value so the three of them cannot
  disagree, and computed once per page load - the library does not change while
  the process runs."
  [catalog]
  (let [values (vocabulary/choices! catalog)]
    {:bundles (sort (:bundle values)) :classes (sort (:class values))
     :roles (map keyword (sort (:role values))) :values values}))

(defn- root! [{:keys [catalog library workspace]} _]
  (if workspace
    (let [context (workspace/activate! workspace (:workspace (workspace/active-context! workspace)))
          colors (workspace/colors! workspace (:workspace context))]
      (htmx/page (views/shell (facets! catalog) (index/root! library) context colors (settings-db/theme! (:store catalog)))))
    (htmx/page (views/shell (facets! catalog) (index/root! library) (settings-db/theme! (:store catalog))))))

;; --- library ----------------------------------------------------------------

(defn- blank->nil [s] (when-not (str/blank? s) s))

(defn- library!
  "`GET /library`. An absent or empty parameter means no filter, which is what
  the \"All bundles\" option submits."
  [{:keys [catalog library] :as deps} {:keys [params]}]
  (when (:workspace deps) (workspace/remember! (:workspace deps) :browse params))
  (if-not (index/available?! library)
    (htmx/fragment (if (index/root! library)
                     (views/library-unavailable (index/root! library))
                     (views/library-needs-root)))
    (htmx/fragment
     (views/library-results
      (db/browse (db/listing! catalog)
                 {:bundle (blank->nil (get params "bundle"))
                  :class  (blank->nil (get params "class"))
                  :role   (some-> (get params "role") blank->nil keyword)
                  :q      (blank->nil (get params "q"))}) (get params "page") (= "1" (get params "chunk"))))))

;; --- part detail ------------------------------------------------------------

(defn- source-file!
  "The STL the mesh pipeline should open. Derived from the catalog record, never
  from the URL: the id in the path only ever selects a part, it never names a
  file."
  [library {:part/keys [id source]}]
  (fs/file (index/root! library) id (index/name-of source)))

(defn- with-navigation [{:keys [workspace catalog] :as deps} part]
  (let [part (cond-> part
               (stand/sized? (:part/mounts part))
               (assoc :part/stand-previews (filterv #(= (:part/id part) (:owner %)) (part-variants/files! catalog))))]
    (if-not workspace part
            (let [{:keys [filters part-order]} (workspace/workspace! workspace :browse)
                  available (db/listing! catalog)
                  ids (filterv #(db/part available %) (or part-order (mapv :part/id (bulk/filtered-parts! deps filters))))]
              (workspace/update-workspace! workspace :browse assoc :part-order ids)
              (assoc part :part/navigation (navigation/neighbors ids (:part/id part)))))))

(defn- ready
  "Send mesh metadata after the swap, when the body-carried region mask is
  available. Face maps must never travel in size-limited HTTP headers."
  [deps part mesh-key]
  (let [part (with-navigation deps part)]
    (if (= :running (:state (facet-recovery/recover! deps part mesh-key)))
      (htmx/fragment (views/detail-preparing part)
                     {:events {:status {:state :preparing
                                        :message "Restoring saved mount faces."}}})
      (let [workspaces (:workspace deps)
            colors (if workspaces (workspace/colors! workspaces :browse) true)]
        (htmx/fragment
         (list (views/detail-ready part mesh-key {:region-layers (db/region-registry! (:catalog deps))
                                                  :roles (vocabulary/roles! (:catalog deps))
                                                  :cut-defaults (settings-db/cut-defaults! (:store (:catalog deps)))
                                                  :active-tab (:inspector-tab (when workspaces (workspace/workspace! workspaces :browse)))})
               (when workspaces (workspace-views/color-state (workspace/active-context! workspaces) colors)))
         {:events {:display {:colors colors}}
          :headers {"HX-Trigger-After-Swap"
                    (htmx/trigger {:load-mesh {:url (urls/mesh-url mesh-key 0) :part-id (:part/id part) :mesh-key mesh-key
                                               :mounts (catalog-part/durable-mounts (:part/mounts part))
                                               :orientation (orientation/orientation-of (:part/orientation part)) :frame true}})}})))))

(defn- preprocessing!
  "Submit the job if it is not already running and answer with whatever is true
  right now. This returns in milliseconds even when the work takes seconds,
  which is the whole point of §7's preprocess-latency rule."
  [{:keys [library jobs] :as deps} part]
  (let [id (:part/id part)
        {:keys [state mesh-key message]} (jobs/submit! jobs id (source-file! library part))]
    (case state
      :ready  (ready deps part mesh-key)
      :failed (htmx/fragment (views/detail-failed part message)
                             {:events {:status {:state :failed :message message}}})
      (htmx/fragment (views/detail-preparing part)
                     {:events {:status {:state   :preparing
                                        :message "Preparing this part for display."}}}))))

(defn- part!
  "`GET /part/*id`. A catch-all rather than `:id` because a part id contains
  separators; see `shipyard.http.urls/encode-id` for why `%2F` is not an option.

  `?retry=1` is the only way a failed job runs again. The poll fragment does not
  carry it, so a failure is shown rather than silently retried on the next tick."
  [{:keys [catalog library cache jobs] :as deps} {:keys [params path-params]}]
  (when (:workspace deps) (workspace/update-workspace! (:workspace deps) :browse workspace-transforms/select-part (:id path-params)))
  (let [id   (:id path-params)
        part (with-navigation deps (:part (db/part-context! catalog id)))]
    (cond
      (nil? (:part/id part))
      (htmx/fragment (views/detail-missing id) {:status 404 :events {:clear nil}})

      (views/unrenderable-reason part)
      (htmx/fragment (views/detail-unrenderable part (views/unrenderable-reason part))
                     {:events {:clear nil}})

      :else
      (let [_      (when (get params "retry") (jobs/forget! jobs id))
            cached (index/mesh-key! library id)]
        (if (and cached (fs/regular-file? (cache/tier-file cache cached 0)))
          ;; Known from a previous run: no job, no poll, no round trip.
          (ready deps part cached)
          (preprocessing! deps part))))))

;; --- facet preview ----------------------------------------------------------

(def ^:private mesh-key-re #"[0-9a-f]{64}")

(defn- parse-triangle-index [s]
  (when (and (string? s) (re-matches #"[0-9]+" s))
    (try
      (parse-long s)
      (catch NumberFormatException _ nil))))

(defn- facet-error
  ([code message] (facet-error code message nil 400))
  ([code message part-id status]
   (htmx/fragment (views/facet-error message)
                  {:status status
                   :events {:facet-error {:code code
                                          :message message
                                          :part-id part-id}}})))

(defn- invalid-selection [part-id]
  (facet-error :invalid-selection "Select a face from the loaded part." part-id 400))

(defn- fresh-entry?! [entry source]
  (try
    (index/fresh-source?! entry source)
    (catch Exception _
      false)))

(defn- facet-preview!
  "`POST /facet`. Turns a selected tier-0 triangle into a transient preview
  event. Durable mount writes are a later M2 endpoint."
  [{:keys [catalog library cache]} {:keys [params]}]
  (let [part-id (get params "part-id")
        mesh-key (get params "mesh-key")
        triangle-index (parse-triangle-index (get params "triangle-index"))]
    (if-not (and (seq part-id)
                 (string? mesh-key)
                 (re-matches mesh-key-re mesh-key)
                 triangle-index)
      (invalid-selection part-id)
      (let [part (:part (db/part-context! catalog part-id))]
        (cond
          (nil? (:part/id part))
          (facet-error :part-not-found "That part is no longer in the library." part-id 404)

          :else
          (let [{:keys [root entry]} (index/part-state! library part-id)
                current-key (:mesh-key entry)
                source (when (and root (:part/source part))
                         (fs/file root part-id (index/name-of (:part/source part))))
                tier0 (when current-key (cache/tier-file cache current-key 0))]
            (cond
              (nil? current-key)
              (facet-error :mesh-not-ready "Open the part and wait for preprocessing to finish." part-id 409)

              (not= mesh-key current-key)
              (facet-error :stale-mesh "The mesh changed. Reopen the part before picking a face." part-id 409)

              (not (fresh-entry?! entry source))
              (facet-error :stale-mesh "The source STL changed. Reopen the part before picking a face." part-id 409)

              (not (fs/regular-file? tier0))
              (facet-error :mesh-not-ready "Open the part and wait for preprocessing to finish." part-id 409)

              :else
              (try
                (let [mesh (wire/decode (Files/readAllBytes (fs/path tier0)))
                      face-options (assoc (settings-db/face-options! (:store catalog) cache)
                                          :selection-angle-deg (or (:facet-angle-deg cache) 1)
                                          :selection-rule :adjacent)
                      {:keys [facet-indices frame points kind-hint roll-ambiguous? roll-source]}
                      (facet/select mesh triangle-index
                                    (facet-input/selection-options face-options (dissoc params "face-seam" "face-rule")))
                      outline (mesh-edges/outline (pitting-geometry/mesh-triangles mesh facet-indices)
                                                  (:seam-tolerance-mm face-options))
                      frame (assoc frame
                                   :face-points points :mount/outline outline)
                      frame (assoc frame :mount/split (split/metadata-for frame frame :horizontal))
                      edit (when-let [original-mount-id (get params "original-mount-id")]
                             (wizard/edit-request {"mount-id" original-mount-id}
                                                  (catalog-part/durable-mounts
                                                   (:part/mounts part))))
                      ;; Every picked face gets a fresh geometry default. Other
                      ;; in-progress fields remain useful, but retaining Kind
                      ;; would turn a previous manual choice into an override
                      ;; of this face's own classification.
                      preview (cond-> {:part part
                                       :frame frame
                                       :mesh-key mesh-key
                                       :facet-indices facet-indices
                                       :face-rule :adjacent
                                       :face-seam (:seam-tolerance-mm face-options)
                                       :face-seed triangle-index
                                       :face-angle (or (get params "face-angle") (:facet-angle-deg cache) 1)
                                       :kind-hint kind-hint
                                       :mirror-offsets (orientation/mirror-offsets (partition 3 (:positions mesh)) (:part/orientation part))
                                       :draft? true
                                       :values (assoc (merge (:values edit)
                                                             (wizard/preview-values params))
                                                      :kind (if (= "true" (get params "reselect"))
                                                              (or (:kind (wizard/preview-values params)) kind-hint) kind-hint))}
                                (:mount edit)
                                (assoc :mode :edit
                                       :original-mount-id (:original-mount-id edit)))]
                  (htmx/fragment
                   (views/facet-preview (assoc preview :roles (vocabulary/roles! catalog) :cut-defaults (settings-db/cut-defaults! (:store catalog))))
                   {:events {:facet-preview {:part-id part-id
                                             :mesh-key mesh-key
                                             :triangle-index triangle-index
                                             :facet-indices facet-indices
                                             :frame (dissoc frame :face-points)
                                             :roll-ambiguous? roll-ambiguous?
                                             :roll-source roll-source}}}))
                (catch clojure.lang.ExceptionInfo e
                  (case (:code (ex-data e))
                    :triangle-out-of-range
                    (facet-error :triangle-out-of-range "Pick a face on the loaded mesh." part-id 422)

                    :degenerate-facet
                    (facet-error :degenerate-facet "Pick a different face; that one cannot define a mount." part-id 422)

                    :invalid-mesh-cache
                    (facet-error :invalid-mesh-cache "The cached mesh is invalid. Reopen the part to rebuild it." part-id 500)

                    (facet-error :invalid-mesh-cache "The cached mesh is invalid. Reopen the part to rebuild it." part-id 500)))))))))))

;; --- durable mounts ---------------------------------------------------------

(defn- mount-response!
  ([deps part-id events] (mount-response! deps part-id events nil))
  ([{:keys [catalog library cache workspace] :as deps} part-id events view-options]
   (let [part (with-navigation deps (:part (db/part-context! catalog part-id)))
         mesh-key (index/mesh-key! library part-id)
         view-options (if (and (:part/id part) (:preview view-options) mesh-key
                               (fs/regular-file? (cache/tier-file cache mesh-key 0)))
                        (let [mesh (wire/decode (Files/readAllBytes (fs/path (cache/tier-file cache mesh-key 0))))]
                          (assoc-in view-options [:preview :mirror-offsets]
                                    (orientation/mirror-offsets (partition 3 (:positions mesh)) (:part/orientation part))))
                        view-options)]
     (if (and (:part/id part) mesh-key)
       (do
         (when workspace (workspace/update-workspace! workspace :browse assoc :inspector-tab "mounts"))
         (let [colors (if workspace (workspace/colors! workspace :browse) true)]
           (htmx/fragment
            (list (views/detail-ready part mesh-key (assoc (merge {:mount-active? true :preserve-regions? true} view-options)
                                                           :region-layers (db/region-registry! catalog) :roles (vocabulary/roles! catalog)
                                                           :cut-defaults (settings-db/cut-defaults! (:store catalog))))
                  (when workspace (workspace-views/color-state (workspace/active-context! workspace) colors)))
            {:events (assoc events :display {:colors colors}
                            :interfaces {:part-id part-id :mesh-key mesh-key
                                         :mounts (catalog-part/durable-mounts (:part/mounts part))})})))
       (if (:part/id part)
         (facet-error :mesh-not-ready "Open the part and wait for preprocessing to finish." part-id 409)
         (facet-error :part-not-found "That part is no longer in the library." part-id 404))))))

(defn- mount-error-response!
  [{:keys [library] :as deps} part-id error events view-options]
  (if (index/mesh-key! library part-id)
    (mount-response! deps part-id events view-options)
    (htmx/fragment (views/facet-error error))))

(defn- selected-facet-indices [cache library params mesh-key]
  (when (and (= mesh-key (get params "mesh-key"))
             (index/fresh-source-file! library (get params "part-id"))
             (fs/regular-file? (cache/tier-file cache mesh-key 0))
             (facet-input/valid-input? (get params "facet-indices")))
    (let [indices (facet-input/parse-indices (get params "facet-indices"))
          mesh (wire/decode (Files/readAllBytes (fs/path (cache/tier-file cache mesh-key 0))))]
      (when (facet-input/in-facet? mesh indices (facet-input/selection-options (select-keys cache [:facet-angle-deg :facet-plane-epsilon-mm :seam-tolerance-mm]) params))
        indices))))

(defn- attach-selected-facet [result mesh-key facet-indices params]
  (if-not facet-indices
    result
    (let [mount-id (get-in result [:mount :mount/id])
          face (cond-> {:mesh-key mesh-key :indices facet-indices
                        :angle-rule (keyword (get params "face-rule" "adjacent"))}
                 (get params "face-seam") (assoc :seam-mm (Double/parseDouble (get params "face-seam")))
                 (get params "face-angle") (assoc :angle-deg (Double/parseDouble (get params "face-angle")))
                 (get params "face-seed") (assoc :seed (parse-long (get params "face-seed"))))]
      (update result :mounts
              (fn [mounts]
                (mapv #(if (= mount-id (:mount/id %))
                         (assoc % :mount/facet face)
                         %)
                      mounts))))))

(defn- selection-error-response [message]
  (htmx/fragment [:span.detail__error message]
                 {:status 422 :headers {"HX-Retarget" "find [data-mount-face-status]" "HX-Reswap" "innerHTML"}}))

(defn- attach-cut-outline!
  [result part cache mesh-key facet-indices params]
  (if (:error result)
    result
    (let [id (get-in result [:mount :mount/id])
          previous (wizard/mount-by-id (:part/mounts part) (or (some-> (get params "original-mount-id") (keyword)) id))
          cut? (get-in result [:mount :mount/cut])
          indices (or facet-indices (when (and cut? (= mesh-key (get-in previous [:mount/facet :mesh-key])))
                                      (get-in previous [:mount/facet :indices])))
          outline (if indices
                    (mesh-edges/outline (pitting-geometry/mesh-triangles
                                         (wire/decode (Files/readAllBytes (fs/path (cache/tier-file cache mesh-key 0)))) indices)
                                        (:seam-tolerance-mm (facet-input/selection-options cache params)))
                    (or (:mount/outline previous) (get-in result [:mount :mount/outline])))
          mounts (mapv (fn [mount]
                         (if (= id (:mount/id mount))
                           (cond-> (dissoc mount :mount/outline)
                             outline (assoc :mount/outline outline)
                             (:mount/cut mount) (assoc-in [:mount/cut :mesh-key] mesh-key))
                           mount)) (:mounts result))
          base (wizard/mount-by-id mounts id)
          mirrored (when (:mirrored-mount result)
                     (wizard/mirror-mount base (:mount/mirror-plane base) (:mount/mirror-offset base)
                                          (:mount/mirror-id base) (:part/orientation part)))]
      (cond
        (and cut? indices (nil? outline)) {:error "The selected face cannot form a closed cut outline. Turn off Create pitted version to save the mount without a cut, or select a surface with a closed boundary."
                                           :invalid-selection? true}
        (and cut? (nil? indices)) {:error "The source mesh changed. Pick the mount face again before generating cuts."}
        :else (assoc result :mounts (if mirrored (wizard/replace-mount mounts mirrored) mounts))))))

(defn- stand-save-pending [part-id resource]
  (htmx/fragment
   [:div.detail__poll {:data-viewport-pending true :data-stand-saving true
                       :hx-get (str "/mounts/save/status?part-id=" (urls/encode-id part-id) "&resource=" resource)
                       :hx-trigger "load delay:400ms" :hx-target "#detail" :hx-sync "this:drop"}
    [:p "Saving mount and preparing stand sizing for every variant…"]]))

(defn- perform-mount-save! [deps part-id mounts revision params]
  (try
    (pitting/save! deps part-id mounts revision)
    {:value {:saved? true}}
    (catch Exception error
      {:value {:error (str "Could not save mounts: " (ex-message error)) :params params}})))

(defn- mount-save-result! [deps part-id result]
  (if-let [error (:error result)]
    (let [part (:part (db/part-context! (:catalog deps) part-id))]
      (mount-error-response! deps part-id error {}
                             (if-let [params (:params result)]
                               {:preview (wizard/error-preview part params error)}
                               {:error error})))
    (mount-response! deps part-id {:clear-preview nil})))

(defn- persist-mounts! [{:keys [preparation workspace library] :as deps} part mounts params]
  (let [part-id (:part/id part)]
    (if (and preparation (or (stand/sized? mounts) (stand/sized? (:part/mounts part))))
      (let [context (when workspace (workspace/active-context! workspace))
            prepared (preparation/request! preparation
                                           {:key [:stand-save part-id context (str (random-uuid))]
                                            :part-id part-id :mesh-key (index/mesh-key! library part-id)
                                            :retained-bytes (* 4 (count (pr-str [mounts params])))
                                            :run! perform-mount-save!
                                            :args [deps part-id mounts (:part/revision part) params]})]
        (if (= :failed (:state prepared))
          (mount-save-result! deps part-id {:error (:message prepared) :params params})
          (stand-save-pending part-id (:resource prepared))))
      (mount-save-result! deps part-id (:value (perform-mount-save! deps part-id mounts (:part/revision part) params))))))

(defn- stand-save-status! [{:keys [preparation workspace] :as deps} {:keys [params]}]
  (let [part-id (get params "part-id")
        resource (get params "resource")
        entry (preparation/status! preparation resource)
        [feature owner context] (:key entry)
        selected? (or (nil? workspace)
                      (and (= part-id (:selection (workspace/workspace! workspace :browse)))
                           (= :part (:view (workspace/workspace! workspace :browse)))))
        current? (or (nil? workspace) (= context (workspace/active-context! workspace)))]
    (cond
      (not selected?) {:status 204 :body ""}
      (and entry (or (not= :stand-save feature) (not= owner part-id) (not current?))) {:status 204 :body ""}
      (nil? entry) (mount-save-result! deps part-id {:error "The source changed or the save result expired. Reopen the part to check the saved mount."})
      (= :ready (:state entry)) (mount-save-result! deps part-id (:value entry))
      (= :failed (:state entry)) (mount-save-result! deps part-id {:error (:message entry)})
      :else (stand-save-pending part-id resource))))

(defn- save-mount!
  [{:keys [catalog library cache] :as deps} {:keys [params]}]
  (let [part-id (get params "part-id")
        part (:part (db/part-context! catalog part-id))
        mesh-key (index/mesh-key! library part-id)
        cache (merge cache (settings-db/face-options! (:store catalog) cache))
        params (if (contains? params "face-seam") params
                   (assoc params "face-seam" (str (:seam-tolerance-mm cache))))]
    (cond
      (nil? (:part/id part))
      (facet-error :part-not-found "That part is no longer in the library." part-id 404)

      :else
      (let [facet-indices (selected-facet-indices cache library params mesh-key)]
        (if (and (contains? params "facet-indices") (nil? facet-indices))
          (selection-error-response "Keep a nonempty selection from one current mount face. Undo/reset the erase, or reopen the part if the source STL changed.")
          (let [result (-> (wizard/save-request params
                                                (catalog-part/durable-mounts (:part/mounts part))
                                                (:part/orientation part)
                                                (:part/role-hint part))
                           (attach-selected-facet mesh-key facet-indices params)
                           (attach-cut-outline! part cache mesh-key facet-indices params))]
            (if-let [error (:error result)]
              (if (:invalid-selection? result)
                (selection-error-response error)
                (mount-error-response!
                 deps
                 part-id
                 error
                 {:authoring {:state :enter
                              :part-id part-id
                              :mesh-key (index/mesh-key! library part-id)}}
                 {:preview (wizard/error-preview part params error)}))
              (persist-mounts! deps part (:mounts result) params))))))))

(defn- edit-mount!
  [{:keys [catalog library] :as deps} {:keys [params]}]
  (let [part-id (get params "part-id")
        part (:part (db/part-context! catalog part-id))
        mesh-key (index/mesh-key! library part-id)]
    (cond
      (nil? (:part/id part))
      (facet-error :part-not-found "That part is no longer in the library." part-id 404)

      (nil? mesh-key)
      (facet-error :mesh-not-ready "Open the part and wait for preprocessing to finish." part-id 409)

      :else
      (let [result (wizard/edit-request params
                                        (catalog-part/durable-mounts (:part/mounts part)))]
        (if-let [error (:error result)]
          (mount-error-response! deps
                                 part-id
                                 error
                                 {}
                                 {:error error})
          (let [frame (:frame result)
                selected (get-in result [:mount :mount/facet])
                indices (when (= mesh-key (:mesh-key selected)) (:indices selected))]
            (mount-response!
             deps
             part-id
             {:authoring {:state :enter
                          :part-id part-id
                          :mesh-key mesh-key}
              :facet-preview {:part-id part-id
                              :mesh-key mesh-key
                              :frame frame
                              :facet-indices indices
                              :roll-source :saved-mount}}
             {:preview {:part part
                        :frame frame
                        :mesh-key mesh-key
                        :facet-indices indices
                        :face-rule (when indices (or (:angle-rule selected) :seed))
                        :face-seam (when indices (or (:seam-mm selected) 0.0))
                        :face-seed (when indices (or (:seed selected) (first indices)))
                        :face-angle (when indices (or (:angle-deg selected) (get-in deps [:cache :facet-angle-deg]) 1))
                        :mode :edit
                        :original-mount-id (:original-mount-id result)
                        :values (:values result)}})))))))

(defn- save-part-metadata!
  [{:keys [catalog] :as deps} {:keys [params]}]
  (let [part-id (get params "part-id")
        part (:part (db/part-context! catalog part-id))]
    (cond
      (nil? (:part/id part))
      (facet-error :part-not-found "That part is no longer in the library." part-id 404)

      :else
      (let [result (metadata/row-edits part (select-keys params ["name" "bundle" "class" "role"]))]
        (if-let [error (:error result)]
          (htmx/fragment [:span.detail__error error]
                         {:status 422 :headers {"HX-Retarget" "find [role=status]" "HX-Reswap" "innerHTML"}})
          (try
            (db/save-metadata! catalog (:changes result))
            (update (if (:part/renderable part)
                      (mount-response! deps part-id {} {:mount-active? false :metadata-message "Saved."})
                      (let [part (with-navigation deps (:part (db/part-context! catalog part-id)))]
                        (htmx/fragment (views/detail-unrenderable part (views/unrenderable-reason part) "Saved."))))
                    :body str (:body (htmx/fragment (into [:div#classification-values {:hx-swap-oob "outerHTML"}]
                                                          (rest (vocabulary-views/choices (:values (facets! catalog))))))))
            (catch Exception e
              (htmx/fragment [:span.detail__error (.getMessage e)]
                             {:status 422 :headers {"HX-Retarget" "find [role=status]" "HX-Reswap" "innerHTML"}}))))))))

(defn- save-part-orientation!
  [{:keys [catalog] :as deps} {:keys [params]}]
  (let [part-id (get params "part-id")
        part (:part (db/part-context! catalog part-id))]
    (cond
      (nil? (:part/id part))
      (facet-error :part-not-found "That part is no longer in the library." part-id 404)

      :else
      (let [result (orientation/save-request params)]
        (if-let [error (:error result)]
          (mount-response! deps
                           part-id
                           {:part-orientation {:part-id part-id
                                               :orientation (orientation/orientation-of
                                                             (:part/orientation part))}}
                           {:orientation-error error :mount-active? false})
          (try
            (let [part-orientation (db/save-part-orientation!
                                    catalog part-id (:orientation result))]
              (mount-response! deps
                               part-id
                               {:part-orientation {:part-id part-id
                                                   :saved? true
                                                   :orientation part-orientation}}
                               {:mount-active? false}))
            (catch Exception _
              (facet-error :part-orientation-save-failed
                           "The part orientation was written, but the catalog did not update. Restart Shipyard to re-ingest it."
                           part-id
                           500))))))))

(defn- delete-mount!
  [{:keys [catalog] :as deps} {:keys [params]}]
  (let [part-id (get params "part-id")
        part (:part (db/part-context! catalog part-id))]
    (cond
      (nil? (:part/id part))
      (facet-error :part-not-found "That part is no longer in the library." part-id 404)

      :else
      (let [existing (catalog-part/durable-mounts (:part/mounts part))
            result (wizard/delete-request params existing)]
        (cond
          (:error result)
          (mount-error-response! deps part-id (:error result) {} {:error (:error result)})

          (= existing (:mounts result))
          (mount-error-response! deps
                                 part-id
                                 "No mount with that id exists."
                                 {}
                                 {:error "No mount with that id exists."})

          :else
          (persist-mounts! deps part (:mounts result) nil))))))

;; --- settings ---------------------------------------------------------------

(defn- save-settings!
  "`POST /settings`. Applies a new library root, or explains why it did not.

  A success answers `HX-Refresh` rather than a fragment. The library has been
  replaced wholesale - the filter facets in the shell were built from the old
  one, and so was every part id the detail panel and the viewport are holding -
  and re-rendering only the results list would leave a page describing two
  different libraries at once."
  [{:keys [workspace] :as deps} {:keys [params]}]
  (if-let [refused (settings/relocate! deps (get params "root"))]
    (htmx/fragment [:p.detail__error refused] {:status 422})
    (do
      (when workspace
        (workspace/update-workspace! workspace :settings update :draft dissoc "root")
        (workspace/update-workspace! workspace :browse dissoc :selection :bulk-selection :drawers)
        (workspace/update-workspace! workspace :browse assoc :view :table :filters {}))
      {:status  204
       :headers {"HX-Refresh"    "true"
                 "cache-control" htmx/fragment-cache-control}
       :body    ""})))

;; --- mesh -------------------------------------------------------------------

(defn- not-found [message]
  {:status  404
   :headers {"content-type" "text/plain; charset=utf-8"
             "cache-control" htmx/fragment-cache-control}
   :body    message})

(defn- mesh!
  "`GET /mesh/<sha256>.<tier>.symesh`. The regex is the whole of the access
  control: only a hex digest and a small integer ever reach the filesystem."
  [{:keys [cache]} {:keys [path-params]}]
  (let [[_ mesh-key tier] (re-matches urls/mesh-file-re (str (:file path-params)))
        f (when mesh-key (cache/tier-file cache mesh-key (parse-long tier)))]
    (if (and f (fs/regular-file? f))
      {:status  200
       :headers {"content-type"   "application/octet-stream"
                 "content-length" (str (fs/size f))
                 "cache-control"  htmx/immutable-cache-control}
       :body    (fs/file f)}
      (not-found "no such mesh"))))

;; --- router -----------------------------------------------------------------

(defn routes [deps]
  [["/" {:get {:handler (partial root! deps)
               :responses contracts/html-responses}}]
   ["/healthz" {:get {:handler healthz
                      :responses contracts/health-responses}}]
   ["/library" {:get {:handler (partial library! deps)
                      :parameters {:query contracts/library-query}
                      :responses contracts/html-responses}}]
   ["/settings" {:post {:handler (partial save-settings! deps)
                        :parameters {:form contracts/settings-form}
                        :responses contracts/html-responses}}]
   ["/facet" {:post {:handler (partial facet-preview! deps)
                     :parameters {:form contracts/facet-form}
                     :responses contracts/html-responses}}]
   ["/mounts" {:post {:handler (partial save-mount! deps)
                      :parameters {:form contracts/mount-form}
                      :responses contracts/html-responses}}]
   ["/mounts/save/status" {:get {:handler (partial stand-save-status! deps)
                                 :parameters {:query [:map [:part-id string?] [:resource [:string {:min 1 :max 80}]]]}
                                 :responses contracts/html-responses}}]
   ["/mounts/edit" {:post {:handler (partial edit-mount! deps)
                           :parameters {:form contracts/mount-id-form}
                           :responses contracts/html-responses}}]
   ["/mounts/delete" {:post {:handler (partial delete-mount! deps)
                             :parameters {:form contracts/mount-id-form}
                             :responses contracts/html-responses}}]
   ["/parts/regions/surfaces" {:get {:handler (partial surface-preparation/request! deps)}}]
   ["/parts/regions/mirror" {:get {:handler (partial mirror-preparation/request! deps)}}]
   ["/parts/regions/projection" {:get {:handler (partial regions/projection! deps)}}]
   ["/parts/regions/snapshot" {:get {:handler (partial regions/snapshot! deps)
                                     :parameters {:query [:map [:part-id string?]
                                                          [:layer {:optional true} string?]
                                                          [:mode {:optional true} [:enum "facets" "faces"]]
                                                          [:angle {:optional true} [:int {:min 0 :max 90}]]]}
                                     :responses contracts/html-responses}}]
   ["/parts/regions/stroke" {:post {:handler (partial regions/save-stroke! deps)
                                    :parameters {:body region-transport/schema}
                                    :responses contracts/html-responses}}]
   ["/parts/regions" {:post {:handler (partial regions/save! deps)
                             :parameters {:form [:map [:part-id string?] [:mesh-key string?]
                                                 [:revision [:and string? [:fn #(some? (parse-long %))]]]
                                                 [:action [:enum "fill" "add" "rename" "delete" "reset"]]
                                                 [:layer {:optional true} string?] [:name {:optional true} string?]
                                                 [:confirmed {:optional true} [:enum "true"]]
                                                 [:mode {:optional true} [:enum "facets" "faces"]]
                                                 [:layer-revision {:optional true} [:int {:min 0}]]
                                                 [:angle {:optional true} [:int {:min 0 :max 90}]]]}
                             :responses contracts/html-responses}}]
   ["/parts/metadata/individual" {:post {:handler (partial save-part-metadata! deps)
                                         :parameters {:form contracts/metadata-form}
                                         :responses contracts/html-responses}}]
   ["/parts/orientation" {:post {:handler (partial save-part-orientation! deps)
                                 :parameters {:form contracts/orientation-form}
                                 :responses contracts/html-responses}}]
   ["/part/*id" {:get {:handler (partial part! deps)
                       :parameters {:path contracts/part-path}
                       :responses contracts/html-responses}}]
   ["/mesh/:file" {:get {:handler (partial mesh! deps)
                         :parameters {:path contracts/mesh-path}
                         :responses contracts/mesh-responses}}]])

(defn router [deps]
  (let [deps (assoc deps :part-handler (partial part! deps)
                    :facets #(facets! (:catalog deps))
                    :database #(db/snapshot! (:catalog deps)))]
    (ring/router
     (into (routes deps)
           (concat (paint-preparation/routes deps)
                   (mount-preview-routes/routes deps)
                   (preparation-routes/routes deps)
                   (file-picker/routes deps)
                   (thumbnail-routes/routes deps)
                   (vocabulary-routes/routes deps)
                   (settings-routes/routes deps)
                   (bulk-routes/routes deps)
                   (when (:workspace deps) (import-routes/routes deps))
                   (when (:assembly deps) (assembly-routes/routes deps))
                   (when (:loadouts deps) (export-routes/routes deps))
                   (when (:workspace deps)
                     (workspace-routes/routes deps))))
     {:data {:coercion malli-coercion/coercion
             :middleware [params/wrap-params
                          region-transport/wrap-body
                          preparation-transport/wrap-body
                          validation/wrap-errors
                          coercion/coerce-request-middleware
                          coercion/coerce-response-middleware]}})))

(def ^:private static-handler
  (ring/create-resource-handler {:path "/"}))

(defn- static-resource [request]
  ;; Shadow's development output has stable filenames. Revalidating them keeps
  ;; the browser viewport and this server's shared CLJC math in lockstep after
  ;; an editor rebuild, instead of previewing with an older quaternion formula.
  (some-> (static-handler request)
          (update :headers assoc "cache-control" "no-cache")))

(defn handler
  "Build the ring handler. `deps` carries :library, :catalog, :cache and :jobs,
  and may carry :config-dir - injectable so a test can relocate the library
  without writing into the developer's real config."
  [deps]
  (let [handler (ring/ring-handler (router deps)
                                   (ring/routes static-resource (ring/create-default-handler)))]
    (if (:workspace deps) (workspace/wrap handler (:workspace deps)) handler)))

(defmethod ig/init-key :shipyard.http/routes [_ opts]
  (handler opts))
