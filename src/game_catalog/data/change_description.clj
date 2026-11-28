(ns game-catalog.data.change-description
  (:require [clojure.string :as str]
            [game-catalog.data.db :as db]))

;; Describes the changes between two database states for the user,
;; for example in commit messages. The configs are the collection configs
;; by collection key, as in game-catalog.data.collections/configs.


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
  "The entity's fields to describe: the columns with an entity key, except
   back references which are not stored, and then the other keys."
  [config old-entity new-entity]
  (let [columns (filter :column/entity-key (:columns config))
        ;; Back references are described by the changes of their forward references
        column-keys (set (map :column/entity-key columns))
        columns (remove :column/back-reference columns)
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
  "Returns the changes between the before and after collections as data.
   Only the stored fields are described, not back references. The values
   of reference fields are the labels of the target entities."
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
                                                (let [display (if target-collection
                                                                #(target-label configs before after target-collection %)
                                                                str)]
                                                  (field-change display field (get old-entity key) (get new-entity key)))))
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

(defn- subject [changes detail max-length]
  (->> changes
       (map #(str (entity-title % max-length) ": " (summary % detail max-length)))
       (str/join "; ")))

(defn- body-lines [changes]
  (mapcat (fn [{:keys [action fields] :as change}]
            (cons (str (entity-title change max-body-value-length)
                       (case action
                         :created ": created"
                         :deleted ": deleted"
                         :modified ":"))
                  (for [field fields]
                    (str "- " (field-description action field max-body-value-length)))))
          changes))

(defn commit-message
  "Returns a commit message which describes the changes for the user.
   Returns nil if there are no changes to describe.

   The subject line is the first of these which fits in 100 characters:
   each entity with its field changes, with only the field names, with only
   the number of fields, or only the number of entities.

   The body has all the changes. It is left out when the subject already has
   them: each entity has only one changed field, or it was created or deleted
   without any values, and no value was cut short. It is also left out if it
   would have more than 50 lines."
  [configs before after]
  (let [changes (entity-changes configs before after)]
    (when (seq changes)
      (let [subject-with (fn [detail]
                           (subject changes detail max-subject-value-length))
            subject-line (or (->> [:values :names :counts]
                                  (map subject-with)
                                  (filter #(<= (count %) max-subject-length))
                                  first)
                             (let [n (count changes)]
                               (str "Changed " n (if (= 1 n) " row" " rows"))))
            complete? (and (= subject-line (subject-with :values))
                           ;; No value was cut short
                           (= subject-line (subject changes :values max-body-value-length))
                           (every? (fn [{:keys [action fields]}]
                                     (if (= :modified action)
                                       (= 1 (count fields))
                                       (empty? fields)))
                                   changes))]
        (message subject-line (when-not complete?
                                (body-lines changes)))))))
