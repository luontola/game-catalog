(ns game-catalog.webapp
  (:require [game-catalog.infra.assets :as assets]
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
      (wrap-cache-control)))

(mount/defstate app
  :start
  (-> #'routes/ring-handler
      (wrap-base)))
