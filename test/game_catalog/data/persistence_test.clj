(ns game-catalog.data.persistence-test
  (:require [clojure.test :refer :all]
            [game-catalog.data.db :as db]
            [game-catalog.data.persistence :as persistence]
            [game-catalog.data.repository :as repository]
            [game-catalog.testing.fake-repository :as fake]
            [game-catalog.testing.util :refer [thrown-with-msg?]]
            [mount.core :as mount]))

(def ^:dynamic *repo*)

(defn with-persistence-fixture [f]
  (binding [*repo* (fake/fake-repository)]
    (-> (mount/only #{#'db/*collections
                      #'persistence/repository
                      #'persistence/commit-hook})
        (mount/swap {#'persistence/repository *repo*})
        (mount/start))
    (try
      (f)
      (finally
        (mount/stop)))))

(use-fixtures :each with-persistence-fixture)

(defn- commit-messages []
  (mapv :message (repository/log *repo* {})))

(deftest entity-path-test
  (is (= "things/123.json" (persistence/entity-path :things "123"))))

(deftest entity-file-test
  (let [entity {:entity/id "1"
                :thing/foo "Foo"
                :thing/bar ["Bar" "Baz"]
                :thing/nil nil
                :thing/number 42}
        content (persistence/entity->file {} :things entity)]
    (testing "the file is pretty JSON"
      (is (= (str "{\n"
                  "  \"entity/id\": \"1\",\n"
                  "  \"thing/bar\": [\n"
                  "    \"Bar\",\n"
                  "    \"Baz\"\n"
                  "  ],\n"
                  "  \"thing/foo\": \"Foo\",\n"
                  "  \"thing/nil\": null,\n"
                  "  \"thing/number\": 42\n"
                  "}\n")
             content)))

    (testing "reading the file gives the same entity"
      (is (= [:things entity] (persistence/file->entity "things/1.json" content)))))

  (testing "error: not an entity path"
    (is (thrown-with-msg? Exception #"Not an entity path: \"things.json\""
                          (persistence/file->entity "things.json" "{}")))))

(deftest file-changes-test
  (let [thing-1 {:entity/id "1", :thing/foo "Foo"}
        thing-2 {:entity/id "2", :thing/foo "Bar"}
        stuff-1 {:entity/id "1", :stuff/foo "Baz"}
        before {:things {"1" thing-1, "2" thing-2}
                :stuff {"1" stuff-1}}]
    (testing "no changes"
      (is (= {} (persistence/file-changes before before))))

    (testing "added entity"
      (let [thing-3 {:entity/id "3"}]
        (is (= {"things/3.json" (persistence/entity->file {} :things thing-3)}
               (persistence/file-changes before (assoc-in before [:things "3"] thing-3))))))

    (testing "modified entity"
      (let [thing-1b (assoc thing-1 :thing/foo "Changed")]
        (is (= {"things/1.json" (persistence/entity->file {} :things thing-1b)}
               (persistence/file-changes before (assoc-in before [:things "1"] thing-1b))))))

    (testing "deleted entity"
      (is (= {"things/1.json" nil}
             (persistence/file-changes before (update before :things dissoc "1")))))

    (testing "added collection"
      (is (= {"gazonks/1.json" (persistence/entity->file {} :gazonks {:entity/id "1"})}
             (persistence/file-changes before (assoc before :gazonks {"1" {:entity/id "1"}})))))

    (testing "an entity which is equal but not identical has no changes"
      (is (= {} (persistence/file-changes before (assoc-in before [:things "1"] (into {} thing-1))))))))

(deftest commit-changes-test
  (testing "a transaction commits the changed files"
    (db/transact! (fn []
                    (db/save! :things {:entity/id "1", :thing/foo "Foo"})
                    (db/save! :stuff {:entity/id "2", :stuff/foo "Bar"})))
    (is (= {"things/1.json" "{\n  \"entity/id\": \"1\",\n  \"thing/foo\": \"Foo\"\n}\n"
            "stuff/2.json" "{\n  \"entity/id\": \"2\",\n  \"stuff/foo\": \"Bar\"\n}\n"}
           (repository/read-files *repo*)))
    (is (= [{:author persistence/app-author
             :changed-paths {"things/1.json" :added
                             "stuff/2.json" :added}}]
           (->> (repository/log *repo* {})
                (map #(select-keys % [:author :changed-paths]))))))

  (testing "one commit for each transaction"
    (db/transact! #(db/save! :things {:entity/id "1", :thing/foo "Changed"}))
    (db/transact! #(db/delete! :stuff "2"))
    (is (= {"things/1.json" "{\n  \"entity/id\": \"1\",\n  \"thing/foo\": \"Changed\"\n}\n"}
           (repository/read-files *repo*)))
    (is (= [{"stuff/2.json" :deleted}
            {"things/1.json" :modified}
            {"things/1.json" :added
             "stuff/2.json" :added}]
           (mapv :changed-paths (repository/log *repo* {})))))

  (testing "the commit message describes the changed files"
    (is (= "Changed stuff/2.json" (first (commit-messages)))))

  (testing "the transaction can replace the commit message"
    (db/transact! {:message "Custom message"}
                  #(db/save! :things {:entity/id "1", :thing/foo "Custom"}))
    (is (= "Custom message" (first (commit-messages)))))

  (testing "no commit if no files changed"
    (let [commit-count (count (commit-messages))]
      (db/transact! #(db/save! :things {:entity/id "1", :thing/foo "Custom"}))
      (is (= commit-count (count (commit-messages))))))

  (testing "if the commit fails, the database is not changed"
    (let [before @db/*collections
          commit-count (count (commit-messages))]
      (is (thrown-with-msg? Exception #"Invalid path: \"things/\.\./1\.json\""
                            (db/transact! #(db/save! :things {:entity/id "../1"}))))
      (is (identical? before @db/*collections))
      (is (= commit-count (count (commit-messages)))))))

(deftest no-repository-test
  (mount/stop)
  (mount/start #'db/*collections #'persistence/repository #'persistence/commit-hook)

  (testing "without a repository, transactions don't commit anything"
    (db/transact! #(db/save! :things {:entity/id "1"}))
    (is (= {:entity/id "1"} (db/get-by-id :things "1")))
    (is (= [] (commit-messages)))))
