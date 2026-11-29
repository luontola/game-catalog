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
                       :column/target-collection :widgets
                       :column/back-reference :widget/things}]}
   :widgets {:collection-key :widgets
             :entity-name "Widget"
             :reference-label :widget/name
             :columns [{:column/name "Name"
                        :column/entity-key :widget/name}
                       {:column/name "Things"
                        :column/entity-key :widget/things
                        :column/target-collection :things
                        :column/back-reference :thing/widgets}]}})

(def widgets
  {"w1" {:entity/id "w1", :widget/name "Foo"}
   "w2" {:entity/id "w2", :widget/name "Bar"}
   "w3" {:entity/id "w3", :widget/name ""}})

(def thing
  {:entity/id "t1"
   :thing/name "Gazonk"
   :thing/size ""
   :thing/tags ["Red" "Green"]
   :thing/widgets ["w1"]})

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
  (testing "an added reference is described as a link, with the labels of the entities"
    (is (= "Linked Thing \"Gazonk\" and Widget \"Bar\""
           (message (changed :thing/widgets ["w1" "w2"])))))

  (testing "a target with a blank label"
    (is (= "Linked Thing \"Gazonk\" and Widget \"(no label)\""
           (message (changed :thing/widgets ["w1" "w3"])))))

  (testing "a missing target is shown as its ID"
    (is (= "Linked Thing \"Gazonk\" and Widget \"w404\""
           (message (changed :thing/widgets ["w1" "w404"])))))

  (testing "a deleted target has its label from before"
    (is (= (str "Widget \"Foo\": deleted; Unlinked Thing \"Gazonk\" and Widget \"Foo\"\n"
                "\n"
                "Widget \"Foo\": deleted\n"
                "- Name was \"Foo\"\n"
                "Unlinked Thing \"Gazonk\" and Widget \"Foo\"")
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
    (is (= "Widget \"New\": created; Linked Thing \"Gazonk\" and Widget \"New\""
           (-> (message (-> (changed :thing/widgets ["w1" "w4"])
                            (assoc-in [:widgets "w4"] {:entity/id "w4", :widget/name "New"})))
               (str/split-lines)
               (first))))))

(deftest deleted-test
  (testing "the links of a deleted entity are described as unlinked"
    (is (= (str "Thing \"Gazonk\": deleted; Unlinked Thing \"Gazonk\" and Widget \"Foo\"\n"
                "\n"
                "Thing \"Gazonk\": deleted\n"
                "- Name was \"Gazonk\"\n"
                "- Tags removed \"Red\", \"Green\"\n"
                "Unlinked Thing \"Gazonk\" and Widget \"Foo\"")
           (message (collections))))))

(def link-configs
  {:things {:collection-key :things
            :entity-name "Thing"
            :reference-label :thing/name
            :columns [{:column/name "Name"
                       :column/entity-key :thing/name}
                      {:column/name "Widgets"
                       :column/entity-key :thing/widgets
                       :column/target-collection :widgets
                       :column/back-reference :widget/things}
                      {:column/name "Parts"
                       :column/entity-key :thing/parts
                       :column/target-collection :things
                       :column/back-reference :thing/part-of}
                      {:column/name "Part Of"
                       :column/entity-key :thing/part-of
                       :column/target-collection :things
                       :column/back-reference :thing/parts}
                      {:column/name "Twins"
                       :column/entity-key :thing/twins
                       :column/target-collection :things
                       :column/back-reference :thing/twins}]}
   :widgets {:collection-key :widgets
             :entity-name "Widget"
             :reference-label :widget/name
             :columns [{:column/name "Name"
                        :column/entity-key :widget/name}
                       {:column/name "Things"
                        :column/entity-key :widget/things
                        :column/target-collection :things
                        :column/back-reference :thing/widgets}]}})

(def linkable
  {:things {"t1" {:entity/id "t1", :thing/name "Foo", :thing/widgets [], :thing/parts [], :thing/part-of [], :thing/twins []}
            "t2" {:entity/id "t2", :thing/name "Bar", :thing/widgets [], :thing/parts [], :thing/part-of [], :thing/twins []}}
   :widgets {"w1" {:entity/id "w1", :widget/name "Gazonk", :widget/things []}
             "w2" {:entity/id "w2", :widget/name "Qux", :widget/things []}
             "w3" {:entity/id "w3", :widget/name "Quux", :widget/things []}}})

(defn- link-message [before & links]
  (let [after (reduce (fn [collections [collection-key entity-id field ids]]
                        (assoc-in collections [collection-key entity-id field] ids))
                      before
                      links)]
    (change-description/commit-message link-configs before after)))

(deftest link-test
  (testing "a link is stored on both sides, but described once"
    (is (= "Linked Thing \"Foo\" and Widget \"Gazonk\""
           (link-message linkable
                         [:things "t1" :thing/widgets ["w1"]]
                         [:widgets "w1" :widget/things ["t1"]]))))

  (testing "a link which only one side has is described too"
    (is (= "Linked Thing \"Foo\" and Widget \"Gazonk\""
           (link-message linkable [:widgets "w1" :widget/things ["t1"]]))))

  (testing "a replace is unlinked, then linked"
    (is (= "Unlinked Thing \"Foo\" and Widget \"Gazonk\"; Linked Thing \"Foo\" and Widget \"Qux\""
           (link-message (-> linkable
                             (assoc-in [:things "t1" :thing/widgets] ["w1"])
                             (assoc-in [:widgets "w1" :widget/things] ["t1"]))
                         [:things "t1" :thing/widgets ["w2"]]
                         [:widgets "w1" :widget/things []]
                         [:widgets "w2" :widget/things ["t1"]]))))

  (testing "a change of order only is a field change of one entity"
    (is (= "Thing \"Foo\": Widgets reordered"
           (link-message (-> linkable
                             (assoc-in [:things "t1" :thing/widgets] ["w1" "w2"])
                             (assoc-in [:widgets "w1" :widget/things] ["t1"])
                             (assoc-in [:widgets "w2" :widget/things] ["t1"]))
                         [:things "t1" :thing/widgets ["w2" "w1"]]))))

  (testing "two columns of the same collection: the entities are in the order of the columns, which are named"
    (is (= "Linked Thing \"Foo\" and Thing \"Bar\" (Parts / Part Of)"
           (link-message linkable
                         [:things "t1" :thing/parts ["t2"]]
                         [:things "t2" :thing/part-of ["t1"]])))
    (is (= "Linked Thing \"Bar\" and Thing \"Foo\" (Parts / Part Of)"
           (link-message linkable
                         [:things "t2" :thing/parts ["t1"]]
                         [:things "t1" :thing/part-of ["t2"]]))))

  (testing "a column which is its own back reference: the entities are in the order of their labels, and the column is named once"
    (is (= "Linked Thing \"Bar\" and Thing \"Foo\" (Twins)"
           (link-message linkable
                         [:things "t1" :thing/twins ["t2"]]
                         [:things "t2" :thing/twins ["t1"]]))))

  (testing "a column which is its own back reference, and the only pair of its collection, is not named"
    (let [link-configs (update-in link-configs [:things :columns]
                                  (fn [columns]
                                    (vec (remove #(#{:thing/parts :thing/part-of} (:column/entity-key %)) columns))))]
      (is (= "Linked Thing \"Bar\" and Thing \"Foo\""
             (change-description/commit-message link-configs
                                                linkable
                                                (-> linkable
                                                    (assoc-in [:things "t1" :thing/twins] ["t2"])
                                                    (assoc-in [:things "t2" :thing/twins] ["t1"])))))))

  (testing "two collections which are linked by more than one pair of columns: the columns are named"
    (let [link-configs (-> link-configs
                           (update-in [:things :columns] conj {:column/name "Main Widget"
                                                               :column/entity-key :thing/main-widget
                                                               :column/target-collection :widgets
                                                               :column/back-reference :widget/main-things})
                           (update-in [:widgets :columns] conj {:column/name "Main Things"
                                                                :column/entity-key :widget/main-things
                                                                :column/target-collection :things
                                                                :column/back-reference :thing/main-widget}))]
      (is (= "Linked Thing \"Foo\" and Widget \"Gazonk\" (Main Widget / Main Things)"
             (change-description/commit-message link-configs
                                                linkable
                                                (-> linkable
                                                    (assoc-in [:things "t1" :thing/main-widget] ["w1"])
                                                    (assoc-in [:widgets "w1" :widget/main-things] ["t1"])))))))

  (testing "if the links don't fit in the subject, only the number of links"
    (let [long-name (apply str (repeat 4 "abcdefghij"))
          before (update linkable :widgets update-vals #(assoc % :widget/name long-name))]
      (is (= (str "2 links added\n"
                  "\n"
                  "Linked Thing \"Foo\" and Widget \"" long-name "\"\n"
                  "Linked Thing \"Foo\" and Widget \"" long-name "\"")
             (link-message before
                           [:things "t1" :thing/widgets ["w1" "w2"]]
                           [:widgets "w1" :widget/things ["t1"]]
                           [:widgets "w2" :widget/things ["t1"]])))))

  (testing "the number of rows counts the linked entities"
    (is (= "Changed 6 rows"
           (-> (change-description/commit-message
                 link-configs
                 linkable
                 (reduce (fn [collections n]
                           (-> collections
                               (assoc-in [:things (str "new" n)] {:entity/id (str "new" n)
                                                                  :thing/name (str "Thing number " n)
                                                                  :thing/widgets ["w1"]})
                               (update-in [:widgets "w1" :widget/things] conj (str "new" n))))
                         linkable
                         (range 5)))
               (str/split-lines)
               (first))))))

(deftest link-changes-test
  (is (= [{:action :linked
           :entities [{:collection-key :things
                       :entity-id "t1"
                       :entity-name "Thing"
                       :label "Foo"
                       :tooltip nil
                       :field-name "Widgets"}
                      {:collection-key :widgets
                       :entity-id "w1"
                       :entity-name "Widget"
                       :label "Gazonk"
                       :tooltip nil
                       :field-name "Things"}]
           :ambiguous? false}]
         (change-description/link-changes link-configs
                                          linkable
                                          (-> linkable
                                              (assoc-in [:things "t1" :thing/widgets] ["w1"])
                                              (assoc-in [:widgets "w1" :widget/things] ["t1"]))))))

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
