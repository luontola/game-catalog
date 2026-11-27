(ns game-catalog.data.db-test
  (:require [clojure.test :refer :all]
            [game-catalog.data.db :as db]
            [game-catalog.testing.util :refer [thrown-with-msg? thrown?]]
            [mount.core :as mount]))

(defn reset-collections-fixture [f]
  (mount/start #'db/*collections)
  (try
    (f)
    (finally
      (db/set-commit-hook! nil)
      (mount/stop))))

(use-fixtures :each reset-collections-fixture)

(deftest init-collection-test
  (testing "puts entities into the collection"
    (let [entities [{:entity/id "1", :name "Thing 1"}
                    {:entity/id "2", :name "Thing 2"}
                    {:entity/id "3", :name "Thing 3"}]]
      (db/init-collection! :things entities)
      (is (= {:things {"1" {:entity/id "1", :name "Thing 1"}
                       "2" {:entity/id "2", :name "Thing 2"}
                       "3" {:entity/id "3", :name "Thing 3"}}}
             @db/*collections))))

  (testing "overwrites existing collection"
    (db/init-collection! :things [{:entity/id "1", :name "Old"}])
    (db/init-collection! :things [{:entity/id "2", :name "New"}])
    (is (= {:things {"2" {:entity/id "2", :name "New"}}}
           @db/*collections)))

  (testing "doesn't affect unrelated collections"
    (db/init-collection! :things [{:entity/id "1", :name "Thing"}])
    (db/init-collection! :stuff [{:entity/id "2", :name "Stuff"}])
    (is (= {:things {"1" {:entity/id "1", :name "Thing"}}
            :stuff {"2" {:entity/id "2", :name "Stuff"}}}
           @db/*collections)))

  (testing "error: missing :entity/id"
    (is (thrown? AssertionError
                 (db/init-collection! :things [{:name "No ID"}])))))

(deftest get-all-test
  (testing "non-existent collection"
    (is (empty? (db/get-all :nonexistent))))

  (testing "empty collection"
    (db/init-collection! :things [])
    (is (empty? (db/get-all :things))))

  (testing "returns all entities in the collection"
    (let [entities [{:entity/id "1", :name "A"}
                    {:entity/id "2", :name "B"}
                    {:entity/id "3", :name "C"}]]
      (db/init-collection! :things entities)
      (is (= (set entities) (set (db/get-all :things)))))))

(deftest get-by-id-test
  (let [entity-1 {:entity/id "1", :name "A"}
        entity-2 {:entity/id "2", :name "B"}]
    (db/init-collection! :things [entity-1
                                  entity-2])

    (testing "non-existent collection"
      (is (nil? (db/get-by-id :nonexistent "1"))))

    (testing "non-existent entity"
      (is (nil? (db/get-by-id :things "666"))))

    (testing "returns the specified entity"
      (is (= entity-1 (db/get-by-id :things "1")))
      (is (= entity-2 (db/get-by-id :things "2"))))))

(deftest save-test
  (testing "adds new entity"
    (let [entity-new {:entity/id "1", :name "New"}]
      (db/transact! #(db/save! :things entity-new))
      (is (= entity-new (db/get-by-id :things "1")))))

  (testing "updates existing entity"
    (let [entity-old {:entity/id "1", :name "Old"}
          entity-new {:entity/id "1", :name "New"}]
      (db/init-collection! :things [entity-old])
      (db/transact! #(db/save! :things entity-new))
      (is (= entity-new (db/get-by-id :things "1")))))

  (testing "doesn't affect other entities"
    (let [entity-1 {:entity/id "1", :name "A"}
          entity-2 {:entity/id "2", :name "B"}]
      (db/init-collection! :things [entity-1])
      (db/transact! #(db/save! :things entity-2))
      (is (= (set [entity-1 entity-2])
             (set (db/get-all :things))))))

  (testing "doesn't affect other collections"
    (let [thing-1 {:entity/id "1", :name "Thing"}
          stuff-1 {:entity/id "1", :name "Stuff"}]
      (db/init-collection! :things [thing-1])
      (db/transact! #(db/save! :stuff stuff-1))
      (is (= [thing-1] (db/get-all :things)))
      (is (= [stuff-1] (db/get-all :stuff)))))

  (testing "error: missing :entity/id"
    (is (thrown? AssertionError
                 (db/transact! #(db/save! :things {:name "No ID"}))))))

(deftest delete-test
  (testing "removes existing entity"
    (let [entity {:entity/id "1", :name "A"}]
      (db/init-collection! :things [entity])
      (db/transact! #(db/delete! :things "1"))
      (is (nil? (db/get-by-id :things "1")))
      (is (empty? (db/get-all :things)))))

  (testing "non-existent collection does nothing"
    (db/transact! #(db/delete! :nonexistent "1"))
    (is (nil? (db/get-by-id :nonexistent "1"))))

  (testing "non-existent entity does nothing"
    (let [entity {:entity/id "1", :name "A"}]
      (db/init-collection! :things [entity])
      (db/transact! #(db/delete! :things "666"))
      (is (= entity (db/get-by-id :things "1")))))

  (testing "doesn't affect other entities"
    (let [entity-1 {:entity/id "1", :name "A"}
          entity-2 {:entity/id "2", :name "B"}]
      (db/init-collection! :things [entity-1 entity-2])
      (db/transact! #(db/delete! :things "1"))
      (is (nil? (db/get-by-id :things "1")))
      (is (= entity-2 (db/get-by-id :things "2")))))

  (testing "doesn't affect other collections"
    (let [thing {:entity/id "1", :name "Thing"}
          stuff {:entity/id "1", :name "Stuff"}]
      (db/init-collection! :things [thing])
      (db/init-collection! :stuff [stuff])
      (db/transact! #(db/delete! :things "1"))
      (is (nil? (db/get-by-id :things "1")))
      (is (= stuff (db/get-by-id :stuff "1"))))))

(deftest referring-ids-test
  (db/init-collection! :things [{:entity/id "t1", :thing/stuffs ["s1" "s2"], :thing/stuff "s1"}
                                {:entity/id "t2", :thing/stuffs ["s2" "s2"], :thing/stuff "s2"}
                                {:entity/id "t3", :thing/stuffs [], :thing/stuff nil}
                                {:entity/id "t4"}])

  (testing "finds references from multiple values"
    (is (= ["t1"] (db/referring-ids :things :thing/stuffs "s1")))
    (is (= #{"t1" "t2"} (set (db/referring-ids :things :thing/stuffs "s2")))))

  (testing "finds references from single values"
    (is (= ["t1"] (db/referring-ids :things :thing/stuff "s1")))
    (is (= ["t2"] (db/referring-ids :things :thing/stuff "s2"))))

  (testing "an entity which refers to the same target many times is returned once"
    (is (= 2 (count (db/referring-ids :things :thing/stuffs "s2")))))

  (testing "no references"
    (is (= [] (db/referring-ids :things :thing/stuffs "s3")))
    (is (= [] (db/referring-ids :things :thing/stuff nil)))
    (is (= [] (db/referring-ids :nonexistent :thing/stuffs "s1"))))

  (testing "the index is updated when the collection changes:"
    (testing "save"
      (db/transact! #(db/save! :things {:entity/id "t3", :thing/stuffs ["s1"]}))
      (is (= #{"t1" "t3"} (set (db/referring-ids :things :thing/stuffs "s1")))))

    (testing "delete"
      (db/transact! #(db/delete! :things "t1"))
      (is (= ["t3"] (db/referring-ids :things :thing/stuffs "s1"))))

    (testing "init"
      (db/init-collection! :things [{:entity/id "t5", :thing/stuffs ["s1"]}])
      (is (= ["t5"] (db/referring-ids :things :thing/stuffs "s1")))))

  (testing "the index is not affected by changes to other collections"
    (db/init-collection! :stuff [{:entity/id "x", :thing/stuffs ["s1"]}])
    (is (= ["t5"] (db/referring-ids :things :thing/stuffs "s1")))))


(deftest transact-test
  (testing "writes outside a transaction are not allowed"
    (is (thrown-with-msg? IllegalStateException #"Writes must be inside db/transact!"
                          (db/save! :things {:entity/id "1"})))
    (is (thrown-with-msg? IllegalStateException #"Writes must be inside db/transact!"
                          (db/delete! :things "1"))))

  (testing "returns what the function returns"
    (is (= :result (db/transact! (fn [] :result)))))

  (testing "calls the commit hook with the collections before and after, and the options"
    (db/init-collection! :things [{:entity/id "1", :name "Old"}])
    (let [*calls (atom [])
          before @db/*collections]
      (db/set-commit-hook! (fn [& args] (swap! *calls conj args)))
      (db/transact! {:message "Foo"}
                    #(db/save! :things {:entity/id "1", :name "New"}))
      (is (= [[before
               {:things {"1" {:entity/id "1", :name "New"}}}
               {:message "Foo"}]]
             @*calls))))

  (testing "doesn't call the commit hook if nothing changed"
    (let [*calls (atom 0)]
      (db/set-commit-hook! (fn [& _] (swap! *calls inc)))
      (db/transact! (fn [] (db/get-all :things)))
      (is (= 0 @*calls))))

  (testing "a nested transaction joins the outer transaction"
    (db/init-collection! :things [])
    (let [*calls (atom [])]
      (db/set-commit-hook! (fn [_before after opts] (swap! *calls conj [after opts])))
      (db/transact! {:message "Outer"}
                    (fn []
                      (db/save! :things {:entity/id "1"})
                      (db/transact! {:message "Inner"}
                                    #(db/save! :things {:entity/id "2"}))
                      (is (= [] @*calls) "no commit before the outer transaction ends")))
      (is (= [[{:things {"1" {:entity/id "1"}
                         "2" {:entity/id "2"}}}
               {:message "Outer"}]]
             @*calls))))

  (testing "if the function throws, undoes the writes and doesn't call the commit hook"
    (db/init-collection! :things [{:entity/id "1", :name "Old"}])
    (let [before @db/*collections
          *calls (atom 0)]
      (db/set-commit-hook! (fn [& _] (swap! *calls inc)))
      (is (thrown-with-msg? RuntimeException #"boom"
                            (db/transact! (fn []
                                            (db/save! :things {:entity/id "1", :name "New"})
                                            (db/save! :things {:entity/id "2", :name "New"})
                                            (throw (RuntimeException. "boom"))))))
      (is (identical? before @db/*collections))
      (is (= 0 @*calls))))

  (testing "if the commit hook throws, undoes the writes"
    (db/init-collection! :things [{:entity/id "1", :name "Old"}])
    (let [before @db/*collections]
      (db/set-commit-hook! (fn [& _] (throw (RuntimeException. "commit failed"))))
      (is (thrown-with-msg? RuntimeException #"commit failed"
                            (db/transact! #(db/save! :things {:entity/id "1", :name "New"}))))
      (is (identical? before @db/*collections))))

  (testing "transactions are serialized"
    (db/set-commit-hook! nil)
    (db/init-collection! :things [])
    (let [first-started (promise)
          finish-first (promise)
          first-tx (future (db/transact! (fn []
                                           (deliver first-started true)
                                           @finish-first
                                           (db/save! :things {:entity/id "1"}))))
          _ @first-started
          second-tx (future (db/transact! (fn []
                                            ;; Sees the first transaction's write
                                            (db/get-by-id :things "1"))))]
      (Thread/sleep 10)
      (is (not (realized? second-tx)) "the second transaction waits for the first")
      (deliver finish-first true)
      @first-tx
      (is (= {:entity/id "1"} (deref second-tx 1000 :timeout))))))
