(ns lexical-frames
  "Compare settled production topology, thread CPU and allocation.
  From either checkout, clojure -Srepro -M path/to/lexical_frames.clj"
  (:require [propagators.compiler.compiler.basis :as basis]
            [propagators.compiler.cps-core :as compiler]
            [propagators.compiler.model.env :as env]
            [propagators.infra.ids :as ids]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]
            [propagators.infra.propagator :as prop])
  (:import [com.sun.management ThreadMXBean]
           [java.lang.management ManagementFactory]))

(def cases
  [[:arithmetic "(+ 1 2)" 3]
   [:application "((network [x] (+ x 2)) 1)" 3]
   [:capture "((network [x] (+ ((network [y] (+ x y)) 4)
                               ((network [x y] (+ x y)) 8 1))) 2)" 15]
   [:late "(let [] (define answer (+ bias 1)) (define bias 4) answer)" 5]])

(defn median [xs] (nth (sort xs) (quot (count xs) 2)))

(defn measure [initial environment [name source expected]]
  (let [^ThreadMXBean bean (ManagementFactory/getThreadMXBean)
        tid (.getId (Thread/currentThread))
        sample (fn []
                 (let [bytes (.getThreadAllocatedBytes bean tid)
                       cpu (.getCurrentThreadCpuTime bean)
                       compiled (compiler/compile-source source environment {:net initial})
                       n (nb/run-propagators (:net compiled) (:props compiled))
                       elapsed (- (.getCurrentThreadCpuTime bean) cpu)
                       allocated (- (.getThreadAllocatedBytes bean tid) bytes)
                       result (net/network-cell-strongest n (:cell compiled))
                       additions (remove (comp (net/net-env initial) key) (net/net-env n))
                       props (filter (comp prop/prop? val) additions)]
                   (assert (= expected result) [name result])
                   {:result result :props (count props) :cells (- (count additions) (count props))
                    :cpu-ns elapsed :bytes allocated}))]
    (dotimes [_ 5] (sample))
    (let [samples (repeatedly 11 sample)
          shapes (set (map #(dissoc % :cpu-ns :bytes) samples))]
      (assert (= 1 (count shapes)) shapes)
      (prn name (assoc (first shapes)
                       :cpu-ns (median (map :cpu-ns samples))
                       :bytes (median (map :bytes samples)))))))

(let [id (ids/new-node-id)
      root (env/declare-root net/empty-net id (basis/default-bindings))
      initial (nb/run-propagators (:net root) (:props root))]
  (prn :basis {:nodes (count (net/net-env initial))})
  (doseq [fixture cases] (measure initial id fixture)))
