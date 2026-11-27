(ns game-catalog.infra.env)

;; The Dockerfile sets APP_ENV=prod. Anything else is development mode,
;; because it's the safe default: for example, caching the assets forever
;; in development would hide the changes to them.
(def prod? (= "prod" (System/getenv "APP_ENV")))

;; The git repository which stores the data. In local dev it's not under
;; target/, because `lein clean` and `lein uberjar` delete all of target/.
;; The Dockerfile sets this.
(def data-repository
  (or (System/getenv "DATA_REPOSITORY")
      "data/repository"))

;; The directory with the Baserow export zip, which is imported if the
;; data repository has no commits. The Dockerfile sets this.
(def import-directory
  (or (System/getenv "IMPORT_DIRECTORY")
      "data"))
