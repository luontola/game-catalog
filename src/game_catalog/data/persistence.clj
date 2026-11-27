(ns game-catalog.data.persistence
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [game-catalog.data.db :as db]
            [game-catalog.data.repository :as repository]
            [game-catalog.infra.json :as json]
            [mount.core :as mount]))

;; Saves every database transaction as a commit in the repository.
;; Each entity is a JSON file in "<collection>/<entity-id>.json".

(def app-author {:name "Game Catalog"
                 :email "game-catalog@localhost"})


;;;; Files

(defn entity-path [collection-key entity-id]
  (str (name collection-key) "/" entity-id ".json"))

(defn entity->file
  "Returns the content of the entity's file. The collections are the state
   of the whole database, because a file may also depend on other entities."
  [_collections _collection-key entity]
  (json/write-value-as-pretty-string entity))

(defn file->entity
  "Returns [collection-key entity] for the file."
  [path content]
  (let [[_ dir] (re-matches #"([^/]+)/[^/]+" path)]
    (when-not dir
      (throw (ex-info (str "Not an entity path: " (pr-str path)) {:path path})))
    [(keyword dir) (json/read-value content)]))

(defn affected-entities
  "Returns [collection-key entity-id] of the entities whose files may differ
   between the before and after collections."
  [before after]
  (set (for [collection-key (into (set (keys before)) (keys after))
             :let [old-collection (get before collection-key)
                   new-collection (get after collection-key)]
             :when (not (identical? old-collection new-collection))
             entity-id (into (set (keys old-collection)) (keys new-collection))
             :when (not (identical? (get old-collection entity-id)
                                    (get new-collection entity-id)))]
         [collection-key entity-id])))

(defn file-changes
  "Returns {path content} for the files which differ between the before and
   after collections. The content is nil for deleted files."
  [before after]
  (->> (affected-entities before after)
       (keep (fn [[collection-key entity-id]]
               (let [old-content (some->> (get-in before [collection-key entity-id])
                                          (entity->file before collection-key))
                     new-content (some->> (get-in after [collection-key entity-id])
                                          (entity->file after collection-key))]
                 (when (not= old-content new-content)
                   [(entity-path collection-key entity-id) new-content]))))
       (into {})))


;;;; Commits

(defn- commit-message [changes]
  ;; TODO: a user-friendly description of the changes (step 5 of the plan)
  (str "Changed " (str/join ", " (sort (keys changes)))))

(defn commit-changes!
  "Commits the file changes between the before and after collections.
   The commit message is (:message opts), or else it describes the changes.
   Returns the commit ID, or nil if no files changed."
  [repo before after opts]
  (let [changes (file-changes before after)]
    (when (seq changes)
      (let [message (or (:message opts) (commit-message changes))
            commit-id (repository/commit! repo {:changes changes
                                                :message message
                                                :author app-author})]
        (log/info "Committed" commit-id (pr-str message))
        commit-id))))

(mount/defstate repository
  ;; TODO: open the git repository (step 7 of the plan); until then, the tests set this
  :start (do (log/warn "No data repository: the changes are not saved")
             nil))

(mount/defstate commit-hook
  :start (when-some [repo repository]
           (db/set-commit-hook! (fn [before after opts]
                                  (commit-changes! repo before after opts))))
  :stop (db/set-commit-hook! nil))
