(ns frontend.db.utils-test
  "Guards DataScript upgrades: transit cache round-trip and Conn semantics"
  (:require [cljs.test :refer [use-fixtures deftest is testing]]
            [datascript.core :as d]
            [frontend.db.conn :as conn]
            [frontend.db.utils :as db-utils]
            [frontend.test.helper :as test-helper :refer [load-test-files]]
            [logseq.db.schema :as db-schema]))

(use-fixtures :each {:before test-helper/start-test-db!
                     :after test-helper/destroy-test-db!})

(defn- datoms->vecs [db]
  (mapv (juxt :e :a :v :tx) (d/datoms db :eavt)))

(deftest transit-round-trip-populated-db
  (load-test-files [{:file/path "pages/page1.md"
                     :file/content "alias:: p1\ntags:: tag1\n\n- TODO parent [[page2]] #tag1\n  id:: 6489d43b-3a55-4a14-9d45-46a9c7cd1b0f\n  - child [[page2]]\n- DONE other ((6489d43b-3a55-4a14-9d45-46a9c7cd1b0f))"}
                    {:file/path "pages/page2.md"
                     :file/content "- page2 block\n  prop:: value"}
                    {:file/path "journals/2023_01_01.md"
                     :file/content "- journal block [[page1]]"}])
  (let [db @(conn/get-db test-helper/test-db false)
        restored (db-utils/string->db (db-utils/db->string db))
        refs-query '[:find ?content
                     :in $ ?name
                     :where
                     [?p :block/name ?name]
                     [?b :block/refs ?p]
                     [?b :block/content ?content]]]
    (testing "schema and every datom survive"
      (is (= (:schema db) (:schema restored)))
      (is (= db-schema/schema (select-keys (:schema restored) (keys db-schema/schema))))
      (is (= (datoms->vecs db) (datoms->vecs restored)))
      (is (= (:max-eid db) (:max-eid restored)))
      (is (= (:max-tx db) (:max-tx restored))))

    (testing "uuids are restored as UUIDs and resolvable via :avet"
      (let [block (d/entity restored [:block/uuid (uuid "6489d43b-3a55-4a14-9d45-46a9c7cd1b0f")])]
        (is (uuid? (:block/uuid block)))
        (is (= "TODO" (:block/marker block)))))

    (testing "ref attributes and reverse refs work on the restored db"
      (let [refs-count (fn [db] (count (:block/_refs (d/entity db [:block/name "page2"]))))]
        (is (= 2 (refs-count db) (refs-count restored)))
        (is (= (d/q refs-query db "page2") (d/q refs-query restored "page2")))))

    (testing "rules-based alias query works on the restored db"
      (is (= #{["page1"]}
             (d/q '[:find ?name
                    :where
                    [?a :block/name "p1"]
                    [?p :block/alias ?a]
                    [?p :block/name ?name]]
                  restored))))))

(deftest conn-reset-and-listeners
  (let [conn (d/create-conn db-schema/schema)
        calls (atom [])]
    (d/listen! conn :test (fn [report] (swap! calls conj (count (:tx-data report)))))
    (testing "reset-conn! swaps the db without firing listeners"
      (conn/reset-conn! conn (d/db-with (d/empty-db db-schema/schema)
                                        [{:block/name "foo"}]))
      (is (= [] @calls))
      (is (some? (d/entity @conn [:block/name "foo"]))))
    (testing "listeners still fire on transact! after reset-conn!"
      (d/transact! conn [{:block/name "bar"}])
      (is (= 1 (count @calls))))
    (testing "unlisten! detaches the listener"
      (d/unlisten! conn :test)
      (d/transact! conn [{:block/name "baz"}])
      (is (= 1 (count @calls))))))
