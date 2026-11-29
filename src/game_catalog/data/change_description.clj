(ns game-catalog.data.change-description
  (:require [clojure.string :as str]
            [game-catalog.data.db :as db]))

;; Describes the changes between two database states for the user,
;; for example in commit messages. The configs are the collection configs
;; by collection key, as in game-catalog.data.collections/configs.
;;
;; A link between two entities is stored on both sides, but it is described
;; once, in the same way whichever side was edited: "Linked X and Y".


;;;; Changes as data

(defn- blank? [value]
  (or (nil? value)
      (= "" value)
      (and (coll? value) (empty? value))))

(defn- not-blank-str [value]
  (let [s (str value)]
    (when-not (str/blank? s)
      s)))

(defn- entity-label [config entity]
  (let [label-fn (or (:reference-label config) :entity/id)]
    (not-blank-str (label-fn entity))))

(defn- entity-tooltip [config entity]
  (when-some [tooltip-fn (:reference-tooltip config)]
    (not-blank-str (tooltip-fn entity))))

(defn- target-label
  "The label of a reference's target: from after, or else before, or else the ID."
  [configs before after target-collection target-id]
  (if-some [target (or (get-in after [target-collection target-id])
                       (get-in before [target-collection target-id]))]
    (or (entity-label (get configs target-collection) target)
        "(no label)")
    (str target-id)))

(defn- fields
  "The entity's fields to describe: the columns with an entity key, and
   then the other keys."
  [config old-entity new-entity]
  (let [columns (filter :column/entity-key (:columns config))
        column-keys (set (map :column/entity-key columns))
        other-keys (->> (concat (keys old-entity) (keys new-entity))
                        (remove column-keys)
                        (remove #{:entity/id})
                        (distinct)
                        (sort))]
    (concat (for [column columns]
              {:key (:column/entity-key column)
               :name (:column/name column)
               :target-collection (:column/target-collection column)})
            (for [k other-keys]
              {:key k
               :name (subs (str k) 1)}))))

(defn- ->items [value]
  (cond
    (blank? value) []
    (sequential? value) (vec value)
    :else [value]))

(defn- reorder-change
  "A reference field's added and removed IDs are described as links,
   so only a change in the order of the other IDs is a field change."
  [{:keys [name]} old-value new-value]
  (let [old-items (->items old-value)
        new-items (->items new-value)]
    (when (not= (filter (set new-items) old-items)
                (filter (set old-items) new-items))
      {:name name
       :reordered? true})))

(defn- field-change [display {:keys [name]} old-value new-value]
  (cond
    (= old-value new-value)
    nil

    (or (sequential? old-value) (sequential? new-value))
    (let [old-items (->items old-value)
          new-items (->items new-value)
          added (remove (set old-items) new-items)
          removed (remove (set new-items) old-items)]
      (cond
        (or (seq added) (seq removed))
        (cond-> {:name name}
          (seq added) (assoc :added (mapv display added))
          (seq removed) (assoc :removed (mapv display removed)))

        (not= old-items new-items)
        {:name name
         :reordered? true}))

    (and (blank? old-value) (blank? new-value))
    nil

    :else
    {:name name
     :old (when-not (blank? old-value)
            (display old-value))
     :new (when-not (blank? new-value)
            (display new-value))}))

(defn entity-changes
  "Returns the changes between the before and after collections as data,
   except the links, which link-changes describes. The only change of
   a reference field is a change in the order of the IDs."
  [configs before after]
  (->> (db/changed-entities before after)
       (keep (fn [[collection-key entity-id]]
               (let [config (get configs collection-key)
                     old-entity (get-in before [collection-key entity-id])
                     new-entity (get-in after [collection-key entity-id])
                     action (cond
                              (nil? old-entity) :created
                              (nil? new-entity) :deleted
                              :else :modified)
                     ;; A modified entity is described with its old label,
                     ;; so that it can be found by its old name after a rename
                     described (or old-entity new-entity)
                     field-changes (->> (fields config old-entity new-entity)
                                        (keep (fn [{:keys [key target-collection] :as field}]
                                                (if target-collection
                                                  (reorder-change field (get old-entity key) (get new-entity key))
                                                  (field-change str field (get old-entity key) (get new-entity key)))))
                                        vec)]
                 (when (or (not= :modified action)
                           (seq field-changes))
                   {:collection-key collection-key
                    :entity-id entity-id
                    :entity-name (or (:entity-name config)
                                     (name collection-key))
                    :label (or (entity-label config described)
                               (when (= :modified action)
                                 (entity-label config new-entity)))
                    :tooltip (or (entity-tooltip config described)
                                 (when (= :modified action)
                                   (entity-tooltip config new-entity)))
                    :action action
                    :fields field-changes}))))
       (sort-by (juxt #(name (:collection-key %))
                      #(str/lower-case (or (:label %) ""))
                      :entity-id))
       vec))


;;;; Links

(defn- reference-columns [config]
  (filter :column/target-collection (:columns config)))

(defn- column-of [configs collection-key field]
  (->> (get-in configs [collection-key :columns])
       (keep-indexed (fn [index column]
                       (when (= field (:column/entity-key column))
                         (assoc column :index index))))
       first))

(defn- link-pairs
  "Returns the pairs of columns which links can be stored in, as sets of
   [collection-key field]. A column which is its own back reference makes
   a set of one."
  [configs]
  (set (for [[collection-key config] configs
             column (reference-columns config)]
         (hash-set [collection-key (:column/entity-key column)]
                   [(:column/target-collection column) (:column/back-reference column)]))))

(defn- ambiguous?
  "A link doesn't say which columns it is in, if the two collections are
   linked by more than one pair of columns, or if it links two different
   columns of the same collection."
  [configs [[collection-key-1 _ field-1] [collection-key-2 _ field-2]]]
  (let [collection-keys (hash-set collection-key-1 collection-key-2)]
    (or (and (= collection-key-1 collection-key-2)
             (not= field-1 field-2))
        (< 1 (count (filter #(= collection-keys (set (map first %)))
                            (link-pairs configs)))))))

(defn- describe-endpoint
  "Describes an entity which a link is stored in: with its label from before
   the change, as entity-changes describes it, or else from after the change.
   An entity which doesn't exist has its ID as its label."
  [configs before after [collection-key entity-id field]]
  (let [config (get configs collection-key)
        entity (or (get-in before [collection-key entity-id])
                   (get-in after [collection-key entity-id]))
        column (column-of configs collection-key field)]
    {:collection-key collection-key
     :entity-id entity-id
     :entity-name (or (:entity-name config)
                      (name collection-key))
     :label (if entity
              (or (entity-label config entity) "(no label)")
              (str entity-id))
     :tooltip (when entity
                (entity-tooltip config entity))
     :field-name (:column/name column)
     ::field field
     ::sort-key [(name collection-key)
                 (or (:index column) Integer/MAX_VALUE)
                 (str/lower-case (if entity (or (entity-label config entity) "") (str entity-id)))
                 (str entity-id)]}))

(defn link-changes
  "Returns the links which were added or removed between the before and
   after collections, each once though it is stored on both sides:
   [{:action :linked                  ; or :unlinked
     :entities [{:collection-key :games, :entity-id \"g1\", :entity-name \"Game\"
                 :label \"Portal 2\", :tooltip nil, :field-name \"Purchases\"}
                {:collection-key :purchases, ...}]
     :ambiguous? false}]               ; whether the text must name the columns
   The two entities are in a fixed order: by collection key, then by the
   column's position, then by label. The removed links come first, so that
   a replace reads \"Unlinked ..; Linked ..\"."
  [configs before after]
  (->> (for [[collection-key entity-id] (db/changed-entities before after)
             :let [config (get configs collection-key)
                   old-entity (get-in before [collection-key entity-id])
                   new-entity (get-in after [collection-key entity-id])]
             column (reference-columns config)
             :let [field (:column/entity-key column)
                   old-ids (->items (get old-entity field))
                   new-ids (->items (get new-entity field))]
             [action ids] [[:unlinked (remove (set new-ids) old-ids)]
                           [:linked (remove (set old-ids) new-ids)]]
             target-id ids]
         {:action action
          :entities (->> [[collection-key entity-id field]
                          [(:column/target-collection column) target-id (:column/back-reference column)]]
                         (map #(describe-endpoint configs before after %))
                         (sort-by ::sort-key)
                         vec)})
       ;; Both sides of a link give the same entities in the same order
       (distinct)
       (sort-by (fn [{:keys [action entities]}]
                  [(if (= :unlinked action) 0 1)
                   (mapv ::sort-key entities)]))
       (mapv (fn [{:keys [entities] :as link}]
               (assoc link
                 :ambiguous? (ambiguous? configs (map (juxt :collection-key :entity-id ::field) entities))
                 :entities (mapv #(dissoc % ::field ::sort-key) entities))))))


;;;; Commit messages

(def ^:private max-subject-length 100)
(def ^:private max-subject-value-length 40)
(def ^:private max-body-value-length 200)
(def ^:private max-body-lines 50)

(defn- clean
  "Makes the text fit on one line, and removes control characters, which
   the repository doesn't allow in commit messages."
  [s max-length]
  (let [s (-> (str s)
              (str/replace #"\p{Cntrl}" " ")
              (str/replace #"\s+" " ")
              (str/trim))]
    (if (< max-length (count s))
      (str (subs s 0 (dec max-length)) "…")
      s)))

(defn- quoted [s max-length]
  (str "\"" (clean s max-length) "\""))

(defn- entity-title [{:keys [entity-name label tooltip]} max-length]
  (str/join " " (cond-> [entity-name]
                  label (conj (quoted label max-length))
                  tooltip (conj (str "(" (clean tooltip max-length) ")")))))

(defn entity-description
  "Describes the entity for the user, for example: Game \"Portal 2\" (tooltip).
   An entity which doesn't exist is described by its ID."
  [configs collections collection-key entity-id]
  (let [config (get configs collection-key)
        entity-name (or (:entity-name config)
                        (name collection-key))]
    (if-some [entity (get-in collections [collection-key entity-id])]
      (entity-title {:entity-name entity-name
                     :label (entity-label config entity)
                     :tooltip (entity-tooltip config entity)}
                    max-body-value-length)
      (str entity-name " " (quoted entity-id max-body-value-length)))))

(defn quoted-label
  "Returns the entity's label in quotes, as the values of reference fields
   are shown. An entity which doesn't exist is shown as its ID."
  [configs collections collection-key entity-id]
  (quoted (target-label configs collections collections collection-key entity-id)
          max-body-value-length))

(defn message
  "Returns a commit message with the subject and the body lines. The body is
   left out if it has too many lines: the diff shows the changes anyway."
  [subject body-lines]
  (if (or (empty? body-lines)
          (< max-body-lines (count body-lines)))
    subject
    (str subject "\n\n" (str/join "\n" body-lines))))

(defn- quoted-list [values max-length]
  (str/join ", " (map #(quoted % max-length) values)))

(defn- field-description [action {:keys [name added removed reordered? old new]} max-length]
  (cond
    (or added removed)
    (str name " " (str/join ", " (cond-> []
                                   added (conj (str "added " (quoted-list added max-length)))
                                   removed (conj (str "removed " (quoted-list removed max-length))))))

    reordered?
    (str name " reordered")

    (= :deleted action)
    (str name " was " (quoted old max-length))

    (nil? old)
    (str name " set to " (quoted new max-length))

    (nil? new)
    (str name " cleared (was " (quoted old max-length) ")")

    :else
    (str name " changed from " (quoted old max-length) " to " (quoted new max-length))))

(defn- field-names [fields]
  (str "changed " (str/join ", " (map :name fields))))

(defn- field-count [fields]
  (let [n (count fields)]
    (str "changed " n (if (= 1 n) " field" " fields"))))

(defn- summary [{:keys [action fields] :as change} detail max-length]
  (case action
    :created "created"
    :deleted "deleted"
    :modified (case detail
                :values (if (= 1 (count fields))
                          (field-description action (first fields) max-length)
                          (field-names fields))
                :names (field-names fields)
                :counts (field-count fields))))

(defn- link-description [{:keys [action entities ambiguous?]} max-length]
  (str (case action
         :linked "Linked "
         :unlinked "Unlinked ")
       (str/join " and " (map #(entity-title % max-length) entities))
       (when ambiguous?
         (str " (" (str/join " / " (distinct (keep :field-name entities))) ")"))))

(defn- link-count [links]
  (let [counted (fn [n verb]
                  (str n (if (= 1 n) " link " " links ") verb))
        removed (count (filter #(= :unlinked (:action %)) links))
        added (count (filter #(= :linked (:action %)) links))]
    (str/join ", " (cond-> []
                     (pos? removed) (conj (counted removed "removed"))
                     (pos? added) (conj (counted added "added"))))))

(defn- subject [changes links detail max-length]
  (->> (concat (map #(str (entity-title % max-length) ": " (summary % detail max-length)) changes)
               (if (= :values detail)
                 (map #(link-description % max-length) links)
                 (when (seq links)
                   [(link-count links)])))
       (str/join "; ")))

(defn- body-lines [changes links]
  (concat (mapcat (fn [{:keys [action fields] :as change}]
                    (cons (str (entity-title change max-body-value-length)
                               (case action
                                 :created ": created"
                                 :deleted ": deleted"
                                 :modified ":"))
                          (for [field fields]
                            (str "- " (field-description action field max-body-value-length)))))
                  changes)
          (map #(link-description % max-body-value-length) links)))

(defn- row-count [changes links]
  (count (distinct (concat (map (juxt :collection-key :entity-id) changes)
                           (for [link links
                                 entity (:entities link)]
                             ((juxt :collection-key :entity-id) entity))))))

(defn commit-message
  "Returns a commit message which describes the changes for the user.
   Returns nil if there are no changes to describe.

   The subject line is the first of these which fits in 100 characters:
   each entity with its field changes and each link, with only the field
   names and the number of links, with only the number of fields and links,
   or only the number of entities.

   The body has all the changes. It is left out when the subject already has
   them: each entity has only one changed field, or it was created or deleted
   without any values, and no value was cut short. It is also left out if it
   would have more than 50 lines."
  [configs before after]
  (let [changes (entity-changes configs before after)
        links (link-changes configs before after)]
    (when (or (seq changes) (seq links))
      (let [subject-with (fn [detail]
                           (subject changes links detail max-subject-value-length))
            subject-line (or (->> [:values :names :counts]
                                  (map subject-with)
                                  (filter #(<= (count %) max-subject-length))
                                  first)
                             (let [n (row-count changes links)]
                               (str "Changed " n (if (= 1 n) " row" " rows"))))
            complete? (and (= subject-line (subject-with :values))
                           ;; No value was cut short
                           (= subject-line (subject changes links :values max-body-value-length))
                           (every? (fn [{:keys [action fields]}]
                                     (if (= :modified action)
                                       (= 1 (count fields))
                                       (empty? fields)))
                                   changes))]
        (message subject-line (when-not complete?
                                (body-lines changes links)))))))
