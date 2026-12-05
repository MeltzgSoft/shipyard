(ns shipyard.part-browser.variant-preview
  "Read-only source-file previews in the Part Browser workspace."
  (:require [shipyard.http.htmx :as htmx]
            [shipyard.catalog.db :as catalog]
            [shipyard.stand.transforms :as stands]
            [shipyard.stand.preview :as stand-preview]
            [shipyard.part-browser.preparation :as preparation]
            [shipyard.part-browser.variants :as variants]
            [shipyard.part-browser.views :as views]))

(defn current! [deps key]
  (try
    (if-let [{:keys [id entry]} (variants/preview-source! deps key)]
      (let [sized? (stands/sized? (:part/mounts (:part (catalog/part-context! (:catalog deps) (:owner entry)))))
            original (preparation/entry! deps {:part/id id})
            prepared (if (and sized? (= :ready (:state original)))
                       (stand-preview/request! deps id (:mesh-key original) entry) original)
            {:keys [state mesh-key mesh-url message]} prepared
            id (or (:id prepared) id)
            entry (cond-> entry sized? (assoc :stand-owner (:owner entry)))]
        (htmx/fragment
         (views/variant-detail key entry state message)
         (if (= :ready state)
           {:headers {"HX-Trigger-After-Swap"
                      (htmx/trigger {:load-mesh {:url mesh-url :part-id id :mesh-key mesh-key
                                                 :frame true :mounts []}})}}
           {:events {:clear nil}})))
      (htmx/fragment (views/variant-detail key nil :failed "This variant is no longer in the library.")
                     {:events {:clear nil}}))
    (catch clojure.lang.ExceptionInfo error
      (htmx/fragment (views/variant-detail key nil :failed (ex-message error))
                     {:events {:clear nil}}))))
