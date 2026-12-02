(ns frontend.db.property-index
  "Lazily-built, incrementally-maintained in-memory index over
  `:block/properties` / `:block/properties-text-values`, used to answer
  property-key, property-value and template autocomplete without scanning every
  block on every keystroke.

  The index is strictly derived from DataScript (never persisted). Per repo it
  holds:
    :prop-counts  {prop-kw -> n}                 entities whose non-empty
                                                 :block/properties has prop-kw
    :prop-values  {prop-kw -> {val-str -> n}}    autocomplete strings
    :templates    {template-val -> #{eid}}
    :eid->contrib {eid -> contribution}          what each eid added, so
                                                 retractions are exact

  Lifecycle:
  - Built on first read for a conn (scan of `:aevt :block/properties`). Until
    then no tx listener is registered, so cold import pays nothing.
  - On build a `:property-index` tx listener is registered on that conn; it
    only touches eids whose properties datoms changed.
  - Every read checks that the index reflects the conn's current db value
    (`identical?`); anything that swapped the db without a tx report
    (`reset-conn!`, a new conn for the repo, ...) triggers a rebuild.
  - `conn/remove-conn!`, `conn/reset-conn!` and `conn/destroy-all!` drop it."
  (:require [clojure.string :as string]
            [datascript.core :as d]
            [frontend.db.conn :as conn]
            [frontend.state :as state]
            [logseq.graph-parser.util.page-ref :as page-ref]))

(def ^:private watched-attrs #{:block/properties :block/properties-text-values})

(defn property-value-for-refs-and-text
  "Given a property value's refs and full text, determines the value to
  autocomplete"
  [[refs text]]
  (if (or (not (coll? refs)) (= 1 (count refs)))
    text
    (map #(cond
            (string/includes? text (page-ref/->page-ref %))
            (page-ref/->page-ref %)
            (string/includes? text (str "#" %))
            (str "#" %)
            :else
            %)
         refs)))

(defn- value-strings
  "Autocomplete strings `property` contributes for one entity. Mirrors the
  original per-row pipeline of `get-property-values`."
  [properties text-properties property]
  (try
    (let [x (property-value-for-refs-and-text [(get properties property)
                                               (get text-properties property)])]
      (->> (if (coll? x) x [x])
           (map str)
           (remove string/blank?)
           set))
    (catch :default e
      (js/console.error "property-index: failed to extract value" (str property) e)
      #{})))

(defn- entity-contribution
  [db eid]
  (let [properties (:v (first (d/datoms db :eavt eid :block/properties)))]
    (when (some? properties)
      (let [text-datom (first (d/datoms db :eavt eid :block/properties-text-values))
            ;; get-property-values joined on both attrs
            values (when text-datom
                     (let [text-properties (:v text-datom)]
                       (->> (concat (keys properties) (keys text-properties))
                            distinct
                            (keep (fn [k]
                                    (let [vs (value-strings properties text-properties k)]
                                      (when (seq vs) [k vs]))))
                            (into {}))))
            template (:template properties)]
        (cond-> {:props (when (seq properties) (set (keys properties)))
                 :values values}
          (some? template) (assoc :template template))))))

(defn- dec-count [m k]
  (let [n (dec (get m k 0))]
    (if (pos? n) (assoc m k n) (dissoc m k))))

(defn- inc-count [m k]
  (assoc m k (inc (get m k 0))))

(defn- apply-contribution
  [idx eid {:keys [props values template] :as contrib} add?]
  (let [f (if add? inc-count dec-count)
        idx (update idx :prop-counts #(reduce f % props))
        idx (reduce-kv (fn [idx k vs]
                         (let [m (reduce f (get-in idx [:prop-values k] {}) vs)]
                           (if (seq m)
                             (assoc-in idx [:prop-values k] m)
                             (update idx :prop-values dissoc k))))
                       idx
                       (or values {}))
        idx (if (contains? contrib :template)
              (let [eids (cond-> (get-in idx [:templates template] #{})
                           add? (conj eid)
                           (not add?) (disj eid))]
                (if (seq eids)
                  (assoc-in idx [:templates template] eids)
                  (update idx :templates dissoc template)))
              idx)]
    (if add?
      (assoc-in idx [:eid->contrib eid] contrib)
      (update idx :eid->contrib dissoc eid))))

(defn- update-eid
  [idx db eid]
  (let [idx (if-let [old (get-in idx [:eid->contrib eid])]
              (apply-contribution idx eid old false)
              idx)]
    (if-let [new (entity-contribution db eid)]
      (apply-contribution idx eid new true)
      idx)))

(def ^:private empty-index
  {:prop-counts {} :prop-values {} :templates {} :eid->contrib {}})

(defn build-index
  "Full build from a db value."
  [db]
  (reduce (fn [idx datom] (update-eid idx db (:e datom)))
          empty-index
          (d/datoms db :aevt :block/properties)))

(defn- affected-eids
  [tx-data]
  (into #{} (comp (filter #(contains? watched-attrs (:a %))) (map :e)) tx-data))

(defn apply-tx
  "Incrementally update `idx` with a tx report's tx-data."
  [idx db-after tx-data]
  (reduce (fn [idx eid] (update-eid idx db-after eid))
          idx
          (affected-eids tx-data)))

(defn- on-tx!
  [db-name conn {:keys [db-before db-after tx-data]}]
  ;; O(1) no-op unless this conn's index is live
  (when-let [entry (get @conn/property-indexes db-name)]
    (when (identical? conn (:conn entry))
      (swap! conn/property-indexes
             (fn [m]
               (let [entry (get m db-name)]
                 (cond
                   (not (identical? conn (:conn entry)))
                   m

                   ;; already rebuilt from db-after (e.g. read by an earlier listener)
                   (identical? db-after (:db entry))
                   m

                   (identical? db-before (:db entry))
                   (assoc m db-name
                          (assoc entry
                                 :db db-after
                                 :index (apply-tx (:index entry) db-after tx-data)))

                   ;; index drifted from this conn's history; rebuild lazily
                   :else
                   (dissoc m db-name))))))))

(defn get-index
  "Returns the up-to-date index for `repo` (current repo by default), building
  it on first use."
  ([] (get-index nil))
  ([repo]
   (when-let [c (conn/get-db repo false)]
     (let [db-name (conn/datascript-db (or repo (state/get-current-repo)))
           db @c
           entry (get @conn/property-indexes db-name)]
       (if (and entry (identical? c (:conn entry)) (identical? db (:db entry)))
         (:index entry)
         (let [index (build-index db)]
           (d/listen! c :property-index (fn [report] (on-tx! db-name c report)))
           (swap! conn/property-indexes assoc db-name {:conn c :db db :index index})
           index))))))
