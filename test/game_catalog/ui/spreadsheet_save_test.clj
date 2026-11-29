(ns game-catalog.ui.spreadsheet-save-test
  (:require [clojure.test :refer :all]
            [game-catalog.data.db :as db]
            [game-catalog.testing.html :as html]
            [game-catalog.testing.util :refer [with-back-references]]
            [game-catalog.ui.spreadsheet :as spreadsheet]
            [game-catalog.ui.spreadsheet.multiselect :as multiselect]
            [game-catalog.ui.spreadsheet.numeric :as numeric]
            [game-catalog.ui.spreadsheet.reference :as reference]
            [game-catalog.ui.spreadsheet.select :as select]
            [mount.core :as mount])
  (:import (org.jsoup.nodes Document Element)))

;; Covers every column type, to serve as an integration test
;; that covers the persistence flow from request to database.
(def things-config
  {:collection-key :things
   :id-generator spreadsheet/sequential-id-generator
   :sort-by :thing/texty
   :columns [{:column/name "Texty"
              :column/entity-key :thing/texty}
             (assoc numeric/column-defaults
               :column/name "Numbery"
               :column/entity-key :thing/numbery)
             (assoc select/column-defaults
               :column/name "Selecty"
               :column/entity-key :thing/selecty
               :column/options ["" "Good" "Bad"])
             (assoc multiselect/column-defaults
               :column/name "Multiy"
               :column/entity-key :thing/multiy
               :column/options ["Foo" "Bar" "Gazonk"])
             (assoc reference/column-defaults
               :column/name "Refy"
               :column/entity-key :thing/refy
               :column/target-collection :things
               :column/back-reference :thing/back-refy)
             (assoc reference/column-defaults
               :column/name "Back Refy"
               :column/entity-key :thing/back-refy
               :column/target-collection :things
               :column/back-reference :thing/refy)]})

(defn reset-collections-fixture [f]
  (mount/start #'db/*collections)
  (db/set-back-reference-fields! (db/back-reference-fields {:things things-config}))
  (try
    (f)
    (finally
      (db/set-back-reference-fields! [])
      (mount/stop))))

(use-fixtures :each reset-collections-fixture)

(defn- init-things!
  "Saves the things to the database, with both sides of their links."
  [entities]
  (db/init-collection! :things (->> {:things (into {} (map (juxt :entity/id identity)) entities)}
                                    (with-back-references (db/back-reference-fields {:things things-config}))
                                    :things
                                    vals)))

(deftest create-row-handler-test
  (init-things! [{:entity/id "1"
                  :thing/texty "Old"}])
  (let [config (update things-config :columns #(into [{:column/name "ID"
                                                       :column/entity-key :entity/id
                                                       :column/read-only? true}]
                                                     %))
        create! (fn [params]
                  (-> ((spreadsheet/create-row-handler config) {:params params})
                      :body
                      (html/parse-table-fragment)))
        autofocused (fn [^Document doc]
                      (->> (.select doc "[autofocus]")
                           (map #(.attr ^Element % "name"))))]

    (testing "saves a blank entity, which has the same values as an empty form"
      (create! {})
      (is (= {:entity/id "2"
              :thing/texty ""
              :thing/numbery nil
              :thing/selecty ""
              :thing/multiy []
              :thing/refy []
              :thing/back-refy []}
             (db/get-by-id :things "2"))))

    (testing "returns the new row in edit mode"
      (let [row (.selectFirst ^Document (create! {}) "tr")]
        (is (.hasClass row "editing"))
        (is (= "3" (.attr row "data-entity-id")))))

    (testing "focuses the first editable column by default"
      (is (= ["thing/texty"]
             (autofocused (create! {})))))

    (testing "focuses the requested column"
      (is (= ["thing/numbery"]
             (autofocused (create! {:focusIndex "2"})))))))

(deftest save-and-continue-handler-test
  (let [save! (fn [entity-id params]
                ((spreadsheet/save-and-continue-handler things-config)
                 {:path-params {:entity-id entity-id}
                  :params params}))]
    (init-things! [{:entity/id "1"
                    :thing/texty "Old"
                    :thing/numbery 100
                    :thing/selecty "Bad"
                    :thing/multiy ["Foo"]
                    :thing/refy ["1"]}])

    (testing "parses form params using each column component"
      (let [response (save! "1" {"thing/texty" "New"
                                 "thing/numbery" "200"
                                 "thing/selecty" "Good"
                                 "thing/multiy" ["Foo" "Bar"]
                                 "thing/refy" ["" "1" "2"]})]
        (is (= {:entity/id "1"
                :thing/texty "New"
                :thing/numbery 200
                :thing/selecty "Good"
                :thing/multiy ["Foo" "Bar"]
                :thing/refy ["1" "2"]
                :thing/back-refy ["1"]}
               (db/get-by-id :things "1")))
        (is (= 204 (:status response))
            "returns no content, so that the row which the user is editing does not change")))

    (testing "saves only the fields which the form has"
      (save! "1" {"thing/texty" "Newer"})
      (is (= {:entity/id "1"
              :thing/texty "Newer"
              :thing/numbery 200
              :thing/selecty "Good"
              :thing/multiy ["Foo" "Bar"]
              :thing/refy ["1" "2"]
              :thing/back-refy ["1"]}
             (db/get-by-id :things "1"))))

    (testing "lists keep the order in which the user added the values, though the browser sends them in another order"
      (save! "1" {"thing/multiy" ["Gazonk" "Foo" "Bar"]
                  "thing/refy" ["" "3" "2" "1"]})
      (is (= {:thing/multiy ["Foo" "Bar" "Gazonk"]
              :thing/refy ["1" "2" "3"]}
             (select-keys (db/get-by-id :things "1") [:thing/multiy :thing/refy])))

      (save! "1" {"thing/multiy" ["Gazonk" "Foo"]
                  "thing/refy" ["" "3" "1"]})
      (is (= {:thing/multiy ["Foo" "Gazonk"]
              :thing/refy ["1" "3"]}
             (select-keys (db/get-by-id :things "1") [:thing/multiy :thing/refy]))
          "removing a value keeps the order of the others"))

    (testing "does not write to the database when nothing changed"
      (let [collections-before @db/*collections
            response (save! "1" {"thing/texty" "Newer"
                                 "thing/numbery" "200"})]
        (is (= 204 (:status response)))
        (is (identical? collections-before @db/*collections))))

    (testing "unknown rows get an error message as plain text, which the frontend can show"
      (is (= {:status 404
              :headers {"Content-Type" "text/plain; charset=utf-8"}
              :body "Row not found. It was probably deleted."}
             (save! "2" {"thing/texty" "New"})))
      (is (nil? (db/get-by-id :things "2"))))))

(deftest save-row-handler-test
  (let [save! (fn [entity-id params]
                ((spreadsheet/save-row-handler things-config)
                 {:path-params {:entity-id entity-id}
                  :params params}))]
    (init-things! [{:entity/id "1"
                    :thing/texty "Old"
                    :thing/numbery 100}])

    (testing "saves the form params, and returns the saved row in view mode"
      (let [response (save! "1" {"thing/texty" "New"})
            row (.selectFirst (html/parse-table-fragment (:body response)) "tr")]
        (is (= {:entity/id "1"
                :thing/texty "New"
                :thing/numbery 100
                :thing/refy []
                :thing/back-refy []}
               (db/get-by-id :things "1")))
        (is (.hasClass row "viewing"))
        (is (= "New 100" (html/visualize-html (str row))))))

    (testing "without form params, only returns the row in view mode"
      (let [collections-before @db/*collections
            response (save! "1" {})
            row (.selectFirst (html/parse-table-fragment (:body response)) "tr")]
        (is (identical? collections-before @db/*collections))
        (is (= "New 100" (html/visualize-html (str row))))))

    (testing "focuses the requested column"
      (let [response (save! "1" {:focusIndex "1"})
            cells (.select (html/parse-table-fragment (:body response)) "td")]
        (is (= [false true false false false false]
               (map #(.hasAttr ^Element % "autofocus") cells)))))

    (testing "unknown rows"
      (is (= 404 (:status (save! "2" {})))))))

(deftest delete-row-handler-test
  (let [config (assoc things-config :target-configs {:things (assoc things-config :reference-label :thing/texty)})
        delete! (fn [entity-id params]
                  ((spreadsheet/delete-row-handler config)
                   {:path-params {:entity-id entity-id}
                    :params params}))]
    (init-things! [{:entity/id "1"
                    :thing/texty "Foo"
                    :thing/refy ["2"]}
                   {:entity/id "2"
                    :thing/texty "Bar"}
                   {:entity/id "3"
                    :thing/texty "Gazonk"}])

    (testing "rows which are not linked to other rows are deleted"
      (is (= 200 (:status (delete! "3" {}))))
      (is (nil? (db/get-by-id :things "3"))))

    (testing "rows which other rows refer to need a confirmation"
      (let [response (delete! "2" {})]
        (is (= {:status 409
                :headers {"Content-Type" "text/plain; charset=utf-8"
                          "Confirm-Delete" "true"}
                :body (str "Other rows are linked to this row:\n"
                           "- things \"Foo\"\n"
                           "\n"
                           "Delete it, and remove the links to it?")}
               response))
        (is (some? (db/get-by-id :things "2")))))

    (testing "rows which refer to other rows need a confirmation too, because the other rows change"
      (let [response (delete! "1" {})]
        (is (= 409 (:status response)))
        (is (= (str "Other rows are linked to this row:\n"
                    "- things \"Bar\"\n"
                    "\n"
                    "Delete it, and remove the links to it?")
               (:body response)))
        (is (some? (db/get-by-id :things "1")))))

    (testing "after the confirmation, the row and its links are deleted"
      (is (= 200 (:status (delete! "2" {:confirm "true"}))))
      (is (nil? (db/get-by-id :things "2")))
      (is (= [] (:thing/refy (db/get-by-id :things "1")))))

    (testing "unknown rows"
      (is (= 404 (:status (delete! "4" {:confirm "true"})))))))

(deftest reference-search-handler-test
  (let [config (assoc things-config :target-configs {:things things-config})
        search (fn [entity-id params]
                 ((spreadsheet/reference-search-handler config)
                  {:path-params {:entity-id entity-id}
                   :params params}))]
    (init-things! [{:entity/id "1", :thing/texty "Foo", :thing/refy ["2"]}
                   {:entity/id "2", :thing/texty "Bar"}
                   {:entity/id "3", :thing/texty "Gazonk"}])

    (testing "returns the options which the request's form doesn't refer to, and they save the row when picked"
      (let [doc (html/parse-fragment (:body (search "1" {:column "thing/refy", :q "", "thing/refy" ["" "3"]})))]
        (is (= [["2" "/spreadsheet/things/1/save-reference"]
                ["1" "/spreadsheet/things/1/save-reference"]]
               (map (fn [^Element row]
                      [(.attr row "data-entity-id") (.attr row "hx-post")])
                    (.select doc "tbody tr"))))))

    (testing "unknown columns"
      (is (= {:status 404, :body "Column not found"}
             (select-keys (search "1" {:column "thing/nope", :q "Foo"}) [:status :body]))))

    (testing "unknown rows"
      (is (= 404 (:status (search "4" {:column "thing/refy", :q "Foo"})))))))

(deftest save-reference-handler-test
  (let [creatable-config (assoc things-config :reference-label :thing/texty)
        config (fn [target-config]
                 (assoc things-config :target-configs {:things target-config}))
        save! (fn [config entity-id params]
                ((spreadsheet/save-reference-handler config)
                 {:path-params {:entity-id entity-id}
                  :params params}))
        pills (fn [response]
                (->> (.select (html/parse-fragment (:body response)) "[reference-item]")
                     (map #(.text ^Element %))))
        focused (fn [response]
                  (->> (.select (html/parse-fragment (:body response)) "[autofocus]")
                       (map #(.attr ^Element % "aria-label"))))
        entities [{:entity/id "1", :thing/texty "Foo", :thing/refy ["2"]}
                  {:entity/id "2", :thing/texty "Bar"}
                  {:entity/id "3", :thing/texty "Gazonk"}]]

    (testing "without a target:"
      (init-things! entities)
      (let [response (save! (config creatable-config) "1" {:column "thing/refy"
                                                           "thing/texty" "Foo 2"
                                                           "thing/refy" ["" "3"]})]
        (testing "saves the row"
          (is (= {:entity/id "1", :thing/texty "Foo 2", :thing/refy ["3"], :thing/back-refy []}
                 (db/get-by-id :things "1"))))

        (testing "returns the editor's content without the picker"
          (is (= ["Gazonk ×"] (pills response)))
          (is (nil? (.selectFirst (html/parse-fragment (:body response)) "dialog"))))

        (testing "does not change the focus, because the user can already be in another field"
          (is (empty? (focused response))))))

    (testing "picking an existing target:"
      (init-things! entities)
      (let [response (save! (config creatable-config) "1" {:column "thing/refy"
                                                           :target "3"
                                                           "thing/texty" "Foo 2"
                                                           "thing/refy" ["" "2"]})]
        (testing "saves the row and the new reference"
          (is (= {:entity/id "1", :thing/texty "Foo 2", :thing/refy ["2" "3"], :thing/back-refy []}
                 (db/get-by-id :things "1"))))

        (testing "returns the editor's content with the new reference"
          (is (= ["Bar ×" "Gazonk ×"] (pills response))))

        (testing "focuses the add button, because the picker which had the focus is closed"
          (is (= ["Add"] (focused response))))))

    (testing "picking with a removal replaces the reference:"
      (init-things! entities)
      (let [response (save! (config creatable-config) "1" {:column "thing/refy"
                                                           :target "3"
                                                           :remove "2"
                                                           "thing/refy" ["" "2"]})]
        (testing "saves the new reference instead of the old one"
          (is (= ["3"] (:thing/refy (db/get-by-id :things "1"))))
          (is (= ["Gazonk ×"] (pills response))))

        (testing "focuses the add button, because the picker which had the focus is closed"
          (is (= ["Add"] (focused response))))))

    (testing "a removal and a pick of the same entity keeps the reference"
      (init-things! entities)
      (save! (config creatable-config) "1" {:column "thing/refy"
                                            :target "2"
                                            :remove "2"
                                            "thing/refy" ["" "2"]})
      (is (= ["2"] (:thing/refy (db/get-by-id :things "1")))))

    (testing "the form's references are used, instead of the saved references, because they are what the user sees"
      (init-things! entities)
      (save! (config creatable-config) "1" {:column "thing/refy"
                                            :target "3"
                                            "thing/refy" ""})
      (is (= ["3"] (:thing/refy (db/get-by-id :things "1")))))

    (testing "removing a reference:"
      (init-things! (assoc-in entities [0 :thing/refy] ["2" "3"]))
      (let [response (save! (config creatable-config) "1" {:column "thing/refy"
                                                           :remove "2"
                                                           "thing/texty" "Foo 2"
                                                           "thing/refy" ["" "2" "3"]})]
        (testing "saves the row without the reference"
          (is (= {:entity/id "1", :thing/texty "Foo 2", :thing/refy ["3"], :thing/back-refy []}
                 (db/get-by-id :things "1")))
          (is (= ["Gazonk ×"] (pills response))))

        (testing "focuses the next remove button, because the response doesn't have the button which had the focus"
          (is (= ["Remove Gazonk"] (focused response)))))

      (testing "focuses the add button after removing the last reference"
        (is (= ["Add"]
               (focused (save! (config creatable-config) "1" {:column "thing/refy"
                                                              :remove "3"
                                                              "thing/refy" ["" "3"]}))))
        (is (= [] (:thing/refy (db/get-by-id :things "1"))))))

    (testing "creating a target:"
      (init-things! entities)
      (let [response (save! (config creatable-config) "1" {:column "thing/refy"
                                                           :create " Qux "
                                                           "thing/refy" ["" "2"]})]
        (testing "creates the target entity with the label"
          (is (= {:entity/id "4", :thing/texty "Qux", :thing/refy [], :thing/back-refy ["1"]}
                 (db/get-by-id :things "4"))))

        (testing "saves the reference to it"
          (is (= ["2" "4"] (:thing/refy (db/get-by-id :things "1"))))
          (is (= ["Bar ×" "Qux ×"] (pills response))))))

    (testing "errors:"
      (init-things! entities)
      (let [collections-before @db/*collections
            error (fn [config entity-id params]
                    (select-keys (save! config entity-id (assoc params "thing/texty" "Changed"))
                                 [:status :body]))]

        (testing "unknown column"
          (is (= {:status 404, :body "Column not found"}
                 (error (config creatable-config) "1" {:column "thing/nope", :target "3"}))))

        (testing "unknown row"
          (is (= {:status 404, :body "Row not found. It was probably deleted."}
                 (error (config creatable-config) "5" {:column "thing/refy", :create "Qux"}))))

        (testing "unknown target"
          (is (= {:status 404, :body "The picked row was not found. It was probably deleted."}
                 (error (config creatable-config) "1" {:column "thing/refy", :target "5"}))))

        (testing "creating to a target collection whose label cannot be set"
          (is (= {:status 400, :body "Cannot create entities in the target collection"}
                 (error (config things-config) "1" {:column "thing/refy", :create "Qux"}))))

        (testing "creating without a label"
          (is (= {:status 400, :body "Cannot create an entity without a label"}
                 (error (config creatable-config) "1" {:column "thing/refy", :create " "}))))

        (testing "errors don't save the row, and don't create entities"
          (is (identical? collections-before @db/*collections)))))))

(deftest reference-picker-handler-test
  (let [target-config (assoc things-config :reference-label :thing/texty)
        config (assoc things-config :target-configs {:things target-config})
        open-picker! (fn [entity-id params]
                       ((spreadsheet/reference-picker-handler config)
                        {:path-params {:entity-id entity-id}
                         :params params}))]
    (init-things! [{:entity/id "1", :thing/texty "Foo", :thing/refy ["2"]}
                   {:entity/id "2", :thing/texty "Bar"}
                   {:entity/id "3", :thing/texty "Gazonk"}])

    (testing "saves the row, and returns the editor's content with the picker open"
      (let [response (open-picker! "1" {:column "thing/refy"
                                        "thing/texty" "Foo 2"
                                        "thing/refy" ["" "2" "3"]})
            doc (html/parse-fragment (:body response))]
        (is (= {:entity/id "1", :thing/texty "Foo 2", :thing/refy ["2" "3"], :thing/back-refy []}
               (db/get-by-id :things "1")))
        (is (= ["Bar ×" "Gazonk ×"]
               (map #(.text ^Element %) (.select doc "[reference-item]"))))
        (is (some? (.selectFirst doc "body > dialog.reference-picker[auto-show-modal]")))

        (testing "with the entities which the saved row doesn't refer to"
          (is (= ["1"]
                 (map #(.attr ^Element % "data-entity-id") (.select doc ".reference-results tbody tr")))))))

    (testing "unknown columns"
      (is (= {:status 404, :body "Column not found"}
             (select-keys (open-picker! "1" {:column "thing/nope"}) [:status :body]))))

    (testing "unknown rows"
      (is (= 404 (:status (open-picker! "4" {:column "thing/refy"})))))))

(deftest normalize-entity-test
  (testing "converts the values to what saving the unchanged form gives"
    (is (= {:entity/id "1"
            :thing/texty ""
            :thing/numbery 123
            :thing/selecty ""
            :thing/multiy []
            :thing/refy []
            :thing/back-refy []}
           (spreadsheet/normalize-entity things-config {:entity/id "1"
                                                        :thing/texty nil
                                                        :thing/numbery "123"
                                                        :thing/selecty nil
                                                        :thing/multiy nil
                                                        :thing/refy nil
                                                        :thing/back-refy nil}))))

  (testing "keeps the values which are already normalized"
    (let [entity {:entity/id "1"
                  :thing/texty "Foo"
                  :thing/numbery 123
                  :thing/selecty "Good"
                  :thing/multiy ["Foo" "Bar"]
                  :thing/refy ["2" "3"]
                  :thing/back-refy ["3"]}]
      (is (= entity (spreadsheet/normalize-entity things-config entity)))))

  (testing "doesn't change read-only columns or unknown fields"
    (let [config (update things-config :columns conj {:column/name "Read-only"
                                                      :column/entity-key :thing/read-only
                                                      :column/read-only? true})]
      (is (= {:entity/id "1"
              :thing/read-only nil
              :thing/unknown nil
              :thing/texty ""
              :thing/numbery nil
              :thing/selecty ""
              :thing/multiy []
              :thing/refy []
              :thing/back-refy []}
             (spreadsheet/normalize-entity config {:entity/id "1"
                                                   :thing/read-only nil
                                                   :thing/unknown nil})))))

  (testing "keeps the order of lists"
    (let [entity {:entity/id "1"
                  :thing/multiy ["Gazonk" "Foo"]
                  :thing/refy ["3" "2"]}]
      (is (= entity (select-keys (spreadsheet/normalize-entity things-config entity) (keys entity))))))

  (testing "saving the entity without changes doesn't change it"
    (init-things! [(spreadsheet/normalize-entity things-config {:entity/id "1"
                                                                :thing/numbery "123"
                                                                :thing/multiy ["Gazonk" "Foo"]
                                                                :thing/refy ["2" "1"]})])
    (let [before (db/get-by-id :things "1")]
      ((spreadsheet/save-and-continue-handler things-config)
       {:path-params {:entity-id "1"}
        ;; The browser sends the lists in a different order than they were added:
        ;; the multiselect in the order of the options, and the references in the
        ;; order of the pills
        :params {"thing/texty" ""
                 "thing/numbery" "123"
                 "thing/selecty" ""
                 "thing/multiy" ["Foo" "Gazonk"]
                 "thing/refy" ["" "1" "2"]}})
      (is (identical? before (db/get-by-id :things "1"))))))

(deftest keep-order-test
  (is (= [] (spreadsheet/keep-order [] [])))
  (is (= ["a" "b"] (spreadsheet/keep-order [] ["a" "b"])))
  (is (= [] (spreadsheet/keep-order ["a" "b"] [])))

  (testing "the old values keep their order"
    (is (= ["b" "a"] (spreadsheet/keep-order ["b" "a"] ["a" "b"]))))

  (testing "the added values go at the end, in the new order"
    (is (= ["b" "a" "d" "c"] (spreadsheet/keep-order ["b" "a"] ["a" "d" "b" "c"]))))

  (testing "the removed values are removed"
    (is (= ["c" "a"] (spreadsheet/keep-order ["c" "b" "a"] ["a" "c"]))))

  (testing "no duplicates"
    (is (= ["a" "b"] (spreadsheet/keep-order ["a" "a"] ["b" "a" "b"])))))
