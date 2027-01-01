(ns propagators.compiler.hypothesis-test
  (:require [clojure.test :refer [deftest is]]
            [propagators.compiler.main :as main]
            [propagators.compiler.functional-network-test :as fixture]
            [propagators.compiler.lowering.returned-outputs :as outputs]
            [propagators.infra.datastructures.compound-object :as obj]
            [propagators.compiler.lowering.application :as app]
            [propagators.compiler.operators.tms :as tms]
            [propagators.infra.cells.value :as value]
            [propagators.infra.core :as core]
            [propagators.infra.datastructures.tms.core :as support]
            [propagators.infra.ids :as ids]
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

(defn- tell [network id update]
  (let [[tasks updated] (core/eval-cell id (message id update) network)]
    (nb/run-propagators updated tasks)))

(defn- reading [n id]
  (support/distributed-base-value (net/network-cell-strongest n id)))

(defn- premises [n id]
  (set (map support/support-premise
            (support/distributed-supports (net/network-cell-content n id)))))

(defn- selected-prefix [length expression]
  (let [{:keys [net props cell]}
        (main/compile-source-with-tms
         (str "(let-cell [prefix]
                 (define entries (list 2 4))
                 (define prefix
                   ((hypo-net 'increment) [xs n]
                     (if (= n 0)
                       (list)
                       (cons (+ 1 (car xs))
                             (prefix (cdr xs) (- n 1))))))
                 (define ys (prefix entries " length "))
                 " expression ")"))
        root (nb/run-propagators net props)
        [target] (some #(when (= 3 (count (:argument-ids %))) (:argument-ids %))
                       (app/application-topologies root))
        branch (tell root (tms/choice-id target) 'increment)]
    (is (value/nothing? (reading root cell)))
    (is (= #{[target 'increment]} (premises branch cell)))
    (is (some :frame-id (app/application-topologies branch)))
    (reading branch cell)))

(deftest recursive-hypotheses-return-supported-list-members
  (is (= :compiler-2/list-empty (selected-prefix 0 "ys")))
  (is (= 3 (selected-prefix 1 "(car ys)")))
  (is (= :compiler-2/list-empty (selected-prefix 1 "(cdr ys)")))
  (is (= 5 (selected-prefix 2 "(car (cdr ys))")))
  (is (= 8 (selected-prefix 2 "(apply (network [x y] (+ x y)) ys)"))))

(deftest supported-members-live-after-installation
  (let [compiled
        (main/compile-source-with-tms
         "(let-cell [late]
            (define make (network [x] (list 2 x)))
            (define f (premise-closure make 'route 1))
            (define ys (f late))
            (list late ys (car ys) (car (cdr ys)) (apply (network [x y] (+ x y)) ys)))")
        initial (fixture/run compiled)
        [late ys a b sum] (fixture/list-ids initial (:cell compiled))
        ready (tell initial late 4)
        withdrawn (tell ready ys (support/distributed-premise-update :route 2 false))
        restored (tell withdrawn ys (support/distributed-premise-update :route 3 true))]
    (is (= 2 (reading initial a)))
    (is (every? value/nothing? (map #(reading initial %) [b sum])))
    (is (= [2 4 6] (mapv #(reading ready %) [a b sum])))
    (is (every? #(= #{:route} (premises ready %)) [a b sum]))
    (is (every? value/nothing? (map #(reading withdrawn %) [a b sum])))
    (is (= [2 4 6] (mapv #(reading restored %) [a b sum])))
    (is (= (net/net-graph ready) (net/net-graph restored)))))

(deftest supported-output-interfaces-wait-for-tails-and-reject-malformed-ones
  (let [{:keys [root head tail] :as fixture} (fixture/output-fixture)
        pair (-> (obj/empty-accessor-network)
                 (obj/register-accessor-parent :car head)
                 (obj/register-accessor-parent :cdr tail))
        initial (-> (fixture/run fixture)
                    (tell root (support/distributed-input-update :pair pair :route 1 :return))
                    (tell head 3))
        [port] (vals (outputs/outputs initial))
        ready (tell initial tail (support/distributed-input-update
                                  :end :compiler-2/list-empty :tail 1 :end))
        withdrawn (tell ready root (support/distributed-premise-update :route 2 false))]
    (is (= 1 (count (outputs/outputs initial))))
    (is (= 3 (reading initial port)))
    (is (= #{:route} (premises initial port)))
    (is (value/nothing? (reading withdrawn port)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"non-list tail"
                          (tell initial tail (support/distributed-input-update
                                              :bad 99 :tail 1 :bad))))))

(deftest supported-output-interfaces-detect-cycles-by-original-members
  (let [{:keys [root head] :as fixture} (fixture/output-fixture)
        pair (-> (obj/empty-accessor-network)
                 (obj/register-accessor-parent :car head)
                 (obj/register-accessor-parent :cdr root))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cyclic output"
                          (tell (fixture/run fixture) root
                                (support/distributed-input-update :pair pair :route 1 :return))))))

(deftest supported-tail-can-gain-its-car-before-its-cdr
  (let [{:keys [root head tail] :as fixture} (fixture/output-fixture)
        pair (-> (obj/empty-accessor-network)
                 (obj/register-accessor-parent :car head)
                 (obj/register-accessor-parent :cdr tail))
        [next-head end] (repeatedly 2 ids/new-node-id)
        initial (-> (fixture/run fixture)
                    (nb/ensure-cell next-head)
                    (nb/ensure-cell end)
                    (tell root (support/distributed-input-update :pair pair :route 1 :return))
                    (tell head 3)
                    (tell next-head 5)
                    (tell end :compiler-2/list-empty))
        [p1 with-head] ((obj/p:car next-head tail) initial)
        partial (nb/run-propagators with-head [p1])
        [p2 with-tail] ((obj/p:cdr end tail) partial)
        ready (nb/run-propagators with-tail [p2])]
    (is (= 1 (count (outputs/outputs partial))))
    (is (= [3 5] (->> (outputs/outputs ready) (sort-by key) (mapv #(reading ready (val %))))))
    (is (every? #(= #{:route} (premises ready %)) (vals (outputs/outputs ready))))))
