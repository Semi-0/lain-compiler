;; Standalone compiler benchmark. Run with src on the classpath.
;; Each phase is bounded to three seconds; aggregate time is uncapped.
(require '[propagators.compiler.main :as compiler]
         '[propagators.compiler.language.parser :as parser]
         '[propagators.compiler.model.env :as env]
         '[propagators.infra.network :as net]
         '[propagators.infra.network-builder :as nb]
         '[propagators.infra.cells.cell :as cell]
         '[propagators.infra.propagator :as prop]
         '[propagators.infra.core :as core]
         '[propagators.infra.message :refer [message]])
(defn timed [phase f]
  (let [started (System/nanoTime)
        work (future (f))
        answer (deref work 3000 ::timeout)
        ms (/ (- (System/nanoTime) started) 1e6)]
    (if (= ::timeout answer)
      (do (prn {:phase phase :timeout true :limit-ms 3000})
          (flush) (System/exit 3))
      (do (prn {:phase phase :ms ms}) (flush) answer))))
(defn topology [network]
  {:cells (count (filter cell/cell? (vals (net/net-env network))))
   :propagators (count (filter prop/prop? (vals (net/net-env network))))})
(defn chain [depth seeded?]
  (let [names (mapv #(symbol (str "c" %)) (range (inc depth)))
        links (mapv #(list '<-> (first %) (second %)) (partition 2 1 names))]
    (list* 'let-cell names
           (concat (if seeded? [(list '<-> 'c0 1)] []) links [(last names)]))))
(defn trial [depth seeded? sample]
  (prn {:sample sample :links depth :seeded seeded?}) (flush)
  (let [ast (parser/parse-form (chain depth seeded?))
        compiled (timed :compile #(compiler/compile-expr ast))
        settled (timed :initial-propagation #(nb/run-propagators (:net compiled) (:props compiled)))
        before (topology settled)]
    (prn {:topology before :result (net/network-cell-strongest settled (:cell compiled))})
    (if seeded?
      (assert (= 1 (net/network-cell-strongest settled (:cell compiled))))
      (let [input-id (first (keep (fn [[id name]] (if (= 'c0 name) id nil)) (env/binding-names settled)))
            _ (assert input-id)
            updated (timed :late-input
                      #(let [[tasks seeded] (core/eval-cell input-id (message input-id 1) settled)]
                         (nb/run-propagators seeded tasks)))]
        (assert (= 1 (net/network-cell-strongest updated (:cell compiled))))
        (prn {:after-update (topology updated) :result 1})))
    (let [repeated (timed :reactivation #(nb/run-propagators settled (:props compiled)))]
      (assert (= before (topology repeated)))
      (prn {:repeat-growth 0}))))
(try
  (trial 10 true :warmup)
  (doseq [seeded? [true false] sample (range 3)] (trial 200 seeded? sample))
  (prn {:complete true})
  (shutdown-agents)
  (catch Throwable error
    (prn {:error (.getMessage error) :class (str (class error))})
    (flush) (System/exit 1)))
