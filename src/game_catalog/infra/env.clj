(ns game-catalog.infra.env)

;; The Dockerfile sets APP_ENV=prod. Anything else is development mode,
;; because it's the safe default: for example, caching the assets forever
;; in development would hide the changes to them.
(def prod? (= "prod" (System/getenv "APP_ENV")))
