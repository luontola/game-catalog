(ns game-catalog.webapp-test
  (:require [clojure.string :as str]
            [clojure.test :refer :all]
            [game-catalog.infra.env :as env]
            [game-catalog.ui.routes :as routes]
            [game-catalog.webapp :as webapp]
            [ring.mock.request :as mock]))

(defn- session-cookie [response]
  ;; The page has the anti-forgery token, which is stored in the session
  (let [cookies (get-in response [:headers "Set-Cookie"])]
    (assert (= 1 (count cookies)) cookies)
    (first cookies)))

(deftest session-cookie-test
  (testing "in development mode, the session cookie is sent also over HTTP"
    (let [response ((webapp/wrap-base #'routes/ring-handler) (mock/request :get "/"))]
      (is (not (str/includes? (session-cookie response) "Secure")))))

  (testing "in production mode, the session cookie is sent only over HTTPS"
    (with-redefs [env/prod? true]
      (let [response ((webapp/wrap-base #'routes/ring-handler) (mock/request :get "/"))]
        (is (str/includes? (session-cookie response) "Secure"))
        (testing "- the reverse proxy handles HTTPS redirects and HSTS"
          (is (= 200 (:status response)))
          (is (nil? (get-in response [:headers "Strict-Transport-Security"]))))))))

(deftest anti-forgery-test
  (let [app (webapp/wrap-base (constantly {:status 200
                                           :headers {}
                                           :body "OK"}))]

    (testing "safe requests need no anti-forgery token"
      (is (= 200 (:status (app (mock/request :get "/foo"))))))

    (testing "unsafe requests without a valid anti-forgery token get an error message as plain text, which the frontend can show"
      (let [response (app (mock/request :post "/foo"))]
        (is (= 403 (:status response)))
        (is (= "text/plain; charset=utf-8" (get-in response [:headers "Content-Type"])))
        (is (= "The session has expired. Reload the page to continue." (:body response)))))))
