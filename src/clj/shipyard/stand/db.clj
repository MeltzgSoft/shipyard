(ns shipyard.stand.db
  "Original-preserving resized variant artifacts, activated by durable mount definitions.
  Immutable prepared files are private application data; failed saves cannot expose
  them through the catalog. No variant source entities or original files are replaced."
  (:require [babashka.fs :as fs]
            [clojure.tools.logging :as log]
            [digest]
            [shipyard.catalog.db :as catalog]
            [shipyard.library.index :as index]
            [shipyard.library.sources :as sources]
            [shipyard.part-browser.variants :as variants]
            [shipyard.stand.geometry :as geometry]
            [shipyard.stand.transforms :as transforms])
  (:import [java.nio.file Files StandardCopyOption CopyOption]
           [java.nio.file.attribute FileAttribute]))

(defn- directory [deps part]
  (when-not (:part/uid part) (throw (ex-info "This part has no durable identity. Reopen the library." {})))
  (fs/path (fs/parent (get-in deps [:catalog :store :directory])) "stand-variants" (str (:part/uid part))))

(defn- source-entries! [{:keys [catalog]} part-id]
  (filterv #(= part-id (:owner %)) (variants/files! catalog)))

(defn- bytes! [deps entry]
  (let [root (index/root! (:library deps)) file (sources/file! root entry)
        bytes (Files/readAllBytes file)]
    (sources/file! root entry)
    bytes))

(defn- context! [deps part-id mounts override]
  (let [part (:part (catalog/part-context! (:catalog deps) part-id))
        entries (source-entries! deps part-id)
        reference (or (first (filter #(= :unsupported (:variant %)) entries))
                      (throw (ex-info "The original unsupported authoring source is required for stand sizing." {})))
        bytes (bytes! deps reference) hash (digest/sha-256 bytes)]
    (doseq [mount mounts :when (and (= :stand (:mount/kind mount)) (or override (:mount/stand-diameter mount)))]
      (when (or (and (:mount/stand-source-hash mount) (not= hash (:mount/stand-source-hash mount)))
                (and (get-in mount [:mount/facet :mesh-key]) (not= hash (get-in mount [:mount/facet :mesh-key]))))
        (throw (ex-info "The stand's authoring source changed. Pick its face again before resizing variants." {}))))
    {:part part :entries entries :reference reference :reference-bytes bytes :reference-hash hash}))

(defn- materialize! [deps {:keys [part reference-bytes reference-hash]} mounts override entry target-bytes]
  (let [cuts (transforms/cuts mounts override)
        key (digest/sha-256 (pr-str [:stand-geometry 2 reference-hash (digest/sha-256 target-bytes) cuts]))
        folder (directory deps part) file (fs/path folder (str key ".stl"))]
    (if (fs/regular-file? file)
      {:path file :created? false}
      (let [bytes (try (geometry/resize-bytes reference-bytes target-bytes mounts cuts (:variant entry))
                       (catch Exception error
                         (throw (ex-info (str "Could not resize " (name (:variant entry)) ": " (ex-message error))
                                         {:variant (:variant entry)} error))))]
        (fs/create-dirs folder)
        (let [staging (Files/createTempFile folder ".stand-preparing-" ".tmp" (make-array FileAttribute 0))]
          (try
            (Files/write staging ^bytes bytes ^"[Ljava.nio.file.OpenOption;" (make-array java.nio.file.OpenOption 0))
            (Files/move staging file (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE]))
            {:path file :created? true}
            (finally (Files/deleteIfExists staging))))))))

(defn discard! [prepared]
  (doseq [{:keys [path created?]} (:files prepared) :when created?]
    (Files/deleteIfExists path)))

(defn prepare-save!
  "Prepare every registered variant before committing mounts. A prospective pitted
  output participates using its new bytes, before the existing pitting transaction."
  [deps part-id mounts prospective]
  (if-not (transforms/sized? mounts)
    {:mounts mounts :files [] :entries [] :directory (directory deps (:part (catalog/part-context! (:catalog deps) part-id)))}
    (let [context (context! deps part-id mounts nil)
          entries (cond-> (vec (remove #(= (:variant prospective) (:variant %)) (:entries context)))
                    prospective (conj prospective))
          prepared (atom [])]
      (try
        (doseq [entry entries]
          (swap! prepared conj (materialize! deps context mounts nil entry (or (:bytes entry) (bytes! deps entry)))))
        (doseq [entry (:entries context)] (sources/file! (index/root! (:library deps)) entry))
        {:mounts (mapv #(cond-> % (:mount/stand-diameter %) (assoc :mount/stand-source-hash (:reference-hash context))) mounts)
         :files @prepared :entries (:entries context) :directory (directory deps (:part context))}
        (catch Throwable failure
          (try (discard! {:files @prepared}) (catch Throwable rollback (.addSuppressed failure rollback)))
          (throw failure))))))

(defn validate! [deps prepared]
  (doseq [entry (:entries prepared)] (sources/file! (index/root! (:library deps)) entry)))

(defn committed! [prepared]
  ;; Old views may still hold a file briefly (especially on Windows). Cleanup
  ;; after commit is best effort; it must never turn a successful save into an error.
  (try
    (let [keep (set (map (comp str :path) (:files prepared)))]
      (doseq [file (when (fs/directory? (:directory prepared)) (fs/list-dir (:directory prepared)))
              :when (and (re-matches #"[0-9a-f]{64}\.stl" (str (fs/file-name file))) (not (keep (str file))))]
        (try (Files/deleteIfExists file)
             (catch Exception error (log/warn "Could not clean old stand preview" (ex-message error))))))
    (catch Exception error (log/warn "Could not inspect old stand previews" (ex-message error)))))

(defn source!
  "Selected saved-size variant for read-only previews. Original authoring sources
  stay registered independently so face indices and paint identity are unchanged."
  [deps part-id entry]
  (let [library-lock (:state (:library deps))]
    (locking library-lock
      (let [mounts (:part/mounts (:part (catalog/part-context! (:catalog deps) part-id)))]
        (if (transforms/sized? mounts)
          (let [context (context! deps part-id mounts nil)]
            (:path (materialize! deps context mounts nil entry (bytes! deps entry))))
          (sources/file! (index/root! (:library deps)) entry))))))

(defn export-bytes!
  "Export always regenerates overrides from untouched originals. Without an
  override, use each stand's saved diameter and its prepared variant artifact."
  [deps part-id entry override]
  (let [library-lock (:state (:library deps))]
    (locking library-lock
      (let [mounts (:part/mounts (:part (catalog/part-context! (:catalog deps) part-id)))]
        (if (seq (transforms/cuts mounts override))
          (if (some? override)
            (let [context (context! deps part-id mounts override)]
              (geometry/resize-bytes (:reference-bytes context) (bytes! deps entry) mounts (transforms/cuts mounts override) (:variant entry)))
            (Files/readAllBytes (source! deps part-id entry)))
          (bytes! deps entry))))))
