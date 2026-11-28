(ns game-catalog.data.back-references-test
  (:require [clojure.string :as str]
            [clojure.test :refer :all]
            [game-catalog.data.db :as db]
            [game-catalog.data.persistence :as persistence]
            [game-catalog.data.repository :as repository]
            [game-catalog.infra.json :as json]
            [game-catalog.testing.fake-repository :as fake]
            [game-catalog.testing.util :refer [thrown-with-msg?]]
            [mount.core :as mount])
  (:import (java.util Random)))

;; Things refer to widgets. The widgets' files have the back references.
(def configs
  {:things {:collection-key :things
            :entity-name "Thing"
            :reference-label :thing/name
            :columns [{:column/name "Name"
                       :column/entity-key :thing/name}
                      {:column/name "Widgets"
                       :column/entity-key :thing/widgets
                       :column/target-collection :widgets
                       :column/multiple? true}
                      {:column/name "Main Widget"
                       :column/entity-key :thing/widget
                       :column/target-collection :widgets
                       :column/multiple? false}]}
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

(defn- by-id [& entities]
  (into {} (map (juxt :entity/id identity)) entities))

(def collections
  {:things (by-id {:entity/id "t1", :thing/name "Foo", :thing/widgets ["w2" "w1"], :thing/widget "w1"}
                  {:entity/id "t2", :thing/name "Bar", :thing/widgets ["w1"], :thing/widget nil})
   :widgets (by-id {:entity/id "w1", :widget/name "Gazonk"}
                   {:entity/id "w2", :widget/name "Qux"}
                   {:entity/id "w3", :widget/name "Quux"})})

(defn- read-json [content]
  (json/read-value content))

(deftest back-reference-fields-test
  (is (= [{:collection-key :widgets
           :field :widget/main-things
           :source-collection :things
           :source-field :thing/widget
           :single? true}
          {:collection-key :widgets
           :field :widget/things
           :source-collection :things
           :source-field :thing/widgets
           :single? false}]
         (persistence/back-reference-fields configs)))

  (testing "back references within a collection are not supported"
    (is (thrown-with-msg? Exception #"Back references within a collection are not supported: :thing/children"
                          (persistence/back-reference-fields
                            {:things {:columns [{:column/entity-key :thing/parent
                                                 :column/target-collection :things}
                                                {:column/entity-key :thing/children
                                                 :column/target-collection :things
                                                 :column/back-reference :thing/parent}]}})))))

(deftest entity->file-test
  (testing "the back references are lists of IDs, sorted by ID"
    (is (= {:entity/id "w1"
            :widget/name "Gazonk"
            :widget/things ["t1" "t2"]
            :widget/main-things ["t1"]}
           (read-json (persistence/entity->file configs collections :widgets (get-in collections [:widgets "w1"]))))))

  (testing "an empty list if nothing refers to the entity"
    (is (= {:entity/id "w3"
            :widget/name "Quux"
            :widget/things []
            :widget/main-things []}
           (read-json (persistence/entity->file configs collections :widgets (get-in collections [:widgets "w3"]))))))

  (testing "the forward references are as they are, in the user's order"
    (is (= ["w2" "w1"]
           (:thing/widgets (read-json (persistence/entity->file configs collections :things (get-in collections [:things "t1"]))))))))


;;;; file-changes, compared with rendering all files

(defn- all-file-changes
  "The brute-force way: render all files before and after."
  [before after]
  (let [old-files (persistence/collections->files configs before)
        new-files (persistence/collections->files configs after)]
    (->> (into (set (keys old-files)) (keys new-files))
         (keep (fn [path]
                 (when (not= (get old-files path) (get new-files path))
                   [path (get new-files path)])))
         (into {}))))

(defn- random-change [^Random random collections]
  (let [pick (fn [coll]
               (when (seq coll)
                 (nth (vec coll) (.nextInt random (count coll)))))
        widget-ids (concat (keys (:widgets collections)) ["w404"])
        new-id (str (.nextInt random 1000000))]
    (case (.nextInt random 6)
      0 (assoc-in collections [:things new-id] {:entity/id new-id
                                                :thing/widgets (vec (distinct (repeatedly (.nextInt random 3) #(pick widget-ids))))
                                                :thing/widget (pick widget-ids)})
      1 (assoc-in collections [:widgets new-id] {:entity/id new-id, :widget/name new-id})
      2 (if-some [id (pick (keys (:things collections)))]
          (update collections :things dissoc id)
          collections)
      3 (if-some [id (pick (keys (:widgets collections)))]
          (update collections :widgets dissoc id)
          collections)
      4 (if-some [id (pick (keys (:things collections)))]
          (assoc-in collections [:things id :thing/widgets] (vec (distinct (repeatedly (.nextInt random 4) #(pick widget-ids)))))
          collections)
      5 (if-some [id (pick (keys (:things collections)))]
          (assoc-in collections [:things id :thing/widget] (pick (cons nil widget-ids)))
          collections))))

(deftest file-changes-test
  (testing "adding a reference changes the target's file"
    (let [after (assoc-in collections [:things "t2" :thing/widgets] ["w1" "w3"])]
      (is (= #{"things/t2.json" "widgets/w3.json"}
             (set (keys (persistence/file-changes configs collections after)))))))

  (testing "removing a reference changes the old target's file"
    (let [after (assoc-in collections [:things "t1" :thing/widget] nil)]
      (is (= #{"things/t1.json" "widgets/w1.json"}
             (set (keys (persistence/file-changes configs collections after)))))))

  (testing "deleting an entity changes the files of its targets"
    (let [after (update collections :things dissoc "t1")]
      (is (= {"things/t1.json" nil
              "widgets/w1.json" (persistence/entity->file configs after :widgets (get-in after [:widgets "w1"]))
              "widgets/w2.json" (persistence/entity->file configs after :widgets (get-in after [:widgets "w2"]))}
             (persistence/file-changes configs collections after)))))

  (testing "random changes give the same result as rendering all files"
    (let [random (Random. 42)]
      (loop [before collections
             n 0]
        (when (< n 500)
          (let [after (random-change random before)
                expected (all-file-changes before after)
                actual (persistence/file-changes configs before after)]
            (if (= expected actual)
              (recur after (inc n))
              (is (= expected actual) (str "change " n)))))))))


;;;; reconcile

(defn- files->file-collections [files]
  (persistence/files->collections (keys configs) files))

(defn- reconcile-files [files]
  (persistence/reconcile configs (files->file-collections files)))

(defn- file [entity]
  (json/write-value-as-pretty-string entity))

(def consistent-files
  (persistence/collections->files configs collections))

(defn- with-file [files collection-key entity]
  (assoc files (persistence/entity-path collection-key (:entity/id entity)) (file entity)))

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
      (is (= "w3" (get-in result [:collections :things "t2" :thing/widget])))
      (is (= [{:fix :added-forward-reference
               :entity [:widgets "w3"], :field :widget/main-things
               :source [:things "t2"], :source-field :thing/widget}
              {:fix :added-forward-reference
               :entity [:widgets "w3"], :field :widget/things
               :source [:things "t1"], :source-field :thing/widgets}]
             (:fixes result)))))

  (testing "a forward reference without a back reference: the memory is already correct"
    (let [result (reconcile-files (with-file consistent-files :widgets {:entity/id "w2"
                                                                        :widget/name "Qux"
                                                                        :widget/things []
                                                                        :widget/main-things []}))]
      (is (= collections (:collections result)))
      (is (= [{:fix :added-back-reference
               :entity [:widgets "w2"], :field :widget/things
               :source [:things "t1"], :source-field :thing/widgets}]
             (:fixes result)))))

  (testing "a back reference to an entity which doesn't exist: removed"
    (let [result (reconcile-files (with-file consistent-files :widgets {:entity/id "w3"
                                                                        :widget/name "Quux"
                                                                        :widget/things ["t404"]
                                                                        :widget/main-things []}))]
      (is (= collections (:collections result)))
      (is (= [{:fix :removed-missing-reference
               :entity [:widgets "w3"], :field :widget/things
               :source [:things "t404"], :source-field :thing/widgets}]
             (:fixes result)))))

  (testing "a back reference which conflicts with a single reference: the forward reference wins"
    (let [result (reconcile-files (with-file consistent-files :widgets {:entity/id "w2"
                                                                        :widget/name "Qux"
                                                                        :widget/things ["t1"]
                                                                        :widget/main-things ["t1"]}))]
      (is (= "w1" (get-in result [:collections :things "t1" :thing/widget])))
      (is (= [{:fix :conflict
               :entity [:widgets "w2"], :field :widget/main-things
               :source [:things "t1"], :source-field :thing/widget
               :kept-target-id "w1"}]
             (:fixes result)))))

  (testing "a new back reference column: the files don't have its field yet"
    (let [old-files (->> collections
                         (mapcat (fn [[collection-key entities]]
                                   (for [entity (vals entities)]
                                     [(persistence/entity-path collection-key (:entity/id entity)) (file entity)])))
                         (into {}))
          result (reconcile-files old-files)]
      (is (= collections (:collections result)))
      (is (= #{:added-back-reference} (set (map :fix (:fixes result)))))
      (is (= 4 (count (:fixes result))))))

  (testing "reconciling the reconciled files gives no fixes"
    (let [broken (with-file consistent-files :widgets {:entity/id "w3"
                                                       :widget/name "Quux"
                                                       :widget/things ["t1" "t404"]
                                                       :widget/main-things ["t1"]})
          result (reconcile-files broken)]
      (is (= [] (:fixes (reconcile-files (persistence/collections->files configs (:collections result)))))))))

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
      (is (= (str "Data recovery: 4 fixes in 3 files\n"
                  "\n"
                  "Thing \"Foo\": Widgets added \"Quux\" (it was in Widget \"Quux\": Things)\n"
                  "Widget \"Qux\": Things added \"Bar\" (it was in Thing \"Bar\": Widgets)\n"
                  "Widget \"Quux\": Things removed \"t404\", which doesn't exist\n"
                  "Widget \"Qux\": Main Things removed \"Foo\" (its Main Widget is \"Gazonk\")")
             (message [fix
                       {:fix :added-back-reference
                        :entity [:widgets "w2"], :field :widget/things
                        :source [:things "t2"], :source-field :thing/widgets}
                       {:fix :removed-missing-reference
                        :entity [:widgets "w3"], :field :widget/things
                        :source [:things "t404"], :source-field :thing/widgets}
                       {:fix :conflict
                        :entity [:widgets "w2"], :field :widget/main-things
                        :source [:things "t1"], :source-field :thing/widget
                        :kept-target-id "w1"}]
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
  (mount/start #'db/*collections)
  (try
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
        (is (= 2 (count (commits repo))))))
    (finally
      (mount/stop))))
