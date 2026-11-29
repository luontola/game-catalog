(ns game-catalog.ui.spreadsheet
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [game-catalog.data.change-description :as change-description]
            [game-catalog.data.db :as db]
            [game-catalog.infra.hiccup :as h]
            [game-catalog.infra.html :as html]
            [game-catalog.ui.spreadsheet.reference :as reference]
            [game-catalog.ui.spreadsheet.text :as text]
            [ring.util.http-response :as http-response]
            [ring.util.response :as response])
  (:import (java.util UUID)))

(defn- entity-type [config]
  (name (:collection-key config)))

(defn- with-defaults [column]
  (merge text/column-defaults column))

(defn- column-type-class [column]
  (when-some [column-type (:column/type column)]
    (str "column-" (name column-type))))

(defn- with-value
  "Adds the cell's value to ctx. Columns may compute it with :column/value-fn,
   for example from other collections, instead of reading it from the entity."
  [{:keys [column entity] :as ctx}]
  (assoc ctx :value (if-some [value-fn (:column/value-fn column)]
                      (value-fn ctx)
                      (get entity (:column/entity-key column)))))

(defn- view-cell [ctx td-attrs]
  (let [ctx (with-value (update ctx :column with-defaults))
        column (:column ctx)
        viewer (:column/viewer column)]
    (h/html
      [:td (merge {:class (column-type-class column)}
                  td-attrs)
       (viewer ctx)])))

(defn view-row
  ([config entity]
   (view-row config entity nil))
  ([config entity focus-index]
   (view-row config entity focus-index nil))
  ([config entity focus-index row-number]
   (h/html
     [:tr.viewing {:id (:entity/id entity) ; for linking to the row
                   :data-entity-type (entity-type config)
                   :data-entity-id (:entity/id entity)
                   ;; Rows after this one can continue the numbering with CSS
                   :style (when row-number
                            (str "counter-set: row-number " row-number))}
      (map-indexed
        (fn [idx column]
          (let [focus? (= idx focus-index)]
            (view-cell {:mode :view
                        :config config
                        :entity entity
                        :column column
                        :row-number row-number}
                       {:tabindex 0
                        :can-enter-edit-mode true
                        :autofocus focus?
                        :auto-scroll-into-view focus?})))
        (:columns config))])))

(defn- pick-columns [config]
  ;; Row numbers would be meaningless in search results
  (remove #(= :row-number (:column/type %)) (:columns config)))

(defn pick-table
  "Renders the entities for picking a whole row, without editing support.
   The first row is highlighted, because the Enter key picks the highlighted row.
   The pick-attrs function returns the row's attributes for picking the entity."
  [config entities pick-attrs]
  (h/html
    [:table.spreadsheet-picker
     [:thead
      [:tr
       (for [column (pick-columns config)]
         [:th (:column/name column)])]]
     [:tbody
      (for [[idx entity] (map-indexed vector entities)]
        [:tr (merge (pick-attrs entity)
                    {:class (when (zero? idx) "highlighted")
                     :data-entity-id (:entity/id entity)})
         (for [column (pick-columns config)]
           (view-cell {:mode :pick
                       :config config
                       :entity entity
                       :column column}
                      {}))])]]))

(defn- form-id [config entity]
  (str (entity-type config) "-form-" (:entity/id entity)))

(defn edit-row
  ([config entity]
   (edit-row config entity nil))
  ([config entity focus-index]
   (let [entity-type (entity-type config)
         entity-id (:entity/id entity)
         form-id (form-id config entity)]
     (h/html
       [:tr.editing {:id entity-id ; for linking to the row
                     :data-entity-type entity-type
                     :data-entity-id entity-id}
        (map-indexed
          (fn [idx column]
            (let [column (with-defaults column)
                  read-only? (:column/read-only? column)
                  focus? (= idx focus-index)
                  ctx (with-value {:mode :edit
                                   :config config
                                   :entity entity
                                   :column column
                                   :form-id form-id
                                   :focus? focus?})
                  editor (if read-only?
                           (:column/viewer column)
                           (:column/editor column))]
              (h/html
                [:td (cond-> {:class (column-type-class column)}
                       read-only? (assoc :tabindex 0
                                         :can-exit-edit-mode true
                                         :autofocus focus?))
                 (editor ctx)])))
          (:columns config))
        ;; HTML doesn't allow <form> between <table> and <td> elements,
        ;; so it must be inside one of the <td>s and referred using IDs.
        ;; It must be the last <td>, so that the cell indexes match the column
        ;; indexes, which the focusIndex parameter is based on.
        [:td.form-element-container
         [:form {:id form-id
                 ;; Every request from the form saves the whole row, so the requests
                 ;; are sent one at a time. Otherwise an old save, which arrives late,
                 ;; could overwrite a newer one. Of the waiting requests, only the last
                 ;; one is sent, because it has the newest values of all the fields.
                 :hx-sync "queue last"}]]]))))

(defn table [config]
  (let [entities (->> (db/get-all (:collection-key config))
                      (sort-by (:sort-by config)))]
    (h/html
      [:table.spreadsheet
       [:thead
        [:tr
         (for [column (:columns config)]
           [:th (:column/name column)])]]
       [:tbody
        (for [[idx entity] (map-indexed vector entities)]
          (view-row config entity nil (inc idx)))]]
      [:button.add-row-button {:type "button"
                               :aria-label "Add row"
                               :title "Add row"
                               :hx-post (str "/spreadsheet/" (entity-type config) "/create")
                               :hx-target ".spreadsheet > tbody"
                               :hx-swap "beforeend"}
       "+"]
      ;; Shows the error message of a failed request
      [:div.status-bar {:role "alert"
                        :hidden true}
       [:span.status-bar-message]
       [:button.status-bar-close {:type "button"
                                  :aria-label "Close"}
        "×"]]
      [:menu#context-menu {:class "context-menu"
                           :popover "auto"}
       [:li
        [:button#context-menu-delete {:type "button"}
         "Delete row"]]])))

(defn- editable-columns [config]
  (->> (:columns config)
       (map with-defaults)
       (remove :column/read-only?)))

(defn- form-updates [config params]
  (->> (editable-columns config)
       (mapcat (fn [column]
                 ((:column/parse-form-params column) params column)))
       (into {})))

(defn keep-order
  "Returns the new values in the order of the old values: the old values
   which are still in the new values keep their order, and the added values
   go at the end. The browser can't keep the order in which the user added
   the values, so the order comes from the saved values."
  [old-values new-values]
  (let [new-set (set new-values)]
    (vec (distinct (concat (filter #(contains? new-set %) old-values)
                           new-values)))))

(defn- keep-list-orders
  "Applies keep-order to the updated fields whose old and new values are lists."
  [old-entity updates]
  (reduce-kv (fn [updates k new-value]
               (let [old-value (get old-entity k)]
                 (if (and (sequential? old-value)
                          (sequential? new-value))
                   (assoc updates k (keep-order old-value new-value))
                   updates)))
             updates
             updates))

(defn- unchanged-form-params
  "The form parameters which the editor sends when the user saves
   the entity without changing anything."
  [config entity]
  (->> (editable-columns config)
       (map (fn [column]
              (let [value (get entity (:column/entity-key column))]
                [(text/form-field-name column)
                 (if (sequential? value)
                   (mapv str value)
                   (str value))])))
       (into {})))

(defn normalize-entity
  "Returns the entity with its field values in the same form as they are
   after the user saves it without changing anything. Imported data must be
   normalized, because otherwise the first save would change the entity.
   The database itself doesn't normalize values: it stores them as they are."
  [config entity]
  (merge entity (keep-list-orders entity (form-updates config (unchanged-form-params config entity)))))

(defn- save-updates!
  "Saves the updated fields of the entity. Returns the up-to-date entity,
   or nil if the entity doesn't exist."
  [config entity-id updates]
  (let [collection-key (:collection-key config)]
    (db/transact!
      (fn []
        (when-some [old-entity (db/get-by-id collection-key entity-id)]
          (let [new-entity (merge old-entity (keep-list-orders old-entity updates))]
            ;; Rows are saved often and usually only one field has changed, or none.
            ;; Every write would invalidate the database's reverse indexes and make
            ;; a commit, so avoid writes if the data has not changed.
            (when (not= old-entity new-entity)
              (db/save! collection-key new-entity)
              (log/info (str "Saved " (name collection-key) " " entity-id ":")
                        (pr-str new-entity)))
            new-entity))))))

(defn- save-form!
  "Saves the form fields which the request has. Returns the up-to-date entity,
   or nil if the entity doesn't exist."
  [config request]
  (save-updates! config
                 (get-in request [:path-params :entity-id])
                 (form-updates config (:params request))))

(defn- error-response
  "Error messages are plain text, which the frontend shows in the status bar."
  [status message]
  (-> (response/response message)
      (response/status status)
      (response/content-type "text/plain; charset=utf-8")))

(defn- row-not-found []
  (error-response 404 "Row not found. It was probably deleted."))

(defn save-and-continue-handler
  "Saves the row, without changing what the user sees."
  [config]
  (fn [request]
    (if (save-form! config request)
      (http-response/no-content)
      (row-not-found))))

(defn save-row-handler
  "Saves the row, if the request has its form fields, and exits edit mode."
  [config]
  (fn [request]
    (let [focus-index (some-> (get-in request [:params :focusIndex]) parse-long)]
      (if-some [entity (save-form! config request)]
        (html/response (view-row config entity focus-index))
        (row-not-found)))))

(defn edit-row-handler [config]
  (fn [request]
    (let [collection-key (:collection-key config)
          entity-id (get-in request [:path-params :entity-id])
          focus-index (some-> (get-in request [:params :focusIndex]) parse-long)
          entity (db/get-by-id collection-key entity-id)]
      (if entity
        (html/response (edit-row config entity focus-index))
        (row-not-found)))))

(defn sequential-id-generator [collection-key]
  (let [entities (db/get-all collection-key)
        max-id (->> entities
                    (map :entity/id)
                    (map parse-long)
                    (apply max 0))]
    (str (inc max-id))))

(defn uuid-id-generator [_collection-key]
  (str (UUID/randomUUID)))

(defn- blank-entity
  "The same field values as saving a form where the user entered nothing."
  [config]
  (let [blank-params (->> (editable-columns config)
                          (map (fn [column]
                                 [(text/form-field-name column) ""]))
                          (into {}))]
    (form-updates config blank-params)))

(defn- first-editable-index [config]
  (->> (:columns config)
       (map with-defaults)
       (keep-indexed (fn [idx column]
                       (when-not (:column/read-only? column)
                         idx)))
       first))

(defn create-row-handler [config]
  (fn [request]
    (let [collection-key (:collection-key config)
          focus-index (or (some-> (get-in request [:params :focusIndex]) parse-long)
                          (first-editable-index config))
          entity (db/transact!
                   (fn []
                     ;; The ID generator may read the database
                     (let [entity (assoc (blank-entity config)
                                    :entity/id ((:id-generator config) collection-key))]
                       (db/save! collection-key entity)
                       entity)))]
      (log/info (str "Created " (name collection-key) " " (:entity/id entity)))
      (html/response (edit-row config entity focus-index)))))

(defn- confirm-delete-response
  "Asks the user to confirm deleting a row which other rows refer to.
   The frontend sends the request again with confirm=true."
  [config referring-entities]
  (let [collections @db/*collections]
    (-> (error-response 409 (str "Other rows refer to this row:\n"
                                 (->> referring-entities
                                      (map (fn [{:keys [collection-key entity-id]}]
                                             (str "- " (change-description/entity-description (:target-configs config) collections collection-key entity-id))))
                                      (str/join "\n"))
                                 "\n\nDelete it, and remove the references to it?"))
        (response/header "Confirm-Delete" "true"))))

(defn delete-row-handler
  "Deletes the row. If other rows refer to it, the request must have
   confirm=true, and the references to it are removed too."
  [config]
  (fn [request]
    (let [collection-key (:collection-key config)
          entity-id (get-in request [:path-params :entity-id])
          confirmed? (= "true" (get-in request [:params :confirm]))]
      ;; The checks are in the same transaction as the delete, so that no other
      ;; request can add a reference to the entity between them
      (db/transact!
        (fn []
          (let [entity (db/get-by-id collection-key entity-id)
                referring-entities (when entity
                                     (reference/referring-entities config entity-id))]
            (cond
              (nil? entity)
              (row-not-found)

              (and (seq referring-entities)
                   (not confirmed?))
              (confirm-delete-response config referring-entities)

              :else
              (do
                (db/delete! collection-key entity-id)
                (log/info (str "Deleted " (name collection-key) " " entity-id)
                          (if (seq referring-entities)
                            (str "and the references from " (pr-str (mapv (juxt :collection-key :entity-id) referring-entities)))
                            ""))
                (http-response/ok "")))))))))

(defn- find-reference-column [config field-name]
  (->> (:columns config)
       (map with-defaults)
       (filter #(and (= :reference (:column/type %))
                     (not (:column/read-only? %))
                     (= field-name (text/form-field-name %))))
       first))

(defn- reference-search-results
  "Renders the target entities which match the query, for the reference picker."
  [{:keys [config column] :as ctx} query exclude-ids]
  (let [;; The options replace a reference which the user sees
        ctx (assoc ctx :value exclude-ids)
        target-config (-> (get-in config [:target-configs (:column/target-collection column)])
                          ;; For the reference columns in the search results
                          (assoc :target-configs (:target-configs config)))
        {:keys [entities more]} (reference/search ctx query exclude-ids)]
    (h/html
      (if (empty? entities)
        [:p.reference-no-matches "No matches"]
        (pick-table target-config entities #(reference/pick-attrs ctx {:target (:entity/id %)})))
      (when (pos? more)
        [:p.reference-more more " more, type to refine"])
      (reference/create-button ctx query (empty? entities)))))

(defn- reference-editor-ctx [config entity column]
  (with-value {:mode :edit
               :config config
               :entity entity
               :column column
               :form-id (form-id config entity)}))

(defn reference-search-handler
  "Returns the picker's options for the query. The request has the column's
   references which the user sees, and the results exclude them."
  [config]
  (fn [request]
    (let [params (:params request)
          entity (db/get-by-id (:collection-key config) (get-in request [:path-params :entity-id]))
          column (find-reference-column config (:column params))]
      (cond
        (nil? column)
        (error-response 404 "Column not found")

        (nil? entity)
        (row-not-found)

        :else
        (html/response (reference-search-results (reference-editor-ctx config entity column)
                                                 (:q params)
                                                 (get params (text/form-field-name column))))))))

(defn reference-picker-handler
  "Saves the row, and returns the content of the reference column's editor
   with the picker open. The picker has the results of an empty search."
  [config]
  (fn [request]
    (let [column (find-reference-column config (get-in request [:params :column]))
          entity (when column
                   (save-form! config request))]
      (cond
        (nil? column)
        (error-response 404 "Column not found")

        (nil? entity)
        (row-not-found)

        :else
        (let [ctx (reference-editor-ctx config entity column)]
          (html/response (reference/editor-content
                           (assoc ctx :picker-results (reference-search-results ctx "" (:value ctx))))))))))

(defn- create-reference-target! [{:keys [config column] :as ctx} label]
  (let [target-collection (:column/target-collection column)
        target-config (get-in config [:target-configs target-collection])
        entity (-> (reference/new-entity ctx label)
                   (assoc :entity/id ((:id-generator target-config) target-collection)))]
    (db/save! target-collection entity)
    (log/info (str "Saved " (name target-collection) " " (:entity/id entity) ":")
              (pr-str entity))
    (:entity/id entity)))

(defn save-reference-handler
  "Saves the row, and returns the content of the reference column's editor
   without the picker, which closes the picker.

   The request can add a reference to the column: the :target parameter
   is the ID of an existing target entity, and the :create parameter is
   the label of a new target entity to create. The :remove parameter is
   the ID of a target entity whose reference to remove. With both, the
   reference is replaced: the removal is done first."
  [config]
  (fn [request]
    (let [params (:params request)
          entity-id (get-in request [:path-params :entity-id])
          column (find-reference-column config (:column params))
          ctx {:config config
               :column column}
          create? (contains? params :create)
          remove-id (:remove params)
          ;; The checks are in the same transaction as the writes, so that
          ;; a failed request changes nothing, and the checked rows can't be
          ;; deleted before the writes. The response is rendered afterwards.
          result (db/transact!
                   (fn []
                     (let [old-entity (db/get-by-id (:collection-key config) entity-id)
                           target-collection (:column/target-collection column)
                           target-id (:target params)]
                       (cond
                         (nil? column)
                         {:error (error-response 404 "Column not found")}

                         (nil? old-entity)
                         {:error (row-not-found)}

                         (and create? (not (reference/creatable? ctx)))
                         {:error (error-response 400 "Cannot create entities in the target collection")}

                         (and create? (str/blank? (:create params)))
                         {:error (error-response 400 "Cannot create an entity without a label")}

                         (and target-id (nil? (db/get-by-id target-collection target-id)))
                         {:error (error-response 404 "The picked row was not found. It was probably deleted.")}

                         :else
                         (let [target-id (if create?
                                           (create-reference-target! ctx (:create params))
                                           target-id)
                               entity-key (:column/entity-key column)
                               updates (form-updates config params)
                               ;; The form has the references which the user sees. The saved
                               ;; references are the fallback for requests without the form.
                               old-value (get updates entity-key (get old-entity entity-key))
                               new-value (cond-> old-value
                                           remove-id (reference/remove-reference remove-id)
                                           target-id (reference/add-reference target-id))]
                           {:entity (save-updates! config entity-id (assoc updates entity-key new-value))
                            :old-value old-value
                            :target-id target-id})))))]
      (if-some [error (:error result)]
        error
        (let [{:keys [entity old-value target-id]} result
              ;; The focus was on the remove button, which the response doesn't have
              focus-item (when (and remove-id (nil? target-id))
                           (reference/item-after (assoc ctx :value old-value) remove-id))]
          (html/response (reference/editor-content
                           (assoc (reference-editor-ctx config entity column)
                             :focus-item focus-item
                             ;; After a pick, the focus was in the picker, which the response closes
                             :focus? (or (some? target-id)
                                         (and (some? remove-id)
                                              (nil? focus-item)))))))))))

(defn make-routes [config]
  (let [entity-type (entity-type config)]
    [[(str "/spreadsheet/" entity-type "/create")
      {:post {:handler (create-row-handler config)}}]
     [(str "/spreadsheet/" entity-type "/:entity-id/edit")
      {:post {:handler (edit-row-handler config)}}]
     [(str "/spreadsheet/" entity-type "/:entity-id/save")
      {:post {:handler (save-row-handler config)}}]
     [(str "/spreadsheet/" entity-type "/:entity-id/save-and-continue")
      {:post {:handler (save-and-continue-handler config)}}]
     [(str "/spreadsheet/" entity-type "/:entity-id/reference-search")
      {:post {:handler (reference-search-handler config)}}]
     [(str "/spreadsheet/" entity-type "/:entity-id/reference-picker")
      {:post {:handler (reference-picker-handler config)}}]
     [(str "/spreadsheet/" entity-type "/:entity-id/save-reference")
      {:post {:handler (save-reference-handler config)}}]
     [(str "/spreadsheet/" entity-type "/:entity-id/delete")
      {:post {:handler (delete-row-handler config)}}]]))
