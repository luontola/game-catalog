(ns game-catalog.infra.assets
  (:require [clojure.string :as str]
            [game-catalog.infra.env :as env]
            [ring.middleware.resource :as resource]
            [ring.util.http-response :as http-response]))

;; The static files in resources/public are served under a path which changes
;; every time the server starts, so that in production the browsers can cache
;; them forever. The version is in the path instead of the query string,
;; so that the relative imports of JavaScript modules also get it.
(def version (Long/toString (System/currentTimeMillis) 36))

(def ^:private prefix (str "/assets/" version))

(defn url [path]
  (assert (str/starts-with? path "/") path)
  (str prefix path))

(defn- asset-response [request]
  ;; A page from before a server restart can request an old version.
  ;; It's not found, because caching the current file with the old URL
  ;; would mix files from different versions.
  (let [uri (:uri request)
        response (when (str/starts-with? uri (str prefix "/"))
                   (resource/resource-request (-> request
                                                  (assoc :uri (subs uri (count prefix)))
                                                  (dissoc :path-info))
                                              "public"))]
    (if response
      (assoc-in response [:headers "cache-control"] (if env/prod?
                                                      "public, max-age=31536000, immutable"
                                                      "no-cache"))
      (http-response/not-found "Not found"))))

(defn wrap-assets [handler]
  (fn [request]
    (if (str/starts-with? (:uri request) "/assets/")
      (asset-response request)
      (handler request))))
