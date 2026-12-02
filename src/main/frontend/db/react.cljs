(ns frontend.db.react
  "Transact the tx with some specified relationship so that the components will
  be refreshed when subscribed data changed.
  It'll be great if we can find an automatically resolving and performant
  solution.
  "
  (:require [datascript.core :as d]
            [frontend.date :as date]
            [frontend.db.conn :as conn]
            [frontend.db.utils :as db-utils]
            [frontend.state :as state]
            [frontend.util :as util :refer [react]]
            [cljs.spec.alpha :as s]
            [clojure.core.async :as async]
            [clojure.string :as string]))

;;; keywords specs for reactive query, used by `react/q` calls
;; ::block
;; pull-block react-query
(s/def ::block (s/tuple #(= ::block %) int?))
;; ::page-blocks
;; get page-blocks react-query
(s/def ::page-blocks (s/tuple #(= ::page-blocks %) int?))
;; ::block-and-children
;; get block&children react-query
(s/def ::block-and-children (s/tuple #(= ::block-and-children %) uuid?))

;; ::journals
;; get journal-list react-query
(s/def ::journals (s/tuple #(= ::journals %)))
;; ::page<-pages
;; get PAGES referencing PAGE
(s/def ::page<-pages (s/tuple #(= ::page<-pages %) int?))
;; ::refs
;; get BLOCKS referencing PAGE or BLOCK
(s/def ::refs (s/tuple #(= ::refs %) int?))
;; custom react-query
(s/def ::custom any?)

(s/def ::react-query-keys (s/or :block ::block
                                :page-blocks ::page-blocks
                                :block-and-children ::block-and-children
                                :journals ::journals
                                :page<-pages ::page<-pages
                                :refs ::refs
                                :custom ::custom))

(s/def ::affected-keys (s/coll-of ::react-query-keys))

;; Query atom of map of Key ([repo q inputs]) -> query entry map.
;; Bounded: once it grows past `max-query-cache-size`, least-recently-used
;; entries that aren't mounted/watched are evicted (see `evict-lru-queries!`).

(defonce query-state (atom {}))

;; Soft cap for `query-state`. Entries referenced by mounted components (or
;; whose result atom has live watchers) are never evicted, so the map can
;; temporarily exceed it.
(defonce max-query-cache-size (atom 100))

;; Monotonic access counter used for LRU ordering
(defonce ^:private *access-tick (volatile! 0))

;; `query-state` size at which the next eviction pass runs. Amortizes the
;; O(n log n) eviction pass when many queries are legitimately mounted.
(defonce ^:private *evict-threshold (volatile! nil))

;; Custom query keys queued on the idle channel -> latest refresh fn
(defonce ^:private *pending-custom-queries (atom {}))

(defn- next-access-tick!
  []
  (vswap! *access-tick inc))

;; Current dynamic component
(def ^:dynamic *query-component* nil)

;; Which reactive queries are triggered by the current component
(def ^:dynamic *reactive-queries* nil)

;; component -> query-key
(defonce query-components (atom {}))

(defn- get-blocks-range
  [result-atom new-result]
  (let [block? (and (coll? new-result)
                    (map? (first new-result))
                    (:block/uuid (first new-result)))]
    (when block?
      {:old [(:db/id (first @result-atom))
             (:db/id (last @result-atom))]
       :new [(:db/id (first new-result))
             (:db/id (last new-result))]})))

(defn- set-blocks-range!
  [result-atom new-result tx-report]
  (when tx-report
    (when-let [range (get-blocks-range result-atom new-result)]
      (state/set-state! [:ui/pagination-blocks-range (get-in tx-report [:db-after :max-tx])] range))))

(defn set-new-result!
  [k new-result tx-report]
  (when-let [result-atom (get-in @query-state [k :result])]
    (set-blocks-range! result-atom new-result tx-report)
    (reset! result-atom new-result)))

(defn swap-new-result!
  [k f]
  (when-let [result-atom (get-in @query-state [k :result])]
    (let [new-result' (f @result-atom)]
      (reset! result-atom new-result'))))

(defn kv
  [key value]
  {:db/id -1
   :db/ident key
   key value})

(defn remove-key!
  [repo-url key]
  (db-utils/transact! repo-url [[:db.fn/retractEntity [:db/ident key]]])
  (set-new-result! [repo-url :kv key] nil nil))

(defn clear-query-state!
  []
  (vreset! *evict-threshold nil)
  (reset! *pending-custom-queries {})
  (reset! query-state {}))

(defn clear-query-state-without-refs-and-embeds!
  []
  (let [state @query-state
        state (->> (filter (fn [[[_repo k] _v]]
                             (contains? #{:blocks :block/block :custom} k)) state)
                   (into {}))]
    (reset! query-state state)))

;;; Attribute extraction for selective `:custom` query invalidation

(def ^:private query-section-keys
  #{:find :with :in :where :keys :strs :syms :timeout :rules})

(defn- query->map
  "Normalizes a datalog query (vector or map form) into a map of section -> vec.
  Returns nil for anything that isn't a recognizable datalog query."
  [query]
  (cond
    (map? query)
    query

    (and (sequential? query) (contains? query-section-keys (first query)))
    (loop [m {}
           section nil
           xs (seq query)]
      (if-let [[x & more] xs]
        (if (contains? query-section-keys x)
          (recur (assoc m x []) x more)
          (recur (update m section conj x) section more))
        m))

    :else
    nil))

(defn- query-var?
  [x]
  (and (symbol? x) (string/starts-with? (name x) "?")))

(defn- src-var?
  [x]
  (and (symbol? x) (string/starts-with? (name x) "$")))

(defn- normalize-attr
  "Reverse refs (:block/_refs) appear in tx-data as their forward attribute."
  [attr]
  (let [n (name attr)]
    (if (string/starts-with? n "_")
      (keyword (namespace attr) (subs n 1))
      attr)))

(defn- add-attr
  [acc attr]
  (if (keyword? attr)
    (update acc :attrs conj (normalize-attr attr))
    (assoc acc :all? true)))

(declare collect-clauses)

(defn- collect-fn-expr
  [acc [f & args]]
  (let [args (vec args)]
    (case f
      (get-else missing?) (add-attr acc (get args 2))
      get-some (reduce add-attr acc (drop 2 args))
      ;; Any other fn that receives a db (or a fn passed in as an input,
      ;; which may close over one) can read arbitrary attributes
      (if (or (query-var? f) (some src-var? args))
        (assoc acc :all? true)
        acc))))

(defn- collect-clause
  [acc clause]
  (cond
    (vector? clause)
    (if (seq? (first clause))
      (collect-fn-expr acc (first clause))
      ;; data pattern: [$src? e a v tx added]
      (let [pattern (if (src-var? (first clause)) (rest clause) clause)]
        (if (< (count pattern) 2)
          (assoc acc :all? true)
          (add-attr acc (second pattern)))))

    (seq? clause)
    (let [head (first clause)]
      (cond
        (src-var? head)
        (collect-clause acc (rest clause))

        (contains? #{'or 'and 'not} head)
        (collect-clauses acc (rest clause))

        (contains? #{'or-join 'not-join} head)
        (collect-clauses acc (drop 2 clause))

        (symbol? head)
        (assoc acc :rule-call? true)

        :else
        (assoc acc :all? true)))

    :else
    (assoc acc :all? true)))

(defn- collect-clauses
  [acc clauses]
  (reduce collect-clause acc clauses))

(defn- pull-pattern-attrs
  "Attributes of a pull pattern level that don't pull `:db/id` (or `*`).
  Levels that do pull `:db/id` are covered by the result entity-id check."
  [pattern]
  (let [has-id? (some #(or (= '* %) (= "*" %) (= :db/id %)) pattern)
        attr-of (fn [x] (cond (keyword? x) x
                              (and (sequential? x) (keyword? (first x))) (first x)))]
    (reduce
     (fn [acc x]
       (if (map? x)
         (reduce-kv
          (fn [acc k v]
            (let [a (attr-of k)
                  acc (if (and a (not has-id?)) (conj acc (normalize-attr a)) acc)]
              (if (sequential? v) (into acc (pull-pattern-attrs v)) acc)))
          acc x)
         (if-let [a (and (not has-id?) (attr-of x))]
           (conj acc (normalize-attr a))
           acc)))
     #{}
     pattern)))

(defn extract-query-attrs
  "Returns the set of attributes a datalog `query` (with `inputs`, which may
  include a `%` rules vector) depends on, or `:all` when that can't be
  determined statically (variable attributes, unknown db fns, unresolvable
  rules or pull patterns, parse failures). Pass `inputs` as `::unknown` when
  inputs are computed lazily (`:inputs-fn`)."
  [query inputs]
  (try
    (if-let [{:keys [where in find]} (query->map query)]
      (let [in (vec (or (seq in) '[$]))
            inputs-known? (not= ::unknown inputs)
            resolve-input (fn [sym]
                            (let [idx (.indexOf in sym)]
                              ;; db is always the first arg passed to d/q
                              (when (and inputs-known? (pos? idx))
                                [(nth (vec inputs) (dec idx) nil)])))
            {:keys [attrs all? rule-call?]} (collect-clauses {:attrs #{}} where)
            rules (when rule-call? (first (resolve-input '%)))
            rules-acc (when (and rule-call? (sequential? rules))
                        (collect-clauses {:attrs #{}}
                                         (mapcat (fn [rule]
                                                   (if (and (sequential? rule) (seq? (first rule)))
                                                     (rest rule)
                                                     [::invalid-rule]))
                                                 rules)))
            pull-patterns (->> (tree-seq coll? seq find)
                               (filter #(and (seq? %) (= 'pull (first %))))
                               (map last))
            pull-attrs (reduce
                        (fn [acc pattern]
                          (cond
                            (= acc :all) :all
                            (sequential? pattern) (into acc (pull-pattern-attrs pattern))
                            (query-var? pattern)
                            (let [[p] (resolve-input pattern)]
                              (if (sequential? p) (into acc (pull-pattern-attrs p)) :all))
                            :else :all))
                        #{}
                        pull-patterns)]
        (if (or all?
                (= :all pull-attrs)
                (and rule-call? (or (nil? rules-acc) (:all? rules-acc))))
          :all
          (into attrs cat [(:attrs rules-acc) pull-attrs])))
      :all)
    (catch :default _e
      :all)))

(defn- collect-result-eids
  "Entity ids appearing in a raw (pre-transform) query result: `:db/id`s of
  pulled maps (including nested refs) and bare integers (`:find ?e`)."
  [result]
  (let [acc (volatile! (transient #{}))
        walk (fn walk [x]
               (cond
                 (map? x)
                 (do
                   (when-let [id (:db/id x)]
                     (when (number? id) (vswap! acc conj! id)))
                   (doseq [v (vals x)]
                     (when (coll? v) (walk v))))

                 (coll? x)
                 (doseq [y x]
                   (if (integer? y)
                     (vswap! acc conj! y)
                     (walk y)))

                 :else nil))]
    (walk result)
    (persistent! @acc)))

(defn- custom-query-key?
  [k]
  (= :custom (second k)))

(defn- result-watched?
  [result-atom]
  (boolean (and result-atom (seq (.-watches ^js result-atom)))))

(defn- evict-lru-queries!
  "Evicts least-recently-used `query-state` entries once it exceeds
  `max-query-cache-size`. Never evicts `protected-k`, queries referenced by a
  mounted component in `query-components`, or queries whose result atom is
  being watched (e.g. `rum/react` in components without `db-mixins/query`)."
  [protected-k]
  (let [cap @max-query-cache-size
        threshold (or @*evict-threshold cap)
        state @query-state
        size (count state)]
    (when (> size threshold)
      (let [mounted (into #{} cat (vals @query-components))
            evict (->> state
                       (remove (fn [[k v]]
                                 (or (= k protected-k)
                                     (contains? mounted k)
                                     (result-watched? (:result v)))))
                       (sort-by (fn [[_k v]] (or (:last-access v) 0)))
                       (take (- size cap))
                       (map first))
            remaining (- size (count evict))]
        (when (seq evict)
          (swap! query-state #(apply dissoc % evict))
          (swap! *pending-custom-queries #(apply dissoc % evict)))
        (vreset! *evict-threshold
                 (max cap (+ remaining (quot (max cap remaining) 2))))))))

(defn add-q!
  ([k query time inputs result-atom transform-fn query-fn inputs-fn]
   (add-q! k query time inputs result-atom transform-fn query-fn inputs-fn nil))
  ([k query time inputs result-atom transform-fn query-fn inputs-fn
    {:keys [watch-attrs result-eids]}]
   (let [time' (int (util/safe-parse-float time))] ;; for robustness. `time` should already be float
     (swap! query-state assoc k (cond-> {:query query
                                         :query-time time'
                                         :inputs inputs
                                         :result result-atom
                                         :transform-fn transform-fn
                                         :query-fn query-fn
                                         :inputs-fn inputs-fn
                                         :last-access (next-access-tick!)}
                                  watch-attrs (assoc :watch-attrs watch-attrs)
                                  result-eids (assoc :result-eids result-eids))))
   (evict-lru-queries! k)
   result-atom))

(defn remove-q!
  [k]
  (swap! query-state dissoc k))

(defn add-query-component!
  [key component]
  (when (and key component)
    (swap! query-components update component (fn [col] (set (conj col key))))))

(defn remove-query-component!
  [component]
  (when-let [queries (get @query-components component)]
    (let [all-queries (apply concat (vals @query-components))]
      (doseq [query queries]
        (let [matched-queries (filter #(= query %) all-queries)]
          (when (= 1 (count matched-queries))
            (remove-q! query))))))
  (swap! query-components dissoc component))

;; TODO: rename :custom to :query/custom
(defn remove-custom-query!
  [repo query]
  (remove-q! [repo :custom query]))

;; Reactive query

(defn get-query-cached-result
  [k]
  (when-let [result (get @query-state k)]
    (when (satisfies? IWithMeta @(:result result))
      (set! (.-state (:result result))
           (with-meta @(:result result) {:query-time (:query-time result)})))
    (swap! query-state (fn [m] (if (contains? m k)
                                 (assoc-in m [k :last-access] (next-access-tick!))
                                 m)))
    (:result result)))

(defn q
  "Reactive query. For `:custom` keys, `:watch-attrs` (a set of attributes or
  `:all`) limits which transactions re-run the query; when omitted it's derived
  from the query via `extract-query-attrs` (`:all` for `:query-fn` queries)."
  [repo k {:keys [use-cache? transform-fn query-fn inputs-fn disable-reactive? watch-attrs]
           :or {use-cache? true
                transform-fn identity}} query & inputs]
  {:pre [(s/valid? ::react-query-keys k)]}
  (let [kv? (and (vector? k) (= :kv (first k)))
        origin-key k
        k (vec (cons repo k))]
    (when-let [db (conn/get-db repo)]
      (let [result-atom (get-query-cached-result k)]
        (when-let [component *query-component*]
          (add-query-component! k component))
        (when-let [queries *reactive-queries*]
          (swap! queries conj origin-key))
        (if (and use-cache? result-atom)
          result-atom
          (let [{:keys [result time]} (util/with-time
                                        (cond
                                          query-fn
                                          (query-fn db nil nil)

                                          inputs-fn
                                          (let [inputs (inputs-fn)]
                                            (apply d/q query db inputs))

                                          kv?
                                          (db-utils/entity db (last k))

                                          (seq inputs)
                                          (apply d/q query db inputs)

                                          :else
                                          (d/q query db)))
                custom? (custom-query-key? k)
                tracking (when custom?
                           {:watch-attrs (cond
                                           (some? watch-attrs) watch-attrs
                                           query-fn :all
                                           :else (extract-query-attrs query (if inputs-fn ::unknown inputs)))
                            ;; Lazy: only walked at refresh time when the
                            ;; tx doesn't touch a watched attribute
                            :result-eids (delay (collect-result-eids result))})
                result (transform-fn result)
                result-atom (or result-atom (atom nil))]
            ;; Don't notify watches now
            (set! (.-state result-atom) result)
            (if disable-reactive?
              result-atom
              (add-q! k query time inputs result-atom transform-fn query-fn inputs-fn tracking))))))))


;; TODO: Extract several parts to handlers


(defn get-current-page
  []
  (let [match (:route-match @state/state)
        route-name (get-in match [:data :name])
        page (case route-name
               :page
               (get-in match [:path-params :name])

               :file
               (get-in match [:path-params :path])

               (date/journal-name))]
    (when page
      (let [page-name (util/page-name-sanity-lc page)]
        (db-utils/entity [:block/name page-name])))))

(defn- get-block-parents
  [db id]
  (let [get-parent (fn [id] (:db/id (:block/parent (db-utils/entity db id))))]
    (loop [result [id]
           id id]
      (if-let [parent (get-parent id)]
        (recur (conj result parent) parent)
        result))))

(defn- get-blocks-parents-from-both-dbs
  [db-after db-before block-entities]
  (let [current-db-parent-ids (->> (set (keep :block/parent block-entities))
                                   (mapcat (fn [parent]
                                             (get-block-parents db-after (:db/id parent)))))
        before-db-parent-ids (->> (map :db/id block-entities)
                                  (mapcat (fn [id]
                                            (get-block-parents db-before id))))]
    (set (concat current-db-parent-ids before-db-parent-ids))))

;; Only these attributes can change which pages mention the current page
(def ^:private page<-pages-attrs
  #{:block/refs :block/path-refs :block/name :block/alias :block/journal?})

(defn get-affected-queries-keys
  "Get affected queries through transaction datoms."
  [{:keys [tx-data db-before db-after]}]
  {:post [(s/valid? ::affected-keys %)]}
  (let [blocks (->> (filter (fn [datom] (contains? #{:block/left :block/parent :block/page} (:a datom))) tx-data)
                    (map :v)
                    (distinct))
        refs (->> (filter (fn [datom]
                            (when (contains? #{:block/refs :block/path-refs} (:a datom))
                              (not= (:v datom)
                                    (:db/id (:block/page (db-utils/entity (:e datom))))))) tx-data)
                  (map :v)
                  (distinct))
        other-blocks (->> (filter (fn [datom] (= "block" (namespace (:a datom)))) tx-data)
                          (map :e))
        blocks (-> (concat blocks other-blocks) distinct)
        block-entities (keep (fn [block-id]
                              (let [block-id (if (and (string? block-id) (util/uuid-string? block-id))
                                               [:block/uuid block-id]
                                               block-id)]
                                (db-utils/entity block-id))) blocks)
        affected-keys (concat
                       (mapcat
                        (fn [block]
                          (let [page-id (or
                                         (when (:block/name block) (:db/id block))
                                         (:db/id (:block/page block)))
                                blocks [[::block (:db/id block)]]
                                path-refs (:block/path-refs block)
                                path-refs' (->> (keep (fn [ref]
                                                        (when-not (= (:db/id ref) page-id)
                                                          [[::refs (:db/id ref)]
                                                           [::block (:db/id ref)]])) path-refs)
                                                (apply concat))
                                page-blocks (when page-id
                                              [[::page-blocks page-id]])]
                            (concat blocks page-blocks path-refs')))
                        block-entities)

                       (mapcat
                        (fn [ref]
                          [[::refs ref]
                           [::block ref]])
                        refs)

                       (when (some #(contains? page<-pages-attrs (:a %)) tx-data)
                         (when-let [current-page-id (:db/id (get-current-page))]
                           [[::page<-pages current-page-id]])))
        parent-ids (get-blocks-parents-from-both-dbs db-after db-before block-entities)
        block-children-keys (->>
                             (keys @query-state)
                             (keep (fn [ks]
                                     (when (and (= ::block-and-children (second ks))
                                                (contains? parent-ids (last ks)))
                                       (vec (rest ks))))))]
    (->>
     (util/concat-without-nil
      affected-keys
      block-children-keys)
     set)))

(defn- execute-query!
  [graph db k tx {:keys [query query-time inputs transform-fn query-fn inputs-fn result]}
   {:keys [skip-query-time-check?]}]
  (when (or skip-query-time-check?
            (<= (or query-time 0) 80))
    (let [raw-result (cond
                       query-fn
                       (let [result (query-fn db tx result)]
                         (if (coll? result)
                           (doall result)
                           result))

                       inputs-fn
                       (let [inputs (inputs-fn)]
                         (apply d/q query db inputs))

                       (keyword? query)
                       (db-utils/get-key-value graph query)

                       (seq inputs)
                       (apply d/q query db inputs)

                       :else
                       (d/q query db))
          _ (when (custom-query-key? k)
              (let [eids (delay (collect-result-eids raw-result))]
                (swap! query-state (fn [m] (if (contains? m k)
                                             (assoc-in m [k :result-eids] eids)
                                             m)))))
          new-result (transform-fn raw-result)]
      ;; `result` is the result atom, compare against its value. Skip `reset!`
      ;; when unchanged so subscribed components aren't re-rendered needlessly.
      (if (and result (= new-result @result))
        ;; Still record the pagination range for this tx, undo/redo reads it
        (set-blocks-range! result new-result tx)
        (set-new-result! k new-result tx)))))

(defn path-refs-need-recalculated?
  [tx-meta]
  (when-let [outliner-op (:outliner-op tx-meta)]
    (not (or
          (contains? #{:collapse-expand-blocks :delete-blocks} outliner-op)
          (:undo? tx-meta) (:redo? tx-meta)))))

(defn- custom-query-affected?
  "A `:custom` query needs re-running when the tx touches an attribute it
  watches, or any entity currently displayed in its result (so edits to e.g.
  `:block/content` of a matched block still show up)."
  [{:keys [watch-attrs result-eids]} tx-attrs tx-eids]
  (or (nil? watch-attrs)
      (= :all watch-attrs)
      (boolean (some #(contains? tx-attrs %) watch-attrs))
      (boolean (when-let [result-eids (some-> result-eids deref)]
                 (some #(contains? result-eids %) @tx-eids)))))

(defn- queue-custom-query!
  "Queues `f` to run when the user is idle, deduping by query key so several
  txs before idle only re-run the query once (with the latest tx)."
  [k f query]
  (let [queued? (contains? @*pending-custom-queries k)]
    (swap! *pending-custom-queries assoc k f)
    (when-not queued?
      (async/put! (state/get-reactive-custom-queries-chan) [k query]))))

(defn refresh!
  "Re-compute corresponding queries (from tx) and refresh the related react components."
  [repo-url {:keys [tx-data tx-meta] :as tx}]
  (when (and repo-url
             (not (:skip-refresh? tx-meta)))
    (when (seq tx-data)
      (let [db (conn/get-db repo-url)
            affected-keys (get-affected-queries-keys tx)
            tx-attrs (into #{} (map :a) tx-data)
            tx-eids (delay (into #{} (map :e) tx-data))]
        (doseq [[k cache] @query-state]
          (let [custom? (= :custom (second k))
                kv? (= :kv (second k))]
            (when (and
                   (= (first k) repo-url)
                   (cond
                     custom? (custom-query-affected? cache tx-attrs tx-eids)
                     kv? (or (contains? tx-attrs (nth k 2 nil))
                             (contains? tx-attrs :db/ident))
                     :else (get affected-keys (vec (rest k)))))
              (let [{:keys [query query-fn]} cache
                    {:keys [custom-query?]} (state/edit-in-query-or-refs-component)]
                (util/profile
                 (str "refresh! " (rest k))
                 (when (or query query-fn)
                   (try
                     (let [f #(execute-query! repo-url db k tx cache {:skip-query-time-check? custom-query?})]
                       ;; Detects whether user is editing in a custom query, if so, execute the query immediately
                       (if (and custom? (not custom-query?))
                         (queue-custom-query! k f query)
                         (f)))
                     (catch :default e
                       (js/console.error e)))))))))))))

(defn set-key-value
  [repo-url key value]
  (if value
    (db-utils/transact! repo-url [(kv key value)])
    (remove-key! repo-url key)))

(defn sub-key-value
  ([key]
   (sub-key-value (state/get-current-repo) key))
  ([repo-url key]
   (when (conn/get-db repo-url)
     (let [m (some-> (q repo-url [:kv key] {} key key) react)]
       (if-let [result (get m key)]
         result
         m)))))

(defn run-custom-queries-when-idle!
  []
  (let [chan (state/get-reactive-custom-queries-chan)]
    (async/go-loop []
      (let [[k query] (async/<! chan)]
        (try
          (if (state/input-idle? (state/get-current-repo))
            (let [f (get @*pending-custom-queries k)]
              (swap! *pending-custom-queries dissoc k)
              ;; Skip queries removed/evicted while queued
              (when (and f (contains? @query-state k))
                (f)))
            (do
              (async/<! (async/timeout 2000))
              (async/put! chan [k query])))
          (catch :default error
            (let [type :custom-query/failed]
              (js/console.error (str type "\n" query))
              (js/console.error error)))))
      (recur))
    chan))
