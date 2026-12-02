(ns frontend.db.conn
  "Contains db connections."
  (:require [clojure.string :as string]
            [frontend.util :as util]
            [frontend.mobile.util :as mobile-util]
            [frontend.state :as state]
            [frontend.config :as config]
            [frontend.util.text :as text-util]
            [frontend.db.page-name-index :as page-name-index]
            [logseq.graph-parser.text :as text]
            [logseq.db :as ldb]
            [logseq.graph-parser.util :as gp-util]))

(defonce conns (atom {}))

(defonce ^{:doc "Derived, in-memory per-repo indexes (see `frontend.db.property-index`).
  Keyed by `datascript-db` name; each value holds the `:conn` it was built for.
  Lives here so conn lifecycle fns can invalidate it without a circular require."}
  property-indexes (atom {}))

(defn clear-property-index!
  "Drop the derived property/template index for `db-name` (or for every entry
  built on `conn` when given a conn)."
  [{:keys [db-name conn]}]
  (swap! property-indexes
         (fn [m]
           (cond
             db-name (dissoc m db-name)
             conn (into {} (remove (fn [[_ v]] (identical? conn (:conn v)))) m)
             :else m))))

(defn get-repo-path
  [url]
  (when url
    (if (util/starts-with? url "http")
      (->> (take-last 2 (string/split url #"/"))
           util/string-join-path)
      url)))

(defn get-repo-name
  [repo-url]
  (cond
    (mobile-util/native-platform?)
    (text-util/get-graph-name-from-path repo-url)

    (config/local-db? repo-url)
    (config/get-local-dir repo-url)

    :else
    (get-repo-path repo-url)))

(defn get-short-repo-name
  "repo-name: from get-repo-name. Dir/Name => Name"
  [repo-name]
  (cond
    (util/electron?)
    (text/get-file-basename repo-name)

    (mobile-util/native-platform?)
    (gp-util/safe-decode-uri-component (text/get-file-basename repo-name))

    :else
    repo-name))

(defn datascript-db
  [repo]
  (when repo
    (let [path (get-repo-path repo)]
      (str (if (util/electron?) "" config/idb-db-prefix)
           path))))

(defn get-db
  ([]
   (get-db (state/get-current-repo) true))
  ([repo-or-deref?]
   (if (boolean? repo-or-deref?)
     (get-db (state/get-current-repo) repo-or-deref?)
     (get-db repo-or-deref? true)))
  ([repo deref?]
   (let [repo (if repo repo (state/get-current-repo))]
     (when-let [conn (get @conns (datascript-db repo))]
       (if deref?
         @conn
         conn)))))

(defn reset-conn! [conn db]
  (page-name-index/clear-conn! conn)
  (clear-property-index! {:conn conn})
  (reset! conn db))

(defn remove-conn!
  [repo]
  (page-name-index/clear! (datascript-db repo))
  (clear-property-index! {:db-name (datascript-db repo)})
  (swap! conns dissoc (datascript-db repo)))

(defn start!
  ([repo]
   (start! repo {}))
  ([repo {:keys [listen-handler]}]
   (let [db-name (datascript-db repo)
         db-conn (ldb/start-conn)]
     (swap! conns assoc db-name db-conn)
     (when listen-handler
       (listen-handler repo)))))

(defn destroy-all!
  []
  (page-name-index/clear!)
  (reset! property-indexes {})
  (reset! conns {}))
