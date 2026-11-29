(ns game-catalog.ui.spreadsheet.reference-test
  (:require [clojure.test :refer :all]
            [game-catalog.data.db :as db]
            [game-catalog.infra.hiccup :as h]
            [game-catalog.infra.json :as json]
            [game-catalog.testing.html :as html]
            [game-catalog.ui.spreadsheet.reference :as reference]
            [mount.core :as mount])
  (:import (org.jsoup.nodes Document Element)))

(def widgets-config
  {:collection-key :widgets
   :sort-by :widget/name
   :reference-label :widget/name
   :reference-tooltip (fn [widget]
                        (some->> (:widget/size widget)
                                 (str "Size ")))})

(def config
  {:collection-key :things
   :target-configs {:widgets widgets-config}})

(def column
  (assoc reference/column-defaults
    :column/entity-key :thing/widgets
    :column/target-collection :widgets))

(def single-column
  (assoc column :column/max-values 1))

(defn reset-collections-fixture [f]
  (mount/start #'db/*collections)
  (try
    (db/init-collection! :widgets [{:entity/id "w1", :widget/name "Foo", :widget/size 1}
                                   {:entity/id "w2", :widget/name "Bar"}
                                   {:entity/id "w3", :widget/name "Gazonk"}
                                   {:entity/id "w4", :widget/name ""}])
    (f)
    (finally
      (mount/stop))))

(use-fixtures :each reset-collections-fixture)

(defn- render-viewer ^Document [ctx]
  (html/parse-fragment
    (reference/viewer (merge {:config config, :column column, :mode :view} ctx))))

(defn- links [^Document doc]
  (->> (.select doc "a")
       (mapv (fn [^Element a]
               (cond-> {:href (.attr a "href")
                        :text (.text a)}
                 (.hasAttr a "title") (assoc :title (.attr a "title")))))))

(deftest viewer-test
  (testing "renders the referred entities as links, in the order in which they were added"
    (let [doc (render-viewer {:value ["w1" "w2"]})]
      (is (= "Foo, Bar" (html/visualize-html (str (.body doc)))))
      (is (= [{:href "/widgets#w1", :text "Foo", :title "Size 1"}
              {:href "/widgets#w2", :text "Bar"}]
             (links doc))))
    (is (= "Bar, Foo" (html/visualize-html (str (.body (render-viewer {:value ["w2" "w1"]})))))))

  (testing "renders back references in the order in which they were linked"
    (let [back-reference-column (assoc column :column/back-reference :widget/things)]
      (is (= "Gazonk, Foo, Bar" (html/visualize-html (str (.body (render-viewer {:column back-reference-column
                                                                                 :value ["w3" "w1" "w2"]}))))))))

  (testing "renders nothing for no references"
    (is (= "" (html/visualize-html (str (reference/viewer {:config config, :column column, :value nil})))))
    (is (= "" (html/visualize-html (str (reference/viewer {:config config, :column column, :value []}))))))

  (testing "a blank label is replaced with a placeholder, so that the link is visible"
    (is (= [{:href "/widgets#w4", :text "(no label)"}]
           (links (render-viewer {:value ["w4"]})))))

  (testing "missing entities are shown as their IDs, in their place"
    (let [doc (render-viewer {:value ["w404" "w1"]})]
      (is (= "w404, Foo" (html/visualize-html (str (.body doc)))))
      (is (= "w404" (.text (.selectFirst doc "span.missing"))))))

  (testing "edit mode shows plain text without links, so that unsaved changes are not lost"
    (let [doc (render-viewer {:value ["w1" "w2"], :mode :edit})]
      (is (= "Foo, Bar" (html/visualize-html (str (.body doc)))))
      (is (empty? (links doc)))))

  (testing "the picker shows plain text without links, because it's used in edit mode"
    (let [doc (render-viewer {:value ["w1" "w2"], :mode :pick})]
      (is (= "Foo, Bar" (html/visualize-html (str (.body doc)))))
      (is (empty? (links doc))))))

(defn- render-editor ^Document [ctx]
  (html/parse-fragment
    (reference/editor (merge {:config config, :entity {:entity/id "t1"}, :column column, :form-id "things-form-1"} ctx))))

(defn- pills [^Document doc]
  (->> (.select doc "[reference-item]")
       (mapv (fn [^Element pill]
               (let [input (.selectFirst pill "input[type=hidden]")]
                 (cond-> {:value (.attr input "value")
                          :text (.text pill)}
                   (.hasAttr pill "title") (assoc :title (.attr pill "title"))))))))

(defn- add-button-labels [^Document doc]
  (->> (.select doc "[editor-entry-point]")
       (mapv (fn [^Element button]
               (.attr button "aria-label")))))

(deftest editor-test
  (testing "multiple references:"
    (let [doc (render-editor {:value ["w3" "w1"], :focus? true})
          hidden (.selectFirst doc ".reference-editor > input[type=hidden]")
          button (.selectFirst doc "[editor-entry-point]")]
      (testing "an empty hidden value lets removing all references be saved"
        (is (= "things-form-1" (.attr hidden "form")))
        (is (= "thing/widgets" (.attr hidden "name")))
        (is (= "" (.attr hidden "value"))))

      (testing "the referred entities are pills, in the order in which they were added"
        (is (= [{:value "w3", :text "Gazonk ×"}
                {:value "w1", :text "Foo ×", :title "Size 1"}]
               (pills doc)))
        (is (= ["things-form-1" "things-form-1"]
               (mapv #(.attr ^Element % "form") (.select doc "[reference-item] > input"))))
        (is (= ["thing/widgets" "thing/widgets"]
               (mapv #(.attr ^Element % "name") (.select doc "[reference-item] > input")))))

      (testing "each pill has a remove button"
        (is (= ["Remove Gazonk" "Remove Foo"]
               (mapv #(.attr ^Element % "aria-label") (.select doc "[reference-item] button"))))
        (is (= ["button" "button"]
               (mapv #(.attr ^Element % "type") (.select doc "[reference-item] button")))))

      (testing "the add button is the entry point, so it gets the focus"
        (is (.hasAttr button "editor-entry-point"))
        (is (.hasAttr button "autofocus"))
        (is (= "button" (.attr button "type")))
        (is (= ["Add"] (add-button-labels doc))))))

  (testing "no references"
    (let [doc (render-editor {:value []})]
      (is (empty? (pills doc)))
      (is (not (.hasAttr (.selectFirst doc "[editor-entry-point]") "autofocus")))))

  (testing "the buttons save the row and render the editor again, through the request queue of the row's form"
    (let [doc (render-editor {:value ["w1"]})
          add-button (.selectFirst doc "[editor-entry-point]")
          remove-button (.selectFirst doc "[reference-item] button")]
      (is (= "/spreadsheet/things/t1/reference-picker" (.attr add-button "hx-post")))
      (is (= {:column "thing/widgets"} (json/read-value (.attr add-button "hx-vals"))))
      (is (= "/spreadsheet/things/t1/save-reference" (.attr remove-button "hx-post")))
      (is (= {:column "thing/widgets", :remove "w1"} (json/read-value (.attr remove-button "hx-vals"))))
      (doseq [^Element button [add-button remove-button]]
        (is (= "[form='things-form-1']" (.attr button "hx-include")))
        (is (= "#things-form-1:queue last" (.attr button "hx-sync"))))))

  (testing "the focus can go to the remove button of a referred entity"
    (let [doc (render-editor {:value ["w3" "w1"], :focus-item "w3"})]
      (is (= ["things-form-1-thing/widgets-remove-w3"]
             (mapv #(.id ^Element %) (.select doc "[autofocus]"))))))

  (testing "the picker is not in the editor before the user opens it"
    (is (nil? (.selectFirst (render-editor {:value []}) "dialog"))))

  (testing "the open picker comes with the first search results"
    (let [doc (render-editor {:value [], :picker-results (h/raw "<p>Results</p>")})
          dialog (.selectFirst doc ".reference-editor > dialog.reference-picker")
          search (.selectFirst dialog ".reference-search")]
      (is (.hasAttr dialog "auto-show-modal") "the frontend opens it as a modal")
      (is (.hasAttr search "autofocus"))
      (is (= "/spreadsheet/things/t1/reference-search" (.attr search "hx-post")))
      (is (= {:column "thing/widgets"} (json/read-value (.attr search "hx-vals"))))
      (is (= "<p>Results</p>" (.html (.selectFirst dialog ".reference-results"))))))

  (testing "limited to one value:"
    (testing "the button replaces the value instead of adding to it"
      (let [doc (render-editor {:column single-column, :value ["w2"]})]
        (is (= [{:value "w2", :text "Bar ×"}] (pills doc)))
        (is (= ["Replace"] (add-button-labels doc)))))

    (testing "the button adds when there is no value"
      (is (= ["Add"] (add-button-labels (render-editor {:column single-column, :value []})))))

    (testing "with too many values, there is no button, but the values can be removed"
      (let [doc (render-editor {:column single-column, :value ["w2" "w1"], :focus? true})]
        (is (= [] (add-button-labels doc)))
        (is (= ["Remove Bar" "Remove Foo"]
               (mapv #(.attr ^Element % "aria-label") (.select doc "[reference-item] button"))))
        (testing "and the focus goes to the last remove button"
          (is (= ["things-form-1-thing/widgets-remove-w1"]
                 (mapv #(.id ^Element %) (.select doc "[autofocus]"))))))))

  (testing "the buttons have IDs, so that the focus can stay on a button when the editor is rendered again"
    (let [doc (render-editor {:value ["w3" "w1"]})]
      (is (= ["things-form-1-thing/widgets-remove-w3"
              "things-form-1-thing/widgets-remove-w1"
              "things-form-1-thing/widgets-add"]
             (mapv #(.id ^Element %) (.select doc "button"))))))

  (testing "a blank label is replaced with a placeholder"
    (is (= [{:value "w4", :text "(no label) ×"}]
           (pills (render-editor {:value ["w4"]})))))

  (testing "missing entities are kept as pills with their IDs, so that saving will not lose them"
    (let [doc (render-editor {:value ["w1" "w404"]})]
      (is (= [{:value "w1", :text "Foo ×", :title "Size 1"}
              {:value "w404", :text "w404 ×", :title "Missing reference"}]
             (pills doc)))
      (is (= [false true]
             (mapv #(.hasClass ^Element % "missing") (.select doc "[reference-item]")))))))

(deftest search-test
  (let [ctx {:config config, :column column}
        search (fn [query exclude-ids]
                 (update (reference/search ctx query exclude-ids) :entities #(mapv :entity/id %)))]
    (testing "an empty query matches all entities, in the target collection's order"
      (is (= {:entities ["w4" "w2" "w1" "w3"], :more 0}
             (search "" nil))))

    (testing "matches a part of the label, ignoring case and surrounding whitespace"
      (is (= {:entities ["w1"], :more 0}
             (search " fO " nil)))
      (is (= {:entities ["w3"], :more 0}
             (search "zon" nil))))

    (testing "excludes the already referred entities"
      (is (= {:entities ["w4" "w3"], :more 0}
             (search "" ["" "w1" "w2"]))))

    (testing "no matches"
      (is (= {:entities [], :more 0}
             (search "xyz" nil))))

    (testing "returns a limited number of matches, and the number of the others"
      (with-redefs [reference/search-limit 3]
        (is (= {:entities ["w4" "w2" "w1"], :more 1}
               (search "" nil)))))))

(deftest create-button-test
  (let [ctx {:config config, :entity {:entity/id "t1"}, :column column, :form-id "things-form-1"}]
    (testing "creates a target entity with the query as its label"
      (let [button (.selectFirst (html/parse-fragment (reference/create-button ctx " Qux " false)) "button")]
        (is (= "Create Qux" (.text button)))
        (is (not (.hasClass button "highlighted")))
        (is (.hasClass button "reference-create"))
        (is (= "/spreadsheet/things/t1/save-reference" (.attr button "hx-post")))
        (is (= {:column "thing/widgets", :create "Qux"} (json/read-value (.attr button "hx-vals"))))
        (is (= {:widget/name "Qux"}
               (reference/new-entity ctx " Qux "))))))

  (testing "limited to one value: also removes the old reference, to replace it"
    (let [ctx {:config config, :entity {:entity/id "t1"}, :column single-column, :form-id "things-form-1", :value ["w2"]}
          button (.selectFirst (html/parse-fragment (reference/create-button ctx "Qux" false)) "button")]
      (is (= {:column "thing/widgets", :create "Qux", :remove "w2"} (json/read-value (.attr button "hx-vals"))))))

  (testing "the button can be the highlighted option, which the Enter key picks"
    (let [ctx {:config config, :column column, :form-id "things-form-1"}
          button (.selectFirst (html/parse-fragment (reference/create-button ctx "Qux" true)) "button")]
      (is (.hasClass button "reference-create"))
      (is (.hasClass button "highlighted"))))

  (testing "no button for a blank query"
    (is (nil? (reference/create-button {:config config, :column column} " " false))))

  (testing "no button when the label is computed by a function"
    (let [config (assoc-in config [:target-configs :widgets :reference-label] (comp str :widget/size))]
      (is (not (reference/creatable? {:config config, :column column})))
      (is (nil? (reference/create-button {:config config, :column column} "Qux" false))))))

(deftest pick-attrs-test
  (let [ctx {:config config, :entity {:entity/id "t1"}, :column column, :form-id "things-form-1"}
        hx-vals (fn [ctx]
                  (json/read-value (:hx-vals (reference/pick-attrs ctx {:target "w3"}))))]
    (testing "adds a reference"
      (is (= {:column "thing/widgets", :target "w3"}
             (hx-vals (assoc ctx :value ["w1" "w2"])))))

    (testing "limited to one value:"
      (let [ctx (assoc ctx :column single-column)]
        (testing "replaces the old reference"
          (is (= {:column "thing/widgets", :target "w3", :remove "w1"}
                 (hx-vals (assoc ctx :value ["" "w1"])))))

        (testing "adds when there is no reference"
          (is (= {:column "thing/widgets", :target "w3"}
                 (hx-vals (assoc ctx :value [""])))))

        (testing "adds when there are too many references, though the editor has no button for it"
          (is (= {:column "thing/widgets", :target "w3"}
                 (hx-vals (assoc ctx :value ["w1" "w2"])))))))))

(deftest add-reference-test
  (testing "adds the reference to the end"
    (is (= ["w1" "w2"] (reference/add-reference ["w1"] "w2")))
    (is (= ["w1"] (reference/add-reference nil "w1"))))

  (testing "an entity is referred only once"
    (is (= ["w1" "w2"] (reference/add-reference ["w1" "w2"] "w1")))))

(deftest remove-reference-test
  (is (= ["w2"] (reference/remove-reference ["w1" "w2"] "w1")))
  (is (= [] (reference/remove-reference ["w1"] "w1")))
  (is (= ["w1"] (reference/remove-reference ["w1"] "w2"))))

(deftest item-after-test
  (let [ctx {:config config, :column column, :value ["w2" "w1" "w3"]}]
    (testing "the items are in the order in which they were added"
      (is (= "w1" (reference/item-after ctx "w2")))
      (is (= "w3" (reference/item-after ctx "w1"))))

    (testing "nothing is after the last item, or after an unknown item"
      (is (nil? (reference/item-after ctx "w3")))
      (is (nil? (reference/item-after ctx "w404"))))))

(deftest parse-form-params-test
  (testing "the value is a list of IDs"
    (is (= {:thing/widgets ["w1" "w2"]}
           (reference/parse-form-params {"thing/widgets" ["" "w1" "w2"]} column)))
    (is (= {:thing/widgets ["w1"]}
           (reference/parse-form-params {"thing/widgets" "w1"} column)))
    (is (= {:thing/widgets []}
           (reference/parse-form-params {"thing/widgets" ""} column))))

  (testing "also when limited to one value"
    (is (= {:thing/widgets ["w1"]}
           (reference/parse-form-params {"thing/widgets" ["" "w1"]} single-column))))

  (testing "no change when the field is not in the form"
    (is (nil? (reference/parse-form-params {} column)))))
