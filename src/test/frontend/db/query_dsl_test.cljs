(ns frontend.db.query-dsl-test
  (:require [cljs.test :refer [are deftest testing use-fixtures is]]
            [clojure.string :as str]
            [datascript.core :as d]
            [logseq.db.rules :as rules]
            [logseq.graph-parser.util.page-ref :as page-ref]
            [frontend.db :as db]
            [frontend.util :as util]
            [frontend.db.query-dsl :as query-dsl]
            [frontend.test.helper :as test-helper :include-macros true :refer [load-test-files]]))

;; TODO: quickcheck
;; 1. generate query filters
;; 2. find illegal queries which can't be executed by datascript
;; 3. find filters combinations which might break the current query implementation

(use-fixtures :each {:before test-helper/start-test-db!
                     :after test-helper/destroy-test-db!})

;; Test helpers
;; ============

(def dsl-query*
  "When $EXAMPLE set, prints query result of build query. Useful for
   documenting examples and debugging"
  (if (some? js/process.env.EXAMPLE)
    (fn dsl-query-star [& args]
      (let [old-build-query query-dsl/build-query]
       (with-redefs [query-dsl/build-query
                     (fn [& args']
                       (let [res (apply old-build-query args')]
                         (println "EXAMPLE:" (pr-str (:query res)))
                         res))]
         (apply query-dsl/query args))))
    query-dsl/query))

(defn- dsl-query
  [s]
  (db/clear-query-state!)
  (when-let [result (dsl-query* test-helper/test-db s)]
    (map first (deref result))))

(defn- custom-query
  [query]
  (db/clear-query-state!)
  (when-let [result (query-dsl/custom-query test-helper/test-db query {})]
    (map first (deref result))))

;; Tests
;; =====

(deftest pre-transform-test
  (testing "page references should be quoted and tags should be handled"
    (are [x y] (= (query-dsl/pre-transform x) y)
     "#foo"
     "#tag foo"

     "(and #foo)"
     "(and #tag foo)"

     "[[test #foo]]"
     "\"[[test #foo]]\""

     "(and [[test #foo]] (or #foo))"
     "(and \"[[test #foo]]\" (or #tag foo))"

     "\"for #clojure\""
     "\"for #clojure\""

     "(and \"for #clojure\")"
     "(and \"for #clojure\")"

     "(and \"for #clojure\" #foo)"
     "(and \"for #clojure\" #tag foo)")))

(defn- block-property-queries-test
  []
  (load-test-files [{:file/path "journals/2022_02_28.md"
                     :file/content "a:: b
- b1
prop-a:: val-a
prop-num:: 2000
- b2
prop-a:: val-a
prop-b:: val-b
- b3
prop-c:: [[page a]], [[page b]], [[page c]]
prop-linked-num:: [[3000]]
prop-d:: [[no-space-link]]
- b4
prop-d:: nada"}])

  (testing "Blocks have given property value"
    (is (= #{"b1" "b2"}
           (set (map (comp first str/split-lines :block/content)
                     (dsl-query "(property prop-a val-a)")))))

    (is (= ["b2"]
           (map (comp first str/split-lines :block/content)
                (dsl-query "(property prop-b val-b)")))))

  (is (= ["b2"]
         (map (comp first str/split-lines :block/content)
              (dsl-query "(and (property prop-b val-b))")))
      "Blocks have property value with empty AND")

  (is (= ["b3"]
         (map (comp first str/split-lines :block/content)
              (dsl-query "(and (property prop-c \"page c\"))")))
      "Blocks have property value from a set of values")

  ;; TODO: optimize
  (is (= ["b3"]
         (map (comp first str/split-lines :block/content)
              (dsl-query "(and (property prop-c \"page c\") (property prop-c \"page b\"))")))
      "Blocks have ANDed property values")

  (is (= #{"b2" "b3"}
         (set
          (map (comp first str/split-lines :block/content)
               (dsl-query "(or (property prop-c \"page c\") (property prop-b val-b))"))))
      "Blocks have ORed property values")

  (is (= ["b1"]
         (map (comp first str/split-lines :block/content)
              (dsl-query "(property prop-num 2000)")))
      "Blocks have integer property value")

  (is (= ["b3"]
         (map (comp first str/split-lines :block/content)
              (dsl-query "(property prop-linked-num 3000)")))
      "Blocks have property with integer page value")

  (is (= ["b3"]
         (map (comp first str/split-lines :block/content)
              (dsl-query "(property prop-d no-space-link)")))
      "Blocks have property value with no space")

  (is (= ["b3" "b4"]
         (map (comp first str/split-lines :block/content)
              (dsl-query "(property prop-d)")))
      "Blocks that have a property"))

(deftest block-property-queries
  (testing "block property tests with default config"
    (test-helper/with-config {}
      (block-property-queries-test))))

(deftest block-property-query-performance
  (let [pages (->> (repeat 10 {:tags ["tag1" "tag2"]})
                   (map-indexed (fn [idx {:keys [tags]}]
                                  {:file/path (str "pages/page" idx ".md")
                                   :file/content (if (seq tags)
                                                   (str "tags:: " (str/join ", " (map page-ref/->page-ref tags)))
                                                   "")})))
        _ (load-test-files pages)
        {:keys [result time]}
        (util/with-time (dsl-query "(and (property tags tag1) (property tags tag2))"))]
    ;; Specific number isn't as important as ensuring query doesn't take orders
    ;; of magnitude longer
    (is (> 25.0 time) "multi property query perf is reasonable")
    (is (= 10 (count result)))))

(defn- page-property-queries-test
  []
  (load-test-files [{:file/path "pages/page1.md"
                     :file/content "parent:: [[child page 1]], [[child-no-space]]\ninteresting:: true"}
                    {:file/path "pages/page2.md"
                     :file/content "foo:: #bar\ninteresting:: false"}
                    {:file/path "pages/page3.md"
                     :file/content "parent:: [[child page 1]], [[child page 2]]\nfoo:: bar\ninteresting:: false"}
                    {:file/path "pages/page4.md"
                     :file/content "parent:: [[child page 2]]\nfoo:: baz"}])

  (is (= ["page1" "page3" "page4"]
         (map :block/name (dsl-query "(page-property parent)")))
      "Pages have given property")

  (is (= ["page1" "page3"]
         (map :block/name (dsl-query "(page-property parent [[child page 1]])")))
      "Pages have property value that is a page and query is a page")

  (is (= ["page1" "page3"]
         (map :block/name (dsl-query "(page-property parent \"child page 1\")")))
      "Pages have property value that is a page and query is a string")

  (is (= ["page1"]
         (map :block/name (dsl-query "(page-property parent [[child-no-space]])")))
      "Pages have property value that is a page with no spaces")

  (is (= ["page3"]
         (map
          :block/name
          (dsl-query "(and (page-property parent [[child page 1]]) (page-property parent [[child page 2]]))")))
      "Page property queries ANDed")

  (is (= ["page1" "page3" "page4"]
         (map
          :block/name
          (dsl-query "(or (page-property parent [[child page 1]]) (page-property parent [[child page 2]]))")))
      "Page property queries ORed")

  (is (= ["page1" "page3"]
         (map :block/name
              (dsl-query "(and (page-property parent [[child page 1]]) (or (page-property interesting true) (page-property parent [[child page 2]])))"))))

  (is (= ["page4"]
         (map
          :block/name
          (dsl-query "(and (page-property parent [[child page 2]]) (not (page-property foo bar)))")))
      "Page property queries nested NOT in second clause")

  (is (= ["page4"]
         (map
          :block/name
          (dsl-query "(and (not (page-property foo bar)) (page-property parent [[child page 2]]))")))
      "Page property queries nested NOT in first clause")

  (testing "boolean values"
    (is (= ["page1"]
           (map :block/name (dsl-query "(page-property interesting true)")))
        "Boolean true")

    (is (= ["page2" "page3"]
           (map :block/name (dsl-query "(page-property interesting false)")))
        "Boolean false")))

(deftest page-property-queries
  (testing "page property tests with default config"
    (test-helper/with-config {}
      (page-property-queries-test))))

(deftest task-queries
  (load-test-files [{:file/path "pages/page1.md"
                     :file/content "foo:: bar
- NOW b1
- TODO b2
- LATER b3
- LATER [#A] b4
- LATER [#B] b5"}])

  (testing "Lowercase query"
    (is (= ["NOW b1"]
           (map :block/content (dsl-query "(task now)"))))

    (is (= ["LATER b3" "LATER [#A] b4" "LATER [#B] b5"]
           (map :block/content (dsl-query "(task later)")))))

  (is (= ["LATER b3" "LATER [#A] b4" "LATER [#B] b5"]
         (map :block/content (dsl-query "(task LATER)")))
      "Uppercase query")

  (testing "Multiple specified tasks results in ORed results"
    (is (= ["NOW b1" "LATER b3" "LATER [#A] b4" "LATER [#B] b5"]
           (map :block/content (dsl-query "(task now later)"))))

    (is (= ["NOW b1" "LATER b3" "LATER [#A] b4" "LATER [#B] b5"]
           (map :block/content (dsl-query "(task [now later])")))
        "Multiple arguments specified with vector notation"))

  (is (= ["NOW b1" "LATER [#A] b4"]
         (map :block/content
              (dsl-query "(or (todo now) (and (todo later) (priority a)))")))
      "Multiple boolean operators with todo and priority operators")

  (is (= ["LATER [#A] b4" "LATER [#B] b5"]
         (map :block/content
              (dsl-query "(and (todo later) (or (priority a) (priority b)))")))))

(deftest sample-queries
  (load-test-files [{:file/path "pages/page1.md"
                     :file/content "foo:: bar
- TODO b1
- TODO b2"}])

  (is (= 1
         (count (dsl-query "(and (task todo) (sample 1))")))
      "Correctly limits block results")
  (is (= 1
         (count (dsl-query "(and (page-property foo) (sample 1))")))
      "Correctly limits page results"))

(deftest priority-queries
  (load-test-files [{:file/path "pages/page1.md"
                     :file/content "foo:: bar
- [#A] b1
- [#B] b2
- [#A] b3"}])

  (testing "one arg queries"
    (is (= ["[#A] b1" "[#A] b3"]
           (map :block/content (dsl-query "(priority A)"))))
    (is (= ["[#A] b1" "[#A] b3"]
           (map :block/content (dsl-query "(priority a)")))))

  (testing "two arg queries"
    (is (= ["[#A] b1" "[#B] b2" "[#A] b3"]
           (map :block/content (dsl-query "(priority a b)"))))
    (is (= ["[#A] b1" "[#B] b2" "[#A] b3"]
           (map :block/content (dsl-query "(priority [a b])")))
        "Arguments with vector notation"))

  (is (= ["[#A] b1" "[#B] b2" "[#A] b3"]
         (map :block/content (dsl-query "(priority a b c)")))
      "Three arg queries and args that have no match"))

(deftest nested-boolean-queries
  (load-test-files [{:file/path "pages/page1.md"
                     :file/content "foo:: bar
- DONE b1 [[page 1]] [[page 3]]
- DONE b2 [[page 1]]"}
                    {:file/path "pages/page2.md"
                     :file/content "foo:: bar
- NOW b3 [[page 1]]
- LATER b4 [[page 2]]
"}])

  (is (= []
         (dsl-query "(and (todo done) (not [[page 1]]))")))

  (is (= ["DONE b1 [[page 1]] [[page 3]]"]
         (map :block/content
              (dsl-query "(and [[page 1]] (and [[page 3]] (not (task todo))))")))
      "Nested not")

  (is (= ["NOW b3 [[page 1]]" "LATER b4 [[page 2]]"]
         (map :block/content
              (dsl-query "(and (todo now later) (or [[page 1]] [[page 2]]))"))))

  (is (= #{"NOW b3 [[page 1]]"
           "LATER b4 [[page 2]]"
           "DONE b1 [[page 1]] [[page 3]]"
           "DONE b2 [[page 1]]"}
         (set (map :block/content
                   (dsl-query "(and (todo now later done) (or [[page 1]] (not [[page 1]])))")))))

  (is (= #{"foo:: bar\n" "DONE b1 [[page 1]] [[page 3]]"
           "DONE b2 [[page 1]]"}
         (->> (dsl-query "(not (and (todo now later) (or [[page 1]] [[page 2]])))")
              (keep :block/content)
              set)))

  (is (= #{"DONE b2 [[page 1]]" "LATER b4 [[page 2]]"}
         (->> (dsl-query "(and \"b\" (or \"2\" \"4\"))")
              (keep :block/content)
              set))
      "AND-OR with full text search")

  ;; FIXME: not working
  ;; Requires or-join and not-join which aren't supported yet
  ; (is (= []
  ;        (dsl-query "(or (priority a) (not (priority c)))")))
  )

(deftest page-tags-and-all-page-tags-queries
  (load-test-files
   [{:file/path "pages/page1.md"
     :file/content "---
tags: [[page-tag-1]], [[page-tag-2]]
---"}
    {:file/path "pages/page2.md"
     :file/content "---
tags: [[page-tag-2]], [[page-tag-3]]
---"}
    {:file/path "pages/page3.md"
     :file/content "---
tags: [[other]]
---"}])

  (are [x y] (= (set y) (set (map :block/name (dsl-query x))))

       "(page-tags [[page-tag-1]])"
       ["page1"]

       "(page-tags page-tag-2)"
       ["page1" "page2"]

       "(page-tags page-tag-1 page-tag-2)"
       ["page1" "page2"]

       "(page-tags page-TAG-1 page-tag-2)"
       ["page1" "page2"]

       "(page-tags [page-tag-1 page-tag-2])"
       ["page1" "page2"]

       "(all-page-tags)"
       ["page-tag-1" "page-tag-2" "page-tag-3" "other"]))

(deftest block-content-query
  (load-test-files [{:file/path "pages/page1.md"
                     :file/content "- b1 Hit\n- b2 Another"}])

  (is (= ["b1 Hit"]
         (map :block/content (dsl-query "\"Hit\""))))

  (is (= []
         (map :block/content (dsl-query "\"miss\"")))
      "Correctly returns no results"))

(deftest page-queries
  (load-test-files [{:file/path "pages/page1.md"
                     :file/content "foo"}
                    {:file/path "pages/page2.md"
                     :file/content "bar"}])

  (is (= ["page1"]
         (map #(get-in % [:block/page :block/name])
              (dsl-query "(page page1)"))))

  (is (= []
         (map #(get-in % [:block/page :block/name])
              (dsl-query "(page nope)")))
      "Correctly returns no results"))

(deftest namespace-queries
  (load-test-files [{:file/path "pages/ns1.page1.md"
                     :file/content "foo"}
                    {:file/path "pages/ns1.page2.md"
                     :file/content "bar"}
                    {:file/path "pages/ns2.page1.md"
                     :file/content "baz"}])

  (is (= #{"ns1/page1" "ns1/page2"}
         (set (map :block/name (dsl-query "(namespace ns1)")))))

  (is (= #{}
         (set (map :block/name (dsl-query "(namespace blarg)"))))
      "Correctly returns no results"))

(deftest empty-queries
  (testing "nil or blank strings should be ignored"
    (are [x] (nil? (dsl-query x))
         nil
         ""
         " "
         "\"\"")))

(deftest page-ref-and-boolean-queries
  (load-test-files [{:file/path "pages/page1.md"
                     :file/content "foo:: bar
- b1 [[page 1]] #tag2
- b2 [[page 2]] #tag1
- b3"}])

  (testing "page-ref queries"

    (is (= ["b2 [[page 2]] #tag1"]
           (map :block/content (dsl-query "[[page 2]]")))
        "Page ref arg")

    (is (= ["b2 [[page 2]] #tag1"]
           (map :block/content (dsl-query "#tag1")))
        "Tag arg")

    (is (= []
           (dsl-query "[[blarg]]"))
        "Nonexistent page returns no results"))

  (testing "basic boolean queries"
    (is (= ["b2 [[page 2]] #tag1"]
           (map :block/content
                (dsl-query "(and [[tag1]] [[page 2]])")))
        "AND query")

    (is (= ["b1 [[page 1]] #tag2" "b2 [[page 2]] #tag1"]
           (map :block/content
                (dsl-query "(or [[tag2]] [[page 2]])")))
        "OR query")

    (is (= ["b1 [[page 1]] #tag2"]
           (map :block/content
                (dsl-query "(or [[tag2]] [[page 3]])")))
        "OR query with nonexistent page should return meaningful results")

    (is (= ["b1 [[page 1]] #tag2" "foo:: bar\n" "b3"]
           (->> (dsl-query "(not [[page 2]])")
                ;; Only filter to page1 to get meaningful results
                (filter #(= "page1" (get-in % [:block/page :block/name])))
                (map :block/content)))
        "NOT query")))

(deftest nested-page-ref-queries
  (load-test-files [{:file/path "pages/page1.md"
                     :file/content "foo:: bar
- p1 [[Parent page]]
  - [[Child page]]
- p2 [[Parent page]]
  - Non linked content"}])
  ;; Datalog result order is unspecified, so compare as sets
  (is (= #{"Non linked content"
           "p2 [[Parent page]]"
           "p1 [[Parent page]]"}
         (set (map :block/content
                   (dsl-query "(and [[Parent page]] (not [[Child page]]))"))))))

(deftest add-bindings-parse
  (testing "No full-graph scans when positive clauses already bind ?b / ?p"
    (are [x y] (= y (:query (query-dsl/parse x)))
      "(and [[foo]] (not [[bar]]))"
      '[(page-ref ?b "foo") (not (page-ref ?b "bar"))]

      "(and (not [[bar]]) [[foo]])"
      '[(page-ref ?b "foo") (not (page-ref ?b "bar"))]

      "(and (page-property status active) [[foo]])"
      '[(page-property ?p :status "active") (page-ref ?b "foo") [?b :block/page ?p]]

      "(and (page-property status active) (not [[foo]]))"
      '[(page-property ?p :status "active") [?b :block/page ?p] (not (page-ref ?b "foo"))]

      "(and (page-property foo bar) (not (page-property baz qux)))"
      '[(page-property ?p :foo "bar") (not (page-property ?p :baz "qux"))]))

  (testing "Negations without a positive binder still bind ?b / ?p first"
    (are [x y] (= y (:query (query-dsl/parse x)))
      "(not [[foo]])"
      '[[?b :block/uuid] (not (page-ref ?b "foo"))]

      "(not (page-property status done))"
      '[[?p :block/name] (not (page-property ?p :status "done"))]

      "(or [[foo]] (not [[bar]]))"
      '[[?b :block/uuid] (or (page-ref ?b "foo") (not (page-ref ?b "bar")))]

      "(not (and [[foo]] (page-property x y)))"
      '[[?b :block/page ?p] (not (page-ref ?b "foo") (page-property ?p :x "y"))]

      "(and (or [[foo]] (not [[bar]])) (and (not [[baz]]) [[qux]]))"
      '[[?b :block/uuid]
        (or (page-ref ?b "foo") (not (page-ref ?b "bar")))
        (and (not (page-ref ?b "baz")) (page-ref ?b "qux"))]))

  (testing "An or whose branches bind different vars runs after the ?b / ?p join"
    (are [x y] (= y (:query (query-dsl/parse x)))
      "(or (page-property status active) [[foo]])"
      '[[?b :block/page ?p] (or (page-property ?p :status "active") (page-ref ?b "foo"))]

      "(and [[foo]] (or (page-property status active) (task now)))"
      '[(page-ref ?b "foo") [?b :block/page ?p] (or (page-property ?p :status "active") (task ?b #{"NOW"}))]))

  (testing "Queries that need no extra bindings are unchanged"
    (are [x y] (= y (:query (query-dsl/parse x)))
      "[[foo]]"
      '(page-ref ?b "foo")

      "(or [[foo]] [[bar]])"
      '(or (page-ref ?b "foo") (page-ref ?b "bar"))

      "(and [[foo]] (task now))"
      '((page-ref ?b "foo") (task ?b #{"NOW"})))))

(deftest add-bindings-queries
  (load-test-files [{:file/path "pages/page1.md"
                     :file/content "status:: active
- b1 [[foo]]
- b2 [[foo]] [[bar]]
- b3 [[bar]]
- b4"}
                    {:file/path "pages/page2.md"
                     :file/content "status:: done
- b5 [[foo]]
- b6"}])

  (let [page-blocks (fn [page q]
                      (->> (dsl-query q)
                           (filter #(= page (get-in % [:block/page :block/name])))
                           (map :block/content)
                           set))]
    (is (= #{"b1 [[foo]]" "b5 [[foo]]"}
           (set (map :block/content (dsl-query "(and [[foo]] (not [[bar]]))"))))
        "AND with NOT")

    (is (= #{"b1 [[foo]]" "b5 [[foo]]"}
           (set (map :block/content (dsl-query "(and (not [[bar]]) [[foo]])"))))
        "AND with NOT before the positive clause")

    (is (= #{"status:: active\n" "b3 [[bar]]" "b4"}
           (page-blocks "page1" "(not [[foo]])"))
        "Standalone NOT")

    (is (= #{"status:: active\n" "b1 [[foo]]" "b2 [[foo]] [[bar]]" "b4"}
           (page-blocks "page1" "(or [[foo]] (not [[bar]]))"))
        "OR with a NOT branch")

    (is (= #{"b1 [[foo]]" "b2 [[foo]] [[bar]]"}
           (set (map :block/content (dsl-query "(and (page-property status active) [[foo]])"))))
        "Page and block filters")

    (is (= #{"status:: active\n" "b3 [[bar]]" "b4"}
           (set (map :block/content (dsl-query "(and (page-property status active) (not [[foo]]))"))))
        "Page filter with block NOT")

    (is (= #{"status:: active\n" "b1 [[foo]]" "b2 [[foo]] [[bar]]" "b3 [[bar]]" "b4" "b5 [[foo]]"}
           (->> (dsl-query "(or (page-property status active) [[foo]])")
                (filter #(contains? #{"page1" "page2"} (get-in % [:block/page :block/name])))
                (map :block/content)
                set))
        "OR of page and block filters")

    (let [page-names (set (map :block/name (dsl-query "(not (page-property status done))")))]
      (is (contains? page-names "page1") "Standalone page NOT keeps other pages")
      (is (not (contains? page-names "page2")) "Standalone page NOT excludes matching page"))))

(deftest between-queries
  (load-test-files [{:file/path "journals/2020_12_26.md"
                     :file/content "- DONE 26-b1
created-at:: 1608968448113
- LATER 26-b2-modified-later
created-at:: 1608968448114
- DONE 26-b3
created-at:: 1608968448115
- 26-b4
created-at:: 1608968448116
"}])

  (are [x y] (= (count (dsl-query x)) y)
       "(and (task now later done) (between [[Dec 26th, 2020]] tomorrow))"
       3

       ;; between with journal pages
       "(and (task now later done) (between [[Dec 26th, 2020]] [[Dec 27th, 2020]]))"
       3

       ;; ;; between with created-at
       ;; "(and (task now later done) (between created-at [[Dec 26th, 2020]] tomorrow))"
       ;; 3
       ))

;; Rule clause ordering
;; ====================

(def ^:private pre-reorder-dsl-rules
  "query-dsl rules as they were written before their :where clauses were
  reordered to put selective lookups first. Used as an oracle to assert the
  reordered rules in logseq.db.rules return identical results."
  {:page-ref '[(page-ref ?b ?page-name)
               [?b :block/path-refs ?br]
               [?br :block/name ?page-name]]
   :page '[(page ?b ?page-name)
           [?b :block/page ?bp]
           [?bp :block/name ?page-name]]
   :namespace '[(namespace ?p ?namespace)
                [?p :block/namespace ?parent]
                [?parent :block/name ?namespace]]
   :between '[(between ?b ?start ?end)
              [?b :block/page ?p]
              [?p :block/journal? true]
              [?p :block/journal-day ?d]
              [(>= ?d ?start)]
              [(<= ?d ?end)]]
   :page-tags '[(page-tags ?p ?tags)
                [?p :block/tags ?t]
                [?t :block/name ?tag]
                [(contains? ?tags ?tag)]]})

(def ^:private reordered-rule-files
  [{:file/path "pages/page1.md"
    :file/content "tags:: page-tag-1, page-tag-2
- TODO b1 [[page a]]
- b2 [[page b]]
  - b2 child"}
   {:file/path "pages/page2.md"
    :file/content "tags:: page-tag-2, page-tag-3
- DONE b3 [[page a]]"}
   {:file/path "pages/page3.md"
    :file/content "tags:: other
- b4"}
   {:file/path "pages/ns1.child1.md"
    :file/content "- ns1 child1"}
   {:file/path "pages/ns1.child2.md"
    :file/content "- ns1 child2"}
   {:file/path "pages/ns2.child1.md"
    :file/content "- ns2 child1"}
   {:file/path "journals/2020_12_26.md"
    :file/content "- TODO j1 [[page a]]
- j2"}
   {:file/path "journals/2020_12_28.md"
    :file/content "- j3 [[page b]]"}])

(defn- query-with-rules
  "Runs `where` against the test db with the given rule definitions and returns
  the set of matching entity ids"
  [rule-defs where]
  (->> (d/q {:find '[?e]
             :in '[$ %]
             :where where}
            (db/get-db test-helper/test-db)
            (vec (vals rule-defs)))
       (map first)
       set))

(deftest reordered-rules-select-before-scanning
  (testing "Each reordered rule starts with a selective lookup instead of a broad scan"
    (are [rule first-clause] (= first-clause (second (get rules/query-dsl-rules rule)))
      :page-ref '[?br :block/name ?page-name]
      :page '[?bp :block/name ?page-name]
      :namespace '[?parent :block/name ?namespace]
      :between '[?p :block/journal-day ?d]
      :page-tags '[(identity ?tags) [?tag ...]])))

(deftest reordered-rules-match-original-rules
  (load-test-files reordered-rule-files)
  (let [new-rules (select-keys rules/query-dsl-rules (keys pre-reorder-dsl-rules))]
    (doseq [[desc where expect-results?]
            [["page-ref" '[(page-ref ?e "page a")] true]
             ["page-ref includes path-refs of children" '[(page-ref ?e "page b")] true]
             ["page-ref with nonexistent page" '[(page-ref ?e "nonexistent")] false]
             ["page-ref joined with an already bound ?b"
              '[[?e :block/marker "TODO"] (page-ref ?e "page a")] true]
             ["page" '[(page ?e "page1")] true]
             ["page with nonexistent page" '[(page ?e "nope")] false]
             ["namespace" '[(namespace ?e "ns1")] true]
             ["namespace with nonexistent namespace" '[(namespace ?e "blarg")] false]
             ["between" '[(between ?e 20201226 20201227)] true]
             ["between spanning multiple journals" '[(between ?e 20201201 20201231)] true]
             ["between with no journals in range" '[(between ?e 20210101 20211231)] false]
             ["between joined with page-ref"
              '[(page-ref ?e "page b") (between ?e 20201227 20201229)] true]
             ["page-tags with one tag" '[(page-tags ?e #{"page-tag-1"})] true]
             ["page-tags with multiple tags" '[(page-tags ?e #{"page-tag-1" "page-tag-3"})] true]
             ["page-tags with existing and nonexistent tags"
              '[(page-tags ?e #{"page-tag-1" "nonexistent"})] true]
             ["page-tags with only nonexistent tags" '[(page-tags ?e #{"nonexistent"})] false]
             ["page-tags with empty tags" '[(page-tags ?e #{})] false]]]
      (testing desc
        (let [expected (query-with-rules pre-reorder-dsl-rules where)
              actual (query-with-rules new-rules where)]
          (is (= expected actual))
          (is (= expect-results? (boolean (seq actual)))))))))

(deftest reordered-rules-dsl-queries
  (load-test-files reordered-rule-files)
  (are [x y] (= (set y) (set (map :block/content (dsl-query x))))
    "(and (task TODO) [[page a]])"
    ["TODO b1 [[page a]]" "TODO j1 [[page a]]"]

    "[[page b]]"
    ["b2 [[page b]]" "b2 child" "j3 [[page b]]"]

    "(and [[page a]] (between [[Dec 25th, 2020]] [[Dec 27th, 2020]]))"
    ["TODO j1 [[page a]]"]

    "(between [[Dec 26th, 2020]] [[Dec 26th, 2020]])"
    ["TODO j1 [[page a]]" "j2"]

    "(between [[Jan 1st, 2021]] [[Jan 2nd, 2021]])"
    []

    "(and (page page1) [[page b]])"
    ["b2 [[page b]]" "b2 child"])

  (are [x y] (= (set y) (set (map :block/name (dsl-query x))))
    "(page-tags page-tag-1 page-tag-3)"
    ["page1" "page2"]

    "(page-tags page-tag-1 nonexistent)"
    ["page1"]

    "(page-tags nonexistent)"
    []

    "(namespace ns1)"
    ["ns1/child1" "ns1/child2"]

    "(and (namespace ns1) (page-tags page-tag-1))"
    []))

(deftest reordered-rules-query-performance
  (let [journal-files (for [day (range 1 29)]
                        {:file/path (str "journals/2020_02_" (when (< day 10) "0") day ".md")
                         :file/content (str "- TODO journal " day " [[hub]]\n- journal note " day)})
        page-files (for [idx (range 200)]
                     {:file/path (str "pages/perf." idx ".md")
                      :file/content (str "tags:: perf-tag-" (mod idx 5) "\n"
                                         (str/join "\n" (for [b (range 5)]
                                                          (str "- block " idx "-" b
                                                               (when (zero? (mod b 2)) " [[hub]]")))))})
        _ (load-test-files (concat journal-files page-files))]
    (doseq [[query expected-count]
            [["[[hub]]" (+ 28 (* 200 3))]
             ;; 5 blocks plus the tags:: property block
             ["(page \"perf/7\")" 6]
             ["(namespace perf)" 200]
             ["(between [[Feb 3rd, 2020]] [[Feb 9th, 2020]])" (* 7 2)]
             ["(page-tags perf-tag-1 perf-tag-2)" 80]]]
      (let [{:keys [result time]} (util/with-time (dsl-query query))]
        (is (= expected-count (count result)) query)
        ;; Specific number isn't as important as ensuring the query doesn't
        ;; take orders of magnitude longer
        (is (> 250.0 time) (str query " perf is reasonable"))))))

(deftest custom-query-test
  (load-test-files [{:file/path "pages/page1.md"
                     :file/content "foo:: bar
- NOW b1
- TODO b2
- LATER b3
- b3"}])

  (is (= ["LATER b3"]
         (map :block/content (custom-query {:query '(task later)}))))

  (is (= ["LATER b3"]
         (map :block/content (custom-query {:query (list 'and '(task later) "b")})))
      "Query with rule that can't be derived from the form itself"))

(deftest sort-by-queries
  (load-test-files [{:file/path "journals/2020_02_25.md"
                     :file/content "rating:: 10"}
                    {:file/path "journals/2020_12_26.md"
                     :file/content "rating:: 8
- DONE 26-b1
created-at:: 1608968448113
fruit:: plum
- LATER 26-b2-modified-later
created-at:: 1608968448114
fruit:: apple
- DONE 26-b3 has no fruit to test sorting of absent property value
created-at:: 1608968448115
- 26-b4
created-at:: 1608968448116
"}])

  (testing "sort-by user block property fruit"
    (let [result (->> (dsl-query "(and (task now later done) (sort-by fruit))")
                      (map #(get-in % [:block/properties :fruit])))]
      (is (= ["plum" "apple" nil]
             result)
          "sort-by correctly defaults to desc"))

    (let [result (->> (dsl-query "(and (task now later done) (sort-by fruit desc))")
                      (map #(get-in % [:block/properties :fruit])))]
      (is (= ["plum" "apple" nil]
             result)
          "sort-by desc"))

    (let [result (->> (dsl-query "(and (task now later done) (sort-by fruit asc))")
                      (map #(get-in % [:block/properties :fruit])))]
      (is (= ["apple" "plum" nil]
             result)
          "sort-by asc")))

  (testing "sort-by hidden, built-in block property created-at"
    (let [result (->> (dsl-query "(and (task now later done) (sort-by created-at desc))")
                      (map #(get-in % [:block/properties :created-at])))]
      (is (= [1608968448115 1608968448114 1608968448113]
             result))
      "sorted-by desc")

    (let [result (->> (dsl-query "(and (todo now later done) (sort-by created-at asc))")
                      (map #(get-in % [:block/properties :created-at])))]
      (is (= [1608968448113 1608968448114 1608968448115]
             result)
          "sorted-by asc")))

  (testing "user page property rating"
    (is (= [10 8]
           (->> (dsl-query "(and (page-property rating) (sort-by rating))")
                (map #(get-in % [:block/properties :rating])))))))

(deftest simplify-query
  (are [x y] (= (query-dsl/simplify-query x) y)
    '(and [[foo]])
    '[[foo]]

    '(and (and [[foo]]))
    '[[foo]]

    '(and (or [[foo]]))
    '[[foo]]

    '(and (not [[foo]]))
    '(not [[foo]])

    '(and (or (and [[foo]])))
    '[[foo]]

    '(not (or [[foo]]))
    '(not [[foo]])))

(comment
 (require '[clojure.pprint :as pprint])
 (test-helper/start-test-db!)

 (query-dsl/query test-db "(task done)")

 ;; Useful for debugging
 (prn
  (datascript.core/q
   '[:find (pull ?b [*])
     :where
     [?b :block/name]]
   (frontend.db/get-db test-db)))

 ;; (or (priority a) (not (priority a)))
 ;; FIXME: Error: Insufficient bindings: #{?priority} not bound in [(contains? #{"A"} ?priority)]
 (pprint/pprint
  (d/q
   '[:find (pull ?b [*])
     :where
     [?b :block/uuid]
     (or (and [?b :block/priority ?priority] [(contains? #{"A"} ?priority)])
         (not [?b :block/priority #{"A"}]
              [(contains? #{"A"} ?priority)]))]
   (frontend.db/get-db test-db))))
