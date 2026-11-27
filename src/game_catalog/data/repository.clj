(ns game-catalog.data.repository
  (:require [clojure.string :as str]))

;; A versioned store of text files. It knows only paths and UTF-8 strings;
;; the persistence layer decides what the files contain.
;;
;; The paths are relative to the repository root, with "/" as separator,
;; and they have the form "<dir>/<name>.json". The implementations are not
;; thread-safe: the caller must not write from many threads at the same time.

(defprotocol Repository
  (read-files [repo]
    "Returns all files in the working tree as {path content}.")

  (commit! [repo {:keys [changes message author]}]
    "Writes the changes and commits them. changes is {path content}, where
     nil content deletes the file. author is {:name .. :email ..}.
     All or nothing: if it throws, the working tree is as it was before.
     Returns the new commit ID, or nil if the changes didn't change anything.")

  (commit-uncommitted! [repo {:keys [message author]}]
    "Commits the uncommitted changes in the working tree, for example after
     a crash between writing the files and committing them. Returns the
     commit ID, or nil if there was nothing to commit.")

  (log [repo {:keys [path limit before]}]
    "Returns the commits, newest first, as maps with the keys :id, :parent-id,
     :author, :time (java.time.Instant), :message and :changed-paths
     ({path status}, where status is :added, :modified or :deleted).
     With :path, only the commits which changed that file, but :changed-paths
     has all files of those commits. :before is a commit ID, for paging:
     the result starts from its parent, so new commits don't move the pages.")

  (read-files-at [repo commit-id paths]
    "Returns {path content} as the files were in the commit. A path which
     didn't exist has nil content. A nil commit-id means the empty state
     before the first commit, which is the parent of the first commit.")

  (ignore-file! [repo path]
    "Makes the repository ignore the untracked file, so that
     commit-uncommitted! doesn't commit it. The path is relative to the
     repository root, and it may be any file, not only \"<dir>/<name>.json\".")

  (push! [repo]
    "Pushes to the upstream branch. Returns :pushed, :no-upstream or
     :rejected (non-fast-forward). Throws on other errors, which the
     caller can retry."))


;;;; Validation, which every implementation must do

;; Paths and commit IDs may come from URLs, so they are validated strictly.
;; A path can't go outside the repository, and a commit ID can't be mistaken
;; for a command line option.

(def ^:private path-pattern
  ;; The name can't start with "." or "-", so that it's never "..",
  ;; a hidden file, or mistaken for a command line option.
  #"[a-z][a-z0-9-]*/[A-Za-z0-9_][A-Za-z0-9._-]*\.json")

(defn valid-path? [path]
  (and (string? path)
       (some? (re-matches path-pattern path))))

(defn validate-path! [path]
  (when-not (valid-path? path)
    (throw (ex-info (str "Invalid path: " (pr-str path))
                    {:path path})))
  path)

(def ^:private ignored-path-pattern
  ;; No wildcards or other special characters, so that the ignore rule
  ;; matches only this one file. A name can't start with ".", so it's never "..".
  #"[A-Za-z0-9_][A-Za-z0-9._-]*(/[A-Za-z0-9_][A-Za-z0-9._-]*)*")

(defn validate-ignored-path! [path]
  (when-not (and (string? path)
                 (re-matches ignored-path-pattern path))
    (throw (ex-info (str "Invalid ignored path: " (pr-str path))
                    {:path path})))
  path)

(defn validate-commit-id! [commit-id]
  (when-not (and (string? commit-id)
                 (re-matches #"[0-9a-f]{4,64}" commit-id))
    (throw (ex-info (str "Invalid commit ID: " (pr-str commit-id))
                    {:commit-id commit-id})))
  commit-id)

(defn validate-commit! [{:keys [changes message author]}]
  (doseq [[path content] changes]
    (validate-path! path)
    (when-not (or (nil? content) (string? content))
      (throw (ex-info (str "Invalid content for " path ": " (pr-str content))
                      {:path path}))))
  (when (or (not (string? message))
            (str/blank? message)
            ;; Reserved for parsing the git log output
            (re-find #"[\x00\x1e\x1f]" message))
    (throw (ex-info (str "Invalid commit message: " (pr-str message))
                    {:message message})))
  (when-not (and (map? author)
                 (not (str/blank? (:name author)))
                 (not (str/blank? (:email author))))
    (throw (ex-info (str "Invalid author: " (pr-str author))
                    {:author author}))))

(defn validate-log-options! [{:keys [path limit before]}]
  (some-> path validate-path!)
  (some-> before validate-commit-id!)
  (when-not (or (nil? limit) (pos-int? limit))
    (throw (ex-info (str "Invalid limit: " (pr-str limit))
                    {:limit limit}))))
