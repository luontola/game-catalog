(ns game-catalog.webapp
  (:require [clojure.tools.logging :as log]
            [game-catalog.infra.assets :as assets]
            [game-catalog.infra.env :as env]
            [game-catalog.ui.routes :as routes]
            [mount.core :as mount]
            [ring-ttl-session.core :as ttl-session]
            [ring.middleware.defaults :as defaults]
            [ring.middleware.reload :as reload])
  (:import (java.time Duration)))

;; defonce to avoid forgetting sessions every time the code is reloaded in development mode
(defonce session-store (ttl-session/ttl-memory-store (.toSeconds (Duration/ofHours 4))))

;; The anti-forgery token is in the session, so requests from a page fail after
;; the session expires or the server restarts. The error message is plain text,
;; so that the frontend shows it to the user.
(def session-expired-response
  {:status 403
   :headers {"Content-Type" "text/plain; charset=utf-8"}
   :body "The session has expired. Reload the page to continue."})

;; Without this, Jetty would respond with an HTML page which has the exception's
;; stack trace and ex-data, also in production. The error message is plain text,
;; so that the frontend shows it to the user. In development mode it is the
;; exception's message and ex-data. The stack trace is in the log.
(defn wrap-internal-error [handler]
  (fn [request]
    (try
      (handler request)
      (catch Throwable t
        (log/error t (str "Request failed: " (-> request :request-method name .toUpperCase) " " (:uri request)
                          (when-some [data (ex-data t)]
                            (str " " (pr-str data)))))
        {:status 500
         :headers {"Content-Type" "text/plain; charset=utf-8"}
         :body (if env/prod?
                 "Internal server error"
                 ;; For an ExceptionInfo, it includes the ex-data
                 (str t))}))))

(defn wrap-cache-control [handler]
  (fn [request]
    (let [response (handler request)]
      ;; The assets set their own cache-control. The other responses are dynamic,
      ;; and the pages have the user's anti-forgery token.
      (update-in response [:headers "cache-control"] #(or % "private, no-cache")))))

(defn- ring-defaults []
  (-> defaults/site-defaults
      ;; Production uses HTTPS, so the session cookie is sent only over HTTPS.
      ;; The reverse proxy redirects HTTP to HTTPS and sends the HSTS header.
      (cond-> env/prod? (assoc-in [:session :cookie-attrs :secure] true))
      (assoc :proxy true)
      (assoc-in [:session :store] session-store)
      (assoc-in [:session :flash] false)
      (assoc-in [:security :anti-forgery] {:error-response session-expired-response})))

(defn wrap-base [handler]
  (-> handler
      (assets/wrap-assets)
      (cond-> (not env/prod?) (reload/wrap-reload {:dirs ["src" "resources"]}))
      (defaults/wrap-defaults (ring-defaults))
      (wrap-internal-error)
      (wrap-cache-control)))

(mount/defstate app
  :start
  (-> #'routes/ring-handler
      (wrap-base)))
