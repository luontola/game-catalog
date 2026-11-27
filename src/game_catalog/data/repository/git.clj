(ns game-catalog.data.repository.git
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [game-catalog.data.repository :as repository])
  (:import (java.io File IOException)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files LinkOption)
           (java.time Instant)
           (java.util List Map)))

;;;; Running git

(def ^:private config-overrides
  ;; The repository must work the same, whatever the user's global git config is.
  ["-c" "commit.gpgsign=false"
   "-c" "core.hooksPath=/dev/null"
   "-c" "core.quotepath=off"
   "-c" "push.default=upstream"])

(defn- run-git
  "Runs git in the directory. Throws if the exit code is not allowed."
  [^File dir args & {:keys [input env allowed-exit-codes]
                     :or {allowed-exit-codes #{0}}}]
  (let [command (into ["git"] (concat config-overrides args))
        builder (doto (ProcessBuilder. ^List command)
                  (.directory dir))
        ^Map environment (.environment builder)
        _ (do
            ;; If these are set, git would use some other repository
            (.remove environment "GIT_DIR")
            (.remove environment "GIT_WORK_TREE")
            (.remove environment "GIT_INDEX_FILE")
            (.put environment "LC_ALL" "C")
            (.put environment "GIT_TERMINAL_PROMPT" "0")
            (.putAll environment ^Map (or env {})))
        process (.start builder)
        ;; Read stderr in another thread, so that git doesn't block when its buffer is full
        stderr (future (String. (.readAllBytes (.getErrorStream process)) StandardCharsets/UTF_8))]
    (with-open [stdin (.getOutputStream process)]
      (when input
        (.write stdin (.getBytes ^String input StandardCharsets/UTF_8))))
    (let [stdout (String. (.readAllBytes (.getInputStream process)) StandardCharsets/UTF_8)
          exit (.waitFor process)
          result {:exit exit, :out stdout, :err @stderr}]
      (when-not (contains? allowed-exit-codes exit)
        (throw (ex-info (str "git " (str/join " " args) " failed with exit code " exit ": " (str/trim (:err result)))
                        (assoc result :args args))))
      result)))

(defn- has-commits? [dir]
  (zero? (:exit (run-git dir ["rev-parse" "--verify" "--quiet" "HEAD"]
                         :allowed-exit-codes #{0 1}))))

(defn- has-staged-changes? [dir]
  (= 1 (:exit (run-git dir ["diff" "--cached" "--quiet"]
                       :allowed-exit-codes #{0 1}))))

(defn- author-env [{:keys [name email]}]
  ;; Until there is auth, the author is also the committer
  {"GIT_AUTHOR_NAME" name
   "GIT_AUTHOR_EMAIL" email
   "GIT_COMMITTER_NAME" name
   "GIT_COMMITTER_EMAIL" email})

(defn- commit-staged!
  "Commits the staged changes. Returns the commit ID, or nil if nothing was staged."
  [dir message author]
  (when (has-staged-changes? dir)
    (run-git dir ["commit" "--quiet" "--no-verify" "--cleanup=verbatim" "--file=-"]
             :input message
             :env (author-env author))
    (str/trim (:out (run-git dir ["rev-parse" "HEAD"])))))


;;;; Working tree files

(defn- pathspec-input [paths]
  ;; Literal paths, not patterns
  (str/join (map #(str ":(literal)" % "\u0000") paths)))

(defn- read-file [^File dir path]
  (let [file (io/file dir path)]
    (when (Files/isRegularFile (.toPath file) (make-array LinkOption 0))
      (slurp file :encoding "UTF-8"))))

(defn- write-file! [^File dir path content]
  (let [file (io/file dir path)]
    (if (nil? content)
      (Files/deleteIfExists (.toPath file))
      (do (io/make-parents file)
          (spit file content :encoding "UTF-8")))))

(defn- list-files [^File dir]
  (let [no-follow (into-array [LinkOption/NOFOLLOW_LINKS])]
    (for [^File subdir (.listFiles dir)
          :when (Files/isDirectory (.toPath subdir) no-follow)
          ^File file (.listFiles subdir)
          :when (Files/isRegularFile (.toPath file) no-follow)
          :let [path (str (.getName subdir) "/" (.getName file))]
          :when (repository/valid-path? path)]
      path)))


;;;; Log

(def ^:private log-format
  ;; The records start with \x1e, and the fields end with \x1f. After the fields,
  ;; --name-status -z gives the changed paths as "\0\n<status>\0<path>\0..."
  (str "%x1e" (str/join (map #(str % "%x1f") ["%H" "%P" "%an" "%ae" "%at" "%B"]))))

(def ^:private statuses
  {"A" :added
   "D" :deleted})

(defn- parse-changed-paths [s]
  (->> (str/split s #"\x00")
       (map str/trim)
       (remove str/blank?)
       (partition 2)
       (map (fn [[status path]]
              [path (get statuses status :modified)]))
       (into {})))

(defn- parse-log [out]
  (->> (str/split out #"\x1e")
       (remove str/blank?)
       (mapv (fn [record]
               (let [[id parent-ids author-name author-email time message changed-paths] (str/split record #"\x1f" -1)]
                 {:id id
                  :parent-id (not-empty (first (str/split parent-ids #" ")))
                  :author {:name author-name
                           :email author-email}
                  :time (Instant/ofEpochSecond (parse-long time))
                  :message (str/trimr message)
                  :changed-paths (parse-changed-paths changed-paths)})))))

(defn- parent-commit [dir commit-id]
  (let [{:keys [exit out]} (run-git dir ["rev-parse" "--verify" "--quiet" (str commit-id "^")]
                                    :allowed-exit-codes #{0 1})]
    (when (zero? exit)
      (str/trim out))))


;;;; Repository

(defrecord GitRepository [^File dir]
  repository/Repository

  (read-files [_]
    (->> (list-files dir)
         (map (juxt identity #(read-file dir %)))
         (into {})))

  (commit! [_ {:keys [changes message author] :as commit}]
    (repository/validate-commit! commit)
    (let [old-contents (->> (keys changes)
                            (map (juxt identity #(read-file dir %)))
                            (into {}))
          changes (->> changes
                       (remove (fn [[path content]]
                                 (= content (get old-contents path))))
                       (into {}))
          written (filter #(some? (get changes %)) (keys changes))
          deleted (filter #(nil? (get changes %)) (keys changes))]
      (when (seq changes)
        (try
          (doseq [[path content] changes]
            (write-file! dir path content))
          ;; The paths go through stdin, because the import commits thousands of files
          (when (seq written)
            (run-git dir ["add" "--pathspec-from-file=-" "--pathspec-file-nul"]
                     :input (pathspec-input written)))
          (when (seq deleted)
            (run-git dir ["rm" "--cached" "--quiet" "--ignore-unmatch" "--pathspec-from-file=-" "--pathspec-file-nul"]
                     :input (pathspec-input deleted)))
          (commit-staged! dir message author)
          (catch Throwable t
            (try
              (doseq [[path content] old-contents]
                (write-file! dir path content))
              (run-git dir ["reset" "--quiet" "--pathspec-from-file=-" "--pathspec-file-nul"]
                       :input (pathspec-input (keys changes)))
              (catch Throwable t2
                (.addSuppressed t t2)))
            (throw t))))))

  (commit-uncommitted! [_ {:keys [message author] :as commit}]
    (repository/validate-commit! commit)
    (when-not (str/blank? (:out (run-git dir ["status" "--porcelain"])))
      (run-git dir ["add" "--all"])
      (commit-staged! dir message author)))

  (log [_ {:keys [path limit before] :as opts}]
    (repository/validate-log-options! opts)
    (let [start (cond
                  before (parent-commit dir before)
                  (has-commits? dir) "HEAD")]
      (if (nil? start)
        []
        (parse-log (:out (run-git dir (cond-> ["log" "-z" "--no-renames" "--full-diff" "--name-status"
                                               (str "--format=" log-format)]
                                        limit (conj (str "--max-count=" limit))
                                        true (conj start "--")
                                        path (conj path))))))))

  (read-files-at [_ commit-id paths]
    (run! repository/validate-path! paths)
    (if (nil? commit-id)
      (zipmap paths (repeat nil))
      (do
        (repository/validate-commit-id! commit-id)
        (let [existing (if (empty? paths)
                         #{}
                         (set (str/split-lines (:out (run-git dir (into ["ls-tree" "-r" "--name-only" commit-id "--"] paths))))))]
          (->> paths
               (map (fn [path]
                      [path (when (contains? existing path)
                              (:out (run-git dir ["cat-file" "blob" (str commit-id ":" path)])))]))
               (into {}))))))

  (ignore-file! [_ path]
    (repository/validate-ignored-path! path)
    (let [exclude-file (io/file dir ".git" "info" "exclude")
          rule (str "/" path)
          content (if (.exists exclude-file)
                    (slurp exclude-file :encoding "UTF-8")
                    "")]
      (when-not (contains? (set (str/split-lines content)) rule)
        (io/make-parents exclude-file)
        (spit exclude-file
              (str content
                   (when-not (or (= "" content) (str/ends-with? content "\n"))
                     "\n")
                   rule "\n")
              :encoding "UTF-8"))
      nil))

  (push! [_]
    (let [upstream? (zero? (:exit (run-git dir ["rev-parse" "--abbrev-ref" "--symbolic-full-name" "@{upstream}"]
                                           :allowed-exit-codes #{0 128})))]
      (if-not upstream?
        :no-upstream
        (let [{:keys [exit out] :as result} (run-git dir ["push" "--porcelain"]
                                                     :allowed-exit-codes #{0 1})]
          (cond
            (zero? exit) :pushed
            (re-find #"(?m)^!\t[^\t]*\t\[rejected\]" out) :rejected
            :else (throw (ex-info (str "git push failed: " (str/trim (str out "\n" (:err result))))
                                  result))))))))

(defn open-repository
  "Opens the git repository in the directory. Creates the directory and
   the repository, if they don't exist. Throws if git is not installed."
  [dir]
  (let [dir (.getAbsoluteFile (io/file dir))]
    (.mkdirs dir)
    (try
      (run-git dir ["--version"])
      (catch IOException e
        (throw (ex-info "Cannot run git. Is it installed?" {:dir (str dir)} e))))
    ;; Check the directory itself, because git commands would also
    ;; find a repository in a parent directory
    (when-not (.exists (io/file dir ".git"))
      (run-git dir ["init" "--quiet" "--initial-branch=main"]))
    (->GitRepository dir)))
