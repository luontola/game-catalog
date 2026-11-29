(ns game-catalog.data.catalog-test
  (:require [clojure.test :refer :all]
            [game-catalog.data.baserow :as baserow]
            [game-catalog.data.catalog :as catalog]
            [game-catalog.data.collections :as collections]
            [game-catalog.ui.spreadsheet :as spreadsheet]
            [game-catalog.ui.spreadsheet.numeric :as numeric]))

(def config
  {:columns [{:column/entity-key :game/name}
             {:column/entity-key :game/status
              :column/options ["" "Backlog" "Completed"]}
             {:column/entity-key :game/tags
              :column/options ["VR" "PvP"]}]})

(defn- thrown-message [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-message e))))

(deftest validate-options-test
  (testing "accepts known options and empty values"
    (is (nil? (catalog/validate-options! config [{:game/name "Game One", :game/status "Backlog", :game/tags ["VR" "PvP"]}
                                                 {:game/name "Game Two", :game/status nil, :game/tags []}
                                                 {:game/name "Game Three"}]))))

  (testing "throws on unknown single option"
    (is (= "Unknown option in :game/status: \"Dropped\""
           (thrown-message #(catalog/validate-options! config [{:game/status "Dropped"}])))))

  (testing "throws on unknown multiple option"
    (is (= "Unknown option in :game/tags: \"LAN Co-Op\""
           (thrown-message #(catalog/validate-options! config [{:game/tags ["VR" "LAN Co-Op"]}]))))))

(deftest normalize-entities-test
  (let [config {:columns [{:column/entity-key :game/name}
                          (assoc numeric/column-defaults
                            :column/entity-key :game/release)]}]
    (testing "converts the values to what saving the unchanged form gives"
      (is (= [{:game/name "", :game/release 2017}]
             (catalog/normalize-entities config [{:game/name nil, :game/release "2017"}]))))

    (testing "throws if a value would be lost"
      (is (= "Cannot import the value of :game/release: \"2017.5\""
             (thrown-message #(catalog/normalize-entities config [{:game/release "2017.5"}])))))))

(deftest read-catalog-test
  (testing "the Baserow export can be imported"
    (let [{:keys [games dlcs purchases]} (catalog/read-catalog (baserow/read-export (baserow/find-export-file "data")))
          game-ids (set (map :entity/id games))
          dlc-ids (set (map :entity/id dlcs))]
      (is (seq games))
      (is (seq dlcs))
      (is (seq purchases))

      (testing "- all references point to existing entities"
        (is (every? game-ids (mapcat :dlc/base-game dlcs)))
        (is (every? game-ids (mapcat :purchase/base-games purchases)))
        (is (every? dlc-ids (mapcat :purchase/dlcs purchases))))

      (testing "- saving the entities without changes doesn't change them"
        (doseq [[collection-key entities] {:games games, :dlcs dlcs, :purchases purchases}
                :let [config (get collections/configs collection-key)]
                entity entities]
          (is (= entity (spreadsheet/normalize-entity config entity))))))))
