(ns frontend.db.model-test
  (:require [cljs.test :refer [use-fixtures deftest is are testing]]
            [clojure.string :as string]
            [frontend.db.model :as model]
            [frontend.db :as db]
            [frontend.db.conn :as conn]
            [logseq.db.schema :as db-schema]
            [frontend.state :as state]
            [frontend.test.helper :as test-helper :refer [load-test-files]]
            [logseq.graph-parser.util.db :as db-util]
            [datascript.core :as d]
            [shadow.resource :as rc]
            [clojure.set :as set]
            [clojure.edn :as edn]))

(use-fixtures :each {:before test-helper/start-test-db!
                     :after test-helper/destroy-test-db!})

(deftest get-namespace-pages
  (load-test-files [{:file/path "pages/a.b.c.md"
                     :file/content "foo"}
                    {:file/path "pages/b.c.md"
                     :file/content "bar"}
                    {:file/path "pages/b.d.md"
                     :file/content "baz"}])

  (is (= ["a/b" "a/b/c"]
         (map :block/name (model/get-namespace-pages test-helper/test-db "a"))))

  (is (= ["b/c" "b/d"]
         (map :block/name (model/get-namespace-pages test-helper/test-db "b")))))

(deftest get-page-namespace-routes
  (load-test-files [{:file/path "pages/a.b.c.md"
                     :file/content "foo"}
                    {:file/path "pages/b.c.md"
                     :file/content "bar"}
                    {:file/path "pages/b.d.md"
                     :file/content "baz"}])

  (is (= '()
         (map :block/name (model/get-page-namespace-routes test-helper/test-db "b/c")))
      "Empty if page exists"))

(defn- scan-routes
  [page]
  (->> (d/datoms (conn/get-db test-helper/test-db) :aevt :block/name)
       (filter #(string/ends-with? (:v %) (str "/" page)))
       (map :e)
       sort))

(defn- route-ids [page]
  (map :db/id (model/get-page-namespace-routes test-helper/test-db page)))

(defn- check-parity!
  []
  (doseq [page ["c" "b/c" "d" "c/d" "b/c/d" "x" "y" "z" "o" "n/o" "zz" "y/z"]]
    (when-not (d/entity (conn/get-db test-helper/test-db) [:block/name page])
      (is (= (scan-routes page) (route-ids page)) (str "routes " page)))))

(deftest page-name-index-namespace-lookups
  (load-test-files [{:file/path "pages/a.b.c.d.md" :file/content "foo"}
                    {:file/path "pages/b.c.md" :file/content "bar"}
                    {:file/path "pages/x.y.md" :file/content "baz"}])
  (is (= ["a/b/c/d"] (map :block/name (model/get-page-namespace-routes test-helper/test-db "c/d")))
      "multi-segment suffix")
  (is (= ["a/b/c/d"] (map :block/name (model/get-page-namespace-routes test-helper/test-db "d")))
      "single-segment suffix of a 4-level namespace")
  (is (nil? (model/get-page-namespace-routes test-helper/test-db "nonexistent")))
  (check-parity!)

  (let [conn (conn/get-db test-helper/test-db false)]
    (testing "add"
      (d/transact! conn [{:block/name "q/c/d" :block/original-name "q/c/d"}])
      (is (some #{"q/c/d"} (map :block/name (model/get-page-namespace-routes test-helper/test-db "d"))))
      (check-parity!))
    (testing "rename"
      (let [eid (:db/id (d/entity @conn [:block/name "q/c/d"]))]
        (d/transact! conn [[:db/add eid :block/name "y/z"]])
        (is (not (some #{eid} (route-ids "d"))))
        (is (= [eid] (route-ids "z")))
        (check-parity!)))
    (testing "delete"
      (let [eid (:db/id (d/entity @conn [:block/name "y/z"]))]
        (d/transact! conn [[:db/retractEntity eid]])
        (is (nil? (model/get-page-namespace-routes test-helper/test-db "z")))
        (check-parity!)))
    (testing "reset-conn! rebuilds the index"
      (conn/reset-conn! conn (d/db-with @conn [{:block/name "m/n/o" :block/original-name "m/n/o"}]))
      (is (= ["m/n/o"] (map :block/name (model/get-page-namespace-routes test-helper/test-db "o"))))
      (check-parity!))))

(deftest test-page-alias-with-multiple-alias
  (load-test-files [{:file/path "aa.md"
                     :file/content "alias:: ab, ac"}
                    {:file/path "ab.md"
                     :file/content "alias:: aa, ad"}
                    {:file/path "ae.md"
                     :file/content "## ref to [[ab]]"}])
  (let [a-aliases (model/page-alias-set test-helper/test-db "aa")
        b-aliases (model/page-alias-set test-helper/test-db "ab")
        alias-names (model/get-page-alias-names test-helper/test-db "aa")
        b-ref-blocks (model/get-page-referenced-blocks "ab")
        a-ref-blocks (model/get-page-referenced-blocks "aa")]

    (are [x y] (= x y)
         4 (count a-aliases)
         4 (count b-aliases)
         4 (count b-ref-blocks)
         4 (count a-ref-blocks)
         #{"ab" "ac" "ad"} (set alias-names))))

(deftest test-page-alias-set
  (load-test-files [{:file/path "aa.md"
                     :file/content "alias:: ab"}
                    {:file/path "ab.md"
                     :file/content "alias:: ac"}
                    {:file/path "ad.md"
                     :file/content "## ref to [[ab]]"}])
  (let [a-aliases (model/page-alias-set test-helper/test-db "aa")
        alias-names (model/get-page-alias-names test-helper/test-db "aa")
        a-ref-blocks (model/get-page-referenced-blocks "aa")]
    (are [x y] (= x y)
         3 (count a-aliases)
         3 (count a-ref-blocks)
         #{"ab" "ac"} (set alias-names))))

(deftest get-pages-that-mentioned-page-with-show-journal
  (load-test-files [{:file/path "journals/2020_08_15.md"
                     :file/content "link 1 to [[page ONE]] and link to [[generic page]]"}
                    {:file/path "journals/2020_09_18.md"
                     :file/content "link 2 to [[page ONE]]"}
                    {:file/path "pages/page ONE.md"
                     :file/content "tags:: a tag
- page one has link to [[Dec 26th, 2020]] journal page"}
                    {:file/path "pages/a tag.md"
                     :file/content "i'm a tag"}
                    {:file/path "pages/generic page.md"
                     :file/content "- link to page one [[page ONE]]"}])

  (is (= '("sep 18th, 2020" "aug 15th, 2020" "generic page")
         (map first (model/get-pages-that-mentioned-page test-helper/test-db "page ONE" true)))
      "Must be 'generic page' + 2 journals")

  (is (= '("generic page")
         (map first (model/get-pages-that-mentioned-page test-helper/test-db "page ONE" false)))
      "Must be only 'generic page'")

  (is (= '("aug 15th, 2020")
         (map first (model/get-pages-that-mentioned-page test-helper/test-db "generic page" true)))
      "Must show only 'aug 15th, 2020'")

  (is (= '()
         (map first (model/get-pages-that-mentioned-page test-helper/test-db "generic page" false)))
      "Must be empty"))

(deftest remove-links-for-each-level-of-the-namespaces
  (load-test-files [{:file/path "pages/generic page.md"
                     :file/content "tags:: [[one/two/tree]], one/two
- link to ns [[one]]
- link to page one [[page ONE]]"}])

  (is (= '("one/two/tree" "page one")
         (map second (model/get-pages-relation test-helper/test-db true)))
      "(get-pages-relation) Must be only ns one/two/tree")

  (is (= '("one/two/tree" "page one")
         (map second (#'model/remove-nested-namespaces-link [["generic page" "one/two/tree"]
                                                           ["generic page" "one/two"]
                                                           ["generic page" "one"]
                                                           ["generic page" "page one"]])))
      "(model/remove-nested-namespaces-link) Must be only ns one/two/tree")

  (is (= '("one/two/tree" "one/two" "one")
         (#'model/get-parents-namespace-list "one/two/tree/four"))
      "Must be one/two/tree one/two one")

  (is (= '("one/two" "one")
         (#'model/get-unnecessary-namespaces-name '("one/two/tree" "one" "one/two" "non nested tag" "non nested link")))
      "Must be  one/two one"))

(deftest entity-query-should-return-nil-if-id-not-exists
  (is (nil? (db/entity 1000000))))

(deftest entity-query-should-support-both-graph-string-and-db
  (is (= 1 (:db/id (db/entity test-helper/test-db 1))))
  (is (= 1 (:db/id (db/entity (conn/get-db test-helper/test-db) 1)))))

(deftest get-block-by-page-name-and-block-route-name
  (load-test-files [{:file/path "foo.md"
                     :file/content "foo:: bar
- b2
- ### Header 2
foo:: bar"}])
  (is (uuid?
       (:block/uuid
        (model/get-block-by-page-name-and-block-route-name test-helper/test-db "foo" "header 2")))
      "Header block's content returns map with :block/uuid")

  (is (nil?
       (model/get-block-by-page-name-and-block-route-name test-helper/test-db "foo" "b2"))
      "Non header block's content returns nil"))


(def broken-outliner-data-with-cycle (-> (rc/inline "fixtures/broken-outliner-data-with-cycle.edn")
                                         edn/read-string))

(deftest get-block-children-ids-on-bad-outliner-data
  (let [db (d/db-with (d/empty-db db-schema/schema)
                      broken-outliner-data-with-cycle)]

    (is (= "bad outliner data, need to re-index to fix"
           (try (model/get-block-children-ids-in-db db #uuid"e538d319-48d4-4a6d-ae70-c03bb55b6fe4")
                (catch :default e
                  (ex-message e)))))))

(deftest get-block-immediate-children
  (load-test-files [{:file/path "pages/page1.md"
                     :file/content "\n
- parent
  - child 1
    - grandchild 1
  - child 2
    - grandchild 2
  - child 3"}])
  (let [parent (-> (d/q '[:find (pull ?b [*]) :where [?b :block/content "parent"]]
                        (conn/get-db test-helper/test-db))
                   ffirst)]
    (is (= ["child 1" "child 2" "child 3"]
           (map :block/content
                (model/get-block-immediate-children test-helper/test-db (:block/uuid parent)))))))

(deftest get-property-values
  (load-test-files [{:file/path "pages/Feature.md"
                     :file/content "type:: [[Class]]"}
                    {:file/path "pages/Class.md"
                     :file/content "type:: https://schema.org/Class\npublic:: true"}
                    {:file/path "pages/DatePicker.md"
                     :file/content "type:: #Feature, #Command"}
                    {:file/path "pages/Whiteboard___Tool___Eraser.md"
                     :file/content "type:: [[Tool]], [[Whiteboard/Object]]"}])

  (let [type-values (set (model/get-property-values :type))
        public-values (set (model/get-property-values :public))]

    (is (contains? type-values "[[Class]]")
        "Property value from single page-ref is wrapped in square brackets")
    (is (= #{} (set/difference #{"[[Tool]]" "[[Whiteboard/Object]]"} type-values))
        "Property values from multiple page-refs are wrapped in square brackets")
    (is (= #{} (set/difference #{"#Feature" "#Command"} type-values))
        "Property values from multiple tags have hashtags")
    (is (contains? type-values "https://schema.org/Class")
        "Property value text is not modified")
    (is (contains? public-values "true")
        "Property value that is not text is not modified")))

(defn- legacy-remove-nested-namespaces-link
  "remove-nested-namespaces-link before T1-06 (O(E^2)), kept for parity checks"
  [pages-relations]
  (distinct (mapcat
             identity
             (for [item (for [a-link-from (mapv first pages-relations)]
                          [a-link-from (mapv second (filterv #(= a-link-from (first %)) pages-relations))])
                   :let [list-to (get item 1)
                         page (get item 0)
                         namespaces-to-remove (#'model/get-unnecessary-namespaces-name list-to)
                         list-to-without-nested-ns (filterv (fn [elem] (not (some #{elem} namespaces-to-remove))) list-to)]]
               (seq (for [item-ok list-to-without-nested-ns]
                      [page item-ok]))))))

(deftest remove-nested-namespaces-link-test
  (let [remove-nested #'model/remove-nested-namespaces-link
        relations [["x" "a"]
                   ["x" "a/b"]
                   ["y" "a"]
                   ["x" "a/b/c"]
                   ["y" "a/b"]
                   ["z" "a"]
                   ["x" "a/b/c"]
                   ["x" "other"]
                   ["y" nil]
                   ["z" "q/r"]]]
    (is (= [["x" "a/b/c"] ["x" "other"] ["y" "a/b"] ["y" nil] ["z" "a"] ["z" "q/r"]]
           (remove-nested relations))
        "Linking to a/b/c suppresses a and a/b for the same source page only")
    (is (= (legacy-remove-nested-namespaces-link relations)
           (remove-nested relations))
        "Same output (including order) as the legacy implementation")
    (is (= [] (remove-nested [])))
    (is (= [] (remove-nested nil))))

  (let [remove-nested #'model/remove-nested-namespaces-link
        ;; 10k edges over 1k source pages with nested namespace targets
        relations (vec (for [i (range 10000)]
                         (let [depth (inc (mod i 4))]
                           [(str "page-" (mod i 1000))
                            (->> (range depth) (map #(str "ns" (mod (+ i %) 7))) (interpose "/") (apply str))])))
        ;; warm up once, then take the best of 3 runs
        result (remove-nested relations)
        elapsed (apply min (repeatedly 3 (fn []
                                           (let [start (js/Date.now)]
                                             (doall (remove-nested relations))
                                             (- (js/Date.now) start)))))]
    (is (= (set (legacy-remove-nested-namespaces-link (take 2000 relations)))
           (set (remove-nested (take 2000 relations)))))
    (is (seq result))
    (println "remove-nested-namespaces-link on 10k edges:" elapsed "ms")
    (is (< elapsed 100) (str "remove-nested-namespaces-link on 10k edges took " elapsed "ms"))))

(deftest get-namespace-relations-for-pages-test
  (load-test-files [{:file/path "pages/a.b.c.md"
                     :file/content "foo"}
                    {:file/path "pages/x.y.md"
                     :file/content "bar"}])
  (is (= #{["a/b" "a"] ["a/b/c" "a/b"]}
         (model/get-namespace-relations-for-pages test-helper/test-db ["a/b" "missing" nil])))
  (is (= #{["a/b" "a"]}
         (model/get-namespace-relations-for-pages test-helper/test-db ["a"])))
  (is (= (set (filter (fn [[child parent]] (or (= child "x/y") (= parent "x/y") (= child "a") (= parent "a")))
                      (model/get-all-namespace-relation test-helper/test-db)))
         (model/get-namespace-relations-for-pages test-helper/test-db ["x/y" "a"]))))

(deftest page-alias-ids-matches-page-alias-set
  (load-test-files [{:file/path "pages/a.md"
                     :file/content "alias:: b, c\n\n- a"}
                    {:file/path "pages/b.md"
                     :file/content "alias:: d\n\n- b"}
                    {:file/path "pages/e.md"
                     :file/content "alias:: a\n\n- e"}
                    {:file/path "pages/f.md"
                     :file/content "alias:: e\n\n- f"}
                    {:file/path "pages/g.md"
                     :file/content "- no alias [[a]]"}])
  (let [db (conn/get-db test-helper/test-db)
        names (map :v (d/datoms db :avet :block/name))]
    (is (seq names))
    (doseq [page-name names]
      (is (= (model/page-alias-set test-helper/test-db page-name)
             (model/page-alias-ids db (:db/id (d/entity db [:block/name page-name]))))
          (str "alias set mismatch for " page-name)))))

(deftest get-pages-links-among-test
  (load-test-files [{:file/path "pages/hub.md"
                     :file/content "- [[x]] [[y]] [[z]]"}
                    {:file/path "pages/x.md"
                     :file/content "alias:: x2\n\n- x refs [[y]] and [[outside]]"}
                    {:file/path "pages/y.md"
                     :file/content "- y refs [[x2]]"}
                    {:file/path "journals/2023_01_02.md"
                     :file/content "- journal refs [[x]]"}])
  (let [repo test-helper/test-db
        pages #{"x" "y" "z" "jan 2nd, 2023"}
        ;; What build-page-graph used to compute with 2 queries per page
        legacy (fn [include-journals]
                 (set (mapcat (fn [page]
                                (concat
                                 (for [p (map first (model/get-page-referenced-pages repo page))
                                       :when (contains? pages p)]
                                   [page p])
                                 (for [p (map first (model/get-pages-that-mentioned-page repo page include-journals))
                                       :when (contains? pages p)]
                                   [p page])))
                              pages)))]
    (is (= (legacy true) (model/get-pages-links-among repo pages true)))
    (is (= (legacy false) (model/get-pages-links-among repo pages false)))
    (is (set/subset? #{["x" "y"] ["y" "x"] ["jan 2nd, 2023" "x"]}
                     (model/get-pages-links-among repo pages true))
        "x -> y, y -> x (via alias x2), journal -> x")
    (is (= #{} (model/get-pages-links-among repo #{"missing"} true)))))
;; T1-05: index-backed replacements for full-scan queries

(defn- with-current-repo
  [f]
  (let [prev (state/get-current-repo)]
    (state/set-current-repo! test-helper/test-db)
    (try (f) (finally (state/set-current-repo! prev)))))

(defn- days-from-today
  [n]
  (let [d (js/Date.)]
    (.setDate d (+ (.getDate d) n))
    d))

(defn- journal-file
  [^js d content]
  (let [pad #(if (< % 10) (str "0" %) (str %))]
    {:file/path (str "journals/" (.getFullYear d) "_" (pad (inc (.getMonth d))) "_" (pad (.getDate d)) ".md")
     :file/content content}))

(deftest get-latest-journals
  (let [days (mapv days-from-today [-5 -1 0 1])
        [five-days-ago yesterday today tomorrow] (mapv db-util/date->int days)]
    (load-test-files (conj (mapv #(journal-file % "- entry") days)
                           {:file/path "pages/not a journal.md"
                            :file/content "- [[foo]]"}))
    (is (= [today yesterday five-days-ago]
           (map :block/journal-day (model/get-latest-journals test-helper/test-db 10)))
        "Includes today, excludes tomorrow, newest first")
    (is (= [today yesterday]
           (map :block/journal-day (model/get-latest-journals test-helper/test-db 2)))
        "Respects n")
    (is (not-any? #(= tomorrow (:block/journal-day %))
                  (model/get-latest-journals test-helper/test-db 10)))
    (is (every? #(and (:block/journal? %) (:block/name %) (:block/uuid %) (:db/id %))
                (model/get-latest-journals test-helper/test-db 10))
        "Pulls whole journal pages with [*]")))

(def ^:private journal-fixture-tx
  [{:block/name "dec 30th, 2020" :block/journal? true :block/journal-day 20201230}
   {:block/name "dec 31st, 2020" :block/journal? true :block/journal-day 20201231}
   {:block/name "jan 1st, 2021" :block/journal? true :block/journal-day 20210101}
   ;; Same day as `today` but not a journal page / not a page
   {:block/name "not journal" :block/journal? false :block/journal-day 20201231}
   {:block/journal? true :block/journal-day 20201231}
   ;; Indexed attr that sorts just before :block/journal-day in :avet
   {:block/name "task" :block/deadline 20201231}])

(deftest get-latest-journals-from-db-boundaries
  (doseq [[desc schema] [["indexed :block/journal-day" db-schema/schema]
                         ["unindexed :block/journal-day (pre-v3 schema)"
                          (assoc db-schema/schema :block/journal-day {})]]]
    (let [db (d/db-with (d/empty-db schema) journal-fixture-tx)
          latest (fn [today n]
                   (map :block/name (#'model/get-latest-journals-from-db db today n)))]
      (is (= ["dec 31st, 2020" "dec 30th, 2020"] (latest 20201231 10))
          (str desc ": includes v == today, excludes later days and non-journal pages"))
      (is (= ["dec 31st, 2020"] (latest 20201231 1)) (str desc ": respects n"))
      (is (= ["jan 1st, 2021" "dec 31st, 2020" "dec 30th, 2020"] (latest 20210101 10))
          (str desc ": newest first"))
      (is (= [] (latest 20201229 10)) (str desc ": nothing before the first journal"))
      (is (= [] (#'model/get-latest-journals-from-db (d/empty-db schema) 20201231 3))
          (str desc ": empty db")))))

(defn- legacy-mentioned-page-names
  "The pre-T1-05 full-scan Datalog query, used as an oracle."
  [page include-journals]
  (let [query-base '[:find ?mentioned-page-name
                     :in $ ?pages
                     :where
                     [?block :block/refs ?p]
                     [(contains? ?pages ?p)]
                     [?block :block/page ?mentioned-page]
                     [?mentioned-page :block/name ?mentioned-page-name]]
        query (if include-journals
                query-base
                (conj query-base '[?mentioned-page :block/journal? false]))]
    (->> (d/q query (conn/get-db test-helper/test-db)
              (model/page-alias-set test-helper/test-db page))
         (map first)
         set)))

(deftest get-pages-that-mentioned-page-aliases-and-journals
  (load-test-files [{:file/path "pages/aa.md"
                     :file/content "alias:: ab"}
                    {:file/path "pages/ref ab.md"
                     :file/content "- link to [[ab]]"}
                    {:file/path "pages/ref aa.md"
                     :file/content "- link to [[aa]]"}
                    {:file/path "pages/lonely.md"
                     :file/content "- no links here"}
                    {:file/path "journals/2020_08_15.md"
                     :file/content "- journal link to [[aa]] and [[lonely other]]"}])
  (let [mentioned (fn [page include-journals]
                    (set (map first (model/get-pages-that-mentioned-page test-helper/test-db page include-journals))))]
    (doseq [page ["aa" "ab" "ref ab" "lonely" "lonely other"]
            include-journals [true false]]
      (is (= (legacy-mentioned-page-names page include-journals)
             (mentioned page include-journals))
          (str "Same result as the legacy query for " page " / " include-journals)))

    (is (set/subset? #{"ref ab" "ref aa" "aug 15th, 2020"} (mentioned "aa" true))
        "Mentions of the page and its alias, journals included")
    (is (not (contains? (mentioned "aa" false) "aug 15th, 2020"))
        "Journals excluded when include-journals is false")
    (is (= (mentioned "aa" true) (mentioned "ab" true))
        "A page and its alias share mentions")
    (is (= #{"aug 15th, 2020"} (mentioned "lonely other" true)))
    (is (= [] (model/get-pages-that-mentioned-page test-helper/test-db "lonely" true))
        "Zero mentions")
    (is (= [] (model/get-pages-that-mentioned-page test-helper/test-db "no such page" true))
        "Nonexistent page")
    (let [result (model/get-pages-that-mentioned-page test-helper/test-db "aa" true)]
      (is (vector? result))
      (is (every? (fn [[page alias :as pair]]
                    (and (= 2 (count pair))
                         (string? page)
                         (= alias (model/get-page-alias test-helper/test-db page))))
                  result)
          "Return shape stays [[page-name page-alias-ids] ...]"))))

(deftest get-file-page-id
  (load-test-files [{:file/path "pages/foo.md"
                     :file/content "- foo"}
                    {:file/path "pages/bar.md"
                     :file/content "- bar"}])
  (with-current-repo
    (fn []
      (is (= (:db/id (db/entity [:block/name "foo"]))
             (model/get-file-page-id "pages/foo.md")))
      (is (= (:db/id (db/entity [:block/name "bar"]))
             (model/get-file-page-id "pages/bar.md")))
      (is (nil? (model/get-file-page-id "pages/missing.md")))
      (is (nil? (model/get-file-page-id nil))))))

(deftest has-children?
  (load-test-files [{:file/path "pages/page1.md"
                     :file/content "- parent\n  - child\n- leaf"}])
  (let [db (conn/get-db test-helper/test-db)
        uuid-of (fn [content]
                  (:block/uuid (d/entity db (d/q '[:find ?b . :in $ ?c :where [?b :block/content ?c]] db content))))]
    (is (true? (model/has-children? db (uuid-of "parent"))))
    (is (true? (model/has-children? test-helper/test-db (uuid-of "parent")))
        "Accepts a repo string")
    (is (true? (model/has-children? db (:block/uuid (d/entity db [:block/name "page1"]))))
        "A page with blocks has children")
    (is (false? (model/has-children? db (uuid-of "child"))))
    (is (false? (model/has-children? db (uuid-of "leaf"))))
    (is (false? (model/has-children? db (random-uuid))) "Nonexistent uuid")
    (is (false? (model/has-children? db nil)) "nil uuid")))

(deftest get-page-alias
  (load-test-files [{:file/path "pages/aa.md"
                     :file/content "alias:: ab, ac"}
                    {:file/path "pages/plain.md"
                     :file/content "- no alias"}])
  (let [db (conn/get-db test-helper/test-db)
        id (fn [page-name] (:db/id (d/entity db [:block/name page-name])))]
    (is (= #{(id "ab") (id "ac")} (set (model/get-page-alias test-helper/test-db "aa"))))
    (is (= #{(id "ab") (id "ac")} (set (model/get-page-alias test-helper/test-db "AA")))
        "Page name is sanitized")
    (is (= () (model/get-page-alias test-helper/test-db "plain")))
    (is (= () (model/get-page-alias test-helper/test-db "no such page")))
    (is (nil? (model/get-page-alias nil "aa")))))

(deftest scheduled-or-deadline-block-ids
  (let [conn (conn/get-db test-helper/test-db false)
        blocks {:in-range-scheduled {:block/scheduled 20261205 :block/marker "TODO"}
                :past-deadline {:block/deadline 20261201 :block/marker "TODO"}
                :repeated-past {:block/scheduled 20261101 :block/repeated? true :block/marker "TODO"}
                :done {:block/scheduled 20261203 :block/marker "DONE"}
                :cancelled {:block/deadline 20261204 :block/marker "CANCELLED"}
                :too-far {:block/scheduled 20261220 :block/marker "TODO"}
                :deadline-no-marker {:block/deadline 20261209}
                :repeated-too-far {:block/scheduled 20261215 :block/repeated? true}
                :both-dates {:block/scheduled 20261202 :block/deadline 20261203}
                :plain {:block/content "no dates"}}
        _ (d/transact! conn (map (fn [[k m]] (assoc m :block/content (name k) :block/uuid (random-uuid))) blocks))
        ids (#'model/scheduled-or-deadline-block-ids @conn 20261202 20261209)
        found (set (map #(:block/content (d/entity @conn %)) ids))]
    (is (= #{"in-range-scheduled" "repeated-past" "deadline-no-marker" "both-dates"} found))
    (is (= (count ids) (count (distinct ids))) "No duplicates for blocks with both dates")))
