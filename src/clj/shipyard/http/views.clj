(ns shipyard.http.views
  "Every panel, as hiccup (TECHNICAL.md §7).

  Pure functions of catalog data - no request map, no I/O - so the whole UI is
  unit-testable without opening a socket (§10.1). The handlers in
  `shipyard.http.routes` do the looking-up; this namespace only decides what a
  thing looks like."
  (:require [shipyard.help.views :as help]
            [shipyard.settings.appearance-views :as appearance]
            [shipyard.regions.views :as regions]
            [shipyard.regions.registry]
            [shipyard.catalog.db :as catalog]
            [clojure.string :as str]
            [clojure.data.json :as json]
            [shipyard.catalog.part :as catalog-part]
            [shipyard.http.urls :as urls]
            [shipyard.file-picker.views :as file-picker]
            [shipyard.http.pagination :as pagination]
            [shipyard.interface-colors :as interface-colors]
            [shipyard.mount.wizard :as wizard]
            [shipyard.mount.cut :as cut]
            [shipyard.part.orientation :as orientation]
            [shipyard.part.orientation-views :as orientation-views]
            [shipyard.part-browser.views :as metadata]
            [shipyard.workspace.views :as workspace-views]))

;; --- parts ------------------------------------------------------------------

(defn unrenderable-reason
  "Why a part cannot use editing/assembly previews, or nil when it can.
  Import thumbnails may independently preview supported geometry."
  [{:part/keys [renderable variants]}]
  (when-not renderable
    (let [variants (set variants)]
      (cond
        (contains? variants :unsupported-pitted)
        (str "Ships only as a pitted/recessed unsupported STL. Shipyard previews "
             "only the plain unsupported source so its displayed geometry stays unpitted.")

        (contains? variants :supported)
        (str "Ships only as a supported STL. The print supports are fused into "
             "that mesh, so a preview would show the scaffold rather than the part.")

        :else "No STL in this folder that Shipyard can open."))))

(defn- role-label [{:part/keys [role-hint role-source]}]
  [:span.part__role
   {:title (case role-source
             :class "Taken from the folder layout."
             :manual "Authored for this part."
             "Guessed from the part name - roughly one in ten is wrong.")
    :class (when (= :inferred role-source) "part__role--guessed")}
   (name (or role-hint :unknown))])

(defn part-card
  "One row in the library list. An unpreviewable part is greyed and carries its
  reason, but stays selectable: its metadata is still worth reading."
  [{:part/keys [id] :as part}]
  (let [reason (unrenderable-reason part)]
    [:li.part {:class (when reason "part--unrenderable")}
     [:button.part__select
      {:type      "button"
       :hx-get    (urls/part-url id)
       :hx-target "#detail"
       :hx-sync "#workspace-navigation:drop"
       :hx-disabled-elt "find input, find button, [data-workspace-transition], [data-workspace-mode]"
       :hx-swap   "innerHTML"}
      [:span.part__name (:part/name part)]
      (role-label part)]
     [:p.part__path id]
     (when reason [:p.part__reason reason])]))

(defn library-results
  "The `GET /library` fragment.

  Carries no `hx-trigger` of its own on purpose: the shell's copy of this id has
  a `load` trigger, and repeating it here would make the panel refetch itself
  forever."
  ([parts] (library-results parts nil))
  ([parts page] (library-results parts page false))
  ([parts page chunk?]
   (let [window (pagination/batch-window parts page chunk?)
         content (list (when (seq (:items window)) [:ul.parts (map part-card (:items window))])
                       (pagination/more window "/library" "#library-results" "#filters"))]
     (if chunk? content
         [:div#library-results.results
          [:p.results__count (case (:total window)
                               0 "No parts match."
                               1 "1 part"
                               (format "%,d parts" (:total window)))]
          content]))))

;; --- part detail ------------------------------------------------------------

(defn- part-back [part]
  [:nav.detail__navigation {:aria-label "Part navigation"}
   [:button (merge workspace-views/transition-attrs
                   {:type "button" :data-part-back "true" :data-workspace-transition "true"
                    :hx-get "/workspace/browse?table=1" :hx-target "#detail"}) "← Back to table"]
   (for [[direction label] [[:previous "← Previous"] [:next "Next →"]]
         :let [id (get-in part [:part/navigation direction])]]
     [:button (merge workspace-views/transition-attrs
                     {:type "button" :data-part-nav (name direction) :data-workspace-transition "true"
                      :aria-label (str (if (= direction :previous) "Previous" "Next") " part")
                      :disabled (nil? id) :hx-target "#detail"}
                     (when id {:hx-get (str "/workspace/browse?part-id=" (urls/encode-id id))})) label])])

(defn- detail-head
  ([part] (detail-head part true))
  ([{:part/keys [id bundle class] :as part} back?]
   [:header.detail__head
    (when back? (part-back part))
    [:h2.detail__name (:part/name part)]
    [:p.detail__crumbs (str/join " › " (remove nil? [bundle class]))]
    [:p.detail__id id]]))

(def ^:private detail-tab-activation
  "Switch inspector tabs without replacing the detail fragment or viewport."
  "var root=this.closest('.detail'); var tab=this.dataset.detailTab; root.querySelectorAll('[data-detail-tab]').forEach(function (el) { var active=el.dataset.detailTab===tab; el.classList.toggle('detail__tab--active', active); el.setAttribute('aria-selected', active); }); root.querySelectorAll('[data-detail-panel]').forEach(function (el) { el.hidden=el.dataset.detailPanel!==tab; }); this.dispatchEvent(new CustomEvent('shipyard:inspector-tab', {bubbles:true}));")

(defn- poll
  "Self-sustaining poll. `load` fires again every time this element is inserted,
  so the cycle continues while the server keeps sending it and stops the moment
  a ready or failed fragment arrives without it - no timer to cancel."
  [id]
  [:div.detail__poll
   {:data-viewport-pending true
    :hx-get     (urls/part-url id)
    :hx-trigger "load delay:400ms"
    :hx-target  "#detail"
    :hx-swap    "innerHTML"}])

(defn- mount-list [{:part/keys [id mounts]}]
  (when (seq mounts)
    (let [part-id id
          visible-mounts (remove #(and (= :mirrored (:mount/origin %))
                                       (:mount/mirror-id %))
                                 mounts)]
      [:section.mounts
       [:h3.mounts__title "Mounts"]
       [:ul.mounts__list
        (for [{:mount/keys [kind accepts capacity] :as mount} visible-mounts]
          [:li.mounts__row
           [:span.mounts__summary
            [:code (name (:mount/id mount))] " " (name kind)
            (when-let [mirror-id (:mount/mirror-id mount)]
              [:span.mounts__accepts " ↔ " [:code (name mirror-id)]])
            (when (seq accepts)
              [:span.mounts__accepts " -> " (str/join ", " (map name accepts))])
            (when (and (= :socket kind) (> (long (or capacity 1)) 1))
              [:span.mounts__accepts " x" capacity])
            [:span.mounts__accepts " / " (if (:mount/mirror-id mount)
                                           "mirrored pair"
                                           (name (or (:mount/origin mount) :picked)))]]
           [:div.mounts__actions
            [:form.mounts__action
             {:method "post" :action "/mounts/edit" :hx-post "/mounts/edit"
              :hx-sync "#workspace-navigation:drop"
              :hx-disabled-elt "find button, [data-workspace-transition], [data-workspace-mode]"
              :hx-target "#detail"
              :hx-swap   "innerHTML"}
             [:input {:type "hidden" :name "part-id" :value part-id}]
             [:input {:type "hidden" :name "mount-id" :value (name (:mount/id mount))}]
             [:button (merge (when (:mount/mirror-id mount) (help/attrs "Edit both mounts in this mirrored pair together.")) {:type "submit"}) (if (:mount/mirror-id mount) "Edit pair" "Edit")]]
            [:form.mounts__action
             {:method "post" :action "/mounts/delete" :hx-post "/mounts/delete"
              :hx-sync "#workspace-navigation:drop"
              :hx-disabled-elt "find button, [data-workspace-transition], [data-workspace-mode]"
              :hx-target "#detail"
              :hx-swap   "innerHTML"}
             [:input {:type "hidden" :name "part-id" :value part-id}]
             [:input {:type "hidden" :name "mount-id" :value (name (:mount/id mount))}]
             [:button {:type "submit"} (if (:mount/mirror-id mount) "Delete pair" "Delete")]]]])]])))

(defn- interface-legend [{:part/keys [mounts]}]
  [:section.interface-legend
   [:h3.interface-legend__title "Interface colors"]
   [:ul.interface-legend__list
    (for [{:keys [type label color]} (interface-colors/legend-items mounts)]
      [:li.interface-legend__item
       [:span.interface-legend__swatch
        {:style (str "--interface-color:" color)
         :aria-hidden "true"}]
       [:span {:data-interface-type (name type)} label]])]
   [:ul.interface-legend__list.interface-legend__orientation
    [:li.interface-legend__item
     [:span.interface-legend__orientation-swatch.interface-legend__orientation-swatch--normal {:aria-hidden "true"}]
     "Normal (+Z)"]
    [:li.interface-legend__item
     [:span.interface-legend__orientation-swatch.interface-legend__orientation-swatch--twist {:aria-hidden "true"}]
     "Twist reference (+X)"]
    [:li.interface-legend__item
     [:span.interface-legend__orientation-swatch.interface-legend__orientation-swatch--up {:aria-hidden "true"}]
     "Up (+Y)"]]])

(declare facet-preview facet-error)

(defn- dismiss-error-button [{:part/keys [id]}]
  [:button.detail__dismiss
   {:type      "button"
    :hx-get    (urls/part-url id)
    :hx-target "#detail"
    :hx-swap   "innerHTML"}
   "Dismiss"])

(defn- part-metadata [{:part/keys [id role-source] :as part} message]
  [:section.part-metadata
   [:h3.part-metadata__title "Part metadata"]
   [:form.part-metadata__form
    {:method "post" :action "/parts/metadata/individual" :hx-post "/parts/metadata/individual"
     :hx-params "*" :hx-include "unset" :hx-sync "#workspace-navigation:drop" :hx-disabled-elt "find fieldset, [data-workspace-transition], [data-workspace-mode]"
     :hx-target "#detail"
     :hx-swap   "innerHTML"}
    [:input {:type "hidden" :name "part-id" :value id}]
    [:fieldset.part-metadata__fields
     (metadata/metadata-fields (str "part-detail-" (urls/encode-id id)) part)
     [:div.part-metadata__actions
      [:button {:type "submit"} "Save metadata"]
      [:span {:role "status"} message]]]]
   [:p.part-metadata__source
    (case role-source
      :manual "Manual"
      :class "From folder"
      "Inferred")]])

(defn- part-orientation [{:part/keys [id] :as part} error]
  (let [[yaw pitch roll] (orientation/to-euler-degrees (:part/orientation part))
        [x y z w] (orientation/orientation-of (:part/orientation part))]
    [:section.part-orientation
     [:h3.part-orientation__title "Part orientation"]
     [:form.part-orientation__form
      {:method "post" :action "/parts/orientation" :hx-post "/parts/orientation"
       :hx-target "#detail"
       :hx-swap   "innerHTML"
       :data-orientation-yaw yaw
       :data-orientation-pitch pitch
       :data-orientation-roll roll}
      [:input {:type "hidden" :name "part-id" :value id}]
      [:input {:type "hidden" :name "part-orientation-mode" :value "euler"}]
      [:input {:type "hidden"
               :name "part-orientation-quaternion"
               :value (str x "," y "," z "," w)}]
      (orientation-views/angle-fields ["part-yaw-deg" "part-pitch-deg" "part-roll-deg"]
                                      [yaw pitch roll] {:label-class "part-orientation__field"})
      [:div.part-orientation__actions
       [:button {:type "submit" :name "action" :value "save"} "Save orientation"]
       [:button {:type "submit" :name "action" :value "reset"} "Reset"]]]
     (when error
       [:p.detail__error error])]))

(defn detail-preparing [{:part/keys [id] :as part}]
  [:div.detail
   (detail-head part)
   [:p.detail__status "Preparing preview…"]
   (poll id)])

(defn- detail-tab-attrs [part-id tab active-tab]
  {:type "button" :role "tab" :aria-selected (str (= tab active-tab))
   :class (when (= tab active-tab) "detail__tab--active") :data-detail-tab tab
   :hx-on:click detail-tab-activation
   :hx-post "/workspace/display/part-tool" :hx-target "#mount-colors-toggle" :hx-swap "outerHTML"
   :hx-params "tool,part-id" :hx-include "unset"
   :hx-vals (json/write-str {:tool tab :part-id part-id})
   :hx-sync "#workspace-navigation:queue all"
   :hx-disabled-elt "[data-workspace-mode], [data-workspace-transition], [data-detail-tab], [data-mount-colors-toggle]"})

(defn detail-ready
  ([part mesh-key] (detail-ready part mesh-key nil))
  ([part mesh-key {:keys [error orientation-error preview region-layers roles cut-defaults mount-active? active-tab preserve-regions? metadata-message]}]
   (let [active-tab (if (or mount-active? preview error) "mounts" (or active-tab "part"))]
     [:div.detail.detail--ready
      (part-back part)
      [:nav.detail__tabs {:role "tablist" :aria-label "Part inspector"}
       (for [[tab label] [["part" "Part"] ["mounts" "Mounts"] ["regions" "Regions"]]]
         [:button.detail__tab (detail-tab-attrs (:part/id part) tab active-tab) label])]
      [:div.detail__summary {:data-detail-panel "part" :role "tabpanel" :hidden (not= active-tab "part")}
       (detail-head part false)
       (when (#{:hull :hull-section} (:part/role-hint part))
         [:button (merge workspace-views/transition-attrs {:type "button"
                                                           :hx-get (str "/workspace/ships?tab=assembly&part-id=" (urls/encode-id (:part/id part)))
                                                           :hx-target "#detail"
                                                           :hx-include workspace-views/navigation-include :hx-swap "innerHTML settle:0ms"
                                                           :data-workspace-mode "ships" :data-hull (:part/id part)}) "Assemble this hull"])
       (part-metadata part metadata-message)
       (part-orientation part orientation-error)]
      [:div.detail__tab-panel {:data-detail-panel "regions" :role "tabpanel" :hidden (not= active-tab "regions")}
       (if preserve-regions?
         [:section#part-regions {:hx-preserve "true"}]
         (regions/panel (:part/id part) mesh-key (catalog/part-regions part) nil nil (or region-layers shipyard.regions.registry/empty-registry)))]
      [:div.detail__tab-panel {:data-detail-panel "mounts" :role "tabpanel" :hidden (not= active-tab "mounts")}
       (interface-legend part)
       (mount-list part)
       (when (seq (:part/stand-previews part))
         [:section
          [:p "Preview saved sizing on each variant:"]
          (for [{:keys [key variant]} (:part/stand-previews part)]
            [:button (merge workspace-views/transition-attrs
                            {:type "button" :data-stand-variant (name variant) :data-workspace-transition true
                             :hx-get (str "/workspace/browse?variant-file=" key) :hx-target "#detail"})
             (str "Preview saved " (name variant))])])
       [:div#mount-authoring.mount-wizard
        {:data-part-id (:part/id part)
         :data-mesh-key mesh-key
         :data-interface-mounts (pr-str (catalog-part/durable-mounts
                                         (:part/mounts part)))}
        [:div#facet-preview
         (cond
           preview (facet-preview (assoc preview :roles roles :cut-defaults cut-defaults))
           error (facet-error error part))]]]])))

(defn detail-failed [{:part/keys [id] :as part} message]
  [:div.detail
   (detail-head part)
   [:p.detail__error "Shipyard could not prepare this part: " [:code message]]
   [:button.detail__retry
    {:type      "button"
     :hx-get    (str (urls/part-url id) "?retry=1")
     :hx-target "#detail"
     :hx-swap   "innerHTML"}
    "Try again"]])

(defn detail-unrenderable
  ([part reason] (detail-unrenderable part reason nil))
  ([part reason message]
   [:div.detail.detail--unrenderable
    (detail-head part)
    [:p.detail__reason reason]
    (part-metadata part message)]))

(defn detail-empty []
  [:div.detail.detail--empty
   [:p.muted "Select a part to view it."]])

(defn detail-missing [id]
  [:div.detail.detail--empty
   [:p.detail__error "No such part: " [:code id]]])

;; --- facet preview ----------------------------------------------------------

(defn- plane-choice [selected offsets plane]
  [:option {:value (name plane) :selected (= selected plane) :data-mirror-offset (get offsets plane)} (name plane)])

(defn- default-kind [part]
  (if (#{:hull :hull-section} (:part/role-hint part)) :socket :plug))

(defn- socket-only-attrs [kind]
  (cond-> {:data-socket-only "true"}
    (= :plug kind) (assoc :hidden true :disabled true)))

(defn- mount-form [{:keys [part frame mesh-key draft? facet-indices face-angle face-seed face-seam face-rule kind-hint mode original-mount-id values roles cut-defaults mirror-offsets]}]
  (let [kind (or (:kind values) (default-kind part))
        accepts (or (:accepts values) #{:weapon})
        profiles (wizard/acceptance-profiles (:part/role-hint part) (or roles wizard/role-options))
        sorted-profiles (sort-by (comp str/lower-case :label) profiles)
        selected-profile (or (:id (wizard/acceptance-profile (:part/role-hint part) accepts))
                             (some #(when (contains? accepts (:id %)) (:id %)) profiles)
                             (:id (first profiles)))
        id-prefix (case kind :plug :plug :stand :stand selected-profile)
        capacity (or (:capacity values) 1)
        mount-id (or (:mount-id values)
                     (some-> (wizard/suggest-mount-id id-prefix (:part/mounts part)) (name)))
        mirror? (:mirror? values)
        mirror-locked? (:mirror-locked? values)
        mirror-id (or (:mirror-id values)
                      (some-> mount-id (keyword) (wizard/suggest-mirror-id) (name)))
        mirror-plane (or (:mirror-plane values) :x)
        mirror-offset (or (:mirror-offset values) (get mirror-offsets mirror-plane) 0)
        edit? (= :edit mode)
        cut-kind (if (#{:pit :recess} (:cut-kind values)) (:cut-kind values) (cut/default-kind kind))
        defaults (or cut-defaults {:pit {:depth 1 :diameter 2} :recess {:depth 1 :border 0.5}})
        cut-enabled? (boolean (and (:cut-kind values) (not= :none (:cut-kind values))))]
    [:form.mount-wizard__form
     {:method "post" :action "/mounts" :hx-post "/mounts"
      :data-mount-draft (str (boolean (or draft? (not edit?))))
      :hx-sync "#workspace-navigation:drop"
      :hx-disabled-elt "find button, [data-workspace-transition], [data-workspace-mode]"
      :hx-target "#detail"
      :hx-swap   "innerHTML"}
     [:input {:type "hidden" :name "part-id" :value (:part/id part)}]
     [:input {:type "hidden" :name "frame" :value (pr-str frame)}]
     (when (and mesh-key facet-indices)
       [:input {:type "hidden" :name "facet-indices" :value (pr-str facet-indices)}])
     (when mesh-key
       [:input {:type "hidden" :name "mesh-key" :value mesh-key}])
     (when edit?
       [:input {:type "hidden" :name "original-mount-id" :value (name original-mount-id)}])
     (when face-rule
       [:input {:type "hidden" :name "face-rule" :value (name face-rule)}])
     (when (some? face-seam)
       [:input {:type "hidden" :name "face-seam" :value face-seam}])
     (when (some? face-seed)
       [:input {:type "hidden" :name "face-seed" :value face-seed}])
     (when (seq facet-indices)
       [:label.mount-wizard__field "Face angle tolerance (°)"
        [:input {:type "number" :name "face-angle" :min 0 :max 90 :step "any"
                 :value (or face-angle 1) :data-mount-face-angle true}]
        [:span.mount-wizard__hint "Maximum angle between neighboring triangles, as in the region painter. Increase to follow curves; larger bends stop selection. Changing this resets face trimming."]])
     (when (and mesh-key facet-indices)
       [:fieldset.mount-wizard__faces
        [:legend "Mount faces" (help/button "Mount face brush" "Left-drag erases whole visible triangles when Trim faces is on. Alt+drag orbits. Save commits the selection.")]
        [:label.mount-wizard__check [:input (merge
                                             (help/attrs "Left-drag erases whole visible triangles; Alt+drag orbits. Save commits the trimmed selection.")
                                             {:type "checkbox" :name "face-edit" :data-mount-face-edit true})] " Trim faces (erase brush)"]
        [:div {:data-mount-face-controls true :hidden true}
         [:label.mount-wizard__field "Brush radius (screen pixels)"
          [:input {:type "range" :min 2 :max 128 :value 12 :data-mount-face-radius true}]]
         [:div.mount-wizard__face-actions
          [:button {:type "button" :data-mount-faces-undo true :disabled true} "Undo erase"]
          [:button {:type "button" :data-mount-faces-reset true} "Reset faces"]]]
        [:p {:data-mount-face-status true :role "status"} (str (count facet-indices) " triangles selected.")]])
     [:label.mount-wizard__field "Mount id"
      [:input {:type "text" :name "mount-id" :value mount-id
               :data-mount-prefix (name id-prefix)
               :data-used-mount-ids (pr-str (vec (sort (map (comp name :mount/id) (:part/mounts part)))))
               :autocomplete "off" :spellcheck "false"}]]
     [:label.mount-wizard__field "Kind"
      [:select {:name "kind"}
       (for [k wizard/kind-options]
         [:option {:value (name k) :selected (= k kind)} (name k)])]
      (when kind-hint
        [:span.mount-wizard__hint
         "Suggested: " (name kind-hint)])]
     [:label.mount-wizard__field {:data-stand-only true :hidden (not= :stand kind)} "Stand socket depth (mm)"
      [:input {:type "number" :name "stand-depth" :min "0.1" :max "100" :step "0.1"
               :value (or (:stand-depth values) 3)}]
      [:span.mount-wizard__hint "For stand mounts, pick the opening face. Depth cuts inward from that face, opposite its outward normal."]]
     [:label.mount-wizard__field {:data-stand-only true :hidden (not= :stand kind)} "Stand socket diameter (mm)"
      [:input {:type "number" :name "stand-diameter" :min "0.1" :max "100" :step "any"
               :value (:stand-diameter values)}]
      [:span.mount-wizard__hint "Optional. Save prepares this cylindrical socket on every variant and preserves original STLs. Preview each saved variant below; export can override the diameter."]]
     [:label.mount-wizard__roles (socket-only-attrs kind) "Accepts"
      [:select {:name "accepts" :disabled (= :plug kind)}
       (for [{:keys [id label]} sorted-profiles]
         [:option {:value (name id) :selected (= selected-profile id)} label])]]
     [:label.mount-wizard__field (socket-only-attrs kind) "Capacity"
      [:input {:type "number" :name "capacity" :value capacity
               :min "1" :max "256" :step "1" :disabled (= :plug kind)}]]
     [:label.mount-wizard__field (socket-only-attrs kind) "Split direction"
      [:select {:name "split-direction" :disabled (= :plug kind)}
       [:option {:value "vertical" :selected (= :vertical (:split-direction values))}
        "Vertical — equal widths"]
       [:option {:value "horizontal" :selected (not= :vertical (:split-direction values))}
        "Horizontal — equal heights"]]]
     [:label.mount-wizard__field "Twist"
      [:input (merge
               (help/attrs "Rotate the alignment arrow. Assembly rotates the child to match the mating mount.")
               {:type "number" :name "twist-deg" :value (or (:twist-deg values) "0")
                :step "1"})]]
     [:label.mount-wizard__field.mount-wizard__alignment "Alignment axis"
      [:select (merge
                (help/attrs "Set a direction on both mating mounts to align their arrows in assembly.")
                {:name "alignment-axis"})
       (for [[axis label] [[:none "None"] [:horizontal "Horizontal (+X)"] [:horizontal-negative "Horizontal (−X)"]
                           [:vertical "Vertical (+Y)"] [:vertical-negative "Vertical (−Y)"]]]
         [:option {:value (name axis) :selected (= axis (or (:alignment-axis values) :none))} label])]]
     (when (or (not edit?) mirror?)
       [:fieldset.mount-wizard__mirror (socket-only-attrs kind)
        [:legend "Mirror"]
        (if mirror-locked?
          (list [:input {:type "hidden" :name "mirror" :value "true"}]
                [:p.mount-wizard__hint "Editing pair"])
          [:label.mount-wizard__check
           [:input {:type "checkbox" :name "mirror" :value "true" :checked mirror?}]
           "Mirror socket"])
        [:label.mount-wizard__field "Plane"
         [:select {:name "mirror-plane"}
          (map (partial plane-choice mirror-plane mirror-offsets) wizard/symmetry-plane-options)]]
        [:label.mount-wizard__field "Offset"
         [:input {:type "number" :name "mirror-offset" :value mirror-offset :step "0.01"}]]
        [:label.mount-wizard__field "Mirrored id"
         [:input {:type "text" :name "mirror-id" :value mirror-id
                  :data-mirror-source mount-id
                  :autocomplete "off" :spellcheck "false"}]]])
     [:fieldset.mount-wizard__cut
      [:legend "Pitted STL"]
      [:label.mount-wizard__check
       [:input (merge
                (help/attrs "Save regenerates the source model’s -pitted.stl variant and keeps the original intact.")
                {:type "checkbox" :name "create-pitted" :checked cut-enabled?})]
       "Create pitted version"]
      [:label.mount-wizard__field {:hidden (not cut-enabled?)} "Cut"
       [:select {:name "cut-kind" :data-cut-kind (name kind) :disabled (not cut-enabled?)}
        (for [[k label] [[:pit "Pit"] [:recess "Recess"]]]
          [:option {:value (name k) :selected (= k cut-kind)} label])]]
      [:label.mount-wizard__field {:hidden (not cut-enabled?)} "Depth (mm)"
       [:input {:type "number" :name "cut-depth" :disabled (not cut-enabled?) :value (or (:cut-depth values) (get-in defaults [cut-kind :depth]))
                :data-pit-depth (get-in defaults [:pit :depth])
                :data-recess-depth (get-in defaults [:recess :depth])
                :data-cut-depth-default (when-not (:cut-depth values) (get-in defaults [cut-kind :depth]))
                :min "0" :step "any"}]]
      [:label.mount-wizard__field {:data-cut-field "pit" :hidden (not (and cut-enabled? (= :pit cut-kind)))} "Diameter (mm)"
       [:input {:type "number" :name "cut-diameter" :disabled (not (and cut-enabled? (= :pit cut-kind))) :value (or (:cut-diameter values) (get-in defaults [:pit :diameter]))
                :min "0" :step "any"}]]
      [:label.mount-wizard__field {:data-cut-field "recess" :hidden (not (and cut-enabled? (= :recess cut-kind)))} "Border (mm)"
       [:input {:type "number" :name "cut-border" :disabled (not (and cut-enabled? (= :recess cut-kind))) :value (or (:cut-border values) (get-in defaults [:recess :border]))
                :min "0" :step "any"}]]]
     [:div.mount-wizard__actions
      (if edit?
        [:button {:type "submit" :name "action" :value "update"} "Save changes"]
        (for [[action label] [[:create "Save mount"] [:replace "Replace"]]]
          [:button {:type "submit" :name "action" :value (name action)} label]))
      [:button.detail__dismiss
       {:type      "button"
        :hx-get    (urls/part-url (:part/id part))
        :hx-target "#detail"
        :hx-swap   "innerHTML"}
       "Cancel"]]]))

(defn facet-preview
  ([] [:div.facet-preview])
  ([{:keys [frame part] :as preview}]
   [:div.facet-preview
    (when-let [error (:error preview)]
      [:div.facet-preview__message
       [:p.detail__error error]
       (when part
         (dismiss-error-button part))])
    (when frame
      (mount-form preview))]))

(defn facet-error
  ([message] (facet-error message nil))
  ([message part]
   [:div.facet-preview.facet-preview--error
    [:div.facet-preview__message
     [:p.detail__error message]
     (when part
       (dismiss-error-button part))]]))

;; --- the library location ---------------------------------------------------

(defn settings-form
  "Library folder selection in the Settings workspace."
  [{:keys [id root error]}]
  [:form.settings__form
   {:id        id
    :method "post" :action "/settings" :hx-post "/settings"
    :hx-target (str "#" id "-message")
    :hx-swap   "innerHTML"}
   (file-picker/field {:id (str id "-root") :value root})
   [:button.settings__save {:type "submit"} "Use this folder"]
   [:div.settings__message {:id (str id "-message")}
    (when error [:p.detail__error error])]])

;; --- shell ------------------------------------------------------------------

(defn options [selected-label values]
  (cons [:option {:value ""} selected-label]
        (for [v values] [:option {:value (str v)} (str v)])))

(defn filter-form
  "The filter controls live in the shell rather than in the `/library`
  fragment. The library does not change while the process runs, so there is
  nothing to re-render - and leaving the search box untouched is what keeps the
  caret in it while you type."
  [{:keys [bundles classes roles]}]
  [:form#filters.filters
   {:data-workspace-filters "true"
    :hx-get     "/library"
    :hx-target  "#library-results"
    :hx-swap    "outerHTML"
    ;; `load from:body` is what populates the list on first paint.
    :hx-trigger "load from:body, change, search, keyup changed delay:300ms"}
   [:label.filters__field "Name"
    [:input {:type "search" :name "q" :placeholder "Search names" :autocomplete "off"}]]
   [:label.filters__field "Bundle"
    [:select {:name "bundle"} (options "All bundles" bundles)]]
   [:label.filters__field "Class"
    [:select {:name "class"} (options "All classes" classes)]]
   [:label.filters__field "Role"
    [:select {:name "role"} (options "All roles" (map name roles))]]])

(defn shell
  "`GET /`. The canvas is created once here and never again: it is an island
  holding a WebGL context and hundreds of megabytes of GPU buffers, so it is
  marked `hx-preserve` and is never the target of a swap (SPEC §6.1)."
  ([facets root] (shell facets root :dark))
  ([facets root theme] (shell facets root {:workspace :browse :activation 0} true theme))
  ([facets root context colors] (shell facets root context colors :dark))
  ([facets _root context colors theme]
   [:html {:lang "en" :data-tooltips-enabled "false"}
    [:head
     [:meta {:charset "utf-8"}]
     [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
     [:meta {:name "htmx-config"
             :content "{\"defaultSettleDelay\":0,\"responseHandling\":[{\"code\":\"204\",\"swap\":false},{\"code\":\"[23]..\",\"swap\":true},{\"code\":\"409|422\",\"swap\":true},{\"code\":\"[45]..\",\"swap\":false,\"error\":true}]}"}]
     [:title "Shipyard"]
     [:link {:rel "stylesheet" :href "/app.css"}]
    ;; htmx is a separate file from the viewport bundle so a broken viewport
    ;; build cannot take the whole UI down with it (TECHNICAL.md §8).
     [:script {:src "/js/htmx.min.js" :defer true}]
     [:script {:src "/browser-lists.js" :defer true}]
     [:script {:src "/filter-sidebars.js" :defer true}]
     [:script {:src "/js/viewport.js" :defer true}]]
    [:body workspace-views/transport-attrs
     (appearance/state theme)
     (workspace-views/context context colors)
     [:header.masthead
      [:h1 "Shipyard"]
      (workspace-views/navigation (:workspace context))
      [:div.masthead__spacer]]
     [:main.layout
      (if (pos? (:activation context))
        [:section#library.panel]
        [:section#library.panel
         [:h2.panel__title "Library"]
         (workspace-views/filter-sidebar
          "library-filter-sidebar"
          (filter-form facets)
          [[:div#library-results.results
            [:p.muted "Loading the library…"]]])])
      [:section.stage
       [:canvas#viewport.stage__canvas {:hx-preserve "true" :aria-busy "false"}]
       [:div#viewport-loading.stage__loading {:hidden true :role "status" :aria-live "polite" :aria-atomic "true"}
        [:span.stage__spinner {:aria-hidden "true"}]
        [:span "Preparing preview…"]]
       (workspace-views/colors-toggle colors (:workspace context))
       [:div.stage__axis-legend {:aria-label "Canonical axes"}
        [:span.stage__axis.stage__axis--x [:i {:aria-hidden "true"}] "+X / Pitch"]
        [:span.stage__axis.stage__axis--y [:i {:aria-hidden "true"}] "+Y / Yaw"]
        [:span.stage__axis.stage__axis--z [:i {:aria-hidden "true"}] "+Z / Roll"]]
       [:section#bulk-orient.bulk-orient__stage]
       [:aside#detail.panel.stage__detail
        (when (pos? (:activation context))
          (merge workspace-views/transition-attrs
                 {:hx-get (str "/workspace/" (name (:workspace context)) "?resume=1")
                  :hx-trigger "load" :hx-swap "innerHTML settle:0ms"}))
        (detail-empty)]]]]]))

(defn- settings-link []
  [:button (merge workspace-views/transition-attrs
                  {:type "button" :data-workspace-transition "true" :hx-get "/workspace/settings"
                   :hx-target "#detail" :hx-include workspace-views/navigation-include}) "Open Settings to choose a library folder"])

(defn library-needs-root
  "First run: no root has ever been set. Ask for one where the parts would have
  been, rather than reporting an empty library - which would be true and
  useless."
  []
  [:div#library-results.results
   [:p "Shipyard does not know where your models are yet."]
   (settings-link)])

(defn library-unavailable
  "A root was set, and it is not there any more - a renamed folder, or an
  unmounted drive. The process still starts, so say so where the parts would
  have been and offer the same form."
  [root]
  [:div#library-results.results
   [:p.detail__error "No library at " [:code root] "."]
   [:p.muted "The folder may have moved, or the drive it is on may not be mounted."]
   (settings-link)])
