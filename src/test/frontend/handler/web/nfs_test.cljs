(ns frontend.handler.web.nfs-test
  (:require [cljs.test :refer [deftest is testing]]
            [frontend.handler.web.nfs :as nfs-handler]))

(def ^:private compute-diffs #'nfs-handler/compute-diffs)

(defn- quiet-compute-diffs
  [old-files new-files]
  (binding [*print-fn* (fn [& _])
            *print-newline* false]
    (compute-diffs old-files new-files)))

(deftest compute-diffs-test
  (let [old-files [{:file/path "pages/a.md" :file/content "a" :file/last-modified-at 1}
                   {:file/path "pages/b.md" :file/content "b" :file/last-modified-at 1}
                   {:file/path "pages/c.md" :file/content "c" :file/last-modified-at 1}
                   {:file/path "pages/d.md" :file/content "d" :file/last-modified-at 1}]
        new-files [;; unchanged
                   {:file/path "pages/a.md" :file/content "a" :file/last-modified-at 1 :file/file :handle}
                   ;; only mtime changed => not modified
                   {:file/path "pages/b.md" :file/content "b" :file/last-modified-at 2}
                   ;; content changed => modified
                   {:file/path "pages/c.md" :file/content "c2" :file/last-modified-at 2}
                   ;; added
                   {:file/path "pages/e.md" :file/content "e" :file/last-modified-at 3}]]
    (is (= {:added #{"pages/e.md"}
            :modified #{"pages/c.md"}
            :deleted #{"pages/d.md"}}
           (quiet-compute-diffs old-files new-files)))

    (testing "nil / empty inputs"
      (is (= {:added #{} :modified #{} :deleted #{}}
             (quiet-compute-diffs nil nil)))
      (is (= {:added #{"pages/a.md" "pages/b.md" "pages/c.md" "pages/d.md"} :modified #{} :deleted #{}}
             (quiet-compute-diffs [] old-files)))
      (is (= {:added #{} :modified #{} :deleted #{"pages/a.md" "pages/b.md" "pages/c.md" "pages/d.md"}}
             (quiet-compute-diffs old-files nil))))))

(deftest compute-diffs-is-linear-test
  (let [n 20000
        old-files (mapv (fn [i] {:file/path (str "pages/p" i ".md")
                                 :file/content (str "content " i)
                                 :file/last-modified-at i})
                        (range n))
        new-files (into []
                        (comp (remove #(contains? #{"pages/p0.md" "pages/p1.md"} (:file/path %)))
                              (map #(if (= "pages/p2.md" (:file/path %))
                                      (assoc % :file/content "changed")
                                      %)))
                        (conj old-files {:file/path "pages/new.md" :file/content "new"}))
        start (js/Date.now)
        result (quiet-compute-diffs old-files new-files)
        elapsed (- (js/Date.now) start)]
    (is (= {:added #{"pages/new.md"}
            :modified #{"pages/p2.md"}
            :deleted #{"pages/p0.md" "pages/p1.md"}}
           result))
    ;; The previous O(N^2) implementation needed ~200M comparisons here
    (is (< elapsed 2000) (str "compute-diffs on " n " files took " elapsed "ms"))))
