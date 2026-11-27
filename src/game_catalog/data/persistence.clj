(ns game-catalog.data.persistence
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [game-catalog.data.baserow :as baserow]
            [game-catalog.data.catalog :as catalog]
            [game-catalog.data.collections :as collections]
            [game-catalog.data.db :as db]
            [game-catalog.data.repository :as repository]
            [game-catalog.data.repository.git :as git]
            [game-catalog.infra.env :as env]
            [game-catalog.infra.json :as json]
            [mount.core :as mount])
  (:import (java.io File)))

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

;;;; Startup

(defn files->collections
  "Converts the repository's files to collections. Throws if a file doesn't
   belong to one of the collections, or its name is not the entity ID."
  [collection-keys files]
  (reduce (fn [collections [path content]]
            (let [[collection-key entity] (file->entity path content)]
              (when-not (contains? collections collection-key)
                (throw (ex-info (str "Unknown collection: " (pr-str path))
                                {:path path})))
              (when-not (= path (entity-path collection-key (:entity/id entity)))
                (throw (ex-info (str "The file name is not the entity ID: " (pr-str path) " has the ID " (pr-str (:entity/id entity)))
                                {:path path, :entity-id (:entity/id entity)})))
              (assoc-in collections [collection-key (:entity/id entity)] entity)))
          (zipmap collection-keys (repeat {}))
          files))

(defn load-database!
  "Loads the database from the repository:
   1. ignores the files at ignored-paths, so that they are not committed
   2. commits the changes which a crash left uncommitted
   3. if the repository has no commits, commits the collections from (import),
      which returns {:message .. :collections ..}
   4. loads the files to the database"
  [repo {:keys [collection-keys ignored-paths import]}]
  (run! #(repository/ignore-file! repo %) ignored-paths)
  (when-some [commit-id (repository/commit-uncommitted! repo {:message "Recovered uncommitted changes"
                                                              :author app-author})]
    (log/warn "Committed uncommitted changes as" commit-id))
  (when (empty? (repository/log repo {:limit 1}))
    (let [{:keys [message collections]} (import)]
      (commit-changes! repo {} collections {:message message})))
  ;; TODO: reconcile the back-references (step 6 of the plan)
  (let [collections (files->collections collection-keys (repository/read-files repo))]
    (doseq [[collection-key entities] collections]
      (db/init-collection! collection-key (vals entities)))
    (log/info "Loaded" (->> collections
                            (map (fn [[collection-key entities]]
                                   (str (count entities) " " (name collection-key))))
                            (sort)
                            (str/join ", ")))))

(defn relative-path
  "Returns the file's path relative to the directory, with \"/\" as separator,
   or nil if the file is not inside the directory."
  [^File dir ^File file]
  (let [dir (.toPath (.getCanonicalFile dir))
        file (.toPath (.getCanonicalFile file))]
    (when (and (.startsWith file dir)
               (not= file dir))
      (str/join "/" (map str (.relativize dir file))))))

(defn import-file-paths
  "Returns the repository paths of the Baserow export files in the import
   directory, if it's inside the repository directory."
  [repository-dir import-dir]
  (->> (baserow/export-files import-dir)
       (keep #(relative-path (File. (str repository-dir)) %))))

(defn import-baserow-export [import-dir]
  (let [file (baserow/find-export-file import-dir)
        _ (log/info "Importing" (str file))
        ;; The catalog's keys are the collection keys
        catalog (catalog/read-catalog (baserow/read-export file))]
    {:message (str "Imported from Baserow export " (.getName file))
     :collections (update-vals catalog (fn [entities]
                                         (->> entities
                                              (map (juxt :entity/id identity))
                                              (into {}))))}))

(mount/defstate repository
  :start (do (log/info "Data repository:" (str (.getAbsoluteFile (File. ^String env/data-repository))))
             (git/open-repository env/data-repository)))

(mount/defstate loader
  :start (load-database! repository {:collection-keys (keys collections/configs)
                                     :ignored-paths (import-file-paths env/data-repository env/import-directory)
                                     :import #(import-baserow-export env/import-directory)}))

;; After the loader, so that loading the database doesn't commit anything
(mount/defstate commit-hook
  :start (db/set-commit-hook! (fn [before after opts]
                                (commit-changes! repository before after opts)))
  :stop (db/set-commit-hook! nil))
