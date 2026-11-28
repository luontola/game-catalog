(ns game-catalog.data.persistence-test
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer :all]
            [game-catalog.data.collections :as collections]
            [game-catalog.data.db :as db]
            [game-catalog.data.persistence :as persistence]
            [game-catalog.data.repository :as repository]
            [game-catalog.data.repository.git :as git]
            [game-catalog.testing.fake-repository :as fake]
            [game-catalog.testing.util :refer [thrown-with-msg? with-temp-dir]]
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
        content (persistence/entity->file {} {} :things entity)]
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
      (is (= {} (persistence/file-changes {} before before))))

    (testing "added entity"
      (let [thing-3 {:entity/id "3"}]
        (is (= {"things/3.json" (persistence/entity->file {} {} :things thing-3)}
               (persistence/file-changes {} before (assoc-in before [:things "3"] thing-3))))))

    (testing "modified entity"
      (let [thing-1b (assoc thing-1 :thing/foo "Changed")]
        (is (= {"things/1.json" (persistence/entity->file {} {} :things thing-1b)}
               (persistence/file-changes {} before (assoc-in before [:things "1"] thing-1b))))))

    (testing "deleted entity"
      (is (= {"things/1.json" nil}
             (persistence/file-changes {} before (update before :things dissoc "1")))))

    (testing "added collection"
      (is (= {"gazonks/1.json" (persistence/entity->file {} {} :gazonks {:entity/id "1"})}
             (persistence/file-changes {} before (assoc before :gazonks {"1" {:entity/id "1"}})))))

    (testing "an entity which is equal but not identical has no changes"
      (is (= {} (persistence/file-changes {} before (assoc-in before [:things "1"] (into {} thing-1))))))))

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

  (testing "the commit message describes the changes"
    (is (str/includes? (first (commit-messages))
                       "stuff \"2\": deleted")))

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

(deftest files->collections-test
  (let [file-1 (persistence/entity->file {} {} :things {:entity/id "1", :thing/foo "Foo"})]
    (testing "groups the entities by collection, and has every collection even without files"
      (is (= {:things {"1" {:entity/id "1", :thing/foo "Foo"}}
              :stuff {}}
             (persistence/files->collections [:things :stuff] {"things/1.json" file-1}))))

    (testing "error: unknown collection"
      (is (thrown-with-msg? Exception #"Unknown collection: \"gazonks/1.json\""
                            (persistence/files->collections [:things] {"gazonks/1.json" file-1}))))

    (testing "error: the file name is not the entity ID"
      (is (thrown-with-msg? Exception #"The file name is not the entity ID: \"things/2.json\" has the ID \"1\""
                            (persistence/files->collections [:things] {"things/2.json" file-1}))))

    (testing "error: invalid JSON"
      (is (thrown? Exception
                   (persistence/files->collections [:things] {"things/1.json" "{"}))))))

(defn- import-things []
  {:message "Imported things"
   :collections {:things {"1" {:entity/id "1", :thing/foo "Foo"}}}})

(defn- reset-db! []
  (reset! db/*collections {}))

(deftest load-database!-test
  (let [options {:configs {:things {}, :stuff {}}
                 :ignored-paths []
                 :import import-things}]
    (testing "an empty repository: imports the data and commits it once"
      (persistence/load-database! *repo* options)
      (is (= {:things {"1" {:entity/id "1", :thing/foo "Foo"}}
              :stuff {}}
             @db/*collections))
      (is (= ["Imported things"] (commit-messages))))

    (db/transact! #(db/save! :stuff {:entity/id "2", :stuff/foo "Bar"}))
    (reset-db!)

    (testing "a repository with commits: loads the files, and doesn't import"
      (persistence/load-database! *repo* (assoc options :import #(throw (AssertionError. "should not import"))))
      (is (= {:things {"1" {:entity/id "1", :thing/foo "Foo"}}
              :stuff {"2" {:entity/id "2", :stuff/foo "Bar"}}}
             @db/*collections))
      (is (= 2 (count (commit-messages)))))))

(deftest relative-path-test
  (with-temp-dir [dir]
    (let [repo-dir (io/file dir "repo")]
      (is (= "foo.zip" (persistence/relative-path repo-dir (io/file repo-dir "foo.zip"))))
      (is (= "foo/bar.zip" (persistence/relative-path repo-dir (io/file repo-dir "foo" "bar.zip"))))
      (is (= "foo.zip" (persistence/relative-path (io/file dir "x" ".." "repo") (io/file repo-dir "foo.zip")))
          "the paths are canonicalized")
      (is (nil? (persistence/relative-path repo-dir (io/file dir "foo.zip"))))
      (is (nil? (persistence/relative-path repo-dir (io/file dir "repo2" "foo.zip")))
          "not a prefix of the name")
      (is (nil? (persistence/relative-path repo-dir repo-dir))))))

(deftest import-file-paths-test
  (with-temp-dir [dir]
    (let [repo-dir (io/file dir "repo")]
      (.mkdirs repo-dir)
      (spit (io/file dir "export_foo.zip") "")
      (spit (io/file repo-dir "export_bar.zip") "")
      (spit (io/file repo-dir "other.zip") "")

      (testing "the import directory is the repository: ignore its export files"
        (is (= ["export_bar.zip"] (persistence/import-file-paths repo-dir repo-dir)))
        (is (= ["export_bar.zip"] (persistence/import-file-paths (str repo-dir) (str repo-dir)))))

      (testing "the import directory is outside the repository: nothing to ignore"
        (is (= [] (persistence/import-file-paths repo-dir dir))))

      (testing "the import directory doesn't exist"
        (is (= [] (persistence/import-file-paths repo-dir (io/file dir "missing"))))))))

(deftest load-database!-git-test
  (with-temp-dir [dir]
    (spit (io/file dir "export_foo.zip") "")
    (let [repo (git/open-repository dir)
          options {:configs {:things {}}
                   :ignored-paths (persistence/import-file-paths dir dir)
                   :import import-things}]
      (reset-db!)

      (testing "the import doesn't commit the export file"
        (persistence/load-database! repo options)
        (is (= [{:message "Imported things"
                 :changed-paths {"things/1.json" :added}}]
               (map #(select-keys % [:message :changed-paths]) (repository/log repo {}))))
        (is (.exists (io/file dir "export_foo.zip")))
        (is (= "" (:out (shell/sh "git" "status" "--porcelain" :dir (str dir))))))

      (testing "commits the uncommitted changes"
        (spit (io/file dir "things" "1.json") (persistence/entity->file {} {} :things {:entity/id "1", :thing/foo "Changed"}))
        (reset-db!)
        (persistence/load-database! repo options)
        (is (= {:things {"1" {:entity/id "1", :thing/foo "Changed"}}}
               @db/*collections))
        (is (= [{:message "Recovered uncommitted changes"
                 :changed-paths {"things/1.json" :modified}}
                {:message "Imported things"
                 :changed-paths {"things/1.json" :added}}]
               (map #(select-keys % [:message :changed-paths]) (repository/log repo {}))))))))

(deftest import-baserow-export-test
  (let [{:keys [message collections]} (persistence/import-baserow-export "data")]
    (is (re-matches #"Imported from Baserow export export_.*\.zip" message))
    (is (= (set (keys collections/configs)) (set (keys collections))))
    (is (every? seq (vals collections)))

    (testing "the files give the same entities as the import, and the references agree"
      (let [files (persistence/collections->files collections/configs collections)]
        (is (= {:collections collections
                :fixes []}
               (persistence/reconcile collections/configs (persistence/files->collections (keys collections/configs) files))))))))
