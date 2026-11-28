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


;;;; Reading and writing

(defn get-all [collection-key]
  (vals (get @*collections collection-key)))

(defn get-by-id [collection-key entity-id]
  (get-in @*collections [collection-key entity-id]))

(defn save! [collection-key entity]
  (assert-in-transaction)
  (let [entity-id (:entity/id entity)]
    (assert entity-id "entity was missing :entity/id")
    (swap! *collections assoc-in [collection-key entity-id] entity)))

(defn delete! [collection-key entity-id]
  (assert-in-transaction)
  (swap! *collections update collection-key dissoc entity-id))

(defn init-collection!
  "Replaces the collection's entities. This is for loading the data at startup,
   and for setting up tests, so it is not a write: it doesn't need a transaction,
   and it doesn't call the commit hook."
  [collection-key entities]
  (let [entities-by-id (->> entities
                            (map (fn [entity]
                                   (let [entity-id (:entity/id entity)]
                                     (assert entity-id "entity was missing :entity/id")
                                     [entity-id entity])))
                            (into {}))]
    (swap! *collections assoc collection-key entities-by-id)))


;;;; Reverse indexes

;; An index is a pure function of the collection's immutable map, so it can be
;; cached for as long as the collection map is the identical object. Every
;; write creates a new collection map, so the index can't get out of sync.
(def ^:private *reverse-indexes (atom {}))

(defn- build-reverse-index [entities field]
  (reduce (fn [index entity]
            (let [value (get entity field)
                  target-ids (if (sequential? value) value [value])]
              (reduce (fn [index target-id]
                        (update index target-id (fnil conj []) (:entity/id entity)))
                      index
                      (distinct (remove nil? target-ids)))))
          {}
          entities))

(defn- reverse-index [collections collection-key field]
  (let [collection (get collections collection-key)
        cache-key [collection-key field]
        cached (get @*reverse-indexes cache-key)]
    (if (and cached (identical? collection (:collection cached)))
      (:index cached)
      (let [index (build-reverse-index (vals collection) field)]
        (swap! *reverse-indexes assoc cache-key {:collection collection
                                                 :index index})
        index))))

(defn referring-ids-in
  "Returns the IDs of the entities in the collection whose field refers to
   the target ID, in the given collections, for example the collections
   before or after a transaction. The field may contain a single ID or a
   sequence of IDs."
  [collections collection-key field target-id]
  (get (reverse-index collections collection-key field) target-id []))

(defn referring-ids
  "Returns the IDs of the entities in the collection whose field refers to
   the target ID. The field may contain a single ID or a sequence of IDs."
  [collection-key field target-id]
  (referring-ids-in @*collections collection-key field target-id))
