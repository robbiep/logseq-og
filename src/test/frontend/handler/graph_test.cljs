(ns frontend.handler.graph-test
  (:require [cljs.test :refer [deftest is use-fixtures]]
            [clojure.set :as set]
            [frontend.db :as db]
            [frontend.handler.graph :as graph-handler]
            [frontend.state :as state]
            [frontend.test.helper :as test-helper :refer [load-test-files]]
            [frontend.util :as util]))

(use-fixtures :each test-helper/start-and-destroy-db)

(defn- legacy-build-page-graph
  "build-page-graph before T1-06: pulls every page, every namespace relation and
  runs 2 queries per neighbouring page. Kept to verify output parity."
  [page theme show-journal]
  (let [build-links #'graph-handler/build-links
        build-nodes #'graph-handler/build-nodes
        normalize-page-name #'graph-handler/normalize-page-name
        dark? (= "dark" theme)
        repo (state/get-current-repo)
        page (util/page-name-sanity-lc page)
        page-entity (db/entity [:block/name page])
        tags (:tags (:block/properties page-entity))
        tags (remove #(= page %) tags)
        ref-pages (db/get-page-referenced-pages repo page)
        mentioned-pages (db/get-pages-that-mentioned-page repo page show-journal)
        namespaces (db/get-all-namespace-relation repo)
        links (concat
               namespaces
               (map (fn [[p _aliases]] [page p]) ref-pages)
               (map (fn [[p _aliases]] [p page]) mentioned-pages)
               (map (fn [tag] [page tag]) tags))
        other-pages (->> (concat (map first ref-pages)
                                 (map first mentioned-pages))
                         (remove nil?)
                         (set))
        other-pages-links (mapcat
                           (fn [page]
                             (let [ref-pages (-> (map first (db/get-page-referenced-pages repo page))
                                                 (set)
                                                 (set/intersection other-pages))
                                   mentioned-pages (-> (map first (db/get-pages-that-mentioned-page repo page show-journal))
                                                       (set)
                                                       (set/intersection other-pages))]
                               (concat
                                (map (fn [p] [page p]) ref-pages)
                                (map (fn [p] [p page]) mentioned-pages))))
                           other-pages)
        links (->> (concat links other-pages-links)
                   (remove nil?)
                   (distinct)
                   (build-links))
        nodes (->> (concat [page] (map first ref-pages) (map first mentioned-pages) tags)
                   (remove nil?)
                   (distinct))
        nodes (build-nodes dark? page links (set tags) nodes namespaces)
        full-pages (db/get-all-pages repo)
        all-pages (map db/get-original-name full-pages)
        page-name->original-name (zipmap (map :block/name full-pages) all-pages)]
    (normalize-page-name
     {:nodes nodes
      :links links
      :page-name->original-name page-name->original-name})))

(def ^:private test-files
  [{:file/path "pages/Hub.md"
    :file/content "tags:: Topic, hub-tag
alias:: Center

- links to [[Alpha]] and [[Beta]] and [[Area/Sub/Leaf]]
- also [[Gamma]]"}
   {:file/path "pages/Alpha.md"
    :file/content "- alpha mentions [[Beta]] and [[Hub]]
- alpha also mentions [[Unrelated]]"}
   {:file/path "pages/Beta.md"
    :file/content "- beta mentions [[Gamma]] and [[Center]]"}
   {:file/path "pages/Gamma.md"
    :file/content "- gamma mentions [[Alpha]]"}
   {:file/path "pages/Delta.md"
    :file/content "- delta mentions [[Center]] and [[Alpha]]"}
   {:file/path "journals/2023_01_02.md"
    :file/content "- journal mentions [[Hub]] and [[Alpha]]"}
   {:file/path "pages/area-sub-leaf.md"
    :file/content "title:: Area/Sub/Leaf

- leaf page mentions [[Beta]]"}
   ;; Namespace hierarchy unrelated to Hub's local graph
   {:file/path "pages/other-ns-deep.md"
    :file/content "title:: Other/Ns/Deep

- unrelated namespace"}])

(defn- by-id [graph] (set (:nodes graph)))
(defn- link-set [graph] (set (:links graph)))

(deftest build-page-graph-parity
  (load-test-files test-files)
  (doseq [page ["hub" "Alpha" "beta" "area/sub/leaf" "other/ns" "missing page"]
          show-journal [true false]]
    (let [legacy (legacy-build-page-graph page "dark" show-journal)
          current (graph-handler/build-page-graph page "dark" show-journal)
          node-ids (set (map :id (:nodes current)))
          extra-legacy-links (set/difference (link-set legacy) (link-set current))]
      (is (= (by-id legacy) (by-id current))
          (str "nodes must match for " page " show-journal=" show-journal))
      (is (set/subset? (link-set current) (link-set legacy))
          (str "no new links for " page " show-journal=" show-journal))
      ;; The only dropped links are global namespace edges not touching this
      ;; page graph (they had no nodes to attach to)
      (is (every? (fn [{:keys [source target]}]
                    (and (not (contains? node-ids source))
                         (not (contains? node-ids target))))
                  extra-legacy-links)
          (str "only unrelated namespace links dropped for " page " show-journal=" show-journal))))

  (let [graph (graph-handler/build-page-graph "hub" "dark" true)
        links (link-set graph)]
    (is (contains? (set (map :id (:nodes graph))) "Area/Sub/Leaf"))
    (is (contains? links {:source "Area/Sub/Leaf" :target "Area/Sub"})
        "namespace edge of a local page is kept")
    (is (contains? links {:source "Alpha" :target "Beta"})
        "links between neighbouring pages are kept")
    (is (not-any? #(= "Other/Ns/Deep" (:source %)) links)
        "unrelated namespace edges are not included")))
