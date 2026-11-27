(ns game-catalog.testing.fake-repository
  (:require [clojure.string :as str]
            [game-catalog.data.repository :as repository])
  (:import (java.time Instant)))

(defn- commit-index [commits commit-id]
  (first (keep-indexed (fn [idx commit]
                         (when (= commit-id (:id commit))
                           idx))
                       commits)))

(defn- find-commit [commits commit-id]
  (if-some [idx (commit-index commits commit-id)]
    (nth commits idx)
    (throw (ex-info (str "Unknown commit: " commit-id) {:commit-id commit-id}))))

(defrecord FakeRepository [*state]
  repository/Repository

  (read-files [_]
    (:files @*state))

  (commit! [_ {:keys [changes message author] :as commit}]
    (repository/validate-commit! commit)
    (let [{:keys [files commits]} @*state
          changes (->> changes
                       (remove (fn [[path content]]
                                 (= content (get files path))))
                       (into {}))]
      (when (seq changes)
        (let [files (reduce (fn [files [path content]]
                              (if (nil? content)
                                (dissoc files path)
                                (assoc files path content)))
                            files
                            changes)
              commit {:id (format "%040x" (inc (count commits)))
                      :parent-id (:id (peek commits))
                      :author author
                      ;; The same precision as git
                      :time (Instant/ofEpochSecond (.getEpochSecond (Instant/now)))
                      :message (str/trimr message)
                      :changed-paths (->> changes
                                          (map (fn [[path content]]
                                                 [path (cond
                                                         (nil? content) :deleted
                                                         (contains? (:files @*state) path) :modified
                                                         :else :added)]))
                                          (into {}))
                      :files files}]
          (reset! *state {:files files
                          :commits (conj commits commit)})
          (:id commit)))))

  (commit-uncommitted! [_ commit]
    ;; The working tree is always committed
    (repository/validate-commit! commit)
    nil)

  (log [_ {:keys [path limit before] :as opts}]
    (repository/validate-log-options! opts)
    (let [commits (:commits @*state)
          older (if before
                  (if-some [idx (commit-index commits before)]
                    (subvec commits 0 idx)
                    [])
                  commits)]
      (cond->> (rseq older)
        path (filter #(contains? (:changed-paths %) path))
        limit (take limit)
        true (mapv #(dissoc % :files)))))

  (read-files-at [_ commit-id paths]
    (run! repository/validate-path! paths)
    (let [files (when (some? commit-id)
                  (repository/validate-commit-id! commit-id)
                  (:files (find-commit (:commits @*state) commit-id)))]
      (->> paths
           (map (juxt identity #(get files %)))
           (into {}))))

  (ignore-file! [_ path]
    ;; The working tree has no other files than the committed ones
    (repository/validate-ignored-path! path)
    nil)

  (push! [_]
    :no-upstream))

(defn fake-repository []
  (->FakeRepository (atom {:files {}
                           :commits []})))
