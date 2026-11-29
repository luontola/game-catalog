(ns game-catalog.data.db
  (:require [clojure.string :as str]
            [mount.core :as mount])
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

;; A link between two entities is stored on both sides: each reference column
;; names the column on the other side with :column/back-reference, and that
;; column names it back. For example, a purchase's :purchase/base-games and
;; a game's :game/purchases. Both sides can be edited, and save! and delete!
;; keep the other side in sync. New links go to the end of the list, so each
;; side keeps the user's order.

(defn- validate-back-reference-columns!
  "Throws if a reference column has no back reference column, or if its
   back reference column doesn't name it back, because then the database
   couldn't keep the two sides in sync."
  [configs]
  (let [columns (into {} (for [[collection-key config] configs
                               column (:columns config)
                               :when (:column/entity-key column)]
                           [[collection-key (:column/entity-key column)] column]))
        problems (for [[[collection-key field] column] (sort-by key columns)
                       :let [target-collection (:column/target-collection column)
                             back-reference-field (:column/back-reference column)
                             back-reference-column (get columns [target-collection back-reference-field])]
                       :when target-collection
                       :let [problem (cond
                                       (nil? back-reference-field)
                                       "has no back reference column"

                                       (nil? back-reference-column)
                                       (str "has a back reference column which doesn't exist: " (pr-str [target-collection back-reference-field]))

                                       (not (and (= collection-key (:column/target-collection back-reference-column))
                                                 (= field (:column/back-reference back-reference-column))))
                                       (str "has a back reference column which doesn't refer back to it: " (pr-str [target-collection back-reference-field])))]
                       :when problem]
                   (str (pr-str [collection-key field]) " " problem))]
    (when (seq problems)
      (throw (ex-info (str "Invalid reference columns:\n" (str/join "\n" problems))
                      {:problems (vec problems)})))))

(defn back-reference-fields
  "Returns the reference columns of the collection configs, one for each
   side of a link:
   [{:collection-key :purchases             ; the entities which have the field
     :field :purchase/base-games            ; the reference column's entity key
     :target-collection :games              ; the entities which it refers to
     :back-reference-field :game/purchases} ; the field on the other side
    {:collection-key :games
     :field :game/purchases
     :target-collection :purchases
     :back-reference-field :purchase/base-games}]
   Throws if the two sides of a link don't name each other."
  [configs]
  (validate-back-reference-columns! configs)
  (->> (for [[collection-key config] configs
             column (:columns config)
             :when (:column/target-collection column)]
         {:collection-key collection-key
          :field (:column/entity-key column)
          :target-collection (:column/target-collection column)
          :back-reference-field (:column/back-reference column)})
       (sort-by (juxt :collection-key :field))
       vec))

(defonce ^:private *back-reference-fields (atom []))

(defn set-back-reference-fields!
  "Sets the reference fields, from back-reference-fields, which save!
   and delete! keep in sync."
  [fields]
  (reset! *back-reference-fields (vec fields)))

(defn- update-existing [collections collection-key entity-id f & args]
  ;; References to entities which don't exist are left as they are
  (if (contains? (get collections collection-key) entity-id)
    (apply update-in collections [collection-key entity-id] f args)
    collections))

(defn- add-id [ids id]
  (let [ids (vec ids)]
    (if (some #{id} ids)
      ids
      (conj ids id))))

(defn- remove-id [ids id]
  (vec (remove #{id} ids)))

(defn sync-back-references
  "Returns the collections with the other side of the entity's links
   updated for its change from old-entity to new-entity: a target which
   it no longer refers to loses it from the back reference field, and
   a new target gets it at the end. A deleted entity (new-entity nil)
   loses all its links. Either entity may be nil."
  [fields collections collection-key old-entity new-entity]
  (let [entity-id (:entity/id (or old-entity new-entity))]
    (reduce (fn [collections {:keys [field target-collection back-reference-field]}]
              (let [old-ids (distinct (get old-entity field))
                    new-ids (distinct (get new-entity field))]
                (as-> collections collections
                  (reduce #(update-existing %1 target-collection %2 update back-reference-field remove-id entity-id)
                          collections
                          (remove (set new-ids) old-ids))
                  (reduce #(update-existing %1 target-collection %2 update back-reference-field add-id entity-id)
                          collections
                          (remove (set old-ids) new-ids)))))
            collections
            (filter #(= collection-key (:collection-key %)) fields))))


;;;; Reading and writing

(defn get-all [collection-key]
  (vals (get @*collections collection-key)))

(defn get-by-id [collection-key entity-id]
  (get-in @*collections [collection-key entity-id]))

(defn- with-missing-reference-fields
  "A reference field which the entity doesn't have keeps its old value,
   or is empty for a new entity, so that saving a part of an entity doesn't
   remove its links, and every entity has all its reference fields."
  [fields collection-key old-entity entity]
  (reduce (fn [entity {:keys [field]}]
            (if (contains? entity field)
              entity
              (assoc entity field (get old-entity field []))))
          entity
          (filter #(= collection-key (:collection-key %)) fields)))

(defn- validate-reference-fields!
  "Throws if a reference field's value is not a list of IDs. For example,
   a single ID string would be read as a list of characters."
  [fields collection-key entity]
  (doseq [{:keys [field] :as reference-field} fields
          :when (= collection-key (:collection-key reference-field))
          :let [value (get entity field)]
          :when (not (or (nil? value) (sequential? value)))]
    (throw (ex-info (str "The reference field " field " of " collection-key " " (:entity/id entity)
                         " must be a list of IDs: " (pr-str value))
                    {:field field, :value value}))))

(defn save!
  "Saves the entity, and updates the other side of its links. A reference
   field which the entity doesn't have keeps its old value."
  [collection-key entity]
  (assert-in-transaction)
  (let [entity-id (:entity/id entity)
        fields @*back-reference-fields]
    (assert entity-id "entity was missing :entity/id")
    (validate-reference-fields! fields collection-key entity)
    (swap! *collections (fn [collections]
                          (let [old-entity (get-in collections [collection-key entity-id])
                                entity (with-missing-reference-fields fields collection-key old-entity entity)]
                            (-> collections
                                (assoc-in [collection-key entity-id] entity)
                                (as-> $ (sync-back-references fields $ collection-key old-entity entity))))))))

(defn delete!
  "Deletes the entity, and removes its links from the other side."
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
   and it doesn't call the commit hook. The two sides of each link must
   already agree."
  [collection-key entities]
  (let [entities-by-id (->> entities
                            (map (fn [entity]
                                   (let [entity-id (:entity/id entity)]
                                     (assert entity-id "entity was missing :entity/id")
                                     [entity-id entity])))
                            (into {}))]
    (swap! *collections assoc collection-key entities-by-id)))
