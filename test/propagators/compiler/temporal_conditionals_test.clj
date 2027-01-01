(ns propagators.compiler.temporal-conditionals-test
  (:require [clojure.test :refer [deftest is]]
            [propagators.compiler.cps-core :as compiler]
            [propagators.compiler.functional-network-test :as fixture]
            [propagators.infra.core :as core]
            [propagators.infra.datastructures.event :as event]
            [propagators.infra.message :refer [message]]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]))

(defn- publish [n [id revision v]]
  (let [[tasks updated] (core/eval-cell id (message id (event/active-event id id revision v)) n)]
    (nb/run-propagators updated tasks)))

(defn- latest [n id]
  (event/active-facts (net/network-cell-content n id)))

(deftest either-input-can-change-a-lazy-condition-without-disconnecting-the-branch
  (let [compiled (compiler/compile-source
                  "(let-cell [a b]
                     (list a b (if (< a b) b a)
                           (cond [(< a b) 10 (= a b) 15 else 20])))")
        n (fixture/run compiled)
        [a b largest band] (fixture/list-ids n (:cell compiled))
        runs (drop 2 (reductions publish n [[a 1 2] [b 1 5] [a 2 8] [b 2 8] [b 3 9]
                                           [b 4 7] [a 3 3]]))]
    (doseq [[id expected] [[largest [5 8 8 9 8 7]] [band [10 20 15 10 20 10]]]]
      (let [facts (mapv #(latest % id) runs)]
        (is (every? #(= 1 (count %)) facts))
        (is (= expected (mapv (comp event/event-value first) facts)))
        (is (= #{[a 3] [b 4]}
               (set (map (juxt :source :timestamp) (event/fact-evidence (ffirst (rseq facts)))))))))))

(deftest a-deselected-branch-cannot-publish-a-new-value
  (let [compiled (compiler/compile-source "(let-cell [on x] (list on x (if on x 0)))")
        n (fixture/run compiled)
        [on x result] (fixture/list-ids n (:cell compiled))
        runs (drop 2 (reductions publish n [[x 1 3] [on 1 true] [on 2 false]
                                           [x 2 9] [on 3 true]]))]
    (is (= (mapv #(mapv event/event-value (latest % result)) runs)
           [[3] [0] [0] [9]]))))
