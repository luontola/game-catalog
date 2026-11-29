(ns game-catalog.testing.util
  (:require [babashka.fs :as fs]
            [clojure.test :refer :all])
  (:import (java.io File)))

;; these can be required to avoid IDE warnings about the built-in clojure.test/is macro special forms
(declare ^{:arglists '([exception-class body])}
         thrown?)
(declare ^{:arglists '([exception-class regex body])}
         thrown-with-msg?)

(defmacro with-fixtures
  "Wraps body with the given fixtures.
   Usage: (with-fixtures [fixture1 fixture2] (testing ...) (testing ...))"
  [fixtures & body]
  `((join-fixtures ~fixtures) (fn [] ~@body)))

(defmacro with-temp-dir
  "Binds sym to a new directory under target/temp, as an absolute File.
   Deletes it afterwards."
  [[sym] & body]
  `(fs/with-temp-dir [dir# {:dir (fs/create-dirs (fs/absolutize "target/temp"))
                            :prefix "test"}]
     (let [~(with-meta sym {:tag `File}) (fs/file dir#)]
       ~@body)))

(defn with-back-references
  "Returns the collections with the missing side of each link added, so that
   test data can list a link on one side only. The added IDs go to the end,
   sorted by ID."
  [fields collections]
  (reduce (fn [result {:keys [collection-key field target-collection back-reference-field]}]
            (update result collection-key
                    update-vals (fn [entity]
                                  (let [listed (vec (get entity field))
                                        referring (->> (vals (get collections target-collection))
                                                       (filter #(some #{(:entity/id entity)} (get % back-reference-field)))
                                                       (map :entity/id)
                                                       (sort))]
                                    (assoc entity field (into listed (remove (set listed) referring)))))))
          collections
          fields))
