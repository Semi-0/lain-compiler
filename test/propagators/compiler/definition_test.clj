(ns propagators.compiler.definition-test
  (:require [clojure.test :refer [deftest is]]
            [propagators.compiler.cps-core :as compiler]
            [propagators.compiler.functional-network-test :as fixture]
            [propagators.infra.cells.value :as value]
            [propagators.infra.core :as core]
            [propagators.infra.datastructures.event :as event]
            [propagators.infra.datastructures.tms.distributed :as tms]
            [propagators.infra.message :refer [message]]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]))

(defn- bindings-under-test []
  (let [compiled (compiler/compile-source
                  "(let-cell [input]
                     (define lag input)
                     (define copy lag)
                     (define unrelated 7)
                     (list input lag copy unrelated))")
        n (fixture/run compiled)]
    [n (fixture/list-ids n (:cell compiled))]))

(defn- publish [n id content]
  (let [[tasks updated] (core/eval-cell id (message id content) n)]
    (nb/run-propagators updated tasks)))

(deftest definitions-forward-scalar-conflicts-only-to-dependent-readers
  (let [[n [input lag copy unrelated]] (bindings-under-test)
        values (fn [n] (mapv #(net/network-cell-strongest n %) [input lag copy]))
        first-reading (publish n input 2)
        conflict (publish first-reading input 4)]
    (is (every? value/nothing? (values n)))
    (is (= [2 2 2] (values first-reading)))
    (is (every? value/contradiction? (values conflict)))
    (is (= 7 (net/network-cell-strongest conflict unrelated)))))

(deftest definitions-forward-ttms-conflicts-with-their-original-evidence
  (let [[n [input lag copy]] (bindings-under-test)
        send (fn [n [revision v]] (publish n input (event/active-event input input revision v)))
        readings (rest (reductions send n [[1 2] [1 2] [2 3] [0 5] [1 4]]))
        final-content (net/network-cell-content (last readings) input)]
    (is (value/contradiction? final-content))
    (is (seq (value/contradiction-provenance final-content)))
    (doseq [id [input lag copy]]
      (is (= (mapv (fn [v] {[input input] v}) [2 2 3 3])
             (mapv #(event/active-values (net/network-cell-content % id)) (butlast readings))))
      (is (= final-content (net/network-cell-content (last readings) id))))))

(deftest a-retractable-conflict-remains-retractable-through-definitions
  (let [[n [input lag copy]] (bindings-under-test)
        conflict (-> n
                     (publish input (tms/distributed-input-update :a 2 :left 1 input))
                     (publish input (tms/distributed-input-update :b 4 :right 1 input)))
        restored (publish conflict input (tms/distributed-premise-update :right 2 false))]
    (doseq [id [input lag copy]]
      (is (value/contradiction? (net/network-cell-strongest conflict id)))
      (is (= 2 (tms/distributed-base-value (net/network-cell-strongest restored id))))
      (is (= (net/network-cell-content restored input) (net/network-cell-content restored id))))))
