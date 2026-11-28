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

;; The files also have the back references, though they are not stored in
;; memory, so that the diffs show everything that changed. For example adding
;; a game to a purchase also changes the game's file.

(defn back-reference-fields
  "Returns the back reference columns of the configs, sorted:
   [{:collection-key :games              ; the entities whose files have the field
     :field :game/purchases              ; the back reference column's entity key
     :source-collection :purchases       ; the entities which refer to them
     :source-field :purchase/base-games  ; the forward reference field
     :single? false}]                    ; whether the forward field has only one ID"
  [configs]
  (->> (for [[collection-key config] configs
             column (:columns config)
             :when (:column/back-reference column)
             :let [source-collection (:column/target-collection column)
                   source-field (:column/back-reference column)
                   source-column (->> (get-in configs [source-collection :columns])
                                      (filter #(= source-field (:column/entity-key %)))
                                      first)]]
         (do
           (when (= collection-key source-collection)
             (throw (ex-info (str "Back references within a collection are not supported: " (:column/entity-key column))
                             {:collection-key collection-key, :field (:column/entity-key column)})))
           {:collection-key collection-key
            :field (:column/entity-key column)
            :source-collection source-collection
            :source-field source-field
            :single? (false? (:column/multiple? source-column))}))
       (sort-by (juxt :collection-key :field))
       vec))

(defn entity-path [collection-key entity-id]
  (str (name collection-key) "/" entity-id ".json"))

(defn- with-back-references [back-reference-fields collections collection-key entity]
  (reduce (fn [entity {:keys [field source-collection source-field]}]
            (assoc entity field (->> (db/referring-ids-in collections source-collection source-field (:entity/id entity))
                                     (sort)
                                     (vec))))
          entity
          (filter #(= collection-key (:collection-key %)) back-reference-fields)))

(defn entity->file
  "Returns the content of the entity's file: its fields, and its back
   reference fields as lists of IDs sorted by ID. The collections are the
   state of the whole database, which has the back references."
  [configs collections collection-key entity]
  (json/write-value-as-pretty-string
    (with-back-references (back-reference-fields configs) collections collection-key entity)))

(defn file->entity
  "Returns [collection-key entity] for the file. The entity is as it is in
   the file, with the back reference fields; reconcile removes them."
  [path content]
  (let [[_ dir] (re-matches #"([^/]+)/[^/]+" path)]
    (when-not dir
      (throw (ex-info (str "Not an entity path: " (pr-str path)) {:path path})))
    [(keyword dir) (json/read-value content)]))

(defn collections->files
  "Returns {path content} for all entities in the collections."
  [configs collections]
  (let [fields (back-reference-fields configs)]
    (into {} (for [[collection-key entities] collections
                   [entity-id entity] entities]
               [(entity-path collection-key entity-id)
                (json/write-value-as-pretty-string
                  (with-back-references fields collections collection-key entity))]))))

(defn- ->ids [value]
  (cond
    (nil? value) []
    (sequential? value) (remove nil? value)
    (= "" value) []
    :else [value]))

(defn- affected-entities
  "The changed entities, and the old and new targets of their reference fields,
   because the targets' files have the back references."
  [configs before after]
  (let [changed (db/changed-entities before after)
        fields-by-source (group-by :source-collection (back-reference-fields configs))]
    (into changed
          (for [[collection-key entity-id] changed
                {:keys [source-field] :as field} (get fields-by-source collection-key)
                entity [(get-in before [collection-key entity-id])
                        (get-in after [collection-key entity-id])]
                target-id (->ids (get entity source-field))]
            [(:collection-key field) target-id]))))

(defn file-changes
  "Returns {path content} for the files which differ between the before and
   after collections. The content is nil for deleted files."
  [configs before after]
  (->> (affected-entities configs before after)
       (keep (fn [[collection-key entity-id]]
               (let [old-content (some->> (get-in before [collection-key entity-id])
                                          (entity->file configs before collection-key))
                     new-content (some->> (get-in after [collection-key entity-id])
                                          (entity->file configs after collection-key))]
                 (when (not= old-content new-content)
                   [(entity-path collection-key entity-id) new-content]))))
       (into {})))


;;;; Reconcile

(defn reconcile
  "Makes the forward reference fields and the back reference fields agree,
   so that a link which exists in at least one direction exists in both.
   The file collections have the entities as they are in the files.

   Returns {:collections .. :fixes [..]}, where the collections are for the
   database, without back reference fields, and each fix is a map with :fix
   and the entities and field. The fixes are:
   - :added-forward-reference: a back reference lists the source, but the
     source's field doesn't refer to the target. The ID is added to the end
     of the source's field.
   - :added-back-reference: the source refers to the target, but the target's
     back reference doesn't list it. Only the target's file changes.
   - :removed-missing-reference: a back reference lists an entity which
     doesn't exist. Only the file changes.
   - :conflict: a back reference lists the source, but the source's single
     reference field refers to another target. The source's field wins."
  [configs file-collections]
  (let [fields (back-reference-fields configs)
        fields-by-collection (group-by :collection-key fields)
        collections (reduce (fn [collections [collection-key entities]]
                              (let [back-reference-keys (map :field (get fields-by-collection collection-key))]
                                (assoc collections collection-key
                                                   (update-vals entities #(apply dissoc % back-reference-keys)))))
                            file-collections
                            file-collections)
        ;; The back references in the files: add the missing forward references
        [collections fixes]
        (reduce (fn [[collections fixes] [{:keys [collection-key field source-collection source-field single?]} target-id source-id]]
                  (let [source (get-in collections [source-collection source-id])
                        value (get source source-field)
                        fix {:entity [collection-key target-id]
                             :field field
                             :source [source-collection source-id]
                             :source-field source-field}]
                    (cond
                      (nil? source)
                      [collections (conj fixes (assoc fix :fix :removed-missing-reference))]

                      (some #{target-id} (->ids value))
                      [collections fixes]

                      (and single? (seq (->ids value)))
                      [collections (conj fixes (assoc fix :fix :conflict, :kept-target-id value))]

                      :else
                      [(assoc-in collections [source-collection source-id source-field]
                                 (if single?
                                   target-id
                                   (conj (vec (->ids value)) target-id)))
                       (conj fixes (assoc fix :fix :added-forward-reference))])))
                [collections []]
                (for [{:keys [collection-key field] :as back-reference} fields
                      [target-id target] (sort-by key (get file-collections collection-key))
                      source-id (->ids (get target field))]
                  [back-reference target-id source-id]))
        ;; The forward references: add the missing back references
        fixes (into fixes
                    (for [{:keys [collection-key field source-collection source-field]} fields
                          [source-id source] (sort-by key (get collections source-collection))
                          target-id (distinct (->ids (get source source-field)))
                          :let [target (get-in file-collections [collection-key target-id])]
                          :when (and (some? target)
                                     (not (some #{source-id} (->ids (get target field)))))]
                      {:fix :added-back-reference
                       :entity [collection-key target-id]
                       :field field
                       :source [source-collection source-id]
                       :source-field source-field}))]
    {:collections collections
     :fixes fixes}))

(defn- column-name [configs collection-key field]
  (or (->> (get-in configs [collection-key :columns])
           (filter #(= field (:column/entity-key %)))
           (map :column/name)
           first)
      (subs (str field) 1)))

(defn- describe-fix [configs collections {:keys [fix entity field source source-field kept-target-id]}]
  (let [[collection-key target-id] entity
        [source-collection source-id] source
        describe #(change-description/entity-description configs collections %1 %2)
        label #(change-description/quoted-label configs collections %1 %2)]
    (case fix
      :added-forward-reference
      (str (describe source-collection source-id) ": " (column-name configs source-collection source-field)
           " added " (label collection-key target-id)
           " (it was in " (describe collection-key target-id) ": " (column-name configs collection-key field) ")")

      :added-back-reference
      (str (describe collection-key target-id) ": " (column-name configs collection-key field)
           " added " (label source-collection source-id)
           " (it was in " (describe source-collection source-id) ": " (column-name configs source-collection source-field) ")")

      :removed-missing-reference
      (str (describe collection-key target-id) ": " (column-name configs collection-key field)
           " removed " (label source-collection source-id) ", which doesn't exist")

      :conflict
      (str (describe collection-key target-id) ": " (column-name configs collection-key field)
           " removed " (label source-collection source-id)
           " (its " (column-name configs source-collection source-field)
           " is " (label collection-key kept-target-id) ")"))))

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
  (let [changes (file-changes configs before after)]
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
        changes (->> (collections->files configs collections)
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

(mount/defstate loader
  :start (load-database! repository {:configs collections/configs
                                     :ignored-paths (import-file-paths env/data-repository env/import-directory)
                                     :import #(import-baserow-export env/import-directory)}))

;; After the loader, so that loading the database doesn't commit anything
(mount/defstate commit-hook
  :start (db/set-commit-hook! (fn [before after opts]
                                (commit-changes! repository collections/configs before after opts)))
  :stop (db/set-commit-hook! nil))
