(ns frontend.db.unlinked-references-test
  "T2-07: the FTS5 candidate path for Unlinked References must return exactly
  what the full `:block/content` scan returns, given any candidate superset."
  (:require [cljs.test :refer [use-fixtures deftest is testing]]
            [datascript.core :as d]
            [frontend.db.conn :as conn]
            [frontend.db.model :as model]
            [frontend.db.react :as react]
            [frontend.state :as state]
            [frontend.test.helper :as test-helper :refer [load-test-files]]))

(use-fixtures :each {:before (fn []
                               (state/set-current-repo! test-helper/test-db)
                               (test-helper/start-test-db!))
                     :after (fn []
                              (reset! react/query-state {})
                              (test-helper/destroy-test-db!))})

(def ^:private files
  [{:file/path "pages/foo.md"
    :file/content "alias:: fooalias\n\n- foo mentions itself, never counted\n- another foo here"}
   {:file/path "pages/c++.md"
    :file/content "- the c++ page"}
   {:file/path "pages/other.md"
    :file/content (str "- plain foo mention\n"
                       "- linked [[foo]] only\n"
                       "- tagged #foo only\n"
                       "- linked [[foo]] and plain foo both\n"
                       "- Foo in another case\n"
                       "- foobar is a different word\n"
                       "- myfoo is a different word too\n"
                       "- via the fooalias alias\n"
                       "- (foo) in parens and foo-bar with dash\n"
                       "- I like c++ a lot\n"
                       "- c is not c++\n"
                       "- DONE task\n  :LOGBOOK:\n  CLOCK: [2023-01-01 Sun 10:00]--[2023-01-01 Sun 10:01] => 00:01:00 foo\n  :END:\n"
                       "- unrelated block")}
   {:file/path "journals/2023_01_01.md"
    :file/content "- journal mentions foo too\n- nothing here"}])

(defn- content-eids [db]
  (mapv :e (d/datoms db :aevt :block/content)))

(defn- contents [db eids]
  (set (map #(:block/content (d/entity db %)) eids)))

(deftest filter-unlinked-block-ids-parity
  (load-test-files files)
  (let [db (conn/get-db test-helper/test-db)
        {:keys [page-id terms]} (model/get-page-unlinked-terms "foo")
        full-scan (model/filter-unlinked-block-ids db page-id terms nil)]
    (testing "terms include the page and its alias"
      (is (= #{"foo" "fooalias"} (set terms))))

    (testing "full scan finds unlinked mentions only"
      (is (= #{"plain foo mention"
               "linked [[foo]] and plain foo both"
               "Foo in another case"
               "via the fooalias alias"
               "(foo) in parens and foo-bar with dash"
               "journal mentions foo too"}
             (contents db full-scan))))

    (testing "every candidate superset yields exactly the full-scan result"
      (let [all (content-eids db)
            junk [999999 page-id (:db/id (d/entity db [:block/name "other"]))]]
        (is (= full-scan (model/filter-unlinked-block-ids db page-id terms all)))
        (is (= full-scan (model/filter-unlinked-block-ids db page-id terms (shuffle (concat all all junk)))))
        (is (= full-scan (model/filter-unlinked-block-ids db page-id terms (concat full-scan junk))))))

    (testing "results stay in ascending eid order like the :aevt scan"
      (is (= (sort full-scan) full-scan)))

    (testing "a candidate subset only ever narrows the result, never adds"
      (is (= (vec (take 2 full-scan))
             (model/filter-unlinked-block-ids db page-id terms (take 2 full-scan))))
      (is (= [] (model/filter-unlinked-block-ids db page-id terms []))))))

(deftest punctuation-page-name
  (load-test-files files)
  (let [db (conn/get-db test-helper/test-db)
        {:keys [page-id terms]} (model/get-page-unlinked-terms "c++")
        full-scan (model/filter-unlinked-block-ids db page-id terms nil)]
    (is (= #{"I like c++ a lot" "c is not c++"} (contents db full-scan)))
    (is (= full-scan (model/filter-unlinked-block-ids db page-id terms (content-eids db))))))

(deftest get-page-unlinked-references-with-candidates
  (load-test-files files)
  (let [db (conn/get-db test-helper/test-db)
        full (model/get-page-unlinked-references "foo")]
    (reset! react/query-state {})
    (is (seq full))
    (is (= full (model/get-page-unlinked-references "foo" (content-eids db)))
        "verifying FTS5-style candidates renders the same groups as the full scan")
    (is (= full (model/get-page-unlinked-references "foo" (shuffle (content-eids db)))))
    (is (= full (model/get-page-unlinked-references "foo" (set (content-eids db))))
        "the renderer passes candidates as a set")
    (is (empty? (model/get-page-unlinked-references "foo" [])))))

(deftest long-content-block-ids
  (load-test-files files)
  (let [db (conn/get-db test-helper/test-db)
        long-ids (model/get-long-content-block-ids db 30)]
    (is (seq long-ids))
    (is (every? #(> (count (:block/content (d/entity db %))) 30) long-ids))
    (is (= (count long-ids)
           (count (filter #(> (count (:v %)) 30) (d/datoms db :aevt :block/content)))))
    (is (empty? (model/get-long-content-block-ids db 1000000)))))
