(ns game-catalog.data.repository-contract-test
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer :all]
            [game-catalog.data.repository :as repository]
            [game-catalog.data.repository.git :as git]
            [game-catalog.testing.fake-repository :as fake]
            [game-catalog.testing.util :refer [thrown-with-msg? with-temp-dir]])
  (:import (java.time Duration Instant)))

(def author {:name "Foo Bar", :email "foo@example.com"})

(defn- commit! [repo changes message]
  (repository/commit! repo {:changes changes
                            :message message
                            :author author}))

(defn- recent? [^Instant time]
  (< (Math/abs (.toSeconds (Duration/between time (Instant/now)))) 10))

(defn contract-tests
  "Tests which every Repository implementation must pass.
   new-repo is a function which returns a new, empty repository."
  [new-repo]
  (testing "new repository is empty"
    (let [repo (new-repo)]
      (is (= {} (repository/read-files repo)))
      (is (= [] (repository/log repo {})))
      (is (= :no-upstream (repository/push! repo)))))

  (testing "commit! writes the files and makes a commit"
    (let [repo (new-repo)
          id (commit! repo {"foo/1.json" "one\n"
                            "bar/2.json" "two\n"}
                      "First commit")]
      (is (string? id))
      (is (= {"foo/1.json" "one\n"
              "bar/2.json" "two\n"}
             (repository/read-files repo)))
      (let [[commit & more] (repository/log repo {})]
        (is (empty? more))
        (is (= {:id id
                :parent-id nil
                :author author
                :message "First commit"
                :changed-paths {"foo/1.json" :added
                                "bar/2.json" :added}}
               (dissoc commit :time)))
        (is (recent? (:time commit))))))

  (testing "commit! adds, modifies and deletes files"
    (let [repo (new-repo)
          id1 (commit! repo {"foo/1.json" "one\n"
                             "foo/2.json" "two\n"}
                       "First commit")
          id2 (commit! repo {"foo/1.json" "one v2\n"
                             "foo/2.json" nil
                             "foo/3.json" "three\n"}
                       "Second commit")]
      (is (= {"foo/1.json" "one v2\n"
              "foo/3.json" "three\n"}
             (repository/read-files repo)))
      (is (= [{:id id2
               :parent-id id1
               :changed-paths {"foo/1.json" :modified
                               "foo/2.json" :deleted
                               "foo/3.json" :added}}
              {:id id1
               :parent-id nil
               :changed-paths {"foo/1.json" :added
                               "foo/2.json" :added}}]
             (->> (repository/log repo {})
                  (map #(select-keys % [:id :parent-id :changed-paths]))))))

    (testing "- only the changed files are in the commit"
      (let [repo (new-repo)]
        (commit! repo {"foo/1.json" "one\n"
                       "foo/2.json" "two\n"}
                 "First commit")
        (commit! repo {"foo/1.json" "one\n"
                       "foo/2.json" "two v2\n"}
                 "Second commit")
        (is (= {"foo/2.json" :modified}
               (:changed-paths (first (repository/log repo {})))))))

    (testing "- no commit if nothing changed"
      (let [repo (new-repo)]
        (commit! repo {"foo/1.json" "one\n"} "First commit")
        (is (nil? (commit! repo {"foo/1.json" "one\n"
                                 "foo/2.json" nil}
                           "Second commit")))
        (is (= 1 (count (repository/log repo {}))))
        (is (nil? (commit! repo {} "Third commit")))
        (is (= 1 (count (repository/log repo {})))))))

  (testing "commit messages are kept as they are, except for trailing whitespace"
    (let [repo (new-repo)
          message "Summary line\n\n# Not a comment\nUnicode: åäö 🎮"]
      (commit! repo {"foo/1.json" "one\n"} (str message "\n\n"))
      (is (= message (:message (first (repository/log repo {})))))))

  (testing "file contents are kept as they are"
    (let [repo (new-repo)
          content "{\n  \"foo\": \"åäö 🎮\"\n}"] ; no trailing newline
      (commit! repo {"foo/1.json" content} "Commit")
      (is (= {"foo/1.json" content} (repository/read-files repo)))
      (is (= {"foo/1.json" content} (repository/read-files-at repo (:id (first (repository/log repo {}))) ["foo/1.json"])))))

  (testing "commit-uncommitted! does nothing if there are no uncommitted changes"
    (let [repo (new-repo)]
      (is (nil? (repository/commit-uncommitted! repo {:message "Recover", :author author})))
      (commit! repo {"foo/1.json" "one\n"} "Commit")
      (is (nil? (repository/commit-uncommitted! repo {:message "Recover", :author author})))
      (is (= 1 (count (repository/log repo {}))))))

  (testing "log"
    (let [repo (new-repo)
          id1 (commit! repo {"foo/1.json" "v1\n"} "Commit 1")
          id2 (commit! repo {"foo/2.json" "v1\n"} "Commit 2")
          id3 (commit! repo {"foo/1.json" "v2\n", "foo/2.json" "v2\n"} "Commit 3")
          id4 (commit! repo {"foo/2.json" "v3\n"} "Commit 4")
          ids (fn [opts]
                (mapv :id (repository/log repo opts)))]
      (testing "- newest first"
        (is (= [id4 id3 id2 id1] (ids {}))))

      (testing "- :limit"
        (is (= [id4 id3] (ids {:limit 2}))))

      (testing "- :before"
        (is (= [id2 id1] (ids {:before id3})))
        (is (= [] (ids {:before id1}))))

      (testing "- :path"
        (is (= [id3 id1] (ids {:path "foo/1.json"})))
        (is (= [] (ids {:path "foo/nope.json"}))))

      (testing "- :path has all the changed paths of the commits"
        (is (= {"foo/1.json" :modified
                "foo/2.json" :modified}
               (:changed-paths (first (repository/log repo {:path "foo/1.json"}))))))

      (testing "- all options together"
        (is (= [id3] (ids {:path "foo/2.json", :before id4, :limit 1})))
        (is (= [id2] (ids {:path "foo/2.json", :before id3, :limit 1}))))

      (testing "- unknown :before commit"
        (is (= [] (ids {:before "0123456789abcdef0123456789abcdef01234567"}))))))

  (testing "read-files-at"
    (let [repo (new-repo)
          id1 (commit! repo {"foo/1.json" "v1\n"} "Commit 1")
          id2 (commit! repo {"foo/1.json" "v2\n", "foo/2.json" "v1\n"} "Commit 2")
          id3 (commit! repo {"foo/1.json" nil} "Commit 3")]
      (is (= {"foo/1.json" "v1\n", "foo/2.json" nil}
             (repository/read-files-at repo id1 ["foo/1.json" "foo/2.json"])))
      (is (= {"foo/1.json" "v2\n", "foo/2.json" "v1\n"}
             (repository/read-files-at repo id2 ["foo/1.json" "foo/2.json"])))
      (is (= {"foo/1.json" nil, "foo/2.json" "v1\n"}
             (repository/read-files-at repo id3 ["foo/1.json" "foo/2.json"])))
      (is (= {} (repository/read-files-at repo id3 [])))

      (testing "- nil commit is the state before the first commit"
        (is (= {"foo/1.json" nil}
               (repository/read-files-at repo nil ["foo/1.json"]))))

      (testing "- unknown commit"
        (is (thrown? Exception
                     (repository/read-files-at repo "0123456789abcdef0123456789abcdef01234567" ["foo/1.json"]))))))

  (testing "validation"
    (let [repo (new-repo)]
      (testing "- paths"
        (doseq [path ["/foo/1.json"
                      "../1.json"
                      "foo/../1.json"
                      "foo/..json"
                      "foo/.1.json"
                      "foo/-1.json"
                      "foo/bar/1.json"
                      "1.json"
                      "foo/1.txt"
                      "Foo/1.json"
                      "foo\\1.json"
                      ""
                      nil]]
          (is (thrown-with-msg? Exception #"^Invalid path: "
                                (commit! repo {path "content"} "Commit"))
              (pr-str path))
          (is (thrown-with-msg? Exception #"^Invalid path: "
                                (repository/read-files-at repo nil [path]))
              (pr-str path)))
        (is (thrown-with-msg? Exception #"^Invalid path: "
                              (repository/log repo {:path "../1.json"}))))

      (testing "- commit IDs"
        (doseq [commit-id ["HEAD" "--output=foo" "abc" "0123456789ABCDEF" "" 123]]
          (is (thrown-with-msg? Exception #"^Invalid commit ID: "
                                (repository/read-files-at repo commit-id ["foo/1.json"]))
              (pr-str commit-id))
          (is (thrown-with-msg? Exception #"^Invalid commit ID: "
                                (repository/log repo {:before commit-id}))
              (pr-str commit-id))))

      (testing "- content"
        (is (thrown-with-msg? Exception #"^Invalid content for foo/1.json: "
                              (commit! repo {"foo/1.json" 123} "Commit"))))

      (testing "- messages"
        (doseq [message [nil "" " \n " "foo\u001ebar" "foo\u001fbar" "foo\u0000bar"]]
          (is (thrown-with-msg? Exception #"^Invalid commit message: "
                                (commit! repo {"foo/1.json" "one\n"} message))
              (pr-str message))
          (is (thrown-with-msg? Exception #"^Invalid commit message: "
                                (repository/commit-uncommitted! repo {:message message, :author author}))
              (pr-str message))))

      (testing "- authors"
        (doseq [author [nil {} {:name "Foo"} {:email "foo@example.com"} {:name "", :email "foo@example.com"}]]
          (is (thrown-with-msg? Exception #"^Invalid author: "
                                (repository/commit! repo {:changes {"foo/1.json" "one\n"}
                                                          :message "Commit"
                                                          :author author}))
              (pr-str author))))

      (testing "- ignored paths"
        (doseq [path ["/foo.zip"
                      "../foo.zip"
                      "foo/../bar.zip"
                      ".foo"
                      "foo/"
                      "*.zip"
                      "!foo.zip"
                      "#foo.zip"
                      "foo bar.zip"
                      "foo\nbar.zip"
                      "foo\\bar.zip"
                      ""
                      nil]]
          (is (thrown-with-msg? Exception #"^Invalid ignored path: "
                                (repository/ignore-file! repo path))
              (pr-str path))))

      (testing "- limit"
        (doseq [limit [0 -1 1.5 "1"]]
          (is (thrown-with-msg? Exception #"^Invalid limit: "
                                (repository/log repo {:limit limit}))
              (pr-str limit))))

      (testing "- nothing was written"
        (is (= {} (repository/read-files repo)))
        (is (= [] (repository/log repo {})))))))

(deftest fake-repository-test
  (contract-tests fake/fake-repository))


;;;; Git

(defn- sh-git [dir & args]
  (let [{:keys [exit out err]} (apply shell/sh "git"
                                      "-c" "commit.gpgsign=false"
                                      "-c" "user.name=Test"
                                      "-c" "user.email=test@example.com"
                                      (concat args [:dir (str dir)]))]
    (when-not (zero? exit)
      (throw (ex-info (str "git " (str/join " " args) " failed: " err) {})))
    out))

(deftest git-repository-test
  (with-temp-dir [dir]
    (let [counter (atom 0)]
      (contract-tests #(git/open-repository (io/file dir (str "repo" (swap! counter inc)))))))

  (testing "open-repository"
    (with-temp-dir [dir]
      (testing "- creates the directory and the repository"
        (let [repo-dir (io/file dir "foo" "bar")
              repo (git/open-repository repo-dir)]
          (is (.exists (io/file repo-dir ".git")))
          (commit! repo {"foo/1.json" "one\n"} "Commit")

          (testing "- opens an existing repository"
            (let [repo (git/open-repository repo-dir)]
              (is (= {"foo/1.json" "one\n"} (repository/read-files repo)))
              (is (= 1 (count (repository/log repo {}))))))))

      (testing "- creates its own repository inside another repository"
        (let [parent-dir (io/file dir "parent")
              _ (git/open-repository parent-dir)
              repo-dir (io/file parent-dir "child")
              repo (git/open-repository repo-dir)]
          (is (.exists (io/file repo-dir ".git")))
          (commit! repo {"foo/1.json" "one\n"} "Commit")
          (is (= [] (repository/log (git/open-repository parent-dir) {})))))))

  (testing "read-files ignores other files"
    (with-temp-dir [dir]
      (let [repo (git/open-repository dir)]
        (doseq [path ["README.md"
                      "foo.json"
                      "foo/1.txt"
                      "foo/.1.json"
                      "foo/bar/1.json"
                      "Foo/1.json"]]
          (let [file (io/file dir path)]
            (io/make-parents file)
            (spit file "ignored")))
        (spit (io/file dir "foo" "1.json") "one\n")
        (is (= {"foo/1.json" "one\n"} (repository/read-files repo))))))

  (testing "commit-uncommitted! commits the changes in the working tree"
    (with-temp-dir [dir]
      (let [repo (git/open-repository dir)]
        (commit! repo {"foo/1.json" "one\n"
                       "foo/2.json" "two\n"}
                 "First commit")
        (spit (io/file dir "foo" "1.json") "one v2\n")
        (io/delete-file (io/file dir "foo" "2.json"))
        (spit (io/file dir "foo" "3.json") "three\n")
        (let [id (repository/commit-uncommitted! repo {:message "Recover", :author author})]
          (is (= {:id id
                  :author author
                  :message "Recover"
                  :changed-paths {"foo/1.json" :modified
                                  "foo/2.json" :deleted
                                  "foo/3.json" :added}}
                 (select-keys (first (repository/log repo {})) [:id :author :message :changed-paths])))
          (is (= "" (sh-git dir "status" "--porcelain")))))))

  (testing "ignore-file! makes commit-uncommitted! skip the file"
    (with-temp-dir [dir]
      (let [repo (git/open-repository dir)
            exclude-file (io/file dir ".git" "info" "exclude")]
        (spit (io/file dir "foo.zip") "ignored")
        (spit (io/file dir "bar.zip") "not ignored")
        (io/make-parents (io/file dir "foo" "1.json"))
        (spit (io/file dir "foo" "1.json") "one\n")
        (is (nil? (repository/ignore-file! repo "foo.zip")))

        (testing "- adds the rule only once, after the existing rules"
          (let [content (slurp exclude-file)]
            (repository/ignore-file! repo "foo.zip")
            (is (= content (slurp exclude-file)))
            (is (str/ends-with? content "\n/foo.zip\n"))))

        (repository/commit-uncommitted! repo {:message "Recover", :author author})
        (is (= {"bar.zip" :added
                "foo/1.json" :added}
               (:changed-paths (first (repository/log repo {})))))
        (is (= "" (sh-git dir "status" "--porcelain"))))))

  (testing "commit! restores the working tree if it fails"
    (with-temp-dir [dir]
      (let [repo (git/open-repository dir)
            lock-file (io/file dir ".git" "index.lock")]
        (commit! repo {"foo/1.json" "one\n"
                       "foo/2.json" "two\n"}
                 "First commit")
        (spit lock-file "") ; makes git fail
        (is (thrown-with-msg? Exception #"index\.lock"
                              (commit! repo {"foo/1.json" "one v2\n"
                                             "foo/2.json" nil
                                             "foo/3.json" "three\n"}
                                       "Second commit")))
        (io/delete-file lock-file)
        (is (= {"foo/1.json" "one\n"
                "foo/2.json" "two\n"}
               (repository/read-files repo)))
        (is (= "" (sh-git dir "status" "--porcelain")))
        (is (= 1 (count (repository/log repo {})))))))

  (testing "push!"
    (with-temp-dir [dir]
      (let [remote-dir (io/file dir "remote.git")
            _ (sh-git dir "init" "--quiet" "--bare" "--initial-branch=main" (str remote-dir))
            local-dir (io/file dir "local")
            repo (git/open-repository local-dir)]
        (commit! repo {"foo/1.json" "one\n"} "First commit")
        (sh-git local-dir "remote" "add" "origin" (str remote-dir))

        (testing "- does nothing without an upstream branch"
          (is (= :no-upstream (repository/push! repo))))

        (sh-git local-dir "push" "--quiet" "--set-upstream" "origin" "main")

        (testing "- pushes to the upstream branch"
          (let [id (commit! repo {"foo/1.json" "one v2\n"} "Second commit")]
            (is (= :pushed (repository/push! repo)))
            (is (= id (str/trim (sh-git remote-dir "rev-parse" "main"))))))

        (testing "- rejected if the remote has commits which the local doesn't have"
          (let [other-dir (io/file dir "other")]
            (sh-git dir "clone" "--quiet" (str remote-dir) (str other-dir))
            (spit (io/file other-dir "foo" "1.json") "other\n")
            (sh-git other-dir "commit" "--quiet" "--all" "--message" "Other commit")
            (sh-git other-dir "push" "--quiet")
            (commit! repo {"foo/1.json" "one v3\n"} "Third commit")
            (is (= :rejected (repository/push! repo)))))

        (testing "- throws on other errors"
          (sh-git local-dir "remote" "set-url" "origin" (str (io/file dir "nope.git")))
          (is (thrown? Exception (repository/push! repo))))))))
