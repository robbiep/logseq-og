(ns frontend.db.react-test
  (:require [cljs.test :refer [deftest is use-fixtures]]
            [datascript.core :as d]
            [frontend.db.conn :as conn]
            [frontend.db.react :as react]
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
