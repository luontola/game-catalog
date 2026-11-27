(ns game-catalog.infra.json-test
  (:require [clojure.test :refer :all]
            [game-catalog.infra.json :as json]))

(deftest write-value-as-pretty-string-test
  (testing "sorts the keys and puts every map entry and array item on its own line"
    (is (= (str "{\n"
                "  \"entity/id\": \"abc\",\n"
                "  \"thing/bar\": [\n"
                "    \"Foo\",\n"
                "    \"Bar\"\n"
                "  ],\n"
                "  \"thing/foo\": \"2020-01-01\"\n"
                "}\n")
           (json/write-value-as-pretty-string {:thing/foo "2020-01-01"
                                               :thing/bar ["Foo" "Bar"]
                                               :entity/id "abc"}))))

  (testing "keeps the order of array items"
    (is (= "[\n  \"b\",\n  \"a\",\n  \"c\"\n]\n"
           (json/write-value-as-pretty-string ["b" "a" "c"]))))

  (testing "sorts the keys in the order of the written strings"
    ;; "-" is before "/", but the namespace "foo" is before "foo-bar"
    (is (= "{\n  \"foo-bar/x\": 1,\n  \"foo/x\": 2\n}\n"
           (json/write-value-as-pretty-string {:foo/x 2, :foo-bar/x 1}))))

  (testing "sorts the keys of nested maps"
    (is (= "{\n  \"a\": {\n    \"x\": 1,\n    \"y\": 2\n  }\n}\n"
           (json/write-value-as-pretty-string {:a {:y 2, :x 1}}))))

  (testing "empty values"
    (is (= (str "{\n"
                "  \"thing/array\": [],\n"
                "  \"thing/map\": {},\n"
                "  \"thing/nil\": null,\n"
                "  \"thing/string\": \"\"\n"
                "}\n")
           (json/write-value-as-pretty-string {:thing/nil nil
                                               :thing/string ""
                                               :thing/array []
                                               :thing/map {}}))))

  (testing "line breaks inside strings are escaped"
    (is (= "\"foo\\nbar\"\n"
           (json/write-value-as-pretty-string "foo\nbar")))))

(deftest pretty-string-round-trip-test
  (let [value {:entity/id "abc"
               :thing/nil nil
               :thing/string ""
               :thing/text "Foo\n\"Bar\""
               :thing/number 2017
               :thing/empty []
               :thing/array ["Foo" "Bar"]}
        written (json/write-value-as-pretty-string value)]
    (testing "reading gives back the same value"
      (is (= value (json/read-value written))))

    (testing "writing again gives the same string"
      (is (= written (json/write-value-as-pretty-string (json/read-value written)))))))
