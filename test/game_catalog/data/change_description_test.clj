(ns game-catalog.data.change-description-test
  (:require [clojure.string :as str]
            [clojure.test :refer :all]
            [game-catalog.data.change-description :as change-description]))

(def configs
  {:things {:collection-key :things
            :entity-name "Thing"
            :reference-label :thing/name
            :reference-tooltip (fn [thing]
                                 (let [size (str (:thing/size thing))]
                                   (when-not (str/blank? size)
                                     (str "Size " size))))
            :columns [{:column/name "#"}
                      {:column/name "Name"
                       :column/entity-key :thing/name}
                      {:column/name "Size"
                       :column/entity-key :thing/size}
                      {:column/name "Tags"
                       :column/entity-key :thing/tags}
                      {:column/name "Widgets"
                       :column/entity-key :thing/widgets
                       :column/target-collection :widgets}
                      {:column/name "Widget"
                       :column/entity-key :thing/widget
                       :column/target-collection :widgets}
                      {:column/name "Gizmos"
                       :column/entity-key :thing/gizmos
                       :column/target-collection :gizmos
                       :column/back-reference :gizmo/thing
                       :column/read-only? true}]}
   :widgets {:collection-key :widgets
             :entity-name "Widget"
             :reference-label :widget/name
             :columns [{:column/name "Name"
                        :column/entity-key :widget/name}]}})

(def widgets
  {"w1" {:entity/id "w1", :widget/name "Foo"}
   "w2" {:entity/id "w2", :widget/name "Bar"}
   "w3" {:entity/id "w3", :widget/name ""}})

(def thing
  {:entity/id "t1"
   :thing/name "Gazonk"
   :thing/size ""
   :thing/tags ["Red" "Green"]
   :thing/widgets ["w1"]
   :thing/widget nil})

(defn- collections [& things]
  {:widgets widgets
   :things (into {} (map (juxt :entity/id identity)) things)})

(def before (collections thing))

(defn- message
  ([after]
   (message before after))
  ([before after]
   (change-description/commit-message configs before after)))

(defn- changed [& kvs]
  (collections (apply assoc thing kvs)))

(deftest single-value-test
  (testing "changed"
    (is (= "Thing \"Gazonk\": Name changed from \"Gazonk\" to \"Gazonk 2\""
           (message (changed :thing/name "Gazonk 2")))
        "the label is from before the change, so that it can be found by its old name"))

  (testing "set"
    (is (= "Thing \"Gazonk\" (Size 5): Size set to \"5\""
           (message (changed :thing/size 5)))
        "the tooltip is from before the change, unless it was blank"))

  (testing "cleared"
    (is (= "Thing \"Gazonk\": Name cleared (was \"Gazonk\")"
           (message (changed :thing/name "")))))

  (testing "nil and an empty string are both blank, so nothing is described"
    (is (nil? (message (changed :thing/size nil))))))

(deftest list-test
  (testing "added"
    (is (= "Thing \"Gazonk\": Tags added \"Blue\", \"Cyan\""
           (message (changed :thing/tags ["Red" "Green" "Blue" "Cyan"])))))

  (testing "removed"
    (is (= "Thing \"Gazonk\": Tags removed \"Red\""
           (message (changed :thing/tags ["Green"])))))

  (testing "added and removed"
    (is (= "Thing \"Gazonk\": Tags added \"Blue\", removed \"Red\""
           (message (changed :thing/tags ["Green" "Blue"])))))

  (testing "reordered"
    (is (= "Thing \"Gazonk\": Tags reordered"
           (message (changed :thing/tags ["Green" "Red"])))))

  (testing "nil and an empty list are both blank, so nothing is described"
    (is (nil? (message (collections (assoc thing :thing/tags []))
                       (collections (assoc thing :thing/tags nil)))))))

(deftest reference-test
  (testing "the values are the labels of the target entities"
    (is (= "Thing \"Gazonk\": Widgets added \"Bar\""
           (message (changed :thing/widgets ["w1" "w2"]))))
    (is (= "Thing \"Gazonk\": Widget set to \"Foo\""
           (message (changed :thing/widget "w1"))))
    (is (= "Thing \"Gazonk\": Widget changed from \"Foo\" to \"Bar\""
           (message (collections (assoc thing :thing/widget "w1"))
                    (collections (assoc thing :thing/widget "w2"))))))

  (testing "a target with a blank label"
    (is (= "Thing \"Gazonk\": Widgets added \"(no label)\""
           (message (changed :thing/widgets ["w1" "w3"])))))

  (testing "a missing target is shown as its ID"
    (is (= "Thing \"Gazonk\": Widgets added \"w404\""
           (message (changed :thing/widgets ["w1" "w404"])))))

  (testing "a deleted target has its label from before"
    (is (= (str "Thing \"Gazonk\": Widgets removed \"Foo\"; Widget \"Foo\": deleted\n"
                "\n"
                "Thing \"Gazonk\":\n"
                "- Widgets removed \"Foo\"\n"
                "Widget \"Foo\": deleted\n"
                "- Name was \"Foo\"")
           (message (-> (changed :thing/widgets [])
                        (update :widgets dissoc "w1")))))))

(deftest created-test
  (testing "a blank entity"
    (is (= "Thing: created"
           (message (collections) (collections {:entity/id "t2"
                                                :thing/name ""
                                                :thing/tags []})))))

  (testing "an entity with values: the label and tooltip, and the values in the body"
    (is (= (str "Thing \"Gazonk\" (Size 5): created\n"
                "\n"
                "Thing \"Gazonk\" (Size 5): created\n"
                "- Name set to \"Gazonk\"\n"
                "- Size set to \"5\"\n"
                "- Tags added \"Red\"")
           (message (collections) (collections {:entity/id "t2"
                                                :thing/name "Gazonk"
                                                :thing/size 5
                                                :thing/tags ["Red"]})))))

  (testing "an entity with only the tooltip"
    (is (= (str "Thing (Size 5): created\n"
                "\n"
                "Thing (Size 5): created\n"
                "- Size set to \"5\"")
           (message (collections) (collections {:entity/id "t2"
                                                :thing/size 5})))))

  (testing "creating a reference target"
    (is (= "Thing \"Gazonk\": Widgets added \"New\"; Widget \"New\": created"
           (-> (message (-> (changed :thing/widgets ["w1" "w4"])
                            (assoc-in [:widgets "w4"] {:entity/id "w4", :widget/name "New"})))
               (str/split-lines)
               (first))))))

(deftest deleted-test
  (is (= (str "Thing \"Gazonk\": deleted\n"
              "\n"
              "Thing \"Gazonk\": deleted\n"
              "- Name was \"Gazonk\"\n"
              "- Tags removed \"Red\", \"Green\"\n"
              "- Widgets removed \"Foo\"")
         (message (collections)))))

(deftest back-reference-test
  (testing "back reference fields are not described, because their forward references are"
    (is (nil? (message (collections (assoc thing :thing/gizmos ["g1"]))
                       (collections (assoc thing :thing/gizmos ["g1" "g2"])))))
    (is (= (str "Thing \"Gazonk\": deleted\n"
                "\n"
                "Thing \"Gazonk\": deleted\n"
                "- Name was \"Gazonk\"\n"
                "- Tags removed \"Red\", \"Green\"\n"
                "- Widgets removed \"Foo\"")
           (message (collections (assoc thing :thing/gizmos ["g1"]))
                    (collections))))))

(deftest many-fields-test
  (testing "the subject has the field names, and the body has the changes"
    (is (= (str "Thing \"Gazonk\": changed Name, Tags\n"
                "\n"
                "Thing \"Gazonk\":\n"
                "- Name changed from \"Gazonk\" to \"Gazonk 2\"\n"
                "- Tags added \"Blue\"")
           (message (changed :thing/name "Gazonk 2"
                             :thing/tags ["Red" "Green" "Blue"])))))

  (testing "the fields are in column order, then the other keys sorted"
    ;; The tooltip was blank before the change, so it's from after the change
    (is (= "Thing \"Gazonk\" (Size 3): changed Name, Size, thing/bar, thing/foo"
           (-> (message (changed :thing/foo "1"
                                 :thing/bar "2"
                                 :thing/size 3
                                 :thing/name "Gazonk 2"))
               (str/split-lines)
               (first))))))

(deftest subject-length-test
  (let [long-text (apply str (repeat 30 "abcdefghij"))]
    (testing "long values are cut short; the body has them longer"
      (is (= (str "Thing \"Gazonk\": Name changed from \"Gazonk\" to \"" (subs long-text 0 39) "…\"\n"
                  "\n"
                  "Thing \"Gazonk\":\n"
                  "- Name changed from \"Gazonk\" to \"" (subs long-text 0 199) "…\"")
             (message (changed :thing/name long-text)))))

    (testing "if the values don't fit, only the field names"
      (is (= "Thing \"Gazonk\": changed Tags"
             (-> (message (changed :thing/tags ["Red" "Green" (subs long-text 0 50) (subs long-text 50 100)]))
                 (str/split-lines)
                 (first)))))

    (testing "if the field names don't fit, only the number of fields"
      (is (= "Thing \"Gazonk\": changed 8 fields"
             (-> (message (apply changed (mapcat (fn [n] [(keyword "thing" (str "long-field-name-" n)) "x"])
                                                 (range 8))))
                 (str/split-lines)
                 (first)))))

    (testing "if the entities don't fit, only the number of entities"
      (is (= "Changed 5 rows"
             (-> (message (collections) (apply collections (for [n (range 5)]
                                                             {:entity/id (str "t" n)
                                                              :thing/name (str "Thing number " n)})))
                 (str/split-lines)
                 (first)))))))

(deftest large-change-test
  (testing "a body of more than 50 lines is left out, because the diff shows the changes"
    (let [things (fn [n]
                   (for [i (range n)]
                     {:entity/id (str "t" i)
                      :thing/name (str "Thing " i)}))]
      ;; Each created thing has two lines in the body: the entity and its name.
      ;; The message has the subject, an empty line and the body.
      (is (= (+ 2 50) (count (str/split-lines (message (collections) (apply collections (things 25)))))))
      (is (= "Changed 26 rows"
             (message (collections) (apply collections (things 26))))))))

(deftest clean-values-test
  (testing "whitespace becomes one space, and control characters are removed"
    (is (= "Thing \"Gazonk\": Name changed from \"Gazonk\" to \"Foo Bar Baz Gazonk\""
           (message (changed :thing/name "Foo\n\nBar\u0000Baz\u001e\u001fGazonk"))))))

(deftest unchanged-test
  (testing "no changes"
    (is (nil? (message before))))

  (testing "an equal but not identical entity has no changes"
    (is (nil? (message (collections (into {} thing)))))))

(deftest no-config-test
  (testing "as a fallback, uses the the collection key, entity ID and entity keys"
    (is (= "gazonks \"g1\": gazonk/foo set to \"x\""
           (message {:gazonks {"g1" {:entity/id "g1"}}}
                    {:gazonks {"g1" {:entity/id "g1", :gazonk/foo "x"}}})))))

(deftest entity-changes-test
  (is (= [{:collection-key :things
           :entity-id "t1"
           :entity-name "Thing"
           :label "Gazonk"
           :tooltip "Size 5"
           :action :modified
           :fields [{:name "Size", :old nil, :new "5"}
                    {:name "Tags", :added ["Blue"], :removed ["Red"]}
                    {:name "Widgets", :reordered? true}]}]
         (change-description/entity-changes configs
                                            (collections (assoc thing :thing/widgets ["w1" "w2"]))
                                            (collections (assoc thing
                                                           :thing/size 5
                                                           :thing/tags ["Green" "Blue"]
                                                           :thing/widgets ["w2" "w1"]))))))
