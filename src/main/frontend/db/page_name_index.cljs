(ns frontend.db.page-name-index
  "Lazily built, incrementally maintained per-repo index over namespaced
  `:block/name` values (names containing \"/\").

  - `:suffix->eids`  every tail after a \"/\": \"a/b/c\" -> \"b/c\", \"c\".
    `(string/ends-with? name (str \"/\" x))` <=> x is one of these tails.

  The index is derived data only. It is built on first use, kept up to date by a
  `d/listen!` callback, and rebuilt whenever the conn's db no longer matches the
  db value it was last synced with (e.g. after `reset-conn!`)."
  (:require [clojure.string :as string]
            [datascript.core :as d]))

;; {repo-key {:conn conn :db db :suffix->eids {}}}
(defonce ^:private *indexes (atom {}))

(defn- name-suffixes
  "Every tail after a \"/\" in `page-name`: \"a/b/c\" -> [\"b/c\" \"c\"]."
  [page-name]
  (loop [i (.indexOf page-name "/") acc (transient [])]
    (if (neg? i)
      (persistent! acc)
      (recur (.indexOf page-name "/" (inc i))
             (conj! acc (subs page-name (inc i)))))))

(defn- update-index-keys
  [m ks f eid]
  (reduce (fn [m k]
            (let [s (f (get m k #{}) eid)]
              (if (seq s) (assoc m k s) (dissoc m k))))
          m ks))

(defn- apply-name
  [index page-name eid added?]
  (if (string? page-name)
    (update index :suffix->eids update-index-keys (name-suffixes page-name)
            (if added? conj disj) eid)
    index))

(defn- build
  [conn db]
  (reduce (fn [index datom]
            (let [v (:v datom)]
              (if (string/includes? v "/")
                (apply-name index v (:e datom) true)
                index)))
          {:conn conn :db db :suffix->eids {}}
          (d/datoms db :aevt :block/name)))

(defn- listener
  [repo-key conn]
  (fn [{:keys [db-before db-after tx-data]}]
    ;; Skip work when the index has not been lazily initialized (cold import).
    (when-let [index (get @*indexes repo-key)]
      (if-not (and (identical? (:conn index) conn)
                   (identical? (:db index) db-before))
        ;; Out of sync (conn replaced or reset out-of-band): drop, rebuild lazily.
        (when (identical? (:conn index) conn)
          (swap! *indexes dissoc repo-key))
        (let [index' (reduce (fn [index datom]
                               (if (= :block/name (:a datom))
                                 (apply-name index (:v datom) (:e datom) (:added datom))
                                 index))
                             index
                             tx-data)]
          (swap! *indexes assoc repo-key (assoc index' :db db-after)))))))

(defn get-index
  "Returns the up-to-date index for `conn`, building it on first use."
  [repo-key conn]
  (let [db @conn
        index (get @*indexes repo-key)]
    (if (and index (identical? (:conn index) conn) (identical? (:db index) db))
      index
      (let [index (build conn db)]
        (d/listen! conn ::page-name-index (listener repo-key conn))
        (swap! *indexes assoc repo-key index)
        index))))

(defn suffix-eids
  "Eids of pages whose name ends with (str \"/\" suffix)."
  [repo-key conn suffix]
  (get-in (get-index repo-key conn) [:suffix->eids suffix]))

(defn clear!
  ([] (reset! *indexes {}))
  ([repo-key] (swap! *indexes dissoc repo-key)))

(defn clear-conn!
  [conn]
  (swap! *indexes (fn [m] (into {} (remove (fn [[_ v]] (identical? (:conn v) conn))) m))))
