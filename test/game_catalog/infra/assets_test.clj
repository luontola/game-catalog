(ns game-catalog.infra.assets-test
  (:require [clojure.string :as str]
            [clojure.test :refer :all]
            [game-catalog.infra.assets :as assets]
            [game-catalog.infra.env :as env]
            [game-catalog.ui.routes :as routes]
            [game-catalog.webapp :as webapp]
            [ring.mock.request :as mock]))

(def app (webapp/wrap-base #'routes/ring-handler))

(defn- get-request [uri]
  (app (mock/request :get uri)))

(deftest url-test
  (is (= (str "/assets/" assets/version "/foo/bar.js")
         (assets/url "/foo/bar.js"))))

(deftest assets-test
  (testing "serves the files in resources/public"
    (let [response (get-request (assets/url "/scripts.js"))]
      (is (= 200 (:status response)))
      (is (str/starts-with? (get-in response [:headers "Content-Type"]) "text/javascript"))
      (is (str/includes? (slurp (:body response)) "import"))))

  (testing "serves the files in subdirectories"
    (is (= 200 (:status (get-request (assets/url "/js/edit-mode.js"))))))

  (testing "in development mode, the browser must check for changes every time"
    (is (= "no-cache" (get-in (get-request (assets/url "/scripts.js")) [:headers "cache-control"]))))

  (testing "in production mode, the browser can cache them forever"
    (with-redefs [env/prod? true]
      (is (= "public, max-age=31536000, immutable"
             (get-in (get-request (assets/url "/scripts.js")) [:headers "cache-control"])))))

  (testing "old versions are not found"
    (is (= 404 (:status (get-request "/assets/old-version/scripts.js")))))

  (testing "missing files are not found"
    (is (= 404 (:status (get-request (assets/url "/no-such-file.js"))))))

  (testing "files outside resources/public are not found"
    (is (= 404 (:status (get-request (assets/url "/../game_catalog/main.clj")))))
    (is (= 404 (:status (get-request (assets/url "/%2e%2e/game_catalog/main.clj"))))))

  (testing "the pages refer to the assets with the current version"
    (let [body (:body (get-request "/"))]
      (is (str/includes? body (str "src=\"" (assets/url "/scripts.js") "\""))))))

(deftest pages-cache-control-test
  (testing "the pages are dynamic and private, also in production mode"
    (with-redefs [env/prod? true]
      (is (= "private, no-cache" (get-in (get-request "/") [:headers "cache-control"]))))))
