;; Measure a fresh let graph in a prepared lexical root, then propagation alone.
(require '[clojure.string :as str]
         '[propagators.compiler.compiler.basis :as basis]
         '[propagators.compiler.main :as compiler]
         '[propagators.compiler.model.env :as env]
         '[propagators.infra.cells.value :as value]
         '[propagators.infra.datastructures.tms.distributed :as tms]
         '[propagators.infra.network :as net]
         '[propagators.infra.network-builder :as nb])
(import '[java.lang.management ManagementFactory]
        '[com.sun.management ThreadMXBean])

(def ^ThreadMXBean meter (ManagementFactory/getThreadMXBean))
(def tid (.getId (Thread/currentThread)))
(assert (and (.isThreadAllocatedMemoryEnabled meter) (.isCurrentThreadCpuTimeSupported meter)
             (.isThreadCpuTimeEnabled meter)))
(def root (env/declare-root net/empty-net (basis/stable-node-id :let-study)
                            (compiler/tms-bindings)))
(def base (nb/run-propagators (:net root) (:props root)))
(defn chain [n]
  (str "(let [x1 1 "
       (str/join " " (for [i (range 2 (inc n))] (str "x" i " (+ x" (dec i) " 1)")))
       "] (+ x" n " 1))"))

(def programs
  [["control" "(+ 1 1)" 2]
   ["one" (chain 1) 2]
   ["four" (chain 4) 5]
   ["eight" (chain 8) 9]
   ["closure" "(let [f (network [x] (+ x 1))] (f 4))" 5]
   ["conflict" "(let [x 1 x 2] (+ x 1))" :conflict]
   ["manual" "(let-cell [x] (premise-input 1 'a 1 x) (premise-input 2 'b 1 x) (+ x 1))" :conflict]])

(defn settle [{:keys [cell net props]}]
  (let [n (nb/run-propagators net props)
        v (tms/distributed-base-value (net/network-cell-strongest n cell))]
    [(if (value/contradiction? v) :conflict v) (- (count (net/net-env n)) (count (net/net-env base)))]))

(defn measure [f expected]
  (let [start (.getThreadAllocatedBytes meter tid)
        cpu (.getCurrentThreadCpuTime meter)
        t (System/nanoTime)
        [answer nodes] (f)
        ns (- (System/nanoTime) t)
        cpu-ns (- (.getCurrentThreadCpuTime meter) cpu)
        bytes (- (.getThreadAllocatedBytes meter tid) start)]
    (when-not (= expected answer)
      (throw (ex-info "Unexpected witness" {:expected expected :actual answer})))
    [bytes cpu-ns ns nodes]))

;; The release needs explicit support and a visible target. Measure the live
;; command separately, always starting from an already settled conflict.
(defn submit [{:keys [net env]} text]
  (let [c (compiler/compile-source text env {:net net})]
    (update c :net nb/run-propagators (:props c))))

(defn repair-probe [automatic?]
  (let [setup (if automatic?
                ["(define total (let [x 1 x 2] (+ x 1)))"]
                ["(define x (premise-input 1 'a 1))" "(premise-input 2 'b 1 x)" "(define total (+ x 1))"])
        initial (reduce submit {:net base :env (:env root)} setup)
        total (env/resolve-binding-id (:net initial) (:env initial) 'total)
        command (if automatic?
                  "(premise-retract (let:premise total 'x 2) 2 (let:source total 'x))"
                  "(premise-retract 'b 2 x)")]
    (assert (value/contradiction? (net/network-cell-strongest (:net initial) total)))
    (fn []
      (let [n (:net (submit initial command))]
        [(tms/distributed-base-value (net/network-cell-strongest n total))
         (- (count (net/net-env n)) (count (net/net-env (:net initial))))]))))

(defn sample [label phase f expected]
  (dotimes [_ 20] (measure f expected))
  (dotimes [i 41]
    (println (str/join "," (into [label phase i] (measure f expected))))))

(println "case,phase,trial,bytes,cpu_ns,wall_ns,entries")
(doseq [[label source expected] programs
        :let [compile! #(compiler/compile-source source (:env root) {:net base :seed :study})
              initial (compile!)]
        [phase f] [["full" #(settle (compile!))] ["settle" #(settle initial)]]]
  (sample label phase f expected))
(sample "manual-repair" "live" (repair-probe false) 2)
(sample "repair" "live" (repair-probe (= "candidate" (first *command-line-args*))) 2)
(shutdown-agents)
