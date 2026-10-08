(ns lazy-runtime-acceptance
  "Opt-in integration check against the sibling runtime's controlled fixture."
  (:require [clojure.test :as test :refer [deftest is]]
            [propagators.runtime.functional-network-effects-test :as fixture]
            [propagators.runtime.boundary.effects :as effects]
            [propagators.infra.network-builder :as nb]))

(deftest lazy-branch-emits-and-executes-only-selected-request-once
  (let [before (count @fixture/executions)
        {:keys [session]} (fixture/compile-session "(if true (emit 7) (emit 99))")
        requests (effects/outbox-effects (:program/net session))]
    (is (= before (count @fixture/executions)))
    (is (= [7] (mapv #(get-in % [:boundary/payload :value]) requests)))
    (let [drained (effects/drain-environment-effects session)
          replayed (effects/drain-environment-effects drained)]
      (is (= [7] (vec (drop before @fixture/executions))))
      (is (= (:environment/effects drained) (:environment/effects replayed))))))

(deftest recursive-effects-do-not-wait-for-an-earlier-list-head
  (let [before (count @fixture/executions)
        {:keys [session compiled]}
        (fixture/compile-session
         "(let-cell [head tail]
            (define visit (network [xs]
              (when xs (emit (car xs)) (visit (cdr xs)) xs)))
            (define xs (cons head (cons 2 tail)))
            (visit xs) head)")
        first-requests (effects/outbox-effects (:program/net session))
        drained (effects/drain-environment-effects session)
        seeded (nb/seed-cell (:program/net drained) (:cell compiled) 3)
        grown (nb/run-propagators seeded (nb/neighbor-propagator-ids seeded (:cell compiled)))
        again (effects/drain-environment-effects (assoc drained :program/net grown))
        replayed (effects/drain-environment-effects again)]
    (is (= [2] (mapv #(get-in % [:boundary/payload :value]) first-requests)))
    (is (= [2 3] (sort (drop before @fixture/executions))))
    (is (= (:environment/effects again) (:environment/effects replayed)))))

(defn check-var [v]
  (let [counts (ref test/*initial-report-counters*)
        started (System/nanoTime)
        execution (future (binding [test/*report-counters* counts]
                            (test/test-vars [v])))
        completed (deref execution 3000 ::timeout)]
    (if (= ::timeout completed)
      (do (future-cancel execution)
          (throw (ex-info "Integration test exceeded three seconds"
                          {:test (:name (meta v))})))
      (let [result {:test (:name (meta v)) :counts @counts
                    :duration-ms (/ (- (System/nanoTime) started) 1e6)}]
        (prn result)
        result))))

(let [results (mapv check-var
                   [#'lazy-branch-emits-and-executes-only-selected-request-once
                    #'recursive-effects-do-not-wait-for-an-earlier-list-head])
      failures (reduce + (map #(+ (:fail (:counts %)) (:error (:counts %))) results))]
  (shutdown-agents)
  (if (zero? failures)
    (System/exit 0)
    (System/exit 1)))
