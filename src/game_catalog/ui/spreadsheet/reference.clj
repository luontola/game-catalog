(ns game-catalog.ui.spreadsheet.reference
  (:require [clojure.string :as str]
            [game-catalog.data.db :as db]
            [game-catalog.infra.hiccup :as h]
            [game-catalog.infra.json :as json]
            [game-catalog.ui.spreadsheet.text :as text]))

;; The value is a vector of entity IDs referring to the :column/target-collection.
;; :column/max-values is only a hint for the editor: with 1 it replaces the
;; value instead of adding to it. The value can still have more IDs, for example
;; from old data, and then the editor lets the user only remove them.
;; The target collection's config determines how the entities are shown,
;; using its :reference-label and :reference-tooltip functions.
;;
;; A link is stored on both sides: :column/back-reference is the target
;; collection's column which lists the entities that refer to its entities.
;; The two columns name each other, and the database keeps them in sync.

(def form-field-name text/form-field-name)

(defn- value->ids [value]
  (cond
    (nil? value) []
    (sequential? value) (->> value
                             (map str)
                             (remove str/blank?)
                             vec)
    (str/blank? value) []
    :else [(str value)]))

(defn- target-config [{:keys [column config]}]
  (get-in config [:target-configs (:column/target-collection column)]))

(defn- entity-label [target-config entity]
  (let [label-fn (or (:reference-label target-config) :entity/id)
        label (str (label-fn entity))]
    (if (str/blank? label)
      "(no label)"
      label)))

(defn- entity-tooltip [target-config entity]
  (when-some [tooltip-fn (:reference-tooltip target-config)]
    (tooltip-fn entity)))

(defn- sort-entities [target-config entities]
  (if-some [sort-key (:sort-by target-config)]
    (sort-by sort-key entities)
    entities))

(defn entity-item [target-config entity]
  {:id (:entity/id entity)
   :label (entity-label target-config entity)
   :tooltip (entity-tooltip target-config entity)})

(defn- items
  "Returns the referred entities, in the order in which they were linked."
  [{:keys [column value] :as ctx}]
  (let [target-config (target-config ctx)
        target-collection (:column/target-collection column)]
    (for [id (value->ids value)]
      (if-some [entity (db/get-by-id target-collection id)]
        (entity-item target-config entity)
        {:id id
         :missing? true}))))

(defn viewer [{:keys [column mode] :as ctx}]
  (let [target-collection (:column/target-collection column)
        items (items ctx)
        ;; Links in edit mode, or in the picker of edit mode, would make it
        ;; too easy to lose unsaved changes
        links? (= :view mode)]
    (h/html
      (for [[idx {:keys [id label tooltip missing?]}] (map-indexed vector items)]
        (list
          (when (pos? idx)
            ", ")
          (if missing?
            [:span.missing {:title "Missing reference"} id]
            (if links?
              [:a {:href (str "/" (name target-collection) "#" id)
                   :title tooltip}
               label]
              label)))))))

(defn- button-id
  "The server renders the editor's buttons again after every change to the
   references. The IDs let htmx keep the focus on the same button."
  [{:keys [column form-id]} suffix]
  (str form-id "-" (form-field-name column) "-" suffix))

(defn request-attrs
  "The htmx attributes for an element which, when clicked, saves the row with
   the given changes to the reference column, and renders the editor again.
   The element must be inside the editor, which has the target of the request.

   The request has the fields of the row's form, and it goes through
   the form's request queue, so that the server gets the user's actions
   in order and the responses come in the same order."
  [{:keys [config entity column form-id]} path params]
  {:hx-post (str "/spreadsheet/" (name (:collection-key config)) "/" (:entity/id entity) "/" path)
   :hx-vals (json/write-value-as-string (assoc params :column (form-field-name column)))
   :hx-include (str "[form='" form-id "']")
   :hx-validate "true"
   :hx-sync (str "#" form-id ":queue last")})

(defn pill [{:keys [column form-id focus-item] :as ctx} {:keys [id label tooltip missing?]}]
  (let [label (if missing? id label)]
    (h/html
      [:span.pill {:reference-item true
                   :class (when missing? "missing")
                   :title (if missing? "Missing reference" tooltip)}
       [:input {:type "hidden"
                :form form-id
                :name (form-field-name column)
                :value id}]
       label
       [:button.pill-remove (merge (request-attrs ctx "save-reference" {:remove id})
                                   {:type "button"
                                    :can-exit-edit-mode true
                                    :id (button-id ctx (str "remove-" id))
                                    :autofocus (= id focus-item)
                                    :aria-label (str "Remove " label)})
        "×"]])))

(def search-limit 50)

(defn search
  "Returns the target entities whose label contains the query, excluding
   the already referred entities. Returns at most search-limit entities,
   and the number of the other matches."
  [ctx query exclude-ids]
  (let [target-config (target-config ctx)
        target-collection (get-in ctx [:column :column/target-collection])
        exclude-ids (set (value->ids exclude-ids))
        query (str/lower-case (str/trim (str query)))
        matches (->> (db/get-all target-collection)
                     (remove #(contains? exclude-ids (:entity/id %)))
                     (filter #(str/includes? (str/lower-case (entity-label target-config %)) query))
                     (sort-entities target-config))]
    {:entities (take search-limit matches)
     :more (max 0 (- (count matches) search-limit))}))

(defn creatable?
  "New target entities can be created from the search query, when the label
   is a field which the query can populate."
  [ctx]
  (keyword? (:reference-label (target-config ctx))))

(defn new-entity [ctx query]
  {(:reference-label (target-config ctx)) (str/trim (str query))})

(defn- replaced-id
  "Returns the ID which the picker replaces, when the column is limited to
   one value, and the value has exactly one ID."
  [{:keys [column value]}]
  (let [ids (value->ids value)]
    (when (and (= 1 (:column/max-values column))
               (= 1 (count ids)))
      (first ids))))

(defn- add-button?
  "The add button is hidden when the value has more IDs than it can replace."
  [{:keys [column value] :as ctx}]
  (let [max-values (:column/max-values column)]
    (or (nil? max-values)
        (< (count (value->ids value)) max-values)
        (some? (replaced-id ctx)))))

(defn pick-attrs
  "The htmx attributes for a picker's option, which adds a reference to
   an existing target entity or to a new one. If the column is limited to
   one value, the request also removes the old reference. The response has
   no picker, which closes the picker.

   The ctx's :value must be the references which the user sees."
  [ctx params]
  (request-attrs ctx "save-reference" (if-some [replaced-id (replaced-id ctx)]
                                        (assoc params :remove replaced-id)
                                        params)))

(defn create-button
  "The highlighted option is the one which the Enter key picks."
  [ctx query highlighted?]
  (let [query (str/trim (str query))]
    (when (and (creatable? ctx)
               (not (str/blank? query)))
      (h/html
        [:button (assoc (pick-attrs ctx {:create query})
                   :type "button"
                   :class (if highlighted?
                            "reference-create highlighted"
                            "reference-create"))
         "Create " [:span.pill query]]))))

(defn add-reference
  "Returns the value with a reference to the target entity at the end."
  [value target-id]
  (vec (distinct (conj (value->ids value) target-id))))

(defn remove-reference
  "Returns the value without the reference to the target entity."
  [value target-id]
  (vec (remove #(= target-id %) (value->ids value))))

(defn item-after
  "Returns the ID of the referred entity which is shown after the target entity."
  [ctx target-id]
  (->> (items ctx)
       (map :id)
       (drop-while #(not= target-id %))
       second))

(defn- picker [{:keys [config entity column picker-results]}]
  (let [title (str "Search " (:column/name column))]
    (h/html
      [:dialog.reference-picker {:aria-label title
                                 ;; Opens the dialog as a modal when it is added to the page
                                 :auto-show-modal true}
       [:div.reference-picker-header
        [:input.reference-search {:type "search"
                                  :name "q"
                                  :placeholder title
                                  :aria-label title
                                  :autofocus true
                                  :autocomplete "off"
                                  :data-1p-ignore true
                                  ;; The Enter key on mobile keyboards picks the highlighted result
                                  :enterkeyhint "go"
                                  :hx-post (str "/spreadsheet/" (name (:collection-key config)) "/" (:entity/id entity) "/reference-search")
                                  :hx-trigger "input changed delay:150ms"
                                  ;; Includes the referred entities, so that the search can exclude them
                                  :hx-include "closest .reference-editor"
                                  :hx-vals (json/write-value-as-string {:column (form-field-name column)})
                                  :hx-target "next .reference-results"
                                  :hx-swap "innerHTML"}]
        ;; Touch screens have no Escape key, and a full-screen dialog has no backdrop to click
        [:button.reference-picker-close {:type "button"
                                         :aria-label "Close"}
         "×"]]
       [:div.reference-results
        picker-results]])))

(defn editor-content
  "The content of the editor element. The frontend replaces it with the
   server's response after the user changes the references.

   The picker is not part of the editor until the user opens it. When ctx
   has :picker-results, the content includes the picker with those results
   of the first search. Content without the picker closes the picker.

   The focus goes to the add button with :focus?, or to the remove button
   of the referred entity in :focus-item. If there is no add button,
   :focus? puts the focus on the last remove button."
  [{:keys [column form-id focus? picker-results] :as ctx}]
  (let [items (items ctx)
        add-button? (add-button? ctx)
        replace? (some? (replaced-id ctx))
        ctx (if (and focus? (not add-button?))
              (assoc ctx :focus-item (:id (last items)))
              ctx)]
    (h/html
      ;; Ensures that removing all references submits an empty value;
      ;; otherwise browsers omit the field entirely, which means "no change".
      [:input {:type "hidden"
               :form form-id
               :name (form-field-name column)
               :value ""}]
      (for [item items]
        (pill ctx item))
      (when add-button?
        [:button.pill-button (merge (request-attrs ctx "reference-picker" {})
                                    {:type "button"
                                     :editor-entry-point true
                                     :can-exit-edit-mode true
                                     :id (button-id ctx "add")
                                     :autofocus focus?
                                     :aria-label (if replace? "Replace" "Add")})
         [:span {:aria-hidden "true"}
          (if replace? "⇄" "+")]])
      (when picker-results
        (picker ctx)))))

(defn editor [ctx]
  (h/html
    ;; The target of the requests from request-attrs. The editor element itself is not
    ;; replaced, so that requests waiting in the row's queue still have it as their target.
    [:span.reference-editor.tight-cell {:hx-target:inherited "this"
                                        :hx-swap:inherited "innerHTML"}
     (editor-content ctx)]))

(defn parse-form-params [params column]
  (let [field-name (form-field-name column)]
    (when (contains? params field-name)
      {(:column/entity-key column) (value->ids (get params field-name))})))

(defn linked-entities
  "Returns descriptions of the existing entities which the given entity is
   linked to, in either direction. Both sides of a link are stored, so the
   entity's own reference fields list them all."
  [config entity-id]
  (let [entity (db/get-by-id (:collection-key config) entity-id)]
    (distinct
      (for [column (:columns config)
            :when (:column/target-collection column)
            :let [target-collection (:column/target-collection column)
                  target-config (get-in config [:target-configs target-collection])]
            target-id (value->ids (get entity (:column/entity-key column)))
            :let [target (db/get-by-id target-collection target-id)]
            :when (some? target)]
        {:collection-key target-collection
         :entity-id target-id
         :label (entity-label target-config target)}))))

(def column-defaults
  {:column/type :reference
   :column/viewer viewer
   :column/editor editor
   :column/parse-form-params parse-form-params
   :column/target-collection nil
   :column/max-values nil})
