(ns propagators.compiler.returned-callable-test
  (:require [clojure.test :refer [deftest is]]
            [propagators.compiler.functional-network-test :as fixture]
            [propagators.compiler.lowering.application :as app]
            [propagators.compiler.main :as main]
            [propagators.compiler.model.closure-value :as closure]
            [propagators.compiler.operators.tms :as tms]
            [propagators.infra.cells.value :as value]
            [propagators.infra.core :as core]
            [propagators.infra.datastructures.tms.core :as support]
            [propagators.infra.message :refer [message]]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]))

(defn- run [source]
  (let [compiled (main/compile-source-with-tms source)
        network (fixture/run compiled)]
    [network (fixture/list-ids network (:cell compiled))]))

(defn- tell [network id update]
  (let [[tasks updated] (core/eval-cell id (message id update) network)]
    (nb/run-propagators updated tasks)))

(defn- result [network id]
  (support/distributed-base-value (net/network-cell-strongest network id)))

(defn- premises [network id]
  (into #{} (map support/support-premise)
        (support/distributed-supports (net/network-cell-content network id))))

(deftest returned-hypothetical-networks-own-their-frames-and-capture-the-selected-factory
  (let [[root [policy service fits a b]]
        (run "(let-cell [policy]
                (define route (network [t] (+ t 1)))
                (define service (policy route))
                (define fits (= (service 2) 4))
                (define policy ((hypo-net 'once) [path] (network [t] (path t))))
                (define policy ((hypo-net 'twice) [path] (network [t] (path (path t)))))
                (list policy service fits (service 2) (service 3)))")
        choose #(tell root (tms/choice-id policy) %)
        once (choose 'once)
        twice (choose 'twice)]
    (doseq [[child label expected] [[once 'once [false 3 4]] [twice 'twice [true 4 5]]]]
      (let [callable (net/network-cell-strongest child service)
            captured (closure/closure-env (app/callable-declaration callable))
            calls (mapv #(app/application-topology-for-result child %) [a b])]
        (is (app/compiler-callable? callable))
        (is (= expected (mapv #(result child %) [fits a b])))
        (doseq [id [service fits a b]]
          (is (= #{[policy label]} (premises child id))))
        (is (= #{service} (set (map :operator-id calls))))
        (is (= #{captured} (set (map :captured-environment-id calls))))
        (is (some #(= captured (:frame-id %)) (app/application-topologies child)))
        (is (every? :frame-id calls))
        (is (= 2 (count (set (map :frame-id calls)))))))
    (is (every? #(value/nothing? (result root %)) [policy service fits a b]))))

(deftest missing-route-waits-and-the-supported-return-stays-live
  (let [[waiting [route step service a b c]]
        (run "(let-cell [route]
                (define factory (network [path] (network [t] (path (path t)))))
                (define policy (premise-closure factory 'twice 1))
                (define service (policy route))
                (define step (network [x] (+ x 1)))
                (list route step service (service 2) (service (premise-input 7 'reading 1))
                      (apply service (list 30))))")
        ready (tell waiting route (result waiting step))
        withdrawn (tell ready service (support/distributed-premise-update :twice 2 false))
        restored (tell withdrawn service (support/distributed-premise-update :twice 3 true))]
    (is (app/compiler-callable? (result waiting service)))
    (is (every? #(value/nothing? (result waiting %)) [a b c]))
    (is (every? #(value/nothing? (result withdrawn %)) [service a b c]))
    (doseq [child [ready restored]]
      (is (= [4 9 32] (mapv #(result child %) [a b c])))
      (is (= [#{:twice} #{:twice :reading} #{:twice}]
             (mapv #(premises child %) [a b c]))))
    (is (= (net/net-graph ready) (net/net-graph withdrawn) (net/net-graph restored)))))

(deftest revising-argument-evidence-does-not-overwrite-the-previous-claim
  (let [[root [reading out]]
        (run "(let-cell [reading]
                (define factory (network [unused] (network [t] t)))
                (define policy (premise-closure factory 'selected 1))
                (define service (policy 0))
                (list reading (service reading)))")
        first-reading (tell root reading (support/distributed-input-update :a 2 :a 1 :sample))
        withdrawn (tell first-reading reading (support/distributed-premise-update :a 2 false))
        next-reading (tell withdrawn reading (support/distributed-input-update :b 7 :b 1 :sample))]
    (is (= 2 (result first-reading out)))
    (is (= #{:selected :a} (premises first-reading out)))
    (is (value/nothing? (result withdrawn out)))
    (is (= 7 (result next-reading out)))
    (is (= #{:selected :b} (premises next-reading out)))))

(deftest a-different-closure-cannot-claim-a-retained-frames-result
  (let [[root [a b service out]]
        (run "(let-cell [service]
                (define a (network [n] (+ n 1)))
                (define b (network [n] (+ n 2)))
                (list a b service (service 2)))")
        use-closure (fn [world id label]
                      (tell world service
                            (support/distributed-input-update label (result root id)
                                                              label 1 :sample)))
        selected (use-closure root a :a)
        withdrawn (tell selected service (support/distributed-premise-update :a 2 false))]
    (is (= 3 (result selected out)))
    (is (value/nothing? (result withdrawn out)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot replace the callable"
                          (use-closure withdrawn b :b)))
    (is (= 4 (result (use-closure root b :b) out)))))

(deftest a-supported-callable-can-return-another-network-or-a-primitive
  (let [[network [sum total]]
        (run "(let []
                (define make (network [n] (network [m] (network [x] (+ n (+ m x))))))
                (define policy (premise-closure make 'selected 1))
                (define add2 (policy 2))
                (define add5 (add2 3))
                (define pass (network [f] f))
                (define keep (premise-closure pass 'primitive 1))
                (define plus (keep +))
                (list (add5 10) (plus 10 5)))")]
    (is (= [15 15] (mapv #(result network %) [sum total])))
    (is (= [#{:selected} #{:primitive}] (mapv #(premises network %) [sum total])))))

(deftest a-returned-closure-projects-support-back-to-defined-inputs
  (let [[network [service output]]
        (run "(let-cell [output]
                (define factory (network [n] (network [target] (define target n) target)))
                (define policy (premise-closure factory 'choice 1))
                (define service (policy 5))
                (service output)
                (list service output))")
        withdrawn (tell network service (support/distributed-premise-update :choice 2 false))]
    (is (= 5 (result network output)))
    (is (= #{:choice} (premises network output)))
    (is (value/nothing? (result withdrawn output)))))

(deftest separate-factory-calls-capture-different-routes-and-leave-unused-branches-lazy
  (let [[network [a b]]
        (run "(let []
                (define factory
                  (network [path] (network [t] (if true (path (path t)) (/ 1 0)))))
                (define policy (premise-closure factory 'twice 1))
                (define first-route (policy (network [x] (+ x 1))))
                (define second-route (policy (network [x] (* x 2))))
                (list (first-route 4) (second-route 4)))")
        capture #(:captured-environment-id (app/application-topology-for-result network %))]
    (is (= [6 16] (mapv #(result network %) [a b])))
    (is (not= (capture a) (capture b)))))

(deftest a-returned-identity-preserves-independent-claims-and-reversible-conflicts
  (let [[root [reading out]]
        (run "(let-cell [reading]
                (define factory (network [unused] (network [x] x)))
                (define service ((premise-closure factory 'policy 1) 0))
                (list reading (service reading)))")
        put (fn [n p v] (tell n reading (support/distributed-input-update p v p 1 :sample)))
        withdraw (fn [n p] (tell n reading (support/distributed-premise-update p 2 false)))
        first-value (put root :a 2)
        equal (put first-value :b 2)
        both (put first-value :b 3)
        only-b (withdraw both :a)
        only-a (withdraw both :b)]
    (is (= 2 (result equal out)))
    (is (= #{:policy :b} (premises (withdraw equal :a) out)))
    (is (value/contradiction? (result both out)))
    (is (= [3 2] (mapv #(result % out) [only-b only-a])))
    (is (= [#{:policy :b} #{:policy :a}] (mapv #(premises % out) [only-b only-a])))))
