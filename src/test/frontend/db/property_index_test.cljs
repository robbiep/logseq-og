(ns frontend.db.property-index-test
  (:require [cljs.test :refer [use-fixtures deftest is testing]]
            [clojure.string :as string]
            [datascript.core :as d]
            [frontend.db.conn :as conn]
            [frontend.db.model :as model]
            [frontend.db.property-index :as property-index]
            [frontend.test.helper :as test-helper :refer [load-test-files]]))

(use-fixtures :each {:before test-helper/start-test-db!
                     :after test-helper/destroy-test-db!})

;; Pre-T2-03 Datalog implementations, kept for parity checks
(defn- legacy-get-all-templates []
  (->> (d/q '[:find ?b ?p :in $ ?pred :where [?b :block/properties ?p] [(?pred $ ?p)]]
            (conn/get-db)
            (fn [_db properties] (some? (:template properties))))
       (map (fn [[e m]] [(get m :template) e]))
       (into {})))

(defn- legacy-get-all-properties []
  (->> (d/q '[:find [?p ...] :where [_ :block/properties ?p]] (conn/get-db))
       (remove empty?)
       (map keys)
       (apply concat)
       distinct
       sort))

(defn- legacy-get-property-values [property]
  (->> (d/q '[:find ?property-val ?text-property-val
              :in $ ?pred
              :where
              [?b :block/properties ?p]
              [?b :block/properties-text-values ?p2]
              [(?pred $ ?p ?p2) [?property-val ?text-property-val]]]
            (conn/get-db)
            (fn [_db properties text-properties]
              [(get properties property) (get text-properties property)]))
       (map property-index/property-value-for-refs-and-text)
       (map (fn [x] (if (coll? x) x [x])))
       (apply concat)
       (map str)
       (remove string/blank?)
       distinct
       sort))

(defn- legacy-get-template-by-name [name]
  (->> (d/q '[:find [(pull ?b [*]) ...]
              :in $ ?name
              :where [?b :block/properties ?p] [(get ?p :template) ?t] [(= ?t ?name)]]
            (conn/get-db) name)
       (sort-by :block/name)
       first))

(defn- all-prop-keys []
  (->> (d/datoms (conn/get-db) :aevt :block/properties)
       (mapcat (comp keys :v))
       distinct))

(defn- assert-parity [label]
  (testing label
    (is (= (legacy-get-all-properties) (model/get-all-properties)) "get-all-properties")
    (doseq [k (conj (all-prop-keys) :nonexistent)]
      (is (= (legacy-get-property-values k) (model/get-property-values k))
          (str "get-property-values " k)))
    (is (= (legacy-get-all-templates) (model/get-all-templates)) "get-all-templates")
    (doseq [t (conj (keys (legacy-get-all-templates)) "nope")]
      (is (= (legacy-get-template-by-name t) (model/get-template-by-name t))
          (str "get-template-by-name " t)))))

(defn- block-eid [content]
  (d/q '[:find ?b . :in $ ?c :where [?b :block/content ?c]] (conn/get-db) content))

(def files
  [{:file/path "pages/Feature.md"
    :file/content "type:: [[Class]]\nowner:: [[Alice]], [[Bob]]"}
   {:file/path "pages/Class.md"
    :file/content "type:: https://schema.org/Class\npublic:: true"}
   {:file/path "pages/DatePicker.md"
    :file/content "type:: #Feature, #Command\n\n- tpl one\n  template:: tpl-a\n  status:: draft\n- tpl two\n  template:: tpl-b\n- plain\n  owner:: [[Bob]]"}
   {:file/path "pages/Other.md"
    :file/content "type:: [[Class]]\n\n- dup\n  status:: draft"}])

(deftest parity-after-load
  (load-test-files files)
  (assert-parity "fresh build")
  (is (some #{"[[Class]]"} (model/get-property-values :type)))
  (is (some #{"[[Alice]]"} (model/get-property-values :owner)) "multi-ref value")
  (is (some #{"#Feature"} (model/get-property-values :type)) "tag values")
  (is (= ["draft"] (model/get-property-values :status)) "duplicate values deduped"))

(deftest incremental-updates
  (load-test-files files)
  ;; build the index first so subsequent txs exercise the listener
  (is (seq (model/get-all-properties)))
  (let [c (conn/get-db false)
        tpl-one (block-eid "tpl one\ntemplate:: tpl-a\nstatus:: draft")
        plain (block-eid "plain\nowner:: [[Bob]]")
        dup (block-eid "dup\nstatus:: draft")]
    (is (and tpl-one plain dup) "fixture blocks found")

    (testing "add a property"
      (d/transact! c [{:db/id plain
                       :block/properties {:owner #{"Bob"} :color "red"}
                       :block/properties-text-values {:owner "[[Bob]]" :color "red"}}])
      (assert-parity "add")
      (is (some #{"red"} (model/get-property-values :color))))

    (testing "update a value and rename a template"
      (d/transact! c [{:db/id tpl-one
                       :block/properties {:template "tpl-renamed" :status "done"}
                       :block/properties-text-values {:template "tpl-renamed" :status "done"}}])
      (assert-parity "update")
      (is (nil? (model/get-template-by-name "tpl-a")))
      (is (= tpl-one (:db/id (model/get-template-by-name "tpl-renamed")))))

    (testing "remove a property"
      (d/transact! c [[:db/retract plain :block/properties]
                      [:db/retract plain :block/properties-text-values]])
      (assert-parity "remove props")
      (is (not (some #{:color} (model/get-all-properties)))))

    (testing "retract entity"
      (d/transact! c [[:db.fn/retractEntity dup]])
      (assert-parity "retractEntity")
      (is (not (some #{"draft"} (model/get-property-values :status)))))

    (testing "reset-conn! invalidates"
      (conn/reset-conn! c (d/db-with @c [{:block/uuid (random-uuid)
                                          :block/properties {:fresh "x"}
                                          :block/properties-text-values {:fresh "x"}}]))
      (assert-parity "after reset-conn!")
      (is (some #{:fresh} (model/get-all-properties))))))

(deftest cold-listener-is-noop
  (load-test-files files)
  (is (empty? @conn/property-indexes) "no index built during import")
  (is (nil? (get (:listeners @(:atom (conn/get-db false))) :property-index))
      "no listener until first read"))

(deftest remove-conn-invalidates
  (load-test-files files)
  (model/get-all-properties)
  (is (seq @conn/property-indexes))
  (conn/remove-conn! test-helper/test-db)
  (is (empty? @conn/property-indexes)))
