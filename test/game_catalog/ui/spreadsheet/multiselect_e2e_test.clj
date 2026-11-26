(ns ^:slow game-catalog.ui.spreadsheet.multiselect-e2e-test
  (:require [clojure.test :refer :all]
            [game-catalog.data.db :as db]
            [game-catalog.infra.assets :as assets]
            [game-catalog.infra.html :as infra.html]
            [game-catalog.testing.browser :as browser]
            [game-catalog.testing.html :as html]
            [game-catalog.ui.layout :as layout]
            [game-catalog.ui.spreadsheet :as spreadsheet]
            [game-catalog.ui.spreadsheet.multiselect :as multiselect])
  (:import (com.microsoft.playwright Locator$WaitForOptions)
           (com.microsoft.playwright.options WaitForSelectorState)))

;; TODO: consider rewriting these tests

(def things-config
  {:collection-key :things
   :id-generator spreadsheet/sequential-id-generator
   :sort-by :thing/name
   :columns [{:column/name "Name"
              :column/entity-key :thing/name}
             (assoc multiselect/column-defaults
               :column/name "Multiy"
               :column/entity-key :thing/multiy
               :column/options ["Foo" "Bar" "Gazonk"])]})

(defn things-page-handler [_request]
  (-> (spreadsheet/table things-config)
      (layout/page)
      (infra.html/response)))

(def test-routes
  [["/"
    {:get {:handler things-page-handler}}]
   (spreadsheet/make-routes things-config)])

(use-fixtures :once (partial browser/fixture test-routes))

(defn wait-for-edit-mode []
  (.waitFor (browser/locator "tr.editing")))

(defn wait-for-view-mode []
  (.waitFor (browser/locator "tr.editing")
            (-> (Locator$WaitForOptions.)
                (.setState WaitForSelectorState/HIDDEN))))

(deftest multiselect-edit-mode-test
  (let [keyboard (.keyboard browser/*page*)]
    (db/init-collection! :things [{:entity/id "1"
                                   :thing/name "Example"
                                   :thing/multiy ["Foo"]}])
    (browser/navigate! "/")

    (testing "renders selected values"
      (is (= (html/normalize-whitespace "
              Name     Multiy
              Example  Foo")
             (html/visualize-html (browser/locator "table")))))

    (testing "saves multiple selected values"
      (.dblclick (browser/locator "td.column-multiselect:text-is('Foo')"))
      (wait-for-edit-mode)

      (let [select (browser/locator "tr.editing select[name='thing/multiy']")]
        (is (some? (.getAttribute select "multiple"))))

      (reset! browser/*request-log [])
      (.evaluate browser/*page* "
        const select = document.querySelector(\"tr.editing select[name='thing/multiy']\");
        for (const option of select.options) {
          option.selected = ['Foo', 'Bar'].includes(option.value);
        }
        select.dispatchEvent(new Event('change', {bubbles: true}));
      ")

      (.press keyboard "Enter")
      (wait-for-view-mode)

      (is (= [{:method "POST", :path "/spreadsheet/things/1/save-and-continue"} ; changing the selection
              {:method "POST", :path "/spreadsheet/things/1/save"}] ; exiting edit mode
             @browser/*request-log))
      (is (= ["Foo" "Bar"]
             (:thing/multiy (db/get-by-id :things "1"))))
      (is (= "Foo, Bar"
             (html/visualize-html (browser/locator "td.column-multiselect:text-is('Foo, Bar')")))))

    (testing "Cmd-Enter focuses the select, not the hidden input, on the new row"
      (.click (browser/locator "td.column-multiselect:text-is('Foo, Bar')"))
      (.press keyboard "ControlOrMeta+Enter")
      (wait-for-edit-mode)

      (is (browser/has-focus? (browser/locator "tr.editing select[name='thing/multiy']"))
          (browser/focused-element)))))

;; FIXME: fails on Firefox, because after select.showPicker() the select doesn't match
;;        the :open selector, so the test thinks that the dropdown did not open
;; FIXME: fails on WebKit, because its select elements have no showPicker function
;;
;; The underlying reason is that Firefox and WebKit don't render <select multiple size="1">
;; as a dropdown, but as a list box, so there is no dropdown to test. These browsers
;; can pass this test only after they add the dropdown, as Chrome did.
;; The list box is tested in multiselect-list-box-size-test.
(deftest multiselect-dropdown-test
  (let [keyboard (.keyboard browser/*page*)
        row (browser/locator "tr.editing")
        select (browser/locator "tr.editing select[name='thing/multiy']")
        dropdown-open? #(.evaluate select "el => el.matches(':open')")
        exiting-edit-mode? #(= "true" (.getAttribute row "data-exiting"))]
    (db/init-collection! :things [{:entity/id "1"
                                   :thing/name "Example"
                                   :thing/multiy ["Foo"]}])
    (browser/navigate! "/")
    (.dblclick (browser/locator "td.column-multiselect:text-is('Foo')"))
    (wait-for-edit-mode)

    (testing "Escape closes the dropdown, but does not exit edit mode"
      (.evaluate select "el => el.showPicker()")
      (is (dropdown-open?))

      (.press keyboard "Escape")

      (is (not (dropdown-open?)))
      (is (not (exiting-edit-mode?)))
      (is (browser/has-focus? select) (browser/focused-element)))

    (testing "Enter in the dropdown does not exit edit mode"
      (.evaluate select "el => el.showPicker()")
      (is (dropdown-open?))

      (.press keyboard "Enter")

      (is (dropdown-open?))
      (is (not (exiting-edit-mode?))))

    (testing "Escape exits edit mode after the dropdown is closed"
      (.press keyboard "Escape")
      (is (not (dropdown-open?)))
      (reset! browser/*request-log [])

      (.press keyboard "Escape")
      (wait-for-view-mode)

      (is (= [{:method "POST", :path "/spreadsheet/things/1/save"}]
             @browser/*request-log)))))

(deftest multiselect-dropdown-detection-test
  (browser/navigate! "/")
  (let [detected? (.evaluate browser/*page* "url => import(url).then(m => m.supportsMultiselectDropdown())"
                             (assets/url "/js/multiselect.js"))]
    (.evaluate browser/*page* "() => {
                                 const select = document.createElement('select')
                                 select.id = 'test-select'
                                 select.multiple = true
                                 select.size = 1
                                 select.append(new Option('a'), new Option('b'))
                                 document.body.prepend(select)
                               }")
    (.click (browser/locator "#test-select"))
    (let [dropdown-opened? (.evaluate browser/*page* "() => {
                                                        try {
                                                          return document.getElementById('test-select').matches(':open')
                                                        } catch {
                                                          return false // the browser doesn't support :open
                                                        }
                                                      }")]
      (testing "detects whether the browser renders <select multiple size=1> as a dropdown"
        (is (= dropdown-opened? detected?))))))

(deftest multiselect-list-box-size-test
  (db/init-collection! :things [{:entity/id "1"
                                 :thing/name "Example"
                                 :thing/multiy ["Foo"]}])
  (browser/navigate! "/")
  (.dblclick (browser/locator "td.column-multiselect:text-is('Foo')"))
  (wait-for-edit-mode)
  (let [dropdown? (.evaluate browser/*page* "url => import(url).then(m => m.supportsMultiselectDropdown())"
                             (assets/url "/js/multiselect.js"))
        size (.evaluate (browser/locator "tr.editing select[name='thing/multiy']") "el => el.size")]
    (if dropdown?
      (testing "the dropdown is kept"
        (is (= 1 size)))
      (testing "without the dropdown, the list box shows all the options, when there are only a few"
        (is (= 3 size))))))
