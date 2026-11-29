(ns game-catalog.data.persistence
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [game-catalog.data.baserow :as baserow]
            [game-catalog.data.catalog :as catalog]
            [game-catalog.data.change-description :as change-description]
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
  "Returns the content of the entity's file."
  [entity]
  (json/write-value-as-pretty-string entity))

(defn file->entity
  "Returns [collection-key entity] for the file."
  [path content]
  (let [[_ dir] (re-matches #"([^/]+)/[^/]+" path)]
    (when-not dir
      (throw (ex-info (str "Not an entity path: " (pr-str path)) {:path path})))
    [(keyword dir) (json/read-value content)]))

(defn collections->files
  "Returns {path content} for all entities in the collections."
  [collections]
  (into {} (for [[collection-key entities] collections
                 [entity-id entity] entities]
             [(entity-path collection-key entity-id)
              (entity->file entity)])))

(defn file-changes
  "Returns {path content} for the files which differ between the before and
   after collections. The content is nil for deleted files."
  [before after]
  (->> (db/changed-entities before after)
       (keep (fn [[collection-key entity-id]]
               (let [old-content (some-> (get-in before [collection-key entity-id]) entity->file)
                     new-content (some-> (get-in after [collection-key entity-id]) entity->file)]
                 (when (not= old-content new-content)
                   [(entity-path collection-key entity-id) new-content]))))
       (into {})))


;;;; Reconcile

(defn- old-format->ids
  "Single-valued references were stored as an ID or null."
  [value]
  (cond
    (nil? value) []
    (sequential? value) (vec value)
    :else [value]))

(defn- normalize-reference-fields
  "Converts the reference fields to lists of IDs. A field which isn't in
   the files yet, for example of a new column, is empty."
  [fields collections]
  (reduce (fn [collections {:keys [collection-key field]}]
            (update collections collection-key update-vals #(update % field old-format->ids)))
          collections
          fields))

(defn reconcile
  "Makes the two sides of each link agree, so that a link which is listed
   on at least one side is listed on both. References to entities which
   don't exist are kept, so that the user can recover them manually.

   Returns {:collections .. :fixes [..]}, where each fix is a map with :fix
   and the entities and fields. The only fix is :added-back-reference:
   the :source entity's :source-field refers to the :entity, but the
   :entity's back reference :field doesn't list the source. The source's
   ID is added to the end of the field."
  [configs file-collections]
  (let [fields (db/back-reference-fields configs)
        collections (normalize-reference-fields fields file-collections)
        fixes (for [{:keys [collection-key field target-collection back-reference-field]} fields
                    [source-id source] (sort-by key (get collections collection-key))
                    target-id (distinct (get source field))
                    :let [target (get-in collections [target-collection target-id])]
                    :when (and (some? target)
                               (not (some #{source-id} (get target back-reference-field))))]
                {:fix :added-back-reference
                 :entity [target-collection target-id]
                 :field back-reference-field
                 :source [collection-key source-id]
                 :source-field field})
        collections (reduce (fn [collections {:keys [entity field source]}]
                              (update-in collections (conj entity field) (fnil conj []) (second source)))
                            collections
                            fixes)]
    {:collections collections
     :fixes (vec fixes)}))

(defn- column-name [configs collection-key field]
  (or (->> (get-in configs [collection-key :columns])
           (filter #(= field (:column/entity-key %)))
           (map :column/name)
           first)
      (subs (str field) 1)))

(defn- describe-fix [configs collections {:keys [fix entity field source source-field]}]
  (let [[collection-key target-id] entity
        [source-collection source-id] source
        describe #(change-description/entity-description configs collections %1 %2)
        label #(change-description/quoted-label configs collections %1 %2)]
    (case fix
      :added-back-reference
      (str (describe collection-key target-id) ": " (column-name configs collection-key field)
           " added " (label source-collection source-id)
           " (it was in " (describe source-collection source-id) ": " (column-name configs source-collection source-field) ")"))))

(defn recovery-message
  "Returns the commit message for the files which reconcile changed."
  [configs {:keys [collections fixes]} changes]
  (let [file-count (count changes)
        files (if (= 1 file-count) " file" " files")]
    (if (empty? fixes)
      (str "Rewrote " file-count files " in the current format")
      (let [descriptions (map #(describe-fix configs collections %) fixes)]
        (if (= 1 (count fixes))
          (str "Data recovery: " (first descriptions))
          (change-description/message (str "Data recovery: " (count fixes) " fixes in " file-count files)
                                      descriptions))))))


;;;; Commits

(defn commit-changes!
  "Commits the file changes between the before and after collections.
   The commit message is (:message opts), or else it describes the changes
   using the collection configs. Returns the commit ID, or nil if no files changed."
  [repo configs before after opts]
  (let [changes (file-changes before after)]
    (when (seq changes)
      (let [message (or (:message opts)
                        (change-description/commit-message configs before after)
                        ;; The files changed, but not in a way that can be described for the user
                        (str "Changed " (str/join ", " (sort (keys changes)))))
            commit-id (repository/commit! repo {:changes changes
                                                :message message
                                                :author app-author})]
        (log/info "Committed" commit-id (pr-str message))
        commit-id))))

;;;; Startup

(defn files->collections
  "Converts the repository's files to collections, with the entities as they
   are in the files. Throws if a file doesn't belong to one of the collections,
   or its name is not the entity ID."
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
   4. loads the files to the database, after reconciling the references,
      and commits the files which reconciling changed"
  [repo {:keys [configs ignored-paths import]}]
  (run! #(repository/ignore-file! repo %) ignored-paths)
  (when-some [commit-id (repository/commit-uncommitted! repo {:message "Recovered uncommitted changes"
                                                              :author app-author})]
    (log/warn "Committed uncommitted changes as" commit-id))
  (when (empty? (repository/log repo {:limit 1}))
    (let [{:keys [message collections]} (import)]
      (commit-changes! repo configs {} collections {:message message})))
  (let [files (repository/read-files repo)
        {:keys [collections] :as reconciled} (reconcile configs (files->collections (keys configs) files))
        changes (->> (collections->files collections)
                     (remove (fn [[path content]]
                               (= content (get files path))))
                     (into {}))]
    (when (seq changes)
      (let [message (recovery-message configs reconciled changes)
            commit-id (repository/commit! repo {:changes changes
                                                :message message
                                                :author app-author})]
        (log/warn "Committed" commit-id (pr-str message))))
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

(mount/defstate back-references
  :start (db/set-back-reference-fields! (db/back-reference-fields collections/configs))
  :stop (db/set-back-reference-fields! []))

(mount/defstate loader
  :start (load-database! repository {:configs collections/configs
                                     :ignored-paths (import-file-paths env/data-repository env/import-directory)
                                     :import #(import-baserow-export env/import-directory)}))

;; After the loader, so that loading the database doesn't commit anything
(mount/defstate commit-hook
  :start (db/set-commit-hook! (fn [before after opts]
                                (commit-changes! repository collections/configs before after opts)))
  :stop (db/set-commit-hook! nil))
