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

;; Things refer to widgets. The widgets have the back references.
(def configs
  {:things {:collection-key :things
            :entity-name "Thing"
            :reference-label :thing/name
            :columns [{:column/name "Name"
                       :column/entity-key :thing/name}
                      {:column/name "Widgets"
                       :column/entity-key :thing/widgets
                       :column/target-collection :widgets}
                      {:column/name "Main Widget"
                       :column/entity-key :thing/widget
                       :column/target-collection :widgets
                       :column/max-values 1}]}
   :widgets {:collection-key :widgets
             :entity-name "Widget"
             :reference-label :widget/name
             :columns [{:column/name "Name"
                        :column/entity-key :widget/name}
                       {:column/name "Things"
                        :column/entity-key :widget/things
                        :column/target-collection :things
                        :column/back-reference :thing/widgets
                        :column/read-only? true}
                       {:column/name "Main Things"
                        :column/entity-key :widget/main-things
                        :column/target-collection :things
                        :column/back-reference :thing/widget
                        :column/read-only? true}]}})

(def fields (db/back-reference-fields configs))

(defn- by-id [& entities]
  (into {} (map (juxt :entity/id identity)) entities))

(def collections
  {:things (by-id {:entity/id "t1", :thing/name "Foo", :thing/widgets ["w2" "w1"], :thing/widget ["w1"]}
                  {:entity/id "t2", :thing/name "Bar", :thing/widgets ["w1"], :thing/widget []})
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

(deftest back-reference-fields-test
  (is (= [{:collection-key :widgets
           :field :widget/main-things
           :source-collection :things
           :source-field :thing/widget}
          {:collection-key :widgets
           :field :widget/things
           :source-collection :things
           :source-field :thing/widgets}]
         fields))

  (testing "every reference column needs a back reference column, so that the references can be kept in sync"
    (is (thrown-with-msg? Exception #"Reference columns without a back reference column in the target collection: \[\[:things :thing/widget\]\]"
                          (db/back-reference-fields (update-in configs [:widgets :columns] #(vec (remove (comp #{:thing/widget} :column/back-reference) %))))))))


;;;; Sync

(deftest save!-test
  (testing "adding a reference adds the source to the end of the target's back references"
    (save! :things (assoc (db/get-by-id :things "t2") :thing/widgets ["w1" "w2"]))
    (is (= ["t1" "t2"] (:widget/things (db/get-by-id :widgets "w2")))))

  (testing "removing a reference removes the source from the target's back references"
    (save! :things (assoc (db/get-by-id :things "t1") :thing/widgets ["w1"]))
    (is (= ["t2"] (:widget/things (db/get-by-id :widgets "w2")))))

  (testing "replacing a reference"
    (save! :things (assoc (db/get-by-id :things "t1") :thing/widget ["w3"]))
    (is (= [] (:widget/main-things (db/get-by-id :widgets "w1"))))
    (is (= ["t1"] (:widget/main-things (db/get-by-id :widgets "w3")))))

  (testing "a new entity's back references are empty"
    (save! :widgets {:entity/id "w4", :widget/name "New"})
    (is (= {:widget/things [], :widget/main-things []} (widget-links "w4"))))

  (testing "a new entity which refers to others"
    (save! :things {:entity/id "t3", :thing/widgets ["w4" "w1"], :thing/widget ["w4"]})
    (is (= {:widget/things ["t3"], :widget/main-things ["t3"]} (widget-links "w4")))
    (is (= ["t1" "t2" "t3"] (:widget/things (db/get-by-id :widgets "w1")))))

  (testing "a reference to an entity which doesn't exist is kept, and changes nothing else"
    (let [before @db/*collections]
      (save! :things (assoc (db/get-by-id :things "t3") :thing/widgets ["w4" "w1" "w404"]))
      (is (= ["w4" "w1" "w404"] (:thing/widgets (db/get-by-id :things "t3"))))
      (is (= (:widgets before) (:widgets @db/*collections)))))

  (testing "a reference field must be a list of IDs, so that an ID is not read as characters"
    (is (thrown-with-msg? Exception #"The reference field :thing/widget of :things t1 must be a list of IDs: \"w3\""
                          (save! :things (assoc (db/get-by-id :things "t1") :thing/widget "w3")))))

  (testing "the back reference fields can't be changed by saving"
    (is (thrown-with-msg? Exception #"Cannot change the back reference field :widget/things of :widgets w1"
                          (save! :widgets (assoc (db/get-by-id :widgets "w1") :widget/things [])))))

  (testing "saving without the back reference fields keeps them"
    (save! :widgets {:entity/id "w1", :widget/name "Renamed"})
    (is (= {:entity/id "w1"
            :widget/name "Renamed"
            :widget/things ["t1" "t2" "t3"]
            :widget/main-things []}
           (db/get-by-id :widgets "w1")))))

(deftest delete!-test
  (testing "deleting a source removes it from its targets' back references"
    (delete! :things "t1")
    (is (= {:widget/things ["t2"], :widget/main-things []} (widget-links "w1")))
    (is (= {:widget/things [], :widget/main-things []} (widget-links "w2"))))

  (testing "deleting a target removes it from the forward references which refer to it"
    (save! :things (assoc (db/get-by-id :things "t2") :thing/widgets ["w2" "w1" "w3"], :thing/widget ["w1"]))
    (delete! :widgets "w1")
    (is (= ["w2" "w3"] (:thing/widgets (db/get-by-id :things "t2"))))
    (is (= [] (:thing/widget (db/get-by-id :things "t2")))))

  (testing "references to entities which don't exist are kept"
    (save! :things {:entity/id "t3", :thing/widgets ["w404" "w2"], :thing/widget ["w404"]})
    (delete! :widgets "w2")
    (is (= {:entity/id "t3", :thing/widgets ["w404"], :thing/widget ["w404"]}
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
  (let [nodes-configs {:nodes {:columns [{:column/entity-key :node/parent
                                          :column/target-collection :nodes
                                          :column/max-values 1}
                                         {:column/entity-key :node/children
                                          :column/target-collection :nodes
                                          :column/back-reference :node/parent
                                          :column/read-only? true}]}}]
    (db/set-back-reference-fields! (db/back-reference-fields nodes-configs))
    (reset! db/*collections {})
    (save! :nodes {:entity/id "n1"})
    (save! :nodes {:entity/id "n2", :node/parent ["n1"]})
    (save! :nodes (assoc (db/get-by-id :nodes "n1") :node/parent ["n1"]))
    (is (= {"n1" {:entity/id "n1", :node/parent ["n1"], :node/children ["n2" "n1"]}
            "n2" {:entity/id "n2", :node/parent ["n1"], :node/children []}}
           (:nodes @db/*collections)))

    (delete! :nodes "n1")
    (is (= {"n2" {:entity/id "n2", :node/parent [], :node/children []}}
           (:nodes @db/*collections)))))


;;;; Random changes, compared with the forward references

(defn- links-agree
  "Returns the back references which don't agree with the forward references."
  [collections]
  (for [{:keys [collection-key field source-collection source-field]} fields
        [target-id target] (get collections collection-key)
        :let [expected (->> (vals (get collections source-collection))
                            (filter #(some #{target-id} (get % source-field)))
                            (map :entity/id)
                            (set))
              actual (get target field)]
        :when (not (and (= expected (set actual))
                        (= (count actual) (count (distinct actual)))))]
    {:target [collection-key target-id field], :expected expected, :actual actual}))

(defn- no-new-dangling-references
  "Returns the forward references to entities which don't exist, other than
   w404 which never existed. Deleting an entity removes the references to it."
  [collections]
  (for [{:keys [collection-key source-collection source-field]} fields
        [source-id source] (get collections source-collection)
        target-id (get source source-field)
        :when (and (not= "w404" target-id)
                   (not (contains? (get collections collection-key) target-id)))]
    {:source [source-collection source-id source-field], :target-id target-id}))

(defn- order-kept
  "Returns the back references whose old links changed their order, or whose
   new links were not added to the end."
  [before after]
  (for [{:keys [collection-key field]} fields
        [target-id target] (get after collection-key)
        :let [old-ids (get-in before [collection-key target-id field] [])
              new-ids (get target field)
              expected (concat (filter (set new-ids) old-ids)
                               (remove (set old-ids) new-ids))]
        :when (not= expected new-ids)]
    {:target [collection-key target-id field], :old old-ids, :new new-ids}))

(defn- random-change! [^Random random]
  (let [collections @db/*collections
        pick (fn [coll]
               (when (seq coll)
                 (nth (vec coll) (.nextInt random (count coll)))))
        widget-ids (concat (keys (:widgets collections)) ["w404"])
        some-widgets #(vec (distinct (repeatedly (.nextInt random 4) (fn [] (pick widget-ids)))))
        new-id (str (.nextInt random 1000000))]
    (case (.nextInt random 6)
      0 (save! :things {:entity/id new-id, :thing/widgets (some-widgets), :thing/widget (some-widgets)})
      1 (save! :widgets {:entity/id new-id, :widget/name new-id})
      2 (some->> (pick (keys (:things collections))) (delete! :things))
      3 (some->> (pick (keys (:widgets collections))) (delete! :widgets))
      4 (when-some [id (pick (keys (:things collections)))]
          (save! :things (assoc (db/get-by-id :things id) :thing/widgets (some-widgets))))
      5 (when-some [id (pick (keys (:things collections)))]
          (save! :things (assoc (db/get-by-id :things id) :thing/widget (some-widgets)))))))

(deftest random-changes-test
  (is true) ; avoid kaocha warning about forgetting an (is ...)
  (let [random (Random. 42)]
    (loop [n 0]
      (when (< n 500)
        (let [before @db/*collections
              _ (random-change! random)
              after @db/*collections
              problems (concat (links-agree after)
                               (no-new-dangling-references after)
                               (order-kept before after))]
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

  (testing "a back reference without a forward reference: adds the forward reference to the end"
    (let [result (reconcile-files (with-file consistent-files :widgets {:entity/id "w3"
                                                                        :widget/name "Quux"
                                                                        :widget/things ["t1"]
                                                                        :widget/main-things ["t2"]}))]
      (is (= ["w2" "w1" "w3"] (get-in result [:collections :things "t1" :thing/widgets])))
      (is (= ["w3"] (get-in result [:collections :things "t2" :thing/widget])))
      (is (= [{:fix :added-forward-reference
               :entity [:widgets "w3"], :field :widget/main-things
               :source [:things "t2"], :source-field :thing/widget}
              {:fix :added-forward-reference
               :entity [:widgets "w3"], :field :widget/things
               :source [:things "t1"], :source-field :thing/widgets}]
             (:fixes result)))))

  (testing "a forward reference without a back reference: adds the back reference to the end"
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
                                        :thing/widget []}))
          result (reconcile-files files)]
      (is (= ["t404"] (get-in result [:collections :widgets "w3" :widget/things])))
      (is (= ["w1" "w404"] (get-in result [:collections :things "t2" :thing/widgets])))
      (is (= [] (:fixes result)))))

  (testing "a field limited to one value can get more values, because the links are kept on both sides"
    (let [result (reconcile-files (with-file consistent-files :widgets {:entity/id "w2"
                                                                        :widget/name "Qux"
                                                                        :widget/things ["t1"]
                                                                        :widget/main-things ["t1"]}))]
      (is (= ["w1" "w2"] (get-in result [:collections :things "t1" :thing/widget])))
      (is (= [{:fix :added-forward-reference
               :entity [:widgets "w2"], :field :widget/main-things
               :source [:things "t1"], :source-field :thing/widget}]
             (:fixes result)))))

  (testing "old single-valued references: an ID or null becomes a list, without fixes"
    (let [result (reconcile-files (-> consistent-files
                                      (with-file :things {:entity/id "t1", :thing/name "Foo", :thing/widgets ["w2" "w1"], :thing/widget "w1"})
                                      (with-file :things {:entity/id "t2", :thing/name "Bar", :thing/widgets ["w1"], :thing/widget nil})))]
      (is (= {:collections collections
              :fixes []}
             result))))

  (testing "a missing forward reference field stays missing, because save! doesn't add it"
    (let [result (reconcile-files (with-file consistent-files :things {:entity/id "t2", :thing/name "Bar", :thing/widgets ["w1"]}))]
      (is (= (update-in collections [:things "t2"] dissoc :thing/widget)
             (:collections result)))
      (is (= [] (:fixes result)))))

  (testing "a new back reference column: the files don't have its field yet"
    (let [result (reconcile-files (-> consistent-files
                                      (with-file :widgets {:entity/id "w1", :widget/name "Gazonk"})
                                      (with-file :widgets {:entity/id "w2", :widget/name "Qux"})
                                      (with-file :widgets {:entity/id "w3", :widget/name "Quux"})))]
      (is (= collections (:collections result)))
      (is (= #{:added-back-reference} (set (map :fix (:fixes result)))))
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
        fix {:fix :added-forward-reference
             :entity [:widgets "w3"], :field :widget/things
             :source [:things "t1"], :source-field :thing/widgets}]
    (testing "one fix"
      (is (= "Data recovery: Thing \"Foo\": Widgets added \"Quux\" (it was in Widget \"Quux\": Things)"
             (message [fix] {"things/t1.json" "", "widgets/w3.json" ""}))))

    (testing "each kind of fix"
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
    ;; The widgets' files don't have the fields of new back reference columns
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
