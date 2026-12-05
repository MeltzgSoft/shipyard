(ns shipyard.stand.preview
  "Backend prepared read-only stand-sized variants with source/revision guards."
  (:require [babashka.fs :as fs]
            [shipyard.catalog.db :as catalog]
            [shipyard.http.urls :as urls]
            [shipyard.library.index :as index]
            [shipyard.library.sources :as sources]
            [shipyard.mesh.cache :as cache]
            [shipyard.part-browser.variants :as variants]
            [shipyard.preparation :as preparation]
            [shipyard.stand.db :as stand]))

(defn- current? [deps entry revision]
  (try
    (and (= revision (:part/revision (catalog/summary! (:catalog deps) (:owner entry))))
         (some? (sources/file! (index/root! (:library deps)) entry)))
    (catch Exception _ false)))

(defn- build! [{:keys [library cache] :as deps} entry revision]
  (let [library-lock (:state library)]
    (locking library-lock
      (when-not (current? deps entry revision) (throw (ex-info "Stand preview changed. Reopen the variant." {})))
      (let [source (fs/file (stand/source! deps (:owner entry) entry))
            id (str "library-file-" (:key entry) "-sized")
            _ (variants/register-preview! deps id source)
            expected (assoc (index/part-state! library id) :source (fs/file source))
            {:keys [mesh-key tris]} (cache/ensure! cache source)]
        (when-not (current? deps entry revision) (throw (ex-info "Stand preview changed. Reopen the variant." {})))
        (index/record-mesh-key! library id mesh-key tris expected)
        {:value {:id id :mesh-key mesh-key :mesh-url (urls/mesh-url mesh-key 0)}}))))

(defn request! [{:keys [preparation catalog] :as deps} original-id mesh-key entry]
  (let [revision (:part/revision (catalog/summary! catalog (:owner entry)))
        prepared (preparation/request! preparation
                                       {:key [:stand-variant 1 (:key entry) revision (:size entry) (:mtime entry)]
                                        :part-id original-id :mesh-key mesh-key
                                        :valid?! #(current? deps entry revision)
                                        :run! build! :args [deps entry revision]})]
    (case (:state prepared)
      :ready (merge {:state :ready} (:value prepared))
      :failed {:state :failed :message "Could not prepare saved stand sizing. Reopen the part and verify its source variants."}
      {:state :preparing :message "Preparing saved stand sizing…"})))
