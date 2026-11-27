(ns game-catalog.infra.json
  (:require [clojure.walk :as walk]
            [jsonista.core :as json])
  (:import (com.fasterxml.jackson.core.util DefaultIndenter DefaultPrettyPrinter Separators Separators$Spacing)
           (com.fasterxml.jackson.databind ObjectMapper ObjectWriter)))

(def ^:private ^ObjectMapper default-mapper
  (json/object-mapper {:decode-key-fn true}))

(defn ^String write-value-as-string [obj]
  (json/write-value-as-string obj default-mapper))

(defn read-value [^String json]
  (json/read-value json default-mapper))


;;;; Pretty format for files in version control

;; Every map entry and array item is on its own line, so that a diff shows
;; exactly which value changed. The line endings don't depend on the OS.
(def ^:private ^ObjectWriter pretty-writer
  (let [indenter (DefaultIndenter. "  " "\n")
        printer (-> (DefaultPrettyPrinter.)
                    (.withSeparators (-> (Separators/createDefaultInstance)
                                         (.withObjectFieldValueSpacing Separators$Spacing/AFTER)
                                         (.withObjectEmptySeparator "")
                                         (.withArrayEmptySeparator ""))))]
    (.indentObjectsWith printer indenter)
    (.indentArraysWith printer indenter)
    (.writer default-mapper printer)))

(defn- key->string [k]
  (if (keyword? k)
    (subs (str k) 1)
    (str k)))

(defn- sort-map-keys [obj]
  (walk/postwalk (fn [x]
                   (if (map? x)
                     (into (sorted-map-by #(compare (key->string %1) (key->string %2))) x)
                     x))
                 obj))

(defn ^String write-value-as-pretty-string
  "Writes the value as JSON with the map keys sorted, every map entry and
   array item on its own line, and a trailing newline. The output is stable,
   so that it gives readable diffs in version control."
  [obj]
  (str (.writeValueAsString pretty-writer (sort-map-keys obj)) "\n"))
