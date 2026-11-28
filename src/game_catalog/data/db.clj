(ns game-catalog.data.db
  (:require [mount.core :as mount])
  (:import (java.util.concurrent.locks ReentrantLock)))

(mount/defstate *collections
  :start (atom {}))


;;;; Transactions

(def ^:private ^ReentrantLock write-lock (ReentrantLock.))

(defonce ^:private *commit-hook (atom nil))

(defn set-commit-hook!
  "Sets the function which transact! calls as (hook before after opts),
   where before and after are the collections. nil means no hook."
  [hook]
  (reset! *commit-hook hook))

(defn- assert-in-transaction []
  (when-not (.isHeldByCurrentThread write-lock)
    (throw (IllegalStateException. "Writes must be inside db/transact!"))))

(defn transact!
  "Runs f while holding the write lock, so that writes are serialized and
   f can read and write without races. After f, calls the commit hook with
   the collections before and after f, if they changed. If f or the hook
   throws, puts the collections back as they were before f, and rethrows.
   Returns what f returns.

   A nested transact! joins the outer transaction, and its opts are ignored.
   opts is passed to the hook, for example {:message \"...\"} to replace
   the generated commit message."
  ([f]
   (transact! nil f))
  ([opts f]
   (if (.isHeldByCurrentThread write-lock)
     (f)
     (do
       (.lock write-lock)
       (try
         (let [before @*collections]
           (try
             (let [result (f)
                   after @*collections]
               (when-some [hook @*commit-hook]
                 (when-not (identical? before after)
                   (hook before after opts)))
               result)
             (catch Throwable t
               (reset! *collections before)
               (throw t))))
         (finally
           (.unlock write-lock)))))))


(defn changed-entities
  "Returns [collection-key entity-id] of the entities which differ between
   the before and after collections. Writes make new maps of only the changed
   collections and entities, so an identical map has no changes."
  [before after]
  (set (for [collection-key (into (set (keys before)) (keys after))
             :let [old-collection (get before collection-key)
                   new-collection (get after collection-key)]
             :when (not (identical? old-collection new-collection))
             entity-id (into (set (keys old-collection)) (keys new-collection))
             :when (not (identical? (get old-collection entity-id)
                                    (get new-collection entity-id)))]
         [collection-key entity-id])))


;;;; Back references

;; A back reference field lists the entities which refer to the entity, for
;; example a game's purchases. The back references are stored like any other
;; field, and save! and delete! keep them in sync with the forward references.
;; New links go to the end of the list, so the lists are in the user's order.

(defn- validate-back-reference-columns!
  "Throws if a forward reference column has no back reference column in
   its target collection, because then the database couldn't keep the
   references in sync: deleting the target would leave them dangling."
  [configs fields]
  (let [synced (set (map (juxt :source-collection :source-field) fields))
        missing (for [[collection-key config] configs
                      column (:columns config)
                      :when (and (:column/target-collection column)
                                 (not (:column/back-reference column))
                                 (not (contains? synced [collection-key (:column/entity-key column)])))]
                  [collection-key (:column/entity-key column)])]
    (when (seq missing)
      (throw (ex-info (str "Reference columns without a back reference column in the target collection: "
                           (pr-str (vec (sort missing))))
                      {:columns (vec (sort missing))})))))

(defn back-reference-fields
  "Returns the back reference columns of the collection configs:
   [{:collection-key :games              ; the entities which have the field
     :field :game/purchases              ; the back reference column's entity key
     :source-collection :purchases       ; the entities which refer to them
     :source-field :purchase/base-games  ; the forward reference field
     :single? false}]                    ; whether the forward field has only one ID
   Throws if a forward reference column has no back reference column."
  [configs]
  (let [fields (->> (for [[collection-key config] configs
                          column (:columns config)
                          :when (:column/back-reference column)
                          :let [source-collection (:column/target-collection column)
                                source-field (:column/back-reference column)
                                source-column (->> (get-in configs [source-collection :columns])
                                                   (filter #(= source-field (:column/entity-key %)))
                                                   first)]]
                      {:collection-key collection-key
                       :field (:column/entity-key column)
                       :source-collection source-collection
                       :source-field source-field
                       :single? (false? (:column/multiple? source-column))})
                    (sort-by (juxt :collection-key :field))
                    vec)]
    (validate-back-reference-columns! configs fields)
    fields))

(defonce ^:private *back-reference-fields (atom []))

(defn set-back-reference-fields!
  "Sets the back reference fields, from back-reference-fields, which save!
   and delete! keep in sync."
  [fields]
  (reset! *back-reference-fields (vec fields)))

(defn ->ids
  "Returns the IDs of a reference field's value, which may be a single ID
   or a sequence of IDs."
  [value]
  (cond
    (nil? value) []
    (sequential? value) (remove #(or (nil? %) (= "" %)) value)
    (= "" value) []
    :else [value]))

(defn- update-existing [collections collection-key entity-id f & args]
  ;; References to entities which don't exist are left as they are
  (if (contains? (get collections collection-key) entity-id)
    (apply update-in collections [collection-key entity-id] f args)
    collections))

(defn- add-id [ids id]
  (let [ids (vec (->ids ids))]
    (if (some #{id} ids)
      ids
      (conj ids id))))

(defn- remove-id [ids id]
  (vec (remove #{id} (->ids ids))))

(defn sync-back-references
  "Returns the collections with the references to and from the entity
   updated for its change from old-entity to new-entity: its old and new
   targets' back references, and if it was deleted, the forward references
   of the entities which referred to it. Either entity may be nil."
  [fields collections collection-key old-entity new-entity]
  (let [entity-id (:entity/id (or old-entity new-entity))]
    (as-> collections collections
      ;; The entity's targets
      (reduce (fn [collections {:keys [field source-field] :as back-reference}]
                (let [old-ids (distinct (->ids (get old-entity source-field)))
                      new-ids (distinct (->ids (get new-entity source-field)))
                      target-collection (:collection-key back-reference)]
                  (as-> collections collections
                    (reduce #(update-existing %1 target-collection %2 update field remove-id entity-id)
                            collections
                            (remove (set new-ids) old-ids))
                    (reduce #(update-existing %1 target-collection %2 update field add-id entity-id)
                            collections
                            (remove (set old-ids) new-ids)))))
              collections
              (filter #(= collection-key (:source-collection %)) fields))
      ;; The entities which referred to a deleted entity
      (if (some? new-entity)
        collections
        (reduce (fn [collections {:keys [field source-collection source-field single?]}]
                  (reduce #(update-existing %1 source-collection %2 update source-field
                                            (fn [value]
                                              (if single?
                                                (when-not (= entity-id value)
                                                  value)
                                                (remove-id value entity-id))))
                          collections
                          (->ids (get old-entity field))))
                collections
                (filter #(= collection-key (:collection-key %)) fields))))))


;;;; Reading and writing

(defn get-all [collection-key]
  (vals (get @*collections collection-key)))

(defn get-by-id [collection-key entity-id]
  (get-in @*collections [collection-key entity-id]))

(defn- with-current-back-references
  "The back reference fields are not written by the caller: they come from
   the old entity, or are empty for a new entity. Throws if the caller tried
   to change them."
  [fields collection-key old-entity entity]
  (reduce (fn [entity {:keys [field]}]
            (let [current (if old-entity
                            (get old-entity field [])
                            [])]
              (when (and (contains? entity field)
                         (not= current (get entity field)))
                (throw (ex-info (str "Cannot change the back reference field " field " of " collection-key " " (:entity/id entity))
                                {:field field, :old current, :new (get entity field)})))
              (assoc entity field current)))
          entity
          (filter #(= collection-key (:collection-key %)) fields)))

(defn save!
  "Saves the entity, and updates the back references of its targets.
   The entity's own back reference fields can't be changed."
  [collection-key entity]
  (assert-in-transaction)
  (let [entity-id (:entity/id entity)
        fields @*back-reference-fields]
    (assert entity-id "entity was missing :entity/id")
    (swap! *collections (fn [collections]
                          (let [old-entity (get-in collections [collection-key entity-id])
                                entity (with-current-back-references fields collection-key old-entity entity)]
                            (-> collections
                                (assoc-in [collection-key entity-id] entity)
                                (as-> $ (sync-back-references fields $ collection-key old-entity entity))))))))

(defn delete!
  "Deletes the entity, and removes the references to it in both directions:
   its targets' back references, and the forward references of the entities
   which refer to it."
  [collection-key entity-id]
  (assert-in-transaction)
  (let [fields @*back-reference-fields]
    (swap! *collections (fn [collections]
                          (if-some [old-entity (get-in collections [collection-key entity-id])]
                            (-> collections
                                (update collection-key dissoc entity-id)
                                (as-> $ (sync-back-references fields $ collection-key old-entity nil)))
                            collections)))))

(defn init-collection!
  "Replaces the collection's entities. This is for loading the data at startup,
   and for setting up tests, so it is not a write: it doesn't need a transaction,
   and it doesn't call the commit hook. The back references must already agree
   with the forward references."
  [collection-key entities]
  (let [entities-by-id (->> entities
                            (map (fn [entity]
                                   (let [entity-id (:entity/id entity)]
                                     (assert entity-id "entity was missing :entity/id")
                                     [entity-id entity])))
                            (into {}))]
    (swap! *collections assoc collection-key entities-by-id)))
