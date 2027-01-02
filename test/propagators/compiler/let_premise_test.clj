(ns propagators.compiler.let-premise-test
  (:require [clojure.test :refer [deftest is]]
            [propagators.compiler.main :as compiler]
            [propagators.compiler.model.env :as env]
            [propagators.infra.cells.value :as value]
            [propagators.infra.datastructures.tms.distributed :as tms]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]))

(defn- run [compiled]
  (update compiled :net nb/run-propagators (:props compiled)))

(defn- start [source] (run (compiler/compile-source source)))
(defn- submit [{:keys [net env]} source]
  (run (compiler/compile-source source env {:net net})))

(defn- id [s sym] (env/resolve-binding-id (:net s) (:env s) sym))
(defn- read-value [s cell]
  (tms/distributed-base-value (net/network-cell-strongest (:net s) cell)))
(defn- result [s] (read-value s (:cell s)))
(defn- supports [s cell]
  (->> (net/network-cell-content (:net s) cell)
       tms/distributed-supports (map tms/support-premise) set))

(deftest trace-from-a-derived-conflict-and-repair-the-origin
  (let [s (start "(define total (let [x 1 x 2 y (+ x 1)] (+ y 10)))")
        total (id s 'total)
        x (:cell (submit s "(let:source total 'x)"))
        left (result (submit s "(let:premise total 'x 1)"))
        right (result (submit s "(let:premise total 'x 2)"))
        fixed (submit s "(premise-retract (let:premise total 'x 2) 2 (let:source total 'x))")
        stale (submit fixed "(premise-believe (let:premise total 'x 2) 1 (let:source total 'x))")
        restored (submit stale "(premise-believe (let:premise total 'x 2) 3 (let:source total 'x))")
        other (submit restored "(premise-retract (let:premise total 'x 1) 4 (let:source total 'x))")]
    (is (not= left right))
    (is (= #{left right} (supports s x)))
    (is (= 3 (count (supports s total))))
    (is (value/contradiction? (read-value s total)))
    (is (= [1 12] (mapv #(read-value fixed %) [x total])))
    (is (= #{left} (supports fixed x)))
    (is (= 12 (read-value stale total)))
    (is (value/contradiction? (read-value restored total)))
    (is (= [2 13] (mapv #(read-value other %) [x total])))
    (is (= total (id other 'total)))
    (is (value/contradiction? (read-value s x)))))

(deftest same-name-in-independent-scopes
  (let [s (-> (start "(define compute (network [n] (let [x n x 2] (+ x 1))))")
              (submit "(define a (compute 1))")
              (submit "(define b (compute 3))")
              (submit "(define combined (+ a b))"))
        pa (result (submit s "(let:premise a 'x 2)"))
        pb (result (submit s "(let:premise b 'x 2)"))
        next (submit s "(premise-retract (let:premise a 'x 2) 2 (let:source a 'x))")]
    (is (not= pa pb))
    (is (= 2 (read-value next (id s 'a))))
    (is (value/contradiction? (read-value next (id s 'b))))
    (doseq [text ["(let:source combined 'x)" "(let:source a 'unknown)"
                  "(let:premise a 'x 3)" "(let:source a x)" "(let:premise a 'x 0)"]]
      (is (thrown? clojure.lang.ExceptionInfo (submit s text)) text))))

(deftest original-support-is-necessary
  (let [s (start "(define v (let [x (premise-input 7 'sensor 1)] (+ x 2)))")
        cell (id s 'v)
        off (submit s "(premise-retract 'sensor 2 (let:source v 'x))")
        on (submit off "(premise-believe 'sensor 3 (let:source v 'x))")]
    (is (contains? (supports s cell) :sensor))
    (is (= 2 (count (supports s cell))))
    (is (value/nothing? (read-value off cell)))
    (is (= 9 (read-value on cell)))))

(deftest ordinary-let-capabilities
  (doseq [[source desired]
          [["(let [y (+ x 1) x 3] (* x y))" 12]
           ["(let [x 4 y (twice x) twice (network [n] (* 2 n))] y)" 8]
           ["(let [f (network [n] (if (= n 0) 1 (* n (f (- n 1)))))] (f 5))" 120]
           ["(let [even? (network [n] (if (= n 0) true (odd? (- n 1))))
                   odd? (network [n] (if (= n 0) false (even? (- n 1))))]
                (odd? 4))" false]
           ["(let [p (list 1 2)] (car p))" 1]
           ["(let [x nil] x)" nil]]]
    (is (= desired (result (start source))) source))
  (is (value/nothing? (result (start "(let [x y y x] x)"))))
  (is (value/nothing? (result (start "(let-cell [x] x)")))))

(deftest equal-claims-are-independent
  (let [s (start "(define answer (let [x 4 x 4] (+ x 1)))")
        answer (id s 'answer)
        fixed (submit s "(premise-retract (let:premise answer 'x 2) 2 (let:source answer 'x))")
        empty (submit fixed "(premise-retract (let:premise answer 'x 1) 3 (let:source answer 'x))")
        again (submit empty "(premise-believe (let:premise answer 'x 2) 4 (let:source answer 'x))")]
    (is (= 5 (read-value s answer) (read-value fixed answer) (read-value again answer)))
    (is (value/nothing? (read-value empty answer)))
    (is (= [2 1 0 1] (mapv #(count (supports % answer)) [s fixed empty again])))))

(deftest a-clause-keeps-its-position-through-forward-references
  (let [s (start "(define answer (let [y (+ x 1) x 3] y))")
        answer (id s 'answer)
        x (result (submit s "(let:premise answer 'x 2)"))
        y (result (submit s "(let:premise answer 'y 1)"))]
    (is (= #{x y} (supports s answer)))
    (is (thrown? clojure.lang.ExceptionInfo (submit s "(let:premise answer 'x 1)")))))

(deftest a-waiting-branch-does-not-explain-a-conflict-in-its-guard
  (let [s (-> (start "(define positive (let [x 1 x 2] (> x 0)))")
              (submit "(define answer (if positive 1 0))"))
        answer (id s 'answer)
        fixed (submit s "(premise-retract (let:premise positive 'x 2) 2 (let:source positive 'x))")]
    (is (value/contradiction? (read-value s (id s 'positive))))
    (is (value/nothing? (read-value s answer)))
    (is (thrown? clojure.lang.ExceptionInfo (submit s "(let:source answer 'x)")))
    (is (= 1 (read-value fixed answer)))))
