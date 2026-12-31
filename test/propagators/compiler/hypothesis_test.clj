(ns propagators.compiler.hypothesis-test
  (:require [clojure.test :refer [deftest is]]
            [propagators.compiler.main :as main]
            [propagators.compiler.lowering.application :as app]
            [propagators.compiler.operators.tms :as tms]
            [propagators.infra.cells.value :as value]
            [propagators.infra.core :as core]
            [propagators.infra.datastructures.tms.core :as support]
            [propagators.infra.message :refer [message]]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]
            [propagators.compiler.language.ast :as ast]
            [propagators.compiler.language.parser :as parser]))

(deftest hypotheses-are-applications-over-a-shared-cell-and-ordinary-networks
  (let [one (parser/parse-string "(define f ((hypo-net 'one) [x] (+ x offset)))")
        two (parser/parse-string "(define f ((hypo-net 'two) [x] (* x 2)))")]
    (is (= 'hypo-net (ast/name (ast/operator one))))
    (is (= ['f 'f] (mapv #(ast/name (first (ast/args %))) [one two])))
    (is (= ['one 'two] (mapv #(ast/value (second (ast/args %))) [one two])))
    (doseq [[application op] [[one '+] [two '*]]]
      (let [closure (last (ast/args application))]
        (is (= :network (ast/type closure)))
        (is (= '[x] (ast/inputs closure)))
        (is (= op (ast/name (ast/operator (ast/body closure))))))))
  (doseq [form ["(define f ((hypo-net x) [v] v))"
                "(define f ((hypo-net 'a 'b) [x] x))"
                "(define f ((hypo-net 'a) [x]))"
                "(define f ((hypo-net 'a) [x 3] x))"]]
    (is (thrown? clojure.lang.ExceptionInfo (parser/parse-string form)))))

(deftest selecting-a-premise-wakes-the-existing-application-in-that-world
  (let [{:keys [net props cell]}
        (main/compile-source-with-tms
         "(let-cell [f]
            (define result (f 5))
            (define f ((hypo-net 'one) [x] (+ x 1)))
            (define f ((hypo-net 'offset) [x] (+ x delta)))
            (define delta 10)
            result)")
        root (nb/run-propagators net props)
        [a b] (filter #(= 3 (count (:argument-ids %))) (app/application-topologies root))
        target (first (:argument-ids a))
        selector (tms/choice-id target)
        branch (fn [label]
                 (let [[tasks updated] (core/eval-cell selector (message selector label) root)]
                   (nb/run-propagators updated tasks)))]
    (is (some? target))
    (is (= target (first (:argument-ids b))))
    (doseq [[label expected] [['one 6] ['offset 15]]]
      (let [child (branch label)]
        (is (= expected (support/distributed-base-value (net/network-cell-strongest child cell))))
        (is (= #{[target label]} (set (map support/support-premise
                                            (support/distributed-supports
                                             (net/network-cell-content child cell))))))
        (is (some :frame-id (app/application-topologies child)))))
    (is (value/nothing? (net/network-cell-strongest root cell)))
    (is (value/nothing? (net/network-cell-strongest root target)))))
