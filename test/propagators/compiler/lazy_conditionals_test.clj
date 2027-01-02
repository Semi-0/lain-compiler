(ns propagators.compiler.lazy-conditionals-test
  (:require [clojure.test :refer [deftest is]]
            [propagators.compiler.let-assertions :refer [supported-value]]
            [propagators.compiler.cps-core :as compiler]
            [propagators.compiler.compiler.basis :as basis]
            [propagators.compiler.common.cps :as cps]
            [propagators.compiler.functional-network-test :as fixture]
            [propagators.compiler.language.ast :as ast]
            [propagators.compiler.language.contract :as contract]
            [propagators.compiler.language.parser :as parser]
            [propagators.compiler.lowering.returned-outputs :as outputs]
            [propagators.compiler.model.env :as env]
            [propagators.compiler.model.operator-value :as operator]
            [propagators.compiler.operators.call-graph :as calls]
            [propagators.infra.cells.value :as value]
            [propagators.infra.datastructures.compound-object :as obj]
            [propagators.infra.gur :as gur]
            [propagators.infra.message :refer [message]]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]
            [propagators.infra.propagator :as prop]
            [propagators.infra.relationship :as relationship]))

(defn scalar [source]
  (let [compiled (compiler/compile-source source)]
    (net/network-cell-strongest (fixture/run compiled) (:cell compiled))))

(defn prefix
  "Read only currently addressable members; an unknown tail is a frontier."
  [network root]
  (loop [id root members [] seen #{}]
    (if (contains? seen id)
      (throw (ex-info "Cyclic test list" {:id id}))
      (let [head (obj/existing-slot-cell-id network :car id)
            tail (obj/existing-slot-cell-id network :cdr id)]
        (if (and head tail)
          (recur tail (conj members (net/network-cell-strongest network head))
                 (conj seen id))
          {:members members :frontier id})))))

(def sum-to
  "(define sum-to (network [n acc]
     (if (= n 0) acc (sum-to (- n 1) (+ acc n)))))")
(def factorial
  "(define factorial (network [n acc]
     (cond [(= n 0) acc else (factorial (- n 1) (* acc n))])))")
(def gcd
  "(define gcd (network [a b]
     (if (= a b) a (if (> a b) (gcd (- a b) b) (gcd a (- b a))))))")
(def map-list
  "(define map-list (network [f xs]
     (when xs (cons (f (car xs)) (map-list f (cdr xs))))))")
(def filter-list
  "(define filter-list (network [predicate xs]
     (when xs
       (if (predicate (car xs))
         (cons (car xs) (filter-list predicate (cdr xs)))
         (filter-list predicate (cdr xs))))))")

(def sparse-filter-list
  "(define filter-list (network [predicate xs]
     (when xs
       (cons (cond [(predicate (car xs)) (car xs)])
             (filter-list predicate (cdr xs))))))")

(deftest when-returns-the-body-result-including-false-availability
  (is (= 5 (scalar "(when true (+ 2 3))")))
  (is (= 5 (scalar "(when false (+ 2 3))")))
  (is (= 5 (supported-value (scalar "(let [answer (when true (+ 2 3))] answer)")))))

(deftest when-returns-a-declaration-receipt
  (let [receipt (scalar "(when true (define answer 42))")]
    (is (not (value/unusable? receipt)))
    (is (not= 42 receipt))))

(deftest if-compiles-only-the-selected-expression
  (is (= 5 (scalar "(if true (+ 2 3) (/ 1 0))")))
  (is (= 7 (scalar "(if false (/ 1 0) (+ 3 4))")))
  (is (= 9 (scalar "(if true 9 (missing 1))"))))

(deftest cond-selects-lazily-and-unmatched-result-waits
  (is (= 20 (scalar "(cond [false (/ 1 0) true 20 else (/ 1 0)])")))
  (is (= 30 (scalar "(cond [false (/ 1 0) else 30])")))
  (is (value/nothing? (scalar "(cond [false (/ 1 0)])"))))

(deftest eager-selector-remains-first-class-as-select
  (is (= 5 (supported-value (scalar "(let [choose select] (choose true 5 7))"))))
  (is (= 7 (scalar "(select false 5 7)")))
  (is (not (contains? (into {} (basis/default-bindings)) 'if))))

(deftest unavailable-and-contradictory-conditions-wait
  (doseq [form ["(when trigger (/ 1 0))" "(if trigger (/ 1 0) (/ 1 0))"]]
    (let [compiled (compiler/compile-source
                    (str "(let-cell [trigger] (list trigger " form "))"))
          initial (fixture/run compiled)
          [trigger result] (fixture/list-ids initial (:cell compiled))
          conflicted (fixture/wake (nb/seed-cell initial trigger value/contradiction)
                                  [trigger])]
      (is (value/nothing? (net/network-cell-strongest initial result)))
      (is (value/nothing? (net/network-cell-strongest conflicted result))))))

(deftest late-condition-and-argument-wake-existing-topology
  (let [compiled (compiler/compile-source
                  "(let-cell [trigger input]
                     (list trigger input (if trigger (+ input 1) (/ 1 0))))")
        initial (fixture/run compiled)
        [trigger input result] (fixture/list-ids initial (:cell compiled))
        selected (fixture/wake (nb/seed-cell initial trigger true) [trigger])
        completed (fixture/wake (nb/seed-cell selected input 4) [input])
        repeated (fixture/wake completed [trigger input])]
    (is (value/nothing? (net/network-cell-strongest selected result)))
    (is (= 5 (net/network-cell-strongest completed result)))
    (is (= (net/net-graph completed) (net/net-graph repeated)))
    (is (= (set (keys (net/net-env completed)))
           (set (keys (net/net-env repeated)))))))

(deftest late-callable-inside-selected-branch
  (let [compiled (compiler/compile-source
                  "(let-cell [late]
                     (define implementation (network [x] (+ x 1)))
                     (list late implementation (if true (late 4) (/ 1 0))))")
        initial (fixture/run compiled)
        [late implementation answer] (fixture/list-ids initial (:cell compiled))
        completed (fixture/wake
                   (nb/seed-cell initial late
                                 (net/network-cell-strongest initial implementation))
                   [late])]
    (is (value/nothing? (net/network-cell-strongest initial answer)))
    (is (= 5 (net/network-cell-strongest completed answer)))))

(deftest selected-branch-captures-lexical-bindings
  (let [source "(let [offset 40]
                  (define add (network [x] (if true (+ offset x) (/ 1 0))))
                  (add 2))"]
    (is (= 42 (supported-value (scalar source))))))

(deftest captured-lexical-value-arrives-after-branch-declaration
  (let [compiled (compiler/compile-source
                  "(let-cell [offset]
                     (define add (network [x] (if true (+ offset x) (/ 1 0))))
                     (list offset (add 2)))")
        initial (fixture/run compiled)
        [offset answer] (fixture/list-ids initial (:cell compiled))
        completed (fixture/wake (nb/seed-cell initial offset 40) [offset])]
    (is (value/nothing? (net/network-cell-strongest initial answer)))
    (is (= 42 (net/network-cell-strongest completed answer)))))

(deftest sum-to-tail-recursion
  (is (= 36 (scalar (str "(let [] " sum-to " (sum-to 8 0))")))))
(deftest factorial-tail-recursion
  (is (= 120 (scalar (str "(let [] " factorial " (factorial 5 1))")))))
(deftest gcd-tail-recursion
  (is (= 6 (scalar (str "(let [] " gcd " (gcd 48 18))")))))

(defn grow-tail [network tail-id head-value]
  (let [head (gur/stable-node-id [:conditional-test tail-id :head])
        tail (gur/stable-node-id [:conditional-test tail-id :tail])
        prepared (reduce nb/ensure-cell network [head tail])
        [props attached] ((obj/p:cons head tail tail-id) prepared)
        seeded (nb/seed-cell attached head head-value)]
    {:net (nb/run-propagators seeded
                             (concat props (nb/neighbor-propagator-ids seeded head)
                                     (nb/neighbor-propagator-ids seeded tail-id)))
     :tail tail}))

(defn partial-program [definition application]
  (compiler/compile-source
   (str "(let-cell [tail] " definition
        " (define xs (cons 1 tail)) (list tail " application "))")))

(deftest map-exposes-prefix-and-grows-at-late-tail
  (let [compiled (partial-program map-list "(map-list (network [x] (+ x 1)) xs)")
        initial (fixture/run compiled)
        [tail answer] (fixture/list-ids initial (:cell compiled))
        grown (grow-tail initial tail 2)
        repeated (fixture/wake (:net grown) [tail])]
    (is (= [2] (:members (prefix initial answer))))
    (is (value/nothing? (net/network-cell-strongest initial
                          (:frontier (prefix initial answer)))))
    (is (= [2 3] (:members (prefix (:net grown) answer))))
    (is (value/nothing? (net/network-cell-strongest (:net grown) (:tail grown))))
    (is (= (net/net-graph (:net grown)) (net/net-graph repeated)))
    (is (= (outputs/outputs (:net grown)) (outputs/outputs repeated)))))

(deftest filter-skips-known-members-and-waits-at-late-tail
  (let [compiled (partial-program filter-list
                                 "(filter-list (network [x] (> x 1)) xs)")
        initial (fixture/run compiled)
        [tail answer] (fixture/list-ids initial (:cell compiled))
        grown (grow-tail initial tail 2)
        skipped (grow-tail (:net grown) (:tail grown) 0)
        extended (grow-tail (:net skipped) (:tail skipped) 3)]
    (is (value/nothing? (net/network-cell-strongest initial answer)))
    (is (= [2] (:members (prefix (:net grown) answer))))
    (is (= [2] (:members (prefix (:net skipped) answer))))
    (is (= [2 3] (:members (prefix (:net extended) answer))))))

(deftest late-head-and-late-predicate
  (let [compiled (compiler/compile-source
                  (str "(let-cell [head tail predicate] " filter-list
                       " (define xs (cons head tail))"
                       " (define implementation (network [x] (> x 1)))"
                       " (list head predicate implementation (filter-list predicate xs)))"))
        initial (fixture/run compiled)
        [head predicate implementation answer] (fixture/list-ids initial (:cell compiled))
        with-predicate (fixture/wake
                        (nb/seed-cell initial predicate
                                      (net/network-cell-strongest initial implementation))
                        [predicate])
        completed (fixture/wake (nb/seed-cell with-predicate head 2) [head])]
    (is (value/nothing? (net/network-cell-strongest with-predicate answer)))
    (is (= [2] (:members (prefix completed answer))))))

(defn pending-first-head [definition application]
  (compiler/compile-source
   (str "(let-cell [head tail] " definition
        " (define xs (cons head (cons 2 tail)))"
        " (list head " application "))")))

(deftest compact-filter-blocks-later-output-at-an-unknown-first-predicate
  (let [compiled (pending-first-head filter-list
                                    "(filter-list (network [x] (> x 1)) xs)")
        result (fixture/run compiled)
        [_ answer] (fixture/list-ids result (:cell compiled))]
    ;; This records the compact expression's dependency limitation. It is not
    ;; acceptance evidence for concurrent sparse filtering.
    (is (value/nothing? (net/network-cell-strongest result answer)))))

(deftest sparse-filter-exposes-later-members-before-the-first-head-arrives
  (let [compiled (pending-first-head sparse-filter-list
                                    "(filter-list (network [x] (> x 1)) xs)")
        initial (fixture/run compiled)
        [head answer] (fixture/list-ids initial (:cell compiled))
        completed (fixture/wake (nb/seed-cell initial head 3) [head])
        repeated (fixture/wake completed [head])]
    (is (= [value/nothing 2] (:members (prefix initial answer))))
    (is (= [3 2] (:members (prefix completed answer))))
    (is (= (net/net-graph completed) (net/net-graph repeated)))))

(deftest sparse-filter-keeps-rejected-positions-unfilled-and-grows-at-tail
  (let [compiled (partial-program sparse-filter-list
                                 "(filter-list (network [x] (> x 1)) xs)")
        initial (fixture/run compiled)
        [tail answer] (fixture/list-ids initial (:cell compiled))
        grown (grow-tail initial tail 2)]
    (is (= [value/nothing] (:members (prefix initial answer))))
    (is (= [value/nothing 2] (:members (prefix (:net grown) answer))))
    (is (value/nothing? (net/network-cell-strongest (:net grown)
                          (:frontier (prefix (:net grown) answer)))))))

(deftest map-exposes-later-members-before-the-first-head-arrives
  (let [compiled (pending-first-head map-list
                                    "(map-list (network [x] (+ x 1)) xs)")
        initial (fixture/run compiled)
        [head answer] (fixture/list-ids initial (:cell compiled))
        completed (fixture/wake (nb/seed-cell initial head 4) [head])]
    (is (= [value/nothing 3] (:members (prefix initial answer))))
    (is (= [5 3] (:members (prefix completed answer))))))

(deftest compound-branch-return-registers-parent-output-ports
  (let [compiled (compiler/compile-source
                  "(let-cell [tail] (define f (network [xs] (if true xs (/ 1 0))))
                     (list tail (f (cons 1 tail))))")
        initial (fixture/run compiled)
        [tail answer] (fixture/list-ids initial (:cell compiled))
        grown (:net (grow-tail initial tail 2))]
    (is (= [1] (:members (prefix initial answer))))
    (is (= [1 2] (:members (prefix grown answer))))
    (is (< (count (outputs/outputs initial)) (count (outputs/outputs grown))))
    (doseq [[_ port] (outputs/outputs grown)]
      (let [owners (:inputs (get (net/net-graph grown) port))]
        (is (seq owners))
        (is (some #(contains? (:outputs (get (net/net-graph grown) %)) port) owners))
        (is (seq (relationship/parents (net/net-relationship grown)
                                      (relationship/node-key [:outer] port))))))))

(deftest condition-compiles-once-and-only-selected-effect-emits
  (let [seen (atom [])
        outbox (gur/stable-node-id [:conditional-test :outbox])
        emit (operator/propagator-operator
              {:name 'emit
               :input-selector (fn [args _ _] args)
               :activate (fn [network inputs outputs _]
                           (let [candidate (net/network-cell-strongest network (first inputs))]
                             (if (value/unusable? candidate)
                               []
                               (do (swap! seen conj candidate)
                                   [(message outbox {:request candidate})
                                    (message (first outputs) {:receipt candidate})]))))})
        compiled (compiler/compile-expr-with-bindings
                  (parser/parse-string "(if (= 1 1) (emit 7) (emit 9))")
                  (conj (basis/default-bindings) ['emit emit])
                  {:net (nb/ensure-cell net/empty-net outbox)})
        result (fixture/run compiled)]
    (is (= [7] @seen))
    (is (= {:request 7} (net/network-cell-strongest result outbox)))
    (is (= {:receipt 7} (net/network-cell-strongest result (:cell compiled))))
    (is (= 1 (count (filter #(= "=" (:operator-label %))
                            (calls/call-sites (parser/parse-string
                                               "(if (= 1 1) (emit 7) (emit 9))"))))))))

(deftest syntax-identities-and-potential-call-traversal-include-branches
  (let [left (parser/parse-string "(if (predicate x) (a x) (b x))")
        right (parser/parse-string "(if (predicate x) (a x) (c x))")]
    (is (= :if-topology (ast/type left)))
    (is (= 3 (count (contract/children left))))
    (is (not= (contract/declaration-key left) (contract/declaration-key right)))
    (is (= ["predicate" "a" "b"] (mapv :operator-label (calls/call-sites left))))
    (is (thrown? clojure.lang.ExceptionInfo (parser/parse-string "(if true 1)")))
    (is (thrown? clojure.lang.ExceptionInfo (parser/parse-string "(cond [else 1 true 2])")))))

(deftest equivalent-declarations-have-stable-conditional-identities
  (let [source "(if true (+ 1 2) (+ 3 4))"
        left (compiler/compile-source source)
        right (compiler/compile-source source)
        gate-ids (fn [compiled]
                   (set (for [[id entry] (net/net-env (:net compiled))
                              :when (and (prop/prop? entry)
                                         (vector? (prop/prop-name entry))
                                         (= :compiler-2/conditional
                                            (first (prop/prop-name entry))))]
                          id)))]
    (is (= (:cell left) (:cell right)))
    (is (= 3 (count (gate-ids left))))
    (is (= (gate-ids left) (gate-ids right)))))

(defn counted-expression [role candidate]
  (obj/compound-object {ast/type-slot :counted-test
                        ast/name-slot role ast/value-slot candidate}))

(defn counting-compiler [calls]
  (cps/make-compiler
   (fn [compile-k state expression continuation]
     (if (= :counted-test (ast/type expression))
       (let [_ (swap! calls update (ast/name expression) (fnil inc 0))
             [declared binding] (basis/new-cell state :counted (ast/value expression))]
         (cps/continue continuation declared binding))
       (compiler/compile-cell-expression compile-k state expression continuation)))))

(deftest condition-compiles-once-and-unselected-body-does-not-compile
  (let [calls (atom {})
        expression (ast/if-topology (counted-expression :condition true)
                                    (counted-expression :then 42)
                                    (counted-expression :else 99))
        compiled (compiler/compile-expr-with-bindings
                  expression (basis/default-bindings)
                  {:compiler (counting-compiler calls)})]
    (is (= {:condition 1} @calls))
    (let [result (fixture/run compiled)
          repeated (fixture/wake result (:props compiled))]
      (is (= 42 (net/network-cell-strongest result (:cell compiled))))
      (is (= {:condition 1 :then 1} @calls))
      (is (= (net/net-graph result) (net/net-graph repeated))))))

(deftest previously-declared-branch-topology-is-retained
  (let [calls (atom {})
        trigger (gur/stable-node-id [:conditional-test :changing-trigger])
        expression (ast/if-topology (ast/sym 'trigger)
                                    (counted-expression :then 42)
                                    (counted-expression :else 99))
        compiled (compiler/compile-expr-with-bindings
                  expression (conj (basis/default-bindings)
                                   ['trigger (env/cell-binding trigger)])
                  {:compiler (counting-compiler calls)
                   :net (nb/ensure-cell net/empty-net trigger)})
        waiting (fixture/run compiled)
        ready-id (fn [role]
                   (first (for [[id node] (net/net-graph waiting)
                                :let [entry (get (net/net-env waiting) id)]
                                :when (and (prop/prop? entry)
                                           (= [:compiler-2/conditional role]
                                              (prop/prop-name entry)))]
                            (first (:outputs node)))))
        then-id (ready-id :if-then-gate)
        else-id (ready-id :if-else-gate)
        initial (fixture/wake (nb/seed-cell waiting then-id true) [then-id])
        changed (fixture/wake (nb/seed-cell initial else-id true) [else-id])
        repeated (fixture/wake changed [then-id else-id])]
    ;; Exercise declaration retention directly; ordinary boolean observations
    ;; do not imply a retraction or replacement contract.
    (is (= {:then 1 :else 1} @calls))
    (is (every? #(contains? (net/net-graph changed) %) (keys (net/net-graph initial))))
    (is (= (net/net-graph changed) (net/net-graph repeated)))
    (is (= (net/net-relationship changed) (net/net-relationship repeated)))))
