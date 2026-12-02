(ns frontend.db.react-test
  (:require [cljs.test :refer [deftest is testing use-fixtures]]
            [clojure.core.async :as async]
            [datascript.core :as d]
            [frontend.db.conn :as conn]
            [frontend.db.react :as react]
            [frontend.state :as state]
            [frontend.test.helper :as test-helper]))

(use-fixtures :each
  (fn [f]
    (react/clear-query-state!)
    (test-helper/start-and-destroy-db f)
    (react/clear-query-state!)))

(deftest refresh-only-notifies-watchers-when-result-changes
  (let [repo test-helper/test-db
        conn (conn/get-db repo false)
        _ (d/transact! conn [{:block/name "foo" :block/original-name "Foo"}])
        page-id (:db/id (d/entity @conn [:block/name "foo"]))
        result-atom (react/q repo [:frontend.db.react/block page-id]
                             {:query-fn (fn [db _tx _result]
                                          (:block/original-name (d/entity db page-id)))}
                             nil)
        notifications (atom 0)]
    (is (= "Foo" @result-atom))
    (add-watch result-atom ::test (fn [_ _ _ _] (swap! notifications inc)))

    (let [tx (d/transact! conn [{:db/id page-id :block/updated-at 1}])]
      (react/refresh! repo tx))
    (is (= 0 @notifications) "Equal result does not notify watchers")
    (is (= "Foo" @result-atom))

    (let [tx (d/transact! conn [{:db/id page-id :block/original-name "Bar"}])]
      (react/refresh! repo tx))
    (is (= 1 @notifications) "Changed result notifies watchers")
    (is (= "Bar" @result-atom))))

;;; T2-02: selective custom/kv invalidation, page<-pages tightening, LRU

(deftest extract-query-attrs-test
  (let [extract react/extract-query-attrs]
    (is (= #{:block/marker :block/page}
           (extract '[:find (pull ?b [*]) :where [?b :block/marker "TODO"] [?b :block/page ?p]] nil))
        "Data patterns; `*` pull relies on result eids")
    (is (= #{:block/name}
           (extract '{:find [?b] :where [[$ ?b :block/name "foo"]]} nil))
        "Map form and explicit src var")
    (is (= #{:block/refs :block/name}
           (extract '[:find ?b :where [?p :block/name "x"] [?p :block/_refs ?b]] nil))
        "Reverse refs normalize to the forward attribute")
    (is (= #{:block/scheduled :block/repeated? :block/marker :block/deadline}
           (extract '[:find ?b
                      :where
                      (or [?b :block/scheduled ?d] [?b :block/deadline ?d])
                      [(get-else $ ?b :block/repeated? false) ?r]
                      (not [(missing? $ ?b :block/marker)])]
                    nil))
        "or / not / get-else / missing?")
    (is (= #{:block/a :block/b :block/c}
           (extract '[:find ?b :where [?b :block/a] [(get-some $ ?b :block/b :block/c) [?attr ?v]]] nil)))
    (is (= #{:block/marker :block/priority}
           (extract '[:find ?b :where [?b :block/marker] (not-join [?b] [?b :block/priority "A"])] nil)))
    (testing "rules are resolved from the `%` input"
      (is (= #{:block/page :block/name :block/marker}
             (extract '[:find ?b :in $ % ?n :where [?b :block/marker] (page ?b ?n)]
                      ['[[(page ?b ?n) [?b :block/page ?p] [?p :block/name ?n]]] "foo"])))
      (is (= :all (extract '[:find ?b :where (page ?b "foo")] nil))
          "Rule call without rules input")
      (is (= :all (extract '[:find ?b :in $ % :where (page ?b "foo")] ::react/unknown))
          "Rules hidden behind :inputs-fn"))
    (testing "conservative fallbacks"
      (is (= :all (extract '[:find ?b :where [?b ?a "foo"]] nil)) "Variable attribute")
      (is (= :all (extract '[:find ?b :where [?b _ "foo"]] nil)) "Blank attribute")
      (is (= :all (extract '[:find ?b :where [?b]] nil)) "Pattern without attribute")
      (is (= :all (extract '[:find ?b :where [?b :block/marker] [(my-fn $ ?b) ?x]] nil)) "Unknown db fn")
      (is (= :all (extract '[:find ?b :in $ ?f :where [?b :block/marker ?m] [(?f ?m)]] [identity]))
          "Fn passed as input")
      (is (= :all (extract "not a query" nil)))
      (is (= :all (extract '[:find ?b :where (get-else $ ?b ?a 1)] nil)) "Dynamic get-else attr"))
    (testing "pull patterns without :db/id contribute their attributes"
      (is (= #{:block/marker :block/content :block/page :block/name}
             (extract '[:find (pull ?b [:block/content {:block/page [:block/name]}]) :where [?b :block/marker]] nil)))
      (is (= #{:block/marker}
             (extract '[:find (pull ?b ?attrs) :in $ ?attrs :where [?b :block/marker]] [[:db/id :block/content]]))
          "Pattern from inputs with :db/id")
      (is (= :all (extract '[:find (pull ?b ?attrs) :in $ ?attrs :where [?b :block/marker]] ::react/unknown))
          "Unresolvable pattern"))))

(defn- with-immediate-custom-refresh
  [f]
  (with-redefs [state/edit-in-query-or-refs-component (constantly {:custom-query? true})]
    (f)))

(deftest custom-query-selective-refresh
  (with-immediate-custom-refresh
    (fn []
      (let [repo test-helper/test-db
            conn (conn/get-db repo false)
            [todo-uuid plain-uuid] [(random-uuid) (random-uuid)]
            _ (d/transact! conn [{:block/uuid todo-uuid :block/content "todo" :block/marker "TODO"}
                                 {:block/uuid plain-uuid :block/content "plain"}])
            runs (atom 0)
            result-atom (react/q repo [:custom :todos]
                                 {:transform-fn (fn [r] (swap! runs inc) (set (map :block/content r)))}
                                 '[:find [(pull ?b [*]) ...] :where [?b :block/marker "TODO"]])
            refresh! (fn [tx-data] (react/refresh! repo (d/transact! conn tx-data)))]
        (is (= #{"todo"} @result-atom))
        (is (= #{:block/marker} (get-in @react/query-state [[repo :custom :todos] :watch-attrs])))
        (reset! runs 0)

        (refresh! [{:block/uuid plain-uuid :block/content "plain edited"}])
        (is (= 0 @runs) "Content edit of an unrelated block skips the query")

        (refresh! [{:block/uuid todo-uuid :block/content "todo edited"}])
        (is (= 1 @runs) "Content edit of a displayed block re-runs the query")
        (is (= #{"todo edited"} @result-atom))

        (refresh! [{:block/uuid plain-uuid :block/marker "TODO"}])
        (is (= 2 @runs) "Watched attribute change re-runs the query")
        (is (= #{"todo edited" "plain edited"} @result-atom))

        (refresh! [{:block/uuid plain-uuid :block/content "now displayed"}])
        (is (= 3 @runs) "Newly matched block is tracked as displayed")))))

(deftest custom-query-dynamic-attr-always-refreshes
  (with-immediate-custom-refresh
    (fn []
      (let [repo test-helper/test-db
            conn (conn/get-db repo false)
            runs (atom 0)
            _ (react/q repo [:custom :dynamic]
                       {:transform-fn (fn [r] (swap! runs inc) r)}
                       '[:find ?b :in $ ?a :where [?b ?a "x"]]
                       :block/content)]
        (reset! runs 0)
        (react/refresh! repo (d/transact! conn [{:block/uuid (random-uuid) :block/updated-at 1}]))
        (is (= 1 @runs))))))

(deftest custom-query-explicit-watch-attrs
  (with-immediate-custom-refresh
    (fn []
      (let [repo test-helper/test-db
            conn (conn/get-db repo false)
            runs (atom 0)
            _ (react/q repo [:custom :fn]
                       {:query-fn (fn [_db _tx _r] (swap! runs inc) [])
                        :watch-attrs #{:block/marker}}
                       nil)
            _ (react/q repo [:custom :fn-all]
                       {:query-fn (fn [_db _tx _r] (swap! runs inc) [])}
                       nil)]
        (is (= :all (get-in @react/query-state [[repo :custom :fn-all] :watch-attrs]))
            ":query-fn without :watch-attrs falls back to :all")
        (reset! runs 0)
        (react/refresh! repo (d/transact! conn [{:block/uuid (random-uuid) :block/content "x"}]))
        (is (= 1 @runs) "Only the :all query ran")
        (react/refresh! repo (d/transact! conn [{:block/uuid (random-uuid) :block/marker "TODO"}]))
        (is (= 3 @runs) "Both ran")))))

(deftest custom-query-idle-queue-dedupes
  (let [repo test-helper/test-db
        conn (conn/get-db repo false)
        chan (async/chan 10)]
    (with-redefs [state/get-reactive-custom-queries-chan (constantly chan)
                  state/edit-in-query-or-refs-component (constantly {:custom-query? false})]
      (react/q repo [:custom :q] {} '[:find ?b :where [?b :block/content]])
      (dotimes [i 3]
        (react/refresh! repo (d/transact! conn [{:block/uuid (random-uuid) :block/content (str i)}])))
      (is (= [repo :custom :q] (first (async/poll! chan))))
      (is (nil? (async/poll! chan)) "Same key queued only once"))))

(deftest kv-query-refreshes-only-on-own-key
  (let [repo test-helper/test-db
        conn (conn/get-db repo false)
        runs (atom 0)
        _ (react/q repo [:kv :test/key] {:transform-fn (fn [r] (swap! runs inc) r)} :test/key :test/key)]
    (reset! runs 0)
    (react/refresh! repo (d/transact! conn [{:block/uuid (random-uuid) :block/content "x"}]))
    (is (= 0 @runs) "Unrelated tx")
    (react/refresh! repo (d/transact! conn [(react/kv :test/key "v")]))
    (is (= 1 @runs) "Own key changed")))

(deftest page<-pages-only-on-ref-changes
  (let [repo test-helper/test-db
        conn (conn/get-db repo false)
        _ (d/transact! conn [{:block/name "current"} {:block/name "other"}])
        current (d/entity @conn [:block/name "current"])
        other-id (:db/id (d/entity @conn [:block/name "other"]))
        block-uuid (random-uuid)
        _ (d/transact! conn [{:block/uuid block-uuid :block/content "a" :block/page other-id}])
        page<-pages-key [:frontend.db.react/page<-pages (:db/id current)]]
    (with-redefs [react/get-current-page (constantly current)]
      (is (not (contains? (react/get-affected-queries-keys
                           (d/transact! conn [{:block/uuid block-uuid :block/content "b"}]))
                          page<-pages-key))
          "Plain content edit")
      (is (contains? (react/get-affected-queries-keys
                      (d/transact! conn [{:block/uuid block-uuid :block/refs [(:db/id current)]}]))
                     page<-pages-key)
          "Refs change"))))

(deftest query-state-lru-eviction
  (let [repo test-helper/test-db
        cap 6
        old-cap @react/max-query-cache-size
        add! (fn [id] (react/q repo [:frontend.db.react/block id] {:query-fn (fn [_ _ _] id)} nil))
        k (fn [id] [repo :frontend.db.react/block id])
        has? (fn [id] (contains? @react/query-state (k id)))]
    (reset! react/max-query-cache-size cap)
    (try
      ;; 1: mounted via query-components, 2: watched result atom, 3: recently accessed
      (binding [react/*query-component* :component-1] (add! 1))
      (add-watch (add! 2) ::watch (fn [_ _ _ _]))
      (add! 3)
      (doseq [id (range 10 40)]
        (react/get-query-cached-result (k 3))
        (add! id))
      (is (<= (count @react/query-state) (+ cap (quot cap 2))) "query-state stays bounded")
      (is (has? 1) "Mounted component's query is never evicted")
      (is (has? 2) "Watched query is never evicted")
      (is (has? 3) "Recently accessed query is kept")
      (is (has? 39) "Most recently added query is kept")
      (is (not (has? 10)) "Old unmounted query is evicted")
      (finally
        (reset! react/max-query-cache-size old-cap)
        (reset! react/query-components {})))))

(deftest lru-keeps-everything-when-all-mounted
  (let [repo test-helper/test-db
        old-cap @react/max-query-cache-size]
    (reset! react/max-query-cache-size 2)
    (try
      (binding [react/*query-component* :component]
        (doseq [id (range 10)]
          (react/q repo [:frontend.db.react/block id] {:query-fn (fn [_ _ _] id)} nil)))
      (is (= 10 (count @react/query-state)))
      (finally
        (reset! react/max-query-cache-size old-cap)
        (reset! react/query-components {})))))
