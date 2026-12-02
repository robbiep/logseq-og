(ns frontend.db.migrate-test
  (:require [cljs.test :refer [deftest is testing use-fixtures]]
            [datascript.core :as d]
            [datascript.transit :as dt]
            [frontend.db.migrate :as migrate]
            [frontend.state :as state]
            [frontend.test.helper :as test-helper]
            [logseq.db.schema :as db-schema]))

(use-fixtures :each
  {:before #(state/set-current-repo! test-helper/test-db)
   :after #(state/set-current-repo! nil)})

(def ^:private newly-indexed-attrs
  [:block/marker :block/priority :block/scheduled :block/deadline :block/journal-day])

(def ^:private v2-schema
  "Schema as it was at `db-schema/version` 2: `:block/collapsed?` indexed and
   none of the sparse task/journal attributes indexed."
  (reduce (fn [schema attr] (update schema attr dissoc :db/index))
          (assoc db-schema/schema :block/collapsed? {:db/index true})
          newly-indexed-attrs))

(defn- old-cache-db
  "Builds a DB with `schema` and `version`, then round-trips it through
   datascript-transit like a persisted `.transit` graph cache."
  [schema version]
  (let [page-uuid (random-uuid)
        db (d/db-with
            (d/empty-db schema)
            (cond-> [{:block/uuid page-uuid
                      :block/name "nov 1st, 2023"
                      :block/original-name "Nov 1st, 2023"
                      :block/journal? true
                      :block/journal-day 20231101}
                     {:block/uuid (random-uuid)
                      :block/name "dec 2nd, 2023"
                      :block/original-name "Dec 2nd, 2023"
                      :block/journal? true
                      :block/journal-day 20231202}
                     {:block/uuid (random-uuid)
                      :block/name "plain page"
                      :block/original-name "plain page"
                      :block/journal? false}
                     {:block/uuid (random-uuid)
                      :block/content "TODO [#A] task"
                      :block/page [:block/uuid page-uuid]
                      :block/marker "TODO"
                      :block/priority "A"
                      :block/scheduled 20231102
                      :block/deadline 20231103
                      :block/collapsed? true}
                     {:block/uuid (random-uuid)
                      :block/content "DONE other"
                      :block/page [:block/uuid page-uuid]
                      :block/marker "DONE"}]
              (some? version)
              (conj {:schema/version version})))]
    (dt/read-transit-str (dt/write-transit-str db))))

(defn- eavt-vecs [db]
  (mapv (fn [d] [(:e d) (:a d) (:v d) (:tx d)]) (d/datoms db :eavt)))

(defn- avet-count
  "Counts `attr` datoms in the raw `:avet` index. (`d/datoms :avet` throws for
   attributes the db's schema doesn't mark `:db/index`.)"
  [db attr]
  (count (filter #(= attr (:a %)) (:avet db))))

(deftest schema-v3-indexes
  (is (= 3 db-schema/version))
  (doseq [attr newly-indexed-attrs]
    (is (true? (get-in db-schema/schema [attr :db/index])) (str attr " is indexed")))
  (is (not (contains? (get db-schema/schema :block/collapsed?) :db/index))
      ":block/collapsed? is no longer indexed"))

(deftest migrate-v2-cache-populates-avet
  (let [old-db (old-cache-db v2-schema 2)
        migrated (migrate/migrate old-db)]
    (testing "an old cache deserializes without :avet entries for the new indexes"
      (is (= 2 (migrate/get-schema-version old-db)))
      (doseq [attr newly-indexed-attrs]
        (is (zero? (avet-count old-db attr)) (str attr " not in :avet before migration")))
      (is (= 1 (avet-count old-db :block/collapsed?))))

    (testing "migration rebuilds :avet under the current schema"
      (is (= db-schema/schema (:schema migrated)))
      (is (= 2 (avet-count migrated :block/journal-day)))
      (is (= 2 (avet-count migrated :block/marker)))
      (is (= 1 (avet-count migrated :block/priority)))
      (is (= 1 (avet-count migrated :block/scheduled)))
      (is (= 1 (avet-count migrated :block/deadline)))
      (is (zero? (avet-count migrated :block/collapsed?))
          ":block/collapsed? dropped from :avet"))

    (testing ":avet lookups and range slices return the indexed datoms"
      (is (= [20231101 20231202]
             (mapv :v (d/datoms migrated :avet :block/journal-day))))
      (is (= [20231202]
             (mapv :v (d/index-range migrated :block/journal-day 20231201 20231231))))
      (is (= [20231202]
             (mapv :v (take 1 (d/rseek-datoms migrated :avet :block/journal-day)))))
      (is (= ["TODO"]
             (mapv :v (d/datoms migrated :avet :block/marker "TODO"))))
      (is (= #{"TODO [#A] task"}
             (set (d/q '[:find [?content ...]
                         :where
                         [?b :block/priority "A"]
                         [?b :block/content ?content]]
                       migrated)))))

    (testing ":eavt datoms, entity ids and tx ids are unchanged"
      (is (= (eavt-vecs old-db) (eavt-vecs migrated)))
      (is (= (:max-eid old-db) (:max-eid migrated)))
      (is (= (:max-tx old-db) (:max-tx migrated))))

    (testing "migrated db keeps working for new transactions"
      (let [db' (d/db-with migrated [{:block/uuid (random-uuid)
                                      :block/marker "LATER"
                                      :block/scheduled 20240101}])]
        (is (= 3 (avet-count db' :block/marker)))
        (is (= [20231102 20240101] (mapv :v (d/datoms db' :avet :block/scheduled))))))))

(deftest migrate-older-versions-populate-avet
  (doseq [version [1 nil]]
    (testing (str "schema version " (pr-str version))
      (let [migrated (migrate/migrate (old-cache-db v2-schema version))]
        (is (= db-schema/schema (:schema migrated)))
        (is (= 2 (avet-count migrated :block/journal-day)))
        (is (= 2 (avet-count migrated :block/marker)))
        (is (zero? (avet-count migrated :block/collapsed?)))))))

(deftest migrate-schema-indexes-is-noop-for-current-schema
  (let [db (old-cache-db db-schema/schema db-schema/version)]
    (is (identical? db (migrate/migrate-schema-indexes db)))
    (is (= 2 (avet-count db :block/journal-day)))))
