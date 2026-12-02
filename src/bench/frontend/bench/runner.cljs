(ns frontend.bench.runner
  "BENCH-02: headless Node benchmark runner for the real frontend DB, query,
  reactivity, diff and graph code paths.

  Build and run:
    yarn bench:build
    yarn bench:run --profile 1k --out tmp/bench-1k.json

  Graphs come from the shared fixture cache written by
  scripts/gen-bench-graph.mjs (BENCH-01). The fixture directory is only ever
  read: every mutation happens in an in-memory DataScript conn. Output follows
  the shared benchmark JSON schema (schemaVersion 1) consumed by
  scripts/compare-bench.mjs (BENCH-03)."
  (:require ["child_process" :as child-process]
            ["fs" :as fs-node]
            ["os" :as os]
            ["path" :as node-path]
            [cljs-time.format :as tf]
            [clojure.string :as string]
            [datascript.core :as d]
            [frontend.config :as config]
            [frontend.date :as date]
            [frontend.db :as db]
            [frontend.db.conn :as conn]
            [frontend.db.model :as model]
            [frontend.db.query-dsl :as query-dsl]
            [frontend.db.react :as react]
            [frontend.db.utils :as db-utils]
            [frontend.handler.graph :as graph-handler]
            [frontend.handler.repo :as repo-handler]
            [frontend.handler.repo-config :as repo-config-handler]
            [frontend.handler.web.nfs :as nfs-handler]
            [frontend.state :as state]
            [medley.core :as medley]))

;; Must match GENERATOR_VERSION in scripts/gen-bench-graph.mjs
(def generator-version 1)
(def schema-version 1)
(def manifest-file ".bench-manifest.json")
(def repo (str config/local-db-prefix "bench"))

(def profiles #{"1k" "5k" "10k" "50k" "100k" "adversarial"})
;; "properties" and "namespaces" stay last: they transact into the db
(def suites ["ingest" "persist" "queries" "graph" "diffs" "react" "react-custom" "properties" "namespaces"])
(def suite-choices (set (conj suites "all")))
(def graph-extensions #{"md" "markdown" "org" "edn" "css"})

;; react suite sizing (fixed by the story so results stay comparable)
(def react-query-count 50)
(def react-tx-count 50)
;; react-custom suite sizing
(def react-custom-tx-count 30)
(def react-custom-nav-pages 500)
;; has-children benchmark: calls per iteration
(def has-children-calls 1000)
;; properties suite sizing: synthetic template blocks (fixtures have none)
(def property-template-count 20)
;; namespaces suite sizing: route lookups per warm iteration
(def namespace-route-lookups 100)

;; =============================================================================
;; CLI
;; =============================================================================

(def usage
  (string/join
   "\n"
   ["Usage: node --expose-gc static/bench.js (--profile <p> | --graph <dir>) [options]"
    ""
    "  --profile <1k|5k|10k|50k|100k|adversarial>  Use the shared cached fixture"
    "                                (LOGSEQ_BENCH_CACHE_DIR or ~/.cache/logseq-og-bench/)"
    "  --graph <dir>                 Use an arbitrary graph directory instead"
    "  --seed <int>                  Fixture seed for --profile (default 42)"
    "  --out <json-path>             Write results as shared-schema JSON"
    "  --iterations <n>              Measured iterations (default 15)"
    "  --warmup <n>                  Warmup iterations (default 3)"
    "  --budget-ms <n>               Per-benchmark time budget; stops sampling early once"
    "                                exceeded, reporting the real :iterations (default 20000)"
    "  --suite <all|queries|react|react-custom|diffs|graph|ingest|persist|properties|namespaces>  (default all)"
    "  -h, --help"]))

(defn- parse-int
  [flag s min-value]
  (let [n (js/Number s)]
    (if (and (js/Number.isInteger n) (>= n min-value))
      n
      (throw (ex-info (str flag " expects an integer >= " min-value ", got " (pr-str s)) {})))))

(defn parse-args
  "Parses CLI args into an options map. Throws ex-info on invalid input."
  [args]
  (let [opts (loop [opts {:iterations 15 :warmup 3 :suite "all" :seed 42 :budget-ms 20000}
                    [flag & more] args]
               (if (nil? flag)
                 opts
                 (let [value (first more)
                       need-value (fn []
                                    (when (or (nil? value) (string/starts-with? value "--"))
                                      (throw (ex-info (str flag " requires a value") {})))
                                    value)]
                   (case flag
                     ("-h" "--help") (recur (assoc opts :help? true) more)
                     "--profile" (recur (assoc opts :profile (need-value)) (rest more))
                     "--graph" (recur (assoc opts :graph (need-value)) (rest more))
                     "--out" (recur (assoc opts :out (need-value)) (rest more))
                     "--suite" (recur (assoc opts :suite (need-value)) (rest more))
                     "--seed" (recur (assoc opts :seed (parse-int flag (need-value) 0)) (rest more))
                     "--iterations" (recur (assoc opts :iterations (parse-int flag (need-value) 1)) (rest more))
                     "--warmup" (recur (assoc opts :warmup (parse-int flag (need-value) 0)) (rest more))
                     "--budget-ms" (recur (assoc opts :budget-ms (parse-int flag (need-value) 1)) (rest more))
                     (throw (ex-info (str "Unknown argument: " flag) {}))))))]
    (cond
      (:help? opts) opts
      (= (some? (:profile opts)) (some? (:graph opts)))
      (throw (ex-info "Pass exactly one of --profile or --graph" {}))
      (and (:profile opts) (not (contains? profiles (:profile opts))))
      (throw (ex-info (str "Unknown --profile " (:profile opts)) {}))
      (not (contains? suite-choices (:suite opts)))
      (throw (ex-info (str "Unknown --suite " (:suite opts)) {}))
      :else opts)))

(defn cache-root
  []
  (or (not-empty (.. js/process -env -LOGSEQ_BENCH_CACHE_DIR))
      (node-path/join (os/homedir) ".cache" "logseq-og-bench")))

(defn- read-manifest
  [dir]
  (let [f (node-path/join dir manifest-file)]
    (when (fs-node/existsSync f)
      (js->clj (js/JSON.parse (fs-node/readFileSync f "utf8")) :keywordize-keys true))))

(defn resolve-graph
  "Returns {:dir :manifest :profile} or throws with a hint on how to generate
  the missing fixture."
  [{:keys [profile graph seed]}]
  (if graph
    (let [dir (node-path/resolve graph)]
      (when-not (and (fs-node/existsSync dir) (.isDirectory (fs-node/statSync dir)))
        (throw (ex-info (str "--graph directory not found: " dir) {})))
      (let [manifest (read-manifest dir)]
        {:dir dir
         :manifest manifest
         :profile (or (:profile manifest) "custom")}))
    (let [dir (node-path/join (cache-root) (str profile "-v" generator-version "-seed" seed))
          manifest (read-manifest dir)]
      (when-not manifest
        (throw (ex-info (str "No generated fixture for profile " profile " at " dir "\n"
                             "Generate it first with:\n"
                             "  node scripts/gen-bench-graph.mjs --profile " profile
                             (when (not= 42 seed) (str " --seed " seed)))
                        {})))
      {:dir dir :manifest manifest :profile profile})))

;; =============================================================================
;; Measurement helpers
;; =============================================================================

(defn- now [] (.now js/performance))

(defn- round2 [x] (/ (js/Math.round (* x 100)) 100))

(defn- gc! []
  (when (fn? (.-gc js/global)) (.gc js/global)))

(defn- mb [bytes] (round2 (/ bytes 1048576)))

(defn- memory
  "Heap/RSS after a forced GC (when --expose-gc is on), so values reflect
  retained memory and are comparable across runs."
  []
  (gc!)
  (let [m (.memoryUsage js/process)]
    {:heapUsedMb (mb (.-heapUsed m))
     :rssMb (mb (.-rss m))}))

(defn percentile
  "Nearest-rank percentile of a sorted vector."
  [sorted p]
  (when (seq sorted)
    (nth sorted (max 0 (dec (js/Math.ceil (* p (count sorted))))))))

(defn summarize
  [samples]
  (let [sorted (vec (sort samples))]
    {:p50 (round2 (percentile sorted 0.5))
     :p95 (round2 (percentile sorted 0.95))
     :max (round2 (peek sorted))}))

(defn- heavy
  "Iteration settings for benchmarks that take seconds each on large graphs."
  [{:keys [iterations warmup] :as opts}]
  (assoc opts :iterations (min iterations 5) :warmup (min warmup 1)))

(defn measure
  "Runs `f` warmup + iterations times and returns a shared-schema ms metric.

  Bounded by budget-ms so pathological baselines (e.g. O(n^2) code on 50k
  graphs) finish: measuring stops once at least one sample was taken and the
  measured total exceeds the budget, and :iterations reports the real sample
  count. A warmup call that alone exceeds the budget is kept as a measured
  sample, since JIT warmup is irrelevant at that duration."
  [{:keys [iterations warmup budget-ms]} f]
  (let [time-f (fn []
                 (let [t0 (now)]
                   (f)
                   (- (now) t0)))
        slow-warmup (loop [i 0]
                      (when (< i warmup)
                        (let [t (time-f)]
                          (if (> t budget-ms) t (recur (inc i))))))
        samples (loop [samples (if slow-warmup [slow-warmup] [])]
                  (if (or (>= (count samples) iterations)
                          (and (seq samples) (> (reduce + samples) budget-ms)))
                    samples
                    (recur (conj samples (time-f)))))]
    (merge {:unit "ms" :iterations (count samples)}
           (summarize samples)
           (memory))))

(defonce *metrics (atom []))

(defn- add-metric!
  [metric-name m]
  (swap! *metrics conj [metric-name m]))

(defn- count-metric
  [v]
  {:unit "count" :value v})

;; =============================================================================
;; Graph loading
;; =============================================================================

(defn read-graph-files
  "Reads all parseable files under dir (skipping dotfiles/dirs such as
  .bench-manifest.json) into file maps. Read-only."
  [dir]
  (letfn [(walk [rel]
            (let [abs-dir (if rel (node-path/join dir rel) dir)]
              (mapcat
               (fn [^js ent]
                 (let [entry-name (.-name ent)
                       rel' (if rel (str rel "/" entry-name) entry-name)
                       ext (some-> (re-find #"\.([^.]+)$" entry-name) second string/lower-case)]
                   (cond
                     (string/starts-with? entry-name ".") nil
                     (.isDirectory ent) (walk rel')
                     (and (.isFile ent) (contains? graph-extensions ext))
                     (let [abs (node-path/join dir rel')]
                       [{:file/path rel'
                         :file/content (fs-node/readFileSync abs "utf8")
                         :file/last-modified-at (.-mtimeMs (fs-node/statSync abs))}]))))
               (fs-node/readdirSync abs-dir #js {:withFileTypes true}))))]
    (vec (sort-by :file/path (walk nil)))))

(defn- ingest!
  "Parses and transacts files into a fresh conn. Returns elapsed ms."
  [files]
  (react/clear-query-state!)
  (conn/destroy-all!)
  (state/set-current-repo! repo)
  (conn/start! repo)
  ;; Load config up front (alter-file restores it asynchronously) so the
  ;; parser sees :file/name-format etc. for every page.
  (when-let [config-file (some #(when (= "logseq/config.edn" (:file/path %)) %) files)]
    (repo-config-handler/set-repo-config-state! repo (:file/content config-file)))
  (let [t0 (now)]
    ;; Synchronous under frontend.util/NODETEST
    (repo-handler/parse-files-and-load-to-db! repo files {:re-render? false
                                                          :verbose false
                                                          :refresh? true})
    (- (now) t0)))

(defn- page-id [page-name]
  (:db/id (db/entity [:block/name page-name])))

;; =============================================================================
;; Suites
;; =============================================================================

(defn- run-ingest!
  [files record?]
  (let [page-files (count (filter #(re-find #"^(pages|journals)/" (:file/path %)) files))
        heap-before-gc (mb (.-heapUsed (.memoryUsage js/process)))
        elapsed (ingest! files)
        peak-heap (max heap-before-gc (mb (.-heapUsed (.memoryUsage js/process))))
        current-db (conn/get-db repo)]
    (when record?
      (add-metric! "ingest/parse-and-transact"
                   (merge {:unit "ms"
                           :iterations 1
                           :p50 (round2 elapsed)
                           :p95 (round2 elapsed)
                           :max (round2 elapsed)
                           :files (count files)
                           :pages (count (d/datoms current-db :aevt :block/name))
                           :datoms (count (d/datoms current-db :eavt))
                           :pagesPerSec (round2 (/ page-files (/ elapsed 1000)))
                           ;; Approximate: heapUsed sampled right after ingest, before GC
                           :peakHeapUsedMb peak-heap}
                          (memory))))
    elapsed))

(defn- run-persist!
  [opts]
  (let [current-db (conn/get-db repo)
        *s (atom nil)
        to-string (measure (heavy opts) #(reset! *s (db-utils/db->string current-db)))
        s @*s]
    (add-metric! "persist/db->string"
                 (assoc to-string :bytes (.byteLength js/Buffer s "utf8")))
    (add-metric! "persist/string->db"
                 (measure (heavy opts) #(db-utils/string->db s)))))

(defn- dsl-query-count
  [q]
  ;; Each dsl query registers a react query; clear so iterations are independent
  (react/clear-query-state!)
  (count (some-> (query-dsl/query repo q) deref)))

(defn- run-queries!
  [opts {:keys [hub hub-2 tag file-path]}]
  (let [dsl (cond-> []
              hub (conj ["query/dsl-page-ref-hub" (str "[[" hub "]]")])
              (and hub hub-2) (conj ["query/dsl-and-not" (str "(and [[" hub "]] (not [[" hub-2 "]]))")])
              true (conj ["query/dsl-between-7d" "(between -7d today)"]
                         ["query/dsl-task-todo" "(task TODO)"])
              tag (conj ["query/dsl-page-tags" (str "(page-tags " tag ")")]))]
    (doseq [[metric-name q] dsl]
      (let [*n (atom nil)
            m (measure opts #(reset! *n (dsl-query-count q)))]
        (add-metric! metric-name (assoc m :resultCount @*n))))

    (add-metric! "model/get-latest-journals"
                 (measure opts (fn []
                                 (react/clear-query-state!)
                                 (doall (model/get-latest-journals repo 5)))))

    (when hub
      (let [*n (atom nil)
            m (measure opts #(reset! *n (count (model/get-pages-that-mentioned-page repo hub false))))]
        (add-metric! "model/get-pages-that-mentioned-page" (assoc m :resultCount @*n))))

    ;; T2-07 impact metric. Expanding "Unlinked References" on the hub page: the
    ;; baseline scans every :block/content datom with regex + remove-logbook.
    ;; The headless runner has no Electron search index, so this always measures
    ;; the full-scan path (what web/mobile and the FTS5 fallback run); the
    ;; Electron FTS5 path is measured by electron/expand-unlinked-references.
    (when hub
      (let [*n (atom nil)
            m (measure (heavy opts)
                       (fn []
                         (react/clear-query-state!)
                         (reset! *n (->> (model/get-page-unlinked-references hub)
                                         (map (comp count second))
                                         (apply +)))))]
        (add-metric! "model/get-page-unlinked-references"
                     (assoc m :resultCount @*n
                            :contentDatoms (count (d/datoms (conn/get-db repo) :aevt :block/content))))))

    (when file-path
      (add-metric! "model/get-file-page-id"
                   (measure opts #(model/get-file-page-id file-path))))

    ;; Half parents, half leaves, so both branches of has-children? are hit.
    (let [current-db (conn/get-db repo)
          parent-ids (->> (d/datoms current-db :aevt :block/parent)
                          (map :v)
                          distinct
                          (take (/ has-children-calls 2)))
          parent-set (set parent-ids)
          leaf-ids (->> (d/datoms current-db :aevt :block/parent)
                        (map :e)
                        (remove parent-set)
                        (take (/ has-children-calls 2)))
          uuids (->> (concat parent-ids leaf-ids)
                     (keep #(:block/uuid (d/entity current-db %)))
                     vec)]
      (when (seq uuids)
        (let [calls (vec (take has-children-calls (cycle uuids)))]
          (add-metric! "model/has-children"
                       (assoc (measure opts #(run! (fn [id] (model/has-children? current-db id)) calls))
                              :callsPerIteration (count calls))))))))

(defn- run-graph!
  [opts {:keys [hub]}]
  (let [*n (atom nil)
        m (measure (heavy opts) #(reset! *n (count (model/get-pages-relation repo true))))]
    (add-metric! "graph/get-pages-relation" (assoc m :resultCount @*n)))
  (when hub
    (let [*n (atom nil)
          m (measure (heavy opts) #(reset! *n (count (:nodes (graph-handler/build-page-graph hub "dark" false)))))]
      (add-metric! "graph/build-page-graph" (assoc m :nodes @*n)))))

(defn- run-diffs!
  [opts files]
  (let [page-files (filterv #(re-find #"^(pages|journals)/" (:file/path %)) files)
        modified (set (map :file/path (take 10 page-files)))
        deleted (set (map :file/path (take-last 5 page-files)))
        new-files (-> (into []
                            (comp (remove #(contains? deleted (:file/path %)))
                                  (map #(if (contains? modified (:file/path %))
                                          (-> %
                                              (update :file/content str "\n- bench modified block\n")
                                              (update :file/last-modified-at inc))
                                          %)))
                            files)
                      (into (map (fn [i]
                                   {:file/path (str "pages/bench-added-" i ".md")
                                    :file/content (str "- bench added page " i "\n")
                                    :file/last-modified-at 0})
                                 (range 5))))
        compute-diffs #'nfs-handler/compute-diffs
        *result (atom nil)
        ;; compute-diffs prn's its counts; keep stdout clean
        m (measure (heavy opts)
                   #(binding [*print-fn* (fn [& _])
                              *print-newline* false]
                      (reset! *result (compute-diffs files new-files))))
        {:keys [added modified deleted]} @*result]
    (add-metric! "diffs/compute-diffs"
                 (assoc m
                        :files (count files)
                        :added (count added)
                        :modified (count modified)
                        :deleted (count deleted)))))

(defn- react-ids-query
  [attr]
  [:find '[?b ...]
   :in '$ '?p
   :where ['?b attr '?p]])

(defn- run-react!
  "Registers react-query-count reactive queries whose results are entity-id
  sets, then transacts react-tx-count content-only edits (ids/refs unchanged)
  and calls react/refresh!. Any watch fire where old = new is spurious."
  [{:keys [warmup]} {:keys [hubs]}]
  (react/clear-query-state!)
  (let [current-db (conn/get-db repo)
        hub-ids (keep page-id hubs)
        ;; Blocks that directly reference a hub, on distinct pages
        edit-blocks (->> hub-ids
                         (mapcat #(d/datoms current-db :avet :block/refs %))
                         (map :e)
                         distinct
                         (keep #(d/entity current-db %))
                         (filter :block/page)
                         (medley/distinct-by #(:db/id (:block/page %))))
        edit-pages (map #(:db/id (:block/page %)) edit-blocks)
        other-pages (->> (d/datoms current-db :aevt :block/file)
                         (map :e)
                         (remove (set (concat hub-ids edit-pages))))
        specs (->> (concat
                    (map (fn [id] [[::react/refs id] (react-ids-query :block/refs) id]) hub-ids)
                    (map (fn [id] [[::react/page-blocks id] (react-ids-query :block/page) id]) hub-ids)
                    (map (fn [id] [[::react/page-blocks id] (react-ids-query :block/page) id])
                         (interleave (take 15 edit-pages) (take 15 other-pages)))
                    (map (fn [id] [[::react/page-blocks id] (react-ids-query :block/page) id])
                         (drop 15 other-pages)))
                   (take react-query-count))
        *fires (atom 0)
        *spurious (atom 0)]
    (doseq [[k query input] specs]
      (let [result-atom (react/q repo k {:use-cache? false :transform-fn set} query input)]
        (add-watch result-atom ::bench
                   (fn [_ _ old new]
                     (swap! *fires inc)
                     (when (= old new) (swap! *spurious inc))))))
    (when (seq edit-blocks)
      (let [blocks (vec edit-blocks)
            conn (conn/get-db repo false)
            tx! (fn [i]
                  (let [block (nth blocks (mod i (count blocks)))
                        tx-report (d/transact! conn
                                               [[:db/add (:db/id block) :block/content
                                                 (str (:block/content block) " bench-edit-" i)]]
                                               {:bench? true})
                        t0 (now)]
                    (react/refresh! repo tx-report)
                    (- (now) t0)))]
        (dotimes [i warmup] (tx! i))
        (reset! *fires 0)
        (reset! *spurious 0)
        (let [samples (mapv #(tx! (+ warmup %)) (range react-tx-count))]
          (add-metric! "react/refresh"
                       (merge {:unit "ms" :iterations react-tx-count}
                              (summarize samples)
                              (memory)
                              {:registeredQueries (count specs)})))
        (add-metric! "react/unchanged-watch-fires" (count-metric @*spurious))
        (add-metric! "react/watch-fires" (count-metric @*fires))))
    (react/clear-query-state!)))

;; -----------------------------------------------------------------------------
;; react-custom: refresh cost of :custom (advanced/DSL) queries per edit
;; -----------------------------------------------------------------------------

(defn- scheduled-journal-title
  "Journal title for the median scheduled/deadline day in the graph, so the
  scheduled-and-deadlines query has results regardless of wall-clock date."
  [current-db]
  (let [days (->> (concat (d/datoms current-db :aevt :block/scheduled)
                          (d/datoms current-db :aevt :block/deadline))
                  (keep :v)
                  (filter number?)
                  sort
                  vec)]
    (when (seq days)
      (date/journal-name (tf/parse (tf/formatter "yyyyMMdd")
                                   (str (nth days (quot (count days) 2))))))))

(defn- register-custom-queries!
  "Registers the advanced queries a typical journal/page view shows."
  [{:keys [hub tag]} current-db]
  (doseq [q (cond-> ["(task TODO DOING)"
                     "(between -7d today)"
                     "(and (task TODO) (priority A))"]
              hub (conj (str "[[" hub "]]"))
              tag (conj (str "(page-tags " tag ")")))]
    (query-dsl/query repo q))

  (when-let [title (scheduled-journal-title current-db)]
    (model/get-date-scheduled-or-deadlines title)))

(defn- custom-query-keys
  []
  (filter #(= :custom (second %)) (keys @react/query-state)))

(defn- instrument-executions!
  "Wraps each registered :custom query's transform-fn to count re-executions
  done by react/refresh!. Works across react.cljs versions because every
  execute path applies the cached :transform-fn."
  [*executions]
  (swap! react/query-state
         (fn [m]
           (reduce (fn [m k]
                     (update-in m [k :transform-fn]
                                (fn [f]
                                  (let [f (or f identity)]
                                    (fn [r] (swap! *executions inc) (f r))))))
                   m
                   (custom-query-keys)))))

(defn- displayed-eids
  []
  (into #{}
        (comp (map #(some-> (get-in @react/query-state [% :result]) deref))
              (mapcat #(tree-seq coll? seq %))
              (keep #(when (map? %) (:db/id %))))
        (custom-query-keys)))

(defn- measure-custom-refresh!
  "Runs react-custom-tx-count txs built by (tx-data-fn i) through
  react/refresh!, executing :custom queries inline (as when editing inside a
  query). Records ms per refresh and total query re-executions."
  [metric-name {:keys [warmup]} tx-data-fn *executions]
  (let [conn (conn/get-db repo false)
        tx! (fn [i]
              (let [tx-report (d/transact! conn (tx-data-fn i) {:bench? true})
                    t0 (now)]
                (react/refresh! repo tx-report)
                (- (now) t0)))]
    (with-redefs [state/edit-in-query-or-refs-component (constantly {:custom-query? true})]
      (dotimes [i warmup] (tx! i))
      (reset! *executions 0)
      (let [samples (mapv #(tx! (+ warmup %)) (range react-custom-tx-count))]
        (add-metric! (str "react-custom/" metric-name)
                     (merge {:unit "ms" :iterations react-custom-tx-count}
                            (summarize samples)
                            (memory)
                            {:registeredCustomQueries (count (custom-query-keys))}))
        (add-metric! (str "react-custom/" metric-name "-executions")
                     (count-metric @*executions))))))

(defn- run-react-custom-refresh!
  [opts target]
  (react/clear-query-state!)
  (let [current-db (conn/get-db repo)
        _ (register-custom-queries! target current-db)
        *executions (atom 0)
        _ (instrument-executions! *executions)
        shown (displayed-eids)
        ;; Plain blocks: no task/schedule/refs and not displayed by any query
        plain (->> (d/datoms current-db :aevt :block/content)
                   (map :e)
                   (remove shown)
                   (map #(d/entity current-db %))
                   (remove #(or (:block/marker %) (:block/scheduled %) (:block/deadline %)
                                (seq (:block/refs %)) (:block/name %)))
                   (take react-custom-tx-count)
                   vec)
        ;; TODO blocks shown by the task query (displayed + marker-filtered)
        todos (->> (d/datoms current-db :avet :block/marker "TODO")
                   (map :e)
                   (filter shown)
                   (take react-custom-tx-count)
                   (map #(d/entity current-db %))
                   vec)
        content-edit (fn [blocks]
                       (fn [i]
                         (let [b (nth blocks (mod i (count blocks)))]
                           [[:db/add (:db/id b) :block/content
                             (str (:block/content (d/entity (conn/get-db repo) (:db/id b))) " e" i)]])))]
    (when (seq plain)
      (measure-custom-refresh! "content-edit-unrelated" opts (content-edit plain) *executions))
    (when (seq todos)
      (measure-custom-refresh! "content-edit-displayed" opts (content-edit todos) *executions)
      ;; Toggle TODO <-> DOING: both stay in (task TODO DOING), membership of
      ;; (and (task TODO) ...) changes
      (measure-custom-refresh! "marker-edit" opts
                               (fn [i]
                                 (let [b (nth todos (mod (quot i 2) (count todos)))]
                                   [[:db/add (:db/id b) :block/marker (if (even? i) "DOING" "TODO")]]))
                               *executions)))
  (react/clear-query-state!))

(defn- run-react-custom-navigation!
  "Simulates visiting many pages without unmounting via query-components:
  each visit registers a linked-references query. Reports how large
  query-state grows."
  [_opts _target]
  (react/clear-query-state!)
  (let [current-db (conn/get-db repo)
        pages (->> (d/datoms current-db :aevt :block/file)
                   (map #(:block/name (d/entity current-db (:e %))))
                   (remove nil?)
                   (take react-custom-nav-pages)
                   vec)]
    (doseq [page pages]
      (model/get-page-referenced-blocks repo page nil))
    (add-metric! "react-custom/query-state-after-navigation"
                 (merge (count-metric (count @react/query-state))
                        {:pagesVisited (count pages)}
                        (memory))))
  (react/clear-query-state!))

(defn- run-react-custom!
  [opts target]
  (run-react-custom-refresh! opts target)
  (run-react-custom-navigation! opts target))

;; -----------------------------------------------------------------------------
;; properties: property-key / property-value / template autocomplete lookups
;; -----------------------------------------------------------------------------

(defn- add-bench-templates!
  "Fixtures contain no `template::` blocks, so add a few (one per page) to give
  the template lookups something to return. Mutates the db: this suite runs last."
  [current-db]
  (let [pages (->> (d/datoms current-db :aevt :block/file)
                   (map :e)
                   (take property-template-count))]
    (d/transact! (conn/get-db repo false)
                 (map-indexed
                  (fn [i page]
                    (let [t (str "bench-template-" i)]
                      {:block/uuid (random-uuid)
                       :block/page page
                       :block/parent page
                       :block/left page
                       :block/format :markdown
                       :block/content (str "template:: " t "\nstatus:: active")
                       :block/properties {:template t :status "active"}
                       :block/properties-text-values {:template t :status "active"}}))
                  pages)
                 {:bench? true})
    (str "bench-template-" (quot (count pages) 2))))

(defn- run-properties!
  "Times the lookups behind property/template autocomplete and the Query
  Builder (model/get-all-properties, get-property-values, get-all-templates,
  get-template-by-name). Implementation-agnostic: valid for the full-scan
  Datalog versions and for cached/indexed ones (T2-03)."
  [opts _target]
  (let [template-name (add-bench-templates! (conn/get-db repo))
        c (conn/get-db repo false)
        lookups [["properties/get-all-properties" #(model/get-all-properties)]
                 ["properties/get-property-values" #(model/get-property-values :status)]
                 ["properties/get-all-templates" #(model/get-all-templates)]
                 ["properties/get-template-by-name"
                  #(some-> (model/get-template-by-name template-name) vector)]]]
    ;; Cold: first call after the conn's db is swapped without a tx (as on
    ;; graph restore), so any lazily-built cache is rebuilt inside the timing.
    (let [*n (atom nil)
          m (measure (heavy opts) (fn []
                                    (conn/reset-conn! c @c)
                                    (reset! *n (count (model/get-all-properties)))))]
      (add-metric! "properties/get-all-properties-cold" (assoc m :resultCount @*n)))
    ;; Warm: repeated keystrokes with no edits in between
    (doseq [[metric-name f] lookups]
      (let [*n (atom nil)
            m (measure opts #(reset! *n (count (f))))]
        (add-metric! metric-name (assoc m :resultCount @*n))))
    ;; Edit then lookup: one property edit (as when typing a value) followed by
    ;; value autocomplete, i.e. tx cost + any cache maintenance + lookup
    (let [blocks (->> (d/datoms (conn/get-db repo) :aevt :block/properties)
                      (filter #(contains? (:v %) :rating))
                      (map :e)
                      (take 50)
                      vec)
          *i (atom 0)
          *n (atom nil)]
      (when (seq blocks)
        (let [m (measure opts
                         (fn []
                           (let [i (swap! *i inc)
                                 eid (nth blocks (mod i (count blocks)))
                                 props (:block/properties (d/entity @c eid))
                                 text (:block/properties-text-values (d/entity @c eid))
                                 v (str (inc (mod i 5)))]
                             (d/transact! c [{:db/id eid
                                              :block/properties (assoc props :rating v)
                                              :block/properties-text-values (assoc text :rating v)}]
                                          {:bench? true})
                             (reset! *n (count (model/get-property-values :rating))))))]
          (add-metric! "properties/edit-then-get-property-values"
                       (assoc m :resultCount @*n)))))))

;; -----------------------------------------------------------------------------
;; namespaces: namespace hierarchy routes & rename partition lookups
;; -----------------------------------------------------------------------------

(defn- namespace-route-queries
  "Nonexistent page names a user could navigate to under the fixture's
  `ns-NN/sub-NN/leaf-NNNNN` pages: single-segment tails (\"leaf-00001\"),
  multi-segment tails (\"sub-01/leaf-00001\") and misses, all sanitized."
  [current-db]
  (let [ns-names (->> (d/datoms current-db :aevt :block/name)
                      (map :v)
                      (filter #(>= (count (string/split % #"/")) 3))
                      (take (quot namespace-route-lookups 3))
                      vec)
        tails (mapcat (fn [n]
                        (let [segs (string/split n #"/")]
                          [(last segs) (string/join "/" (take-last 2 segs))]))
                      ns-names)
        misses (map #(str "bench-missing-leaf-" %) (range))]
    (->> (concat tails misses)
         (remove #(d/entity current-db [:block/name %]))
         (take namespace-route-lookups)
         vec)))

(defn- run-namespaces!
  "Times model/get-page-namespace-routes (hierarchy on a nonexistent page) and
  model/get-pages-by-name-partition (page rename). Implementation-agnostic:
  valid for the full :block/name scan and for indexed versions (T2-04)."
  [opts _target]
  (let [c (conn/get-db repo false)
        queries (namespace-route-queries @c)
        q (first queries)
        routes-count (fn [] (->> queries
                                 (map #(count (model/get-page-namespace-routes repo %)))
                                 (apply +)))]
    (when (seq queries)
      ;; Cold: first lookup after the conn's db is swapped without a tx (as on
      ;; graph restore), so any lazily-built index is rebuilt inside the timing.
      (let [*n (atom nil)
            m (measure (heavy opts) (fn []
                                      (conn/reset-conn! c @c)
                                      (reset! *n (count (model/get-page-namespace-routes repo q)))))]
        (add-metric! "namespaces/get-page-namespace-routes-cold" (assoc m :resultCount @*n)))
      ;; Warm: a batch of hierarchy lookups with no edits in between
      (let [*n (atom nil)
            m (measure opts #(reset! *n (routes-count)))]
        (add-metric! "namespaces/get-page-namespace-routes"
                     (assoc m :resultCount @*n :lookups (count queries))))
      ;; Edit then lookup: rename one namespaced page, then a hierarchy lookup,
      ;; i.e. tx cost + any index maintenance + lookup
      (let [eid (->> (d/datoms @c :aevt :block/name)
                     (filter #(string/includes? (:v %) "/"))
                     first
                     :e)
            *i (atom 0)
            *n (atom nil)
            m (measure opts
                       (fn []
                         (let [i (swap! *i inc)
                               new-name (str "bench-ns-" i "/" q)]
                           (d/transact! c [{:db/id eid
                                            :block/name new-name
                                            :block/original-name new-name}]
                                        {:bench? true})
                           (reset! *n (count (model/get-page-namespace-routes repo q))))))]
        (add-metric! "namespaces/rename-then-get-page-namespace-routes"
                     (assoc m :resultCount @*n))))
    ;; Page rename: the two partition lookups handler/page.cljs makes for
    ;; renaming a namespace root (\"[[old]]\" and \"[[old/\" substrings)
    (when-let [root (->> (d/datoms @c :aevt :block/name)
                         (map :v)
                         (filter #(string/includes? % "/"))
                         first)]
      (let [old (first (string/split root #"/"))
            *n (atom nil)
            m (measure opts
                       (fn []
                         (reset! *n (+ (count (model/get-pages-by-name-partition repo (str "[[" old "]]")))
                                       (count (model/get-pages-by-name-partition repo (str "[[" old "/")))))))]
        (add-metric! "namespaces/get-pages-by-name-partition"
                     (assoc m :resultCount @*n))))))

;; =============================================================================
;; Output
;; =============================================================================

(defn- git
  [& args]
  (try
    (-> (child-process/execSync (str "git " (string/join " " args))
                                #js {:encoding "utf8" :stdio #js ["ignore" "pipe" "ignore"]})
        str
        string/trim
        not-empty)
    (catch :default _ nil)))

(defn build-report
  [{:keys [profile suite]} metrics]
  (let [ms #js {}]
    (doseq [[k v] metrics]
      (aset ms k (clj->js v)))
    #js {:schemaVersion schema-version
         :timestamp (.toISOString (js/Date.))
         :commit (git "rev-parse" "--short" "HEAD")
         :branch (git "rev-parse" "--abbrev-ref" "HEAD")
         :runner "node"
         :profile profile
         :nodeVersion (.-version js/process)
         :suite suite
         :metrics ms}))

(defn- fmt [x] (if (number? x) (str x) "-"))

(defn- print-summary!
  [metrics]
  (let [width (apply max 20 (map (comp count first) metrics))
        pad (fn [s n] (.padEnd (str s) n))
        lpad (fn [s n] (.padStart (str s) n))]
    (println)
    (println (str (pad "metric" width) (lpad "p50" 10) (lpad "p95" 10) (lpad "max" 10) (lpad "heapMB" 10) "  value"))
    (println (apply str (repeat (+ width 47) "-")))
    (doseq [[k {:keys [unit p50 p95 max heapUsedMb value]}] metrics]
      (println (str (pad k width)
                    (lpad (fmt p50) 10) (lpad (fmt p95) 10) (lpad (fmt max) 10)
                    (lpad (fmt heapUsedMb) 10)
                    (if (= unit "count") (str "  " value) ""))))))

;; =============================================================================
;; Main
;; =============================================================================

(defn- targets
  "Known page names to benchmark against, from the BENCH-01 manifest when
  available, else discovered from the db."
  [manifest files]
  (let [hubs (->> (or (seq (:hubPageNames manifest))
                      (when (page-id "hub-0") (map #(str "hub-" %) (range 10))))
                  (filter page-id)
                  vec)
        ;; Most-used page tag, so (page-tags ...) has results to return
        tag (some->> (d/datoms (conn/get-db repo) :aevt :block/tags)
                     (map :v)
                     frequencies
                     (sort-by (juxt (comp - val) key))
                     ffirst
                     (d/entity (conn/get-db repo))
                     :block/name)
        file-path (or (some #(when (= (:file/path %) (str "pages/" (first hubs) ".md")) (:file/path %)) files)
                      (some #(when (re-find #"^pages/" (:file/path %)) (:file/path %)) files))]
    {:hubs hubs
     :hub (first hubs)
     :hub-2 (second hubs)
     :tag tag
     :file-path file-path}))

(defn run!*
  [{:keys [suite out] :as opts}]
  (let [{:keys [dir manifest profile]} (resolve-graph opts)
        selected (if (= suite "all") (set suites) #{suite})
        _ (println (str "bench: profile=" profile " suite=" suite " graph=" dir))
        files (read-graph-files dir)
        _ (when (empty? files) (throw (ex-info (str "No graph files found in " dir) {})))
        _ (println (str "bench: ingesting " (count files) " files..."))
        elapsed (run-ingest! files (contains? selected "ingest"))
        _ (println (str "bench: ingest done in " (round2 elapsed) " ms"))
        target (targets manifest files)]
    (when-not (:hub target)
      (println "bench: no hub-N pages in this graph; hub-dependent benchmarks are skipped"))
    (doseq [s suites
            :when (and (contains? selected s) (not= s "ingest"))]
      (println (str "bench: running suite " s "..."))
      (case s
        "persist" (run-persist! opts)
        "queries" (run-queries! opts target)
        "graph" (run-graph! opts target)
        "diffs" (run-diffs! opts files)
        "react" (run-react! opts target)
        "react-custom" (run-react-custom! opts target)
        "properties" (run-properties! opts target)
        "namespaces" (run-namespaces! opts target)))
    (let [metrics @*metrics
          report (build-report {:profile profile :suite suite} metrics)]
      (print-summary! metrics)
      (when out
        (let [out-path (node-path/resolve out)]
          (fs-node/mkdirSync (node-path/dirname out-path) #js {:recursive true})
          (fs-node/writeFileSync out-path (str (js/JSON.stringify report nil 2) "\n"))
          (println (str "\nbench: wrote " out-path))))
      (when-not (fn? (.-gc js/global))
        (println "bench: WARNING: run with node --expose-gc for stable heapUsedMb/rssMb"))
      report)))

(defn- exit!
  "Exits once stdout has flushed. Explicit exit is needed because loaded
  frontend namespaces leave handles open that keep Node alive."
  [code]
  (.write js/process.stdout "" #(js/process.exit code)))

(defn main
  [& args]
  (try
    (let [opts (parse-args args)]
      (if (:help? opts)
        (println usage)
        (run!* opts))
      (exit! 0))
    (catch :default e
      (binding [*print-fn* *print-err-fn*]
        (println (str "bench: " (or (ex-message e) e)))
        (if (ex-data e)
          (println (str "\n" usage))
          (some-> (.-stack e) println)))
      (exit! 1))))
