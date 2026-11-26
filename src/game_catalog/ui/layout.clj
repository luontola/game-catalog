(ns game-catalog.ui.layout
  (:require [game-catalog.infra.assets :as assets]
            [game-catalog.infra.hiccup :as h]
            [game-catalog.infra.html :as html]
            [hiccup.page :as hiccup.page]))

(defn page [view]
  (str (h/html
         (assert (= :html hiccup.util/*html-mode*))
         (hiccup.page/doctype :html5)
         [:html {:lang "en"}
          [:head
           [:meta {:charset "utf-8"}]
           [:title {} "Game Catalog"]
           [:meta {:name "viewport", :content "width=device-width, initial-scale=1"}]
           [:link {:rel "stylesheet", :href (assets/url "/reset.css")}]
           [:link {:rel "stylesheet", :href (assets/url "/simple.css")}]
           [:link {:rel "stylesheet", :href (assets/url "/styles.css")}]
           ;; We don't use htmx history. With it enabled, going back in history
           ;; would reload the whole page body, and the focused element is lost.
           [:meta {:name "htmx-config", :content "{\"history\": false}"}]
           [:script {:type "module"
                     :src (assets/url "/scripts.js")}]]
          [:body {:hx-headers:inherited (html/anti-forgery-headers-json)}
           [:header
            [:h1 "Game Catalog"]
            [:nav
             [:ul
              [:li [:a {:href "/"} "Home"]]
              [:li [:a {:href "/games"} "Games"]]
              [:li [:a {:href "/dlcs"} "DLCs"]]
              [:li [:a {:href "/purchases"} "Purchases"]]
              [:li [:a {:href "https://github.com/luontola/game-catalog"} "GitHub Project"]]]]]
           [:main
            view]]])))
