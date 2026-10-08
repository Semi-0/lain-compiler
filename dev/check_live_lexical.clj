(ns live-lexical-verification
  "Run compiler or selected integration suites with an independent limit per var."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as test]))

(def maximum-test-ms 3000)

(defn test-namespaces []
  (->> (file-seq (io/file "test"))
       (filter #(and (.isFile %) (str/ends-with? (.getName %) "_test.clj")))
       (map #(-> (.getPath %) (subs 5)
                 (str/replace #"\.clj$" "")
                 (str/replace "_" "-") (str/replace "/" ".") symbol))
       sort vec))

(defn check-var [v]
  (let [counts (ref test/*initial-report-counters*)
        started-at (java.util.Date.)
        started (System/nanoTime)
        execution (future (binding [test/*report-counters* counts]
                            (test/test-vars [v])))
        completed (deref execution maximum-test-ms ::timeout)
        elapsed (/ (- (System/nanoTime) started) 1e6)
        result {:namespace (ns-name (:ns (meta v))) :test (:name (meta v))
                :started-at started-at :finished-at (java.util.Date.)
                :duration-ms elapsed :counts @counts
                :timeout (or (= ::timeout completed) (> elapsed maximum-test-ms))}]
    (prn result)
    (flush)
    (if (:timeout result)
      (do (future-cancel execution) (System/exit 2))
      result)))

(defn summary [results]
  {:counts (reduce #(merge-with + %1 (:counts %2)) {} results)
   :maximum-ms (apply max (map :duration-ms results))})

(let [namespaces (if (seq *command-line-args*)
                   (mapv symbol *command-line-args*)
                   (test-namespaces))]
  (doseq [namespace namespaces] (require namespace))
  (let [results (mapv check-var
                     (mapcat (fn [namespace]
                               (->> (ns-interns namespace) vals
                                    (filter (comp :test meta))
                                    (sort-by (comp str :name meta))))
                             namespaces))]
    (doseq [namespace namespaces]
      (prn {:suite namespace
            :summary (summary (filter #(= namespace (:namespace %)) results))}))
    (prn {:summary (summary results)})
    (shutdown-agents)
    (System/exit (if (some #(pos? (+ (:fail (:counts %)) (:error (:counts %)))) results)
                   1 0))))
