;; External canonical-monorepo probe, not runnable against pinned infrastructure.
;; Run from the TTMS-enabled monorepo snapshot; see doc/bi-sync-200-benchmarks.md.
(require '[propagators.compiler-2.main :as compiler]
         '[propagators.compiler-2.language.parser :as parser]
         '[propagators.compiler-2.model.env :as env]
         '[propagators.network :as net]
         '[propagators.network-builder :as nb]
         '[propagators.cells.cell :as cell]
         '[propagators.propagator :as prop]
         '[propagators.core :as core]
         '[propagators.message :refer [message]])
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

(require '[propagators.datastructures.support-collection :as evidence]
         '[propagators.datastructures.layered-value :as datum]
         '[propagators.cells.value :as value])
(defn source-update [source timestamp status base]
  (evidence/content
   {:base base :support #{{:source source :timestamp timestamp :premises-status status}}}))
(defn snapshot [network out-id]
  (let [v (net/network-cell-strongest network out-id)
        content (net/network-cell-content network out-id)]
    {:base (datum/layer-value v :base)
     :support (datum/support-of v)
     :unusable (value/unusable? v)
     :evidence-count (count (:support/observations content))}))
(defn deliver [network source timestamp status base]
  (let [[tasks updated] (core/eval-cell source (message source (source-update source timestamp status base)) network)]
    (nb/run-propagators updated tasks)))
(defn check-transition [network source out-id timestamp status base]
  (let [updated (timed [:ttms-update timestamp status]
                 #(deliver network source timestamp status base))
        observed (snapshot updated out-id)
        expected #{{:source source :timestamp timestamp :premises-status status}}
        passed (and (= expected (:support observed))
                    (= (= status :retracted) (:unusable observed))
                    (if (= status :active) (= base (:base observed)) true))]
    (prn {:transition timestamp :status status :observed observed :passed passed
          :topology (topology updated)}) (flush)
    (if passed updated (throw (ex-info "TTMS output contract failed" {:timestamp timestamp :status status :observed observed})))))
(try
  (let [depth 200
        ast (parser/parse-form (chain depth false))
        compiled (timed :compile #(compiler/compile-expr ast))
        settled (timed :initial-propagation #(nb/run-propagators (:net compiled) (:props compiled)))
        source (first (keep (fn [[id name]] (if (= 'c0 name) id nil)) (env/binding-names settled)))
        counts (topology settled)]
    (assert source)
    (prn {:links depth :initial-topology counts})
    (loop [network settled updates [[1 :active 1] [2 :active 2] [3 :retracted value/nothing] [4 :active 3]]]
      (if-let [[epoch status base] (first updates)]
        (let [updated (check-transition network source (:cell compiled) epoch status base)]
          (assert (= counts (topology updated)))
          (recur updated (next updates)))
        (prn {:complete true :topology-growth 0}))))
  (shutdown-agents)
  (catch Throwable error
    (prn {:error (.getMessage error) :class (str (class error))})
    (flush) (System/exit 1)))
