(ns game-catalog.testing.util
  (:require [babashka.fs :as fs]
            [clojure.test :refer :all]
            [game-catalog.data.db :as db])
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
  "Returns the collections with their back reference fields computed from
   the forward references, sorted by ID. For setting up consistent test data."
  [fields collections]
  (reduce (fn [result {:keys [collection-key field source-collection source-field]}]
            (update result collection-key
                    update-vals (fn [target]
                                  (assoc target field (->> (vals (get collections source-collection))
                                                           (filter #(some #{(:entity/id target)} (db/->ids (get % source-field))))
                                                           (map :entity/id)
                                                           (sort)
                                                           (vec))))))
          collections
          fields))
