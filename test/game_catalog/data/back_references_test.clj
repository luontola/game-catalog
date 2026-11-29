(ns game-catalog.data.back-references-test
  (:require [clojure.string :as str]
            [clojure.test :refer :all]
            [game-catalog.data.db :as db]
            [game-catalog.data.persistence :as persistence]
            [game-catalog.data.repository :as repository]
            [game-catalog.testing.fake-repository :as fake]
            [game-catalog.testing.util :refer [thrown-with-msg?]]
            [mount.core :as mount])
  (:import (java.util Random)))

;; Things and widgets are linked in two ways. Each link is stored on both sides.
(def configs
  {:things {:collection-key :things
            :entity-name "Thing"
            :reference-label :thing/name
            :columns [{:column/name "Name"
                       :column/entity-key :thing/name}
                      {:column/name "Widgets"
                       :column/entity-key :thing/widgets
                       :column/target-collection :widgets
                       :column/back-reference :widget/things}
                      {:column/name "Main Widget"
                       :column/entity-key :thing/main-widget
                       :column/target-collection :widgets
                       :column/back-reference :widget/main-things}]}
   :widgets {:collection-key :widgets
             :entity-name "Widget"
             :reference-label :widget/name
             :columns [{:column/name "Name"
                        :column/entity-key :widget/name}
                       {:column/name "Things"
                        :column/entity-key :widget/things
                        :column/target-collection :things
                        :column/back-reference :thing/widgets}
                       {:column/name "Main Things"
                        :column/entity-key :widget/main-things
                        :column/target-collection :things
                        :column/back-reference :thing/main-widget}]}})

(def fields (db/back-reference-fields configs))

(defn- by-id [& entities]
  (into {} (map (juxt :entity/id identity)) entities))

(def collections
  {:things (by-id {:entity/id "t1", :thing/name "Foo", :thing/widgets ["w2" "w1"], :thing/main-widget ["w1"]}
                  {:entity/id "t2", :thing/name "Bar", :thing/widgets ["w1"], :thing/main-widget []})
   :widgets (by-id {:entity/id "w1", :widget/name "Gazonk", :widget/things ["t1" "t2"], :widget/main-things ["t1"]}
                   {:entity/id "w2", :widget/name "Qux", :widget/things ["t1"], :widget/main-things []}
                   {:entity/id "w3", :widget/name "Quux", :widget/things [], :widget/main-things []})})

(defn- db-fixture [f]
  (mount/start #'db/*collections)
  (db/set-back-reference-fields! fields)
  (try
    (reset! db/*collections collections)
    (f)
    (finally
      (db/set-back-reference-fields! [])
      (mount/stop))))

(use-fixtures :each db-fixture)

(defn- save! [collection-key entity]
  (db/transact! #(db/save! collection-key entity)))

(defn- delete! [collection-key entity-id]
  (db/transact! #(db/delete! collection-key entity-id)))

(defn- widget-links [widget-id]
  (select-keys (db/get-by-id :widgets widget-id) [:widget/things :widget/main-things]))

(defn- thing-links [thing-id]
  (select-keys (db/get-by-id :things thing-id) [:thing/widgets :thing/main-widget]))

(deftest back-reference-fields-test
  (is (= [{:collection-key :things
           :field :thing/main-widget
           :target-collection :widgets
           :back-reference-field :widget/main-things}
          {:collection-key :things
           :field :thing/widgets
           :target-collection :widgets
           :back-reference-field :widget/things}
          {:collection-key :widgets
           :field :widget/main-things
           :target-collection :things
           :back-reference-field :thing/main-widget}
          {:collection-key :widgets
           :field :widget/things
           :target-collection :things
           :back-reference-field :thing/widgets}]
         fields))

  (testing "the two sides of a link must name each other, so that they can be kept in sync:"
    (let [update-column (fn [collection-key field f & args]
                          (update-in configs [collection-key :columns]
                                     (fn [columns]
                                       (mapv #(if (= field (:column/entity-key %))
                                                (apply f % args)
                                                %)
                                             columns))))]
      (testing "no back reference column"
        (is (thrown-with-msg? Exception #"Invalid reference columns:\n\[:things :thing/main-widget\] has no back reference column"
                              (db/back-reference-fields (update-column :things :thing/main-widget dissoc :column/back-reference)))))

      (testing "the back reference column doesn't exist"
        (is (thrown-with-msg? Exception #"\[:things :thing/main-widget\] has a back reference column which doesn't exist: \[:widgets :widget/foo\]"
                              (db/back-reference-fields (update-column :things :thing/main-widget assoc :column/back-reference :widget/foo)))))

      (testing "the back reference column doesn't refer back to it"
        (is (thrown-with-msg? Exception #"\[:things :thing/main-widget\] has a back reference column which doesn't refer back to it: \[:widgets :widget/things\]"
                              (db/back-reference-fields (update-column :things :thing/main-widget assoc :column/back-reference :widget/things))))))))


;;;; Sync

(deftest save!-test
  (testing "adding a reference adds the entity to the end of the other side"
    (save! :things (assoc (db/get-by-id :things "t2") :thing/widgets ["w1" "w2"]))
    (is (= ["t1" "t2"] (:widget/things (db/get-by-id :widgets "w2")))))

  (testing "removing a reference removes the entity from the other side"
    (save! :things (assoc (db/get-by-id :things "t1") :thing/widgets ["w1"]))
    (is (= ["t2"] (:widget/things (db/get-by-id :widgets "w2")))))

  (testing "the links can be edited from both sides"
    (save! :widgets (assoc (db/get-by-id :widgets "w3") :widget/things ["t2" "t1"]))
    (is (= ["w1" "w2" "w3"] (:thing/widgets (db/get-by-id :things "t2"))))
    (is (= ["w1" "w3"] (:thing/widgets (db/get-by-id :things "t1"))))

    (save! :widgets (assoc (db/get-by-id :widgets "w1") :widget/things ["t2"]))
    (is (= ["w3"] (:thing/widgets (db/get-by-id :things "t1")))))

  (testing "a new entity's reference fields are empty"
    (save! :widgets {:entity/id "w4", :widget/name "New"})
    (is (= {:widget/things [], :widget/main-things []} (widget-links "w4"))))

  (testing "a new entity which refers to others"
    (save! :things {:entity/id "t3", :thing/widgets ["w4" "w1"], :thing/main-widget ["w4"]})
    (is (= {:widget/things ["t3"], :widget/main-things ["t3"]} (widget-links "w4")))
    (is (= ["t2" "t3"] (:widget/things (db/get-by-id :widgets "w1")))))

  (testing "a reference to an entity which doesn't exist is kept, and changes nothing else"
    (let [before @db/*collections]
      (save! :things (assoc (db/get-by-id :things "t3") :thing/widgets ["w4" "w1" "w404"]))
      (is (= ["w4" "w1" "w404"] (:thing/widgets (db/get-by-id :things "t3"))))
      (is (= (:widgets before) (:widgets @db/*collections)))))

  (testing "a reference field must be a list of IDs, so that an ID is not read as characters"
    (is (thrown-with-msg? Exception #"The reference field :thing/main-widget of :things t1 must be a list of IDs: \"w3\""
                          (save! :things (assoc (db/get-by-id :things "t1") :thing/main-widget "w3")))))

  (testing "saving without a reference field keeps its links"
    (save! :widgets {:entity/id "w1", :widget/name "Renamed"})
    (is (= {:entity/id "w1"
            :widget/name "Renamed"
            :widget/things ["t2" "t3"]
            :widget/main-things ["t1"]}
           (db/get-by-id :widgets "w1")))))

(deftest delete!-test
  (testing "deleting an entity removes it from the other side of its links"
    (delete! :things "t1")
    (is (= {:widget/things ["t2"], :widget/main-things []} (widget-links "w1")))
    (is (= {:widget/things [], :widget/main-things []} (widget-links "w2"))))

  (testing "in both directions"
    (save! :things (assoc (db/get-by-id :things "t2") :thing/widgets ["w2" "w1" "w3"]))
    (delete! :widgets "w1")
    (is (= {:thing/widgets ["w2" "w3"], :thing/main-widget []} (thing-links "t2"))))

  (testing "references to entities which don't exist are kept"
    (save! :things {:entity/id "t3", :thing/widgets ["w404" "w2"]})
    (delete! :widgets "w2")
    (is (= {:entity/id "t3", :thing/widgets ["w404"], :thing/main-widget []}
           (db/get-by-id :things "t3"))))

  (testing "deleting an entity which doesn't exist changes nothing"
    (let [before @db/*collections]
      (delete! :things "t404")
      (is (identical? before @db/*collections))))

  (testing "a transaction rolls back the references too"
    (let [before @db/*collections]
      (is (thrown? Exception
                   (db/transact! (fn []
                                   (db/delete! :widgets "w3")
                                   (throw (Exception. "rollback"))))))
      (is (identical? before @db/*collections)))))

(deftest self-reference-test
  (testing "two columns in the same collection"
    (let [nodes-configs {:nodes {:columns [{:column/entity-key :node/parent
                                            :column/target-collection :nodes
                                            :column/back-reference :node/children}
                                           {:column/entity-key :node/children
                                            :column/target-collection :nodes
                                            :column/back-reference :node/parent}]}}]
      (db/set-back-reference-fields! (db/back-reference-fields nodes-configs))
      (reset! db/*collections {})
      (save! :nodes {:entity/id "n1"})
      (save! :nodes {:entity/id "n2", :node/parent ["n1"]})
      (save! :nodes (assoc (db/get-by-id :nodes "n1") :node/parent ["n1"]))
      (is (= {"n1" {:entity/id "n1", :node/parent ["n1"], :node/children ["n2" "n1"]}
              "n2" {:entity/id "n2", :node/parent ["n1"], :node/children []}}
             (:nodes @db/*collections)))

      (save! :nodes {:entity/id "n3", :node/children ["n2"]})
      (is (= ["n1" "n3"] (:node/parent (db/get-by-id :nodes "n2"))))

      (delete! :nodes "n1")
      (is (= {"n2" {:entity/id "n2", :node/parent ["n3"], :node/children []}
              "n3" {:entity/id "n3", :node/parent [], :node/children ["n2"]}}
             (:nodes @db/*collections)))))

  (testing "a column which is its own back reference column"
    (let [people-configs {:people {:columns [{:column/entity-key :person/friends
                                              :column/target-collection :people
                                              :column/back-reference :person/friends}]}}]
      (db/set-back-reference-fields! (db/back-reference-fields people-configs))
      (reset! db/*collections {})
      (save! :people {:entity/id "p1"})
      (save! :people {:entity/id "p2", :person/friends ["p1"]})
      (is (= {"p1" {:entity/id "p1", :person/friends ["p2"]}
              "p2" {:entity/id "p2", :person/friends ["p1"]}}
             (:people @db/*collections)))

      (save! :people (assoc (db/get-by-id :people "p1") :person/friends []))
      (is (= {"p1" {:entity/id "p1", :person/friends []}
              "p2" {:entity/id "p2", :person/friends []}}
             (:people @db/*collections))))))


;;;; Random changes

(defn- links-agree
  "Returns the reference fields which don't agree with the other side."
  [collections]
  (for [{:keys [collection-key field target-collection back-reference-field]} fields
        [entity-id entity] (get collections collection-key)
        :let [expected (->> (vals (get collections target-collection))
                            (filter #(some #{entity-id} (get % back-reference-field)))
                            (map :entity/id)
                            (set))
              actual (->> (get entity field)
                          (filter #(contains? (get collections target-collection) %)))]
        :when (not (and (= expected (set actual))
                        (= (count actual) (count (distinct actual)))))]
    {:entity [collection-key entity-id field], :expected expected, :actual actual}))

(defn- no-new-dangling-references
  "Returns the references to entities which don't exist, other than w404 and
   t404 which never existed. Deleting an entity removes the references to it."
  [collections]
  (for [{:keys [collection-key field target-collection]} fields
        [entity-id entity] (get collections collection-key)
        target-id (get entity field)
        :when (and (not (#{"w404" "t404"} target-id))
                   (not (contains? (get collections target-collection) target-id)))]
    {:entity [collection-key entity-id field], :target-id target-id}))

(defn- order-kept
  "Returns the reference fields whose old links changed their order, or whose
   new links were not added to the end. The saved entity's own fields are in
   the order which was saved."
  [before after saved]
  (for [{:keys [collection-key field]} fields
        [entity-id entity] (get after collection-key)
        :when (not= saved [collection-key entity-id])
        :let [old-ids (get-in before [collection-key entity-id field] [])
              new-ids (get entity field)
              expected (concat (filter (set new-ids) old-ids)
                               (remove (set old-ids) new-ids))]
        :when (not= expected new-ids)]
    {:entity [collection-key entity-id field], :old old-ids, :new new-ids}))

(defn- random-change!
  "Makes a random change. Returns [collection-key entity-id] of the saved entity."
  [^Random random]
  (let [collections @db/*collections
        pick (fn [coll]
               (when (seq coll)
                 (nth (vec coll) (.nextInt random (count coll)))))
        some-ids (fn [ids]
                   (vec (distinct (repeatedly (.nextInt random 4) #(pick ids)))))
        some-widgets #(some-ids (concat (keys (:widgets collections)) ["w404"]))
        some-things #(some-ids (concat (keys (:things collections)) ["t404"]))
        new-id (str (.nextInt random 1000000))
        save! (fn [collection-key entity]
                (save! collection-key entity)
                [collection-key (:entity/id entity)])
        update! (fn [collection-key field ids]
                  (when-some [id (pick (keys (get collections collection-key)))]
                    (save! collection-key (assoc (db/get-by-id collection-key id) field ids))))]
    (case (.nextInt random 8)
      0 (save! :things {:entity/id new-id, :thing/widgets (some-widgets), :thing/main-widget (some-widgets)})
      1 (save! :widgets {:entity/id new-id, :widget/things (some-things), :widget/main-things (some-things)})
      2 (some->> (pick (keys (:things collections))) (delete! :things))
      3 (some->> (pick (keys (:widgets collections))) (delete! :widgets))
      4 (update! :things :thing/widgets (some-widgets))
      5 (update! :things :thing/main-widget (some-widgets))
      6 (update! :widgets :widget/things (some-things))
      7 (update! :widgets :widget/main-things (some-things)))))

(deftest random-changes-test
  (is true) ; avoid kaocha warning about forgetting an (is ...)
  (let [random (Random. 42)]
    (loop [n 0]
      (when (< n 500)
        (let [before @db/*collections
              saved (random-change! random)
              after @db/*collections
              problems (concat (links-agree after)
                               (no-new-dangling-references after)
                               (order-kept before after saved))]
          (if (empty? problems)
            (recur (inc n))
            (is (empty? problems) (str "change " n))))))))


;;;; reconcile

(defn- files [collections]
  (persistence/collections->files collections))

(defn- reconcile-files [files]
  (persistence/reconcile configs (persistence/files->collections (keys configs) files)))

(defn- with-file [files collection-key entity]
  (assoc files (persistence/entity-path collection-key (:entity/id entity)) (persistence/entity->file entity)))

(def consistent-files (files collections))

(deftest reconcile-test
  (testing "consistent files: no fixes"
    (is (= {:collections collections
            :fixes []}
           (reconcile-files consistent-files))))

  (testing "a link which is missing from one side is added to the end of that side"
    (let [result (reconcile-files (with-file consistent-files :widgets {:entity/id "w3"
                                                                        :widget/name "Quux"
                                                                        :widget/things ["t1"]
                                                                        :widget/main-things ["t2"]}))]
      (is (= ["w2" "w1" "w3"] (get-in result [:collections :things "t1" :thing/widgets])))
      (is (= ["w3"] (get-in result [:collections :things "t2" :thing/main-widget])))
      (is (= [{:fix :added-back-reference
               :entity [:things "t2"], :field :thing/main-widget
               :source [:widgets "w3"], :source-field :widget/main-things}
              {:fix :added-back-reference
               :entity [:things "t1"], :field :thing/widgets
               :source [:widgets "w3"], :source-field :widget/things}]
             (:fixes result)))))

  (testing "in both directions"
    (let [result (reconcile-files (with-file consistent-files :widgets {:entity/id "w1"
                                                                        :widget/name "Gazonk"
                                                                        :widget/things ["t2"]
                                                                        :widget/main-things ["t1"]}))]
      (is (= collections (assoc-in (:collections result) [:widgets "w1" :widget/things] ["t1" "t2"])))
      (is (= ["t2" "t1"] (get-in result [:collections :widgets "w1" :widget/things])))
      (is (= [{:fix :added-back-reference
               :entity [:widgets "w1"], :field :widget/things
               :source [:things "t1"], :source-field :thing/widgets}]
             (:fixes result)))))

  (testing "references to entities which don't exist are kept"
    (let [files (-> consistent-files
                    (with-file :widgets {:entity/id "w3"
                                         :widget/name "Quux"
                                         :widget/things ["t404"]
                                         :widget/main-things []})
                    (with-file :things {:entity/id "t2"
                                        :thing/name "Bar"
                                        :thing/widgets ["w1" "w404"]
                                        :thing/main-widget []}))
          result (reconcile-files files)]
      (is (= ["t404"] (get-in result [:collections :widgets "w3" :widget/things])))
      (is (= ["w1" "w404"] (get-in result [:collections :things "t2" :thing/widgets])))
      (is (= [] (:fixes result)))))

  (testing "old single-valued references: an ID or null becomes a list, without fixes"
    (let [result (reconcile-files (-> consistent-files
                                      (with-file :things {:entity/id "t1", :thing/name "Foo", :thing/widgets ["w2" "w1"], :thing/main-widget "w1"})
                                      (with-file :things {:entity/id "t2", :thing/name "Bar", :thing/widgets ["w1"], :thing/main-widget nil})))]
      (is (= {:collections collections
              :fixes []}
             result))))

  (testing "a new reference column: the files don't have its field yet"
    (let [result (reconcile-files (-> consistent-files
                                      (with-file :widgets {:entity/id "w1", :widget/name "Gazonk"})
                                      (with-file :widgets {:entity/id "w2", :widget/name "Qux"})
                                      (with-file :widgets {:entity/id "w3", :widget/name "Quux"})))]
      (is (= collections (:collections result)))
      (is (= 4 (count (:fixes result))))))

  (testing "reconciling the reconciled files gives no fixes"
    (let [broken (with-file consistent-files :widgets {:entity/id "w3"
                                                       :widget/name "Quux"
                                                       :widget/things ["t1" "t404"]
                                                       :widget/main-things ["t1"]})
          result (reconcile-files broken)]
      (is (seq (:fixes result)))
      (is (= {:collections (:collections result)
              :fixes []}
             (reconcile-files (files (:collections result))))))))

(deftest recovery-message-test
  (let [message (fn [fixes changes]
                  (persistence/recovery-message configs {:collections collections, :fixes fixes} changes))
        fix {:fix :added-back-reference
             :entity [:things "t1"], :field :thing/widgets
             :source [:widgets "w3"], :source-field :widget/things}]
    (testing "one fix"
      (is (= "Data recovery: Thing \"Foo\": Widgets added \"Quux\" (it was in Widget \"Quux\": Things)"
             (message [fix] {"things/t1.json" "", "widgets/w3.json" ""}))))

    (testing "several fixes"
      (is (= (str "Data recovery: 2 fixes in 3 files\n"
                  "\n"
                  "Thing \"Foo\": Widgets added \"Quux\" (it was in Widget \"Quux\": Things)\n"
                  "Widget \"Qux\": Things added \"Bar\" (it was in Thing \"Bar\": Widgets)")
             (message [fix
                       {:fix :added-back-reference
                        :entity [:widgets "w2"], :field :widget/things
                        :source [:things "t2"], :source-field :thing/widgets}]
                      {"things/t1.json" "", "widgets/w2.json" "", "widgets/w3.json" ""}))))

    (testing "many fixes: no body, because the diff shows them"
      (is (= "Data recovery: 51 fixes in 1 file"
             (message (repeat 51 fix) {"widgets/w3.json" ""}))))

    (testing "no fixes, but the files changed"
      (is (= "Rewrote 2 files in the current format"
             (message [] {"things/t1.json" "", "widgets/w3.json" ""}))))))


;;;; Startup

(defn- commits [repo]
  (mapv :message (repository/log repo {})))

(deftest load-database!-test
  (reset! db/*collections {})
  (let [repo (fake/fake-repository)
        options {:configs configs
                 :ignored-paths []
                 :import #(throw (AssertionError. "should not import"))}]
    ;; The widgets' files don't have the fields of new reference columns
    (repository/commit! repo {:changes (-> consistent-files
                                           (with-file :widgets {:entity/id "w1", :widget/name "Gazonk"})
                                           (with-file :widgets {:entity/id "w2", :widget/name "Qux"}))
                              :message "Commit"
                              :author persistence/app-author})

    (testing "the files are fixed in one commit"
      (persistence/load-database! repo options)
      (is (= collections @db/*collections))
      (is (= consistent-files (repository/read-files repo)))
      (is (= ["Data recovery: 4 fixes in 2 files" "Commit"]
             (map #(first (str/split-lines %)) (commits repo)))))

    (testing "the next start doesn't commit"
      (reset! db/*collections {})
      (persistence/load-database! repo options)
      (is (= collections @db/*collections))
      (is (= 2 (count (commits repo)))))))
