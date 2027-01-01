(ns propagators.compiler.strict-primitive-test
  (:require [clojure.test :refer [deftest is]]
            [propagators.compiler.compiler.basis :as basis]
            [propagators.compiler.cps-core :as compiler]
            [propagators.compiler.functional-network-test :as fixture]
            [propagators.compiler.operators.tms :as selector]
            [propagators.infra.cells.value :as value]
            [propagators.infra.core :as core]
            [propagators.infra.datastructures.event :as event]
            [propagators.infra.datastructures.tms.core :as tms]
            [propagators.infra.message :refer [message]]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]))

(defn- example [source]
  (let [compiled (compiler/compile-source source)
        n (fixture/run compiled)]
    [n (fixture/list-ids n (:cell compiled))]))

(defn- publish [n id content]
  (let [[tasks updated] (core/eval-cell id (message id content) n)]
    (nb/run-propagators updated tasks)))

(defn- strongest [n id]
  (tms/distributed-base-value (net/network-cell-strongest n id)))

(defn- premises [n id]
  (into #{} (map tms/support-premise)
        (tms/distributed-supports (net/network-cell-content n id))))

(deftest a-conflict-cannot-leave-stale-arithmetic-in-either-input-order
  (let [[n [x y sum reverse-sum predicate via-argument via-capture intact]]
        (example "(let-cell [x y]
                    (list x y (+ x y) (+ y x) (= (+ x y) 7)
                          ((network [m] (+ 5 m)) x)
                          ((network [m] (+ m x)) 5)
                          ((network [m] 42) x)))")
        outputs [sum reverse-sum predicate via-argument via-capture]
        x-first (publish n x 2)
        complete (publish x-first y 5)
        early (publish x-first x 3)]
    (is (value/nothing? (strongest x-first sum)))
    (is (= [7 7 true 7 7] (mapv #(strongest complete %) outputs)))
    (doseq [conflict [(publish complete x 3) (publish early y 5)]]
      (is (every? value/contradiction? (map #(strongest conflict %) outputs)))
      (is (= 5 (strongest conflict y)))
      (is (= 42 (strongest conflict intact))))))

(deftest a-first-event-can-wait-for-an-ordinary-input
  (let [[n [x y sum]] (example "(let-cell [x y] (list x y (+ x y)))")
        first-reading (event/active-event x x 1 2)
        event-first (publish n x first-reading)]
    (is (value/nothing? (strongest event-first sum)))
    (doseq [ready [(publish event-first y 5) (-> n (publish y 5) (publish x first-reading))]]
      (let [facts (event/active-facts (net/network-cell-content ready sum))
            conflict (publish ready x (event/active-event x x 1 4))]
        (is (= [7] (mapv event/event-value facts)))
        (is (= (event/fact-evidence first-reading) (event/fact-evidence (first facts))))
        (is (value/contradiction? (strongest conflict sum)))
        (is (= (value/contradiction-provenance (strongest conflict x))
               (value/contradiction-provenance (strongest conflict sum))))))))

(deftest a-conflicting-arm-does-not-outlive-its-guard
  (let [[n [x guard selected unused]]
        (example "(let-cell [x guard]
                    (list x guard (if guard (+ x 5) 42) (if guard 42 (+ x 5))))")
        valid (publish n x 2)
        choose (publish valid guard (tms/distributed-input-update :a true :first 1 guard))
        conflict (publish choose x 3)
        withdrawn (publish conflict guard (tms/distributed-premise-update :first 2 false))
        other (publish withdrawn guard (tms/distributed-input-update :b false :second 1 guard))]
    (is (= 7 (strongest choose selected)))
    (is (value/contradiction? (strongest conflict selected)))
    (is (= #{:first} (premises conflict selected)))
    (is (= 42 (strongest conflict unused)))
    (is (every? value/nothing? (map #(strongest withdrawn %) [selected unused])))
    (is (= 42 (strongest other selected)))
    (is (value/contradiction? (strongest other unused)))
    (is (= #{:second} (premises other unused)))))

(deftest a-nested-conflict-follows-the-selected-networks-and-active-premises
  (let [[root [lag f g goal]]
        (example "(let-cell [lag]
                    (define f ((hypo-net 'sensor) [n] (+ n lag)))
                    (define g ((hypo-net 'read) [n] (+ n 0)))
                    (define g ((hypo-net 'ignore) [n] 7))
                    (list lag f g (= (g (f 5)) 7)))")
        branch (fn [label]
                 (-> root
                     (publish (selector/choice-id f) 'sensor)
                     (publish (selector/choice-id g) label)))
        steps [(tms/distributed-input-update :a 2 :east 1 lag)
               (tms/distributed-input-update :b 3 :west 1 lag)
               (tms/distributed-premise-update :east 2 false)
               (tms/distributed-premise-update :east 3 true)
               (tms/distributed-premise-update :west 2 false)]
        run #(reductions (fn [n update] (publish n lag update)) (branch %) steps)
        [waiting valid conflict revised again restored] (run 'read)
        selected #{[f 'sensor] [g 'read]}]
    (is (value/nothing? (strongest waiting goal)))
    (is (true? (strongest valid goal)))
    (doseq [n [conflict again]]
      (is (value/contradiction? (strongest n goal)))
      (is (= (conj selected :east :west) (premises n goal))))
    (is (false? (strongest revised goal)))
    (is (= (conj selected :west) (premises revised goal)))
    (is (true? (strongest restored goal)))
    (is (= (conj selected :east) (premises restored goal)))
    (doseq [n (run 'ignore)]
      (is (true? (strongest n goal)))
      (is (= #{[g 'ignore]} (premises n goal))))
    (is (value/nothing? (strongest root goal)))))

(deftest empty-list-requires-a-known-end
  (doseq [[source expected]
          [["(empty-list? (list))" true]
           ["(empty-list? (list 1))" false]
           ["(empty-list? (cdr (list 1)))" true]
           ["(empty-list? 42)" false]
           ["(let-cell [out] (empty-list? (list) out) out)" true]
           ["(let-cell [tail] (empty-list? (cons 1 tail)))" false]]]
    (let [compiled (compiler/compile-source source)]
      (is (= expected (strongest (fixture/run compiled) (:cell compiled))) source)))
  (let [[n [tail done]] (example "(let-cell [tail]
                                    (list tail (empty-list? (cdr (cons 1 tail)))))")]
    (is (value/nothing? (strongest n done)))
    (is (true? (strongest (publish n tail basis/list-empty-marker) done)))))

(deftest empty-list-follows-supported-tail-changes
  (let [[n [tail done]] (example "(let-cell [tail] (list tail (empty-list? tail)))")
        supported (publish n tail (tms/distributed-input-update :a basis/list-empty-marker :end 1 tail))
        withdrawn (publish supported tail (tms/distributed-premise-update :end 2 false))
        complete (publish n tail (event/active-event tail tail 1 basis/list-empty-marker))
        changed (publish complete tail (event/active-event tail tail 2 42))]
    (is (true? (strongest supported done)))
    (is (= #{:end} (premises supported done)))
    (is (value/nothing? (strongest withdrawn done)))
    (is (true? (event/reading (strongest complete done))))
    (is (false? (event/reading (strongest changed done))))))
