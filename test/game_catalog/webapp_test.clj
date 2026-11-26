(ns game-catalog.webapp-test
  (:require [clojure.string :as str]
            [clojure.test :refer :all]
            [clojure.tools.logging.test :as log-test]
            [game-catalog.infra.env :as env]
            [game-catalog.ui.routes :as routes]
            [game-catalog.webapp :as webapp]
            [ring.mock.request :as mock]))

(defn- session-cookie [response]
  ;; The page has the anti-forgery token, which is stored in the session
  (let [cookies (get-in response [:headers "Set-Cookie"])]
    (assert (= 1 (count cookies)) cookies)
    (first cookies)))

(deftest internal-error-test
  (let [exception (ex-info "Boom" {:foo 1})
        app (webapp/wrap-base (fn [_] (throw exception)))]

    (testing "in development mode, the response has the exception's message and ex-data as plain text, which the frontend can show"
      (log-test/with-log
        (let [response (app (mock/request :post "/foo"))] ; no anti-forgery token
          (is (= 403 (:status response)) "sanity check: the anti-forgery middleware stops the request before the handler"))
        (let [response (app (mock/request :get "/foo"))]
          (is (= 500 (:status response)))
          (is (= "text/plain; charset=utf-8" (get-in response [:headers "Content-Type"])))
          (is (= "clojure.lang.ExceptionInfo: Boom {:foo 1}" (:body response)))
          (is (= "private, no-cache" (get-in response [:headers "cache-control"]))))
        (testing "- the exception is logged"
          (is (log-test/logged? 'game-catalog.webapp :error [Throwable #"Boom"] "Request failed: GET /foo {:foo 1}")))))

    (testing "in production mode, the response doesn't reveal the exception"
      (with-redefs [env/prod? true]
        (log-test/with-log
          (let [response (app (mock/request :get "/foo"))]
            (is (= 500 (:status response)))
            (is (= "text/plain; charset=utf-8" (get-in response [:headers "Content-Type"])))
            (is (= "Internal server error" (:body response))))
          (testing "- the exception is logged"
            (is (log-test/logged? 'game-catalog.webapp :error [Throwable #"Boom"] "Request failed: GET /foo {:foo 1}"))))))

    (testing "exceptions without ex-data"
      (let [app (webapp/wrap-base (fn [_] (throw (IllegalStateException. "Boom"))))]
        (log-test/with-log
          (is (= "java.lang.IllegalStateException: Boom" (:body (app (mock/request :get "/foo")))))
          (is (log-test/logged? 'game-catalog.webapp :error [Throwable #"Boom"] "Request failed: GET /foo")))))))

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
