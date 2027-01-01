(ns propagators.compiler.compiler.basis
  "Construction helpers and default operator environment for compile-2."
  (:refer-clojure :exclude [* + - /])
  (:require [clojure.core :as core]
            [clojure.set :as set]
            [propagators.infra.cells.value :as value]
            [propagators.compiler.model.context :as context]
            [propagators.compiler.compiler.dispatch :as compiler-dispatch]
            [propagators.compiler.model.env :as env]
            [propagators.compiler.model.operator-value :as operator-value]
            [propagators.compiler.operators.call-graph :as call-graph]
            [propagators.infra.datastructures.compound-object :as obj]
            [propagators.infra.datastructures.compound-object.network-slot :as network-slot]
            [propagators.infra.datastructures.dependency :as dependency]
            [propagators.infra.datastructures.event :as event]
            [propagators.infra.datastructures.tms.distributed :as tms]
            [propagators.infra.ids :as ids]
            [propagators.infra.layered :as layered]
            [propagators.infra.message :refer [message]]
            [propagators.infra.network :as net]
            [propagators.compiler.lowering.declaration-effects :as nb]
            [propagators.infra.propagator :as prop]
            [propagators.infra.datastructures.behavior.core :as behavior]
            [propagators.infra.datastructures.behavior.arithmetic :as behavior-arithmetic]))

(defn stable-node-id [& seed]
  (ids/derived-id seed))

(defn node-id [{:keys [seed path]} role]
  (stable-node-id seed path role))

(defn strongest-or-nothing
  [network id]
  (if (contains? (net/net-env network) id)
    (net/network-cell-strongest network id)
    value/nothing))

(defn seed-cell [network id v]
  (nb/seed-cell (nb/ensure-cell network id) id v))

(defn new-cell
  ([state role] (new-cell state role value/nothing))
  ([{:keys [net] :as state} role v]
   (let [id (node-id state role)]
     [(assoc state :net (if (value/nothing? v)
                          (nb/ensure-cell net id)
                          (seed-cell net id v)))
      (env/cell-binding id)])))

(defn child [state segment]
  (update state :path conj segment))

(defn add-props [state prop-ids]
  (-> state
      (update :net nb/register-props prop-ids)
      (update :props into prop-ids)))

(defn installer-operator [installer]
  (fn [network arg-ids out-id]
    (let [[prop-id network'] ((apply installer (conj (vec arg-ids) out-id))
                              network)]
      [network' [prop-id] out-id])))

(defn- prop-ids
  [x]
  (vec (if (sequential? x) x [x])))

(def contextual-operator-key ::contextual-operator?)
(def application-activate-key ::application-activate)
(def output-selector-key ::output-selector)

(defn- slot-messages
  [slot-key value-id collection-id network]
  ((network-slot/network-slot-activation slot-key value-id collection-id)
   nil
   nil
   network))

(defn- cons-operator
  []
  (letfn [(plan [arg-ids out-id]
            (let [arg-ids (vec arg-ids)
                  [head-id tail-id collection-id]
                  (case (count arg-ids)
                    2 [(first arg-ids) (second arg-ids) out-id]
                    3 [(first arg-ids) (second arg-ids) (nth arg-ids 2)]
                    (throw (ex-info "p:cons expects head+tail or head+tail+collection"
                                    {:arg-ids arg-ids})))]
              {:head-id head-id
               :tail-id tail-id
               :collection-id collection-id}))]
    (operator-value/operator-closure
     {:name 'p:cons
      :output-selector (fn [arg-ids fallback-id]
                         (if (= 3 (count arg-ids))
                           (nth (vec arg-ids) 2)
                           fallback-id))
      :install (fn [network arg-ids out-id]
                 (let [{:keys [head-id tail-id collection-id]} (plan arg-ids out-id)
                       [ids network'] ((obj/p:cons head-id tail-id collection-id)
                                       network)]
                   [network' (prop-ids ids) collection-id]))
      :activate (fn [network _context-id arg-ids out-id]
                  (let [{:keys [head-id tail-id collection-id]} (plan arg-ids out-id)]
                    (into (slot-messages :car head-id collection-id network)
                          (slot-messages :cdr tail-id collection-id network))))})))

(def list-empty-marker :compiler-2/list-empty)

(defn declare-list
  [state element-bindings out-id]
  (let [element-ids (mapv env/binding-id element-bindings)]
    (when-not (every? some? element-ids)
      (throw (ex-info "list elements must compile to cells"
                      {:bindings element-bindings})))
    (let [[state' empty-binding] (new-cell state :list-empty list-empty-marker)
          empty-id (env/binding-id empty-binding)
          [state'' cons-ids]
          (reduce
           (fn [[state ids] idx]
             (if (zero? idx)
               [state (conj ids out-id)]
               (let [[state' binding] (new-cell state [:list-cons idx])]
                 [state' (conj ids (env/binding-id binding))])))
           [state' []]
           (range (count element-ids)))
          tail-ids (conj (vec (rest cons-ids)) empty-id)
          [installed-prop-ids network']
          (reduce
           (fn [[acc-prop-ids network] [head-id tail-id collection-id]]
             (let [network (reduce nb/ensure-cell network
                                   [head-id tail-id collection-id])
                   [ids network'] ((obj/p:cons head-id tail-id collection-id)
                                   network)]
               [(into acc-prop-ids (prop-ids ids)) network']))
           [[] (:net state'')]
           (map vector element-ids tail-ids cons-ids))]
      [(-> state''
           (assoc :net (if (empty? element-ids)
                         (seed-cell network' out-id list-empty-marker)
                         network'))
           (add-props installed-prop-ids))
       (env/cell-binding out-id)])))

(defn- list-topology
  [network element-ids out-id]
  (let [state {:net network
               :seed [:compiler-2/list out-id]
               :path []
               :props []
               :applications []}
        [compiled _binding]
        (declare-list state (mapv env/cell-binding element-ids) out-id)]
    {:net (:net compiled)
     :props (:props compiled)}))

(defn list-application-effects
  "Declare one reactive cons topology for an ordinary runtime application."
  [network element-ids out-id]
  ((requiring-resolve
    'propagators.compiler.lowering.topology-effects/declare-once)
   network
   [:list out-id]
   out-id
   #(list-topology % element-ids out-id)))

(defn list-compiler-operands
  [compile-k state operand-forms out-id k]
  (let [base-path (:path state)
        forms (vec operand-forms)]
    (letfn [(step [state idx bindings]
              (if (= idx (count forms))
                (let [[state' binding] (declare-list state bindings out-id)]
                  #(k state' binding))
                (fn []
                  (compile-k
                   (child state [:list-element idx])
                   (nth forms idx)
                   (fn [state' binding]
                     #(step (assoc state' :path base-path)
                            (inc idx)
                            (conj bindings binding)))))))]
      (step state 0 []))))

(defn list-operator
  []
  (operator-value/operator-closure
   {:name 'list
    :compiler-activate
    (fn [_compile* network _context-id arg-ids out-id]
      (list-application-effects network arg-ids out-id))
    :compiler-operands list-compiler-operands}))

(defn- accessor-operator
  "car and cdr are ordinary slot accessors with a fixed key. All three use
  the same live wiring so no raw member copy can escape premise tracking."
  [name fixed-key]
  (let [bind-arity (if fixed-key 2 3)
        plan (fn [network args out]
               (let [args (vec args)
                     read? (= (count args) (dec bind-arity))]
                 (when-not (or read? (= (count args) bind-arity))
                   (throw (ex-info (if fixed-key
                                     (str name " expects collection or value+collection")
                                     "p:slot expects key+collection or key+value+collection")
                                   {:arg-ids args})))
                 {:key (or fixed-key (net/network-cell-strongest network (first args)))
                  :field (if read? out (peek (pop args)))
                  :collection (peek args)
                  :read? read?}))]
    (operator-value/operator-closure
     {:name name
      :output-selector (fn [args out] (if (= (count args) bind-arity) (last args) out))
      :install
      (fn [network args out]
        (let [{:keys [key field collection read?]} (plan network args out)
              result (if read? out collection)
              slot (when (and read? (not (value/unusable? key)))
                     (obj/existing-slot-cell-id network key collection field))]
          (cond
            (value/unusable? key) [network [] result]
            ;; Reusing an existing port copies values outward only. Until the
            ;; field is known, let nested reads send demand back through p:slot.
            (and slot (not (value/nothing? (net/network-cell-strongest network slot))))
            [network [] slot]
            :else (let [[id n] ((obj/p:slot key field collection) network)]
                    [n [id] result]))))
      :activate
      (fn [network _context-id args out]
        (let [{:keys [key field collection]} (plan network args out)]
          (cond
            (value/nothing? key) []
            (value/contradiction? key) [(message field value/contradiction)
                                        (message collection value/contradiction)]
            :else (slot-messages key field collection network))))})))

(defn slot-operator
  "Generic compiler-2 `p:slot`.

  `(p:slot 'field coll)` reads a symbol-keyed field into the expression result.
  `(p:slot 'field value coll)` connects the cell and field bidirectionally.
  Existing compound protocols may use other key values."
  []
  (accessor-operator 'p:slot nil))

(defn contextual-operator?
  [operator]
  (if (operator-value/operator-closure? operator)
    (operator-value/operator-contextual? operator)
    (true? (-> operator meta contextual-operator-key))))

(defn application-activate
  [operator]
  (if (operator-value/operator-closure? operator)
    (operator-value/operator-activate operator)
    (-> operator meta application-activate-key)))

(defn output-id
  [operator arg-ids fallback-id]
  (if (operator-value/operator-closure? operator)
    (operator-value/operator-output-id operator arg-ids fallback-id)
    (if-let [select-output (-> operator meta output-selector-key)]
      (select-output arg-ids fallback-id)
      fallback-id)))

(defn- behavior-projection?
  [v]
  (and (contains? (obj/public-slot-keys v) behavior/base-layer)
       (contains? (obj/public-slot-keys v) behavior/summary-layer)))

(defn- unwrap-behavior-current
  [v]
  (cond
    (behavior-projection? v) (behavior/base-value v)
    (behavior/behavior-value? v) (unwrap-behavior-current
                                  (behavior/strongest-value v))
    :else v))

(defn- unwrap-compiler-value
  [v]
  (-> v
      tms/distributed-base-value
      dependency/unwrap
      event/reading
      unwrap-behavior-current))

(declare dependency-sources)

(defn- wrap-primitive-result
  [claim-id result arg-values arg-contents]
  (let [sources (apply set/union #{} (map dependency-sources arg-values))]
    (let [result* (if (or (empty? sources)
                          (value/unusable? result))
                    result
                    (dependency/dependency-value result sources))]
      (or (tms/distributed-result-update claim-id result* arg-contents)
          result*))))

(defn- supported-conflict [claim-id args previous]
  (let [owner (tms/distributed-result-update claim-id true args)]
    (tms/distributed-projection-update claim-id owner value/contradiction previous)))

(defn- temporal-result [network out-id f args contents bases claim-id supported?]
  ;; The same node observes the signal across changes of premise support.
  ;; Only the surrounding claim, not the clock, belongs to a support set.
  (when-let [delta (event/lift [:compiler-2/primitive out-id #{}] f contents bases)]
    (when-not (value/nothing? delta)
      (if supported?
        (let [previous (net/network-cell-content network out-id)
              claim (get (tms/distributed-slots previous) (tms/claim-slot-key claim-id))
              history (event/merge-content (if claim (tms/claim-value claim) value/nothing) delta)]
          (if (value/contradiction? history)
            (supported-conflict claim-id args previous)
            (tms/distributed-result-update claim-id history args)))
        delta))))

(defn- primitive-messages
  [f current-net arg-ids out-id]
  (let [values (mapv #(net/network-cell-strongest current-net %) arg-ids)
        args (mapv #(net/network-cell-content current-net %) arg-ids)
        bases (mapv unwrap-compiler-value values)
        support (->> args
                     (filter tms/distributed-value?)
                     (mapcat tms/distributed-supports)
                     (map (juxt tms/support-premise tms/support-source tms/support-kind-value))
                     set)
        claim-id [:compiler-2/primitive out-id support]
        contents (if (seq support)
                   (mapv #(if (tms/distributed-projection? %2) (tms/distributed-base-value %2) %1)
                         args values)
                   args)]
    (cond
      (some value/nothing? args) []

      ;; A temporal disagreement must stay retractable. A permanent
      ;; contradiction or a withdrawn premise is handled by its own layer.
      (and (some value/contradiction? bases)
           (some true? (map #(and (value/contradiction? %1)
                                  (not (event/event-protocol-value? %2)))
                            values args)))
      (if (seq support)
        [(message out-id (supported-conflict claim-id args (net/network-cell-content current-net out-id)))]
        (mapv #(message out-id %) (filter value/contradiction? args)))

      (and (some value/nothing? bases)
           (some true? (map #(and (value/nothing? %1)
                                  (not (event/event-protocol-value? %2)))
                            bases contents)))
      (when-let [update (tms/distributed-state-update args)] [(message out-id update)])

      (some event/event-protocol-value? contents)
      (when-let [v (temporal-result current-net out-id f args contents bases claim-id (seq support))]
        [(message out-id v)])

      :else
      [(message out-id (wrap-primitive-result claim-id (apply f bases) values args))])))

(defn primitive-operator
  "Compile-2-local primitive wrapper that waits for partial inputs."
  [f]
  (operator-value/propagator-operator
   {:name :primitive
    :activate (fn [current-net inputs outputs _context-id]
                (primitive-messages f current-net inputs (first outputs)))}))

(defn- dependency-sources
  [v]
  (if (dependency/dependency-value? v)
    (dependency/sources v)
    #{}))

(defn contextual-primitive-operator
  "Primitive wrapper that reads the implicit compiler-2 context cell and emits
  a dependency value."
  [f]
  (operator-value/propagator-operator
   {:name :contextual-primitive
    :contextual? true
    :input-selector (fn [arg-ids _fallback-id context-id]
                      (into [context-id] arg-ids))
    :activate (fn [current-net inputs outputs _context-id]
                (let [context-id (first inputs)
                      arg-ids (subvec (vec inputs) 1)
                      out-id (first outputs)]
                  (if-not (prop/concrete-inputs? current-net inputs)
                    []
                    (let [context-value (net/network-cell-strongest current-net
                                                                    context-id)
                          arg-values (mapv #(net/network-cell-strongest current-net %)
                                           arg-ids)
                          bases (mapv unwrap-compiler-value arg-values)
                          unusable-input? (apply value/any-unusable-values? bases)
                          base-result (if unusable-input?
                                        value/nothing
                                        (apply f bases))]
                      (if (or unusable-input?
                              (value/unusable? base-result))
                        []
                        [(message out-id
                                  (dependency/dependency-value
                                   base-result
                                   (conj (apply set/union
                                                (map dependency-sources
                                                     arg-values))
                                         (context/dependency-source
                                          context-value))))])))))}))

(defn behavior-operator
  "Compiler-2 operator wrapper for behavior-history stdlib operators."
  [op f]
  (with-meta
    (fn [network arg-ids out-id]
      (let [[prop-id network']
            ((apply (behavior-arithmetic/behavior-propagator op f)
                    (conj (vec arg-ids) out-id))
             network)]
        [network' [prop-id] out-id]))
    {application-activate-key
     (fn [current-net _context-id arg-ids out-id]
       (behavior-arithmetic/behavior-messages op f arg-ids out-id current-net))}))

(defn execute-sub-env-operator []
  (operator-value/operator-closure
   {:name 'execute-sub-env
    :compiler-activate
    (fn [compile* network _context-id arg-ids out-id]
      (let [[expr-id parent-env-id & watch-ids] (vec arg-ids)
            child-env-id (stable-node-id :compiler-2 :execute-sub-env out-id)]
        ((requiring-resolve
          'propagators.compiler.lowering.application/execute-sub-env-messages-with)
         compile*
         parent-env-id
         expr-id
         child-env-id
         out-id
         network)))
    :install (fn [network arg-ids out-id]
               (let [[expr-id parent-env-id & watch-ids] (vec arg-ids)
                     child-env-id (stable-node-id :compiler-2 :execute-sub-env out-id)
                     [prop-id installed]
                     (((requiring-resolve
                        'propagators.compiler.lowering.application/p:execute-sub-env)
                       parent-env-id
                       expr-id
                       watch-ids
                       child-env-id
                       out-id)
                      network)]
                 [installed [prop-id] out-id]))
    :activate (fn [network _context-id arg-ids out-id]
                (let [[expr-id parent-env-id & _watch-ids] (vec arg-ids)
                      child-env-id (stable-node-id :compiler-2 :execute-sub-env out-id)]
                  ((requiring-resolve
                    'propagators.compiler.lowering.application/execute-sub-env-messages)
                   parent-env-id
                   expr-id
                   child-env-id
                   out-id
                   network)))}))

(defn- sync-update
  [network id]
  (let [content (net/network-cell-content network id)
        strongest (net/network-cell-strongest network id)]
    (cond
      (tms/distributed-value? content)
      (tms/distributed-forward-update content)

      (or (value/contradiction? content)
          (event/event-content? content)
          ((requiring-resolve 'propagators.infra.datastructures.behavior/behavior-value?) content))
      content

      (not (value/unusable? strongest))
      strongest

      :else nil)))

(defn- sync-messages
  [network a b]
  (layered/bidirectional-transport-messages sync-update network a b))

(declare forward-sync-messages)

(defn- chain-forward-sync-messages
  [network ids]
  (into []
        (mapcat (fn [[a b]]
                  (forward-sync-messages network a b)))
        (partition 2 1 ids)))

(defn- chain-sync-messages
  [network ids]
  (into []
        (mapcat (fn [[a b]]
                  (sync-messages network a b)))
        (partition 2 1 ids)))

(defn- forward-sync-messages
  [network a b]
  (layered/forward-transport-messages sync-update network a b))

(defn mono-sync-messages
  "Forward one cell with the same layered content policy as `->`."
  [network from-id to-id]
  (forward-sync-messages network from-id to-id))

(defn- sync-chain-ids
  [name arg-ids]
  (let [arg-ids (vec arg-ids)]
    (when (< (count arg-ids) 2)
      (throw (ex-info (str name " expects at least two arguments")
                      {:arg-ids arg-ids})))
    arg-ids))

(defn- sync-output-id
  [arg-ids fallback-id]
  [(or (peek (vec arg-ids)) fallback-id)])

(defn sync-operator []
  (operator-value/propagator-operator
   {:name '->
    :prepare-network
    (fn [network {:keys [inputs outputs]}]
      (if (some #(event/protocol-cell? network %) inputs)
        (reduce event/mark-protocol-cell network outputs)
        network))
    :output-selector sync-output-id
    :input-selector (fn [arg-ids _fallback-id _context-id]
                      (sync-chain-ids '-> arg-ids))
    :activate (fn [current-net inputs _outputs _context-id]
                (chain-forward-sync-messages current-net inputs))}))

(defn- switch-ids
  [arg-ids fallback-id]
  (let [[value-id condition-id explicit-out-id] (vec arg-ids)
        out-id (or explicit-out-id fallback-id)]
    (when-not (and value-id condition-id out-id
                   (<= 2 (count arg-ids) 3))
      (throw (ex-info "switch expects value, condition, and optional output"
                      {:arg-ids arg-ids})))
    [value-id condition-id out-id]))

(defn- signal [content strongest]
  (if (tms/distributed-projection? strongest)
    (tms/distributed-base-value strongest)
    content))

(defn- versions [raw]
  (when (tms/distributed-value? raw)
    (:tms/premises (tms/tms-view (tms/distributed-slots raw)))))

(defn- branch-supports [raw states]
  (when states
    (for [s (tms/distributed-supports raw)]
      (assoc (tms/support-data s) :support/epoch
             (some-> (get states (tms/support-premise s)) tms/epoch)))))

(defn- selection [out-id condition guard raw selected result]
  (let [inputs [guard selected]
        gate-states (versions condition)
        arm-states (versions raw)
        claims (set (concat (mapcat event/supports inputs)
                            (branch-supports condition gate-states)
                            (branch-supports raw arm-states)))
        pending? (or (value/nothing? result) (not (event/compatible? inputs)))
        evidence (into (event/combined-evidence inputs)
                       (filter :timestamp) (value/contradiction-provenance result))]
    ;; A new guard revision supersedes the whole previous selection.
    ;; At the same revision an arm can become available or conflict.
    [(message out-id
              (event/event-fact
               {:input-id out-id :source [:event/derived :conditional out-id]
                :timestamp {:condition (update-vals (or gate-states {}) tms/epoch)
                            :guard (event/stamps (event/latest-facts guard))
                            :premises (update-vals (or arm-states {}) tms/epoch)
                            :rejected (if (value/contradiction? selected) 1 0)
                            :selected (event/stamps (event/latest-facts selected))
                            :valid (if pending? 0 1)}
                :source-state (if pending? event/retracted-state event/active-state)
                :evidence evidence :supports claims :value (when-not pending? result)}))]))

(defn unavailable-guard
  "Withdraw a versioned selection even before either arm exists.
  Ordinary, unversioned guards wait for usable data."
  [network condition-id out-id has-else?]
  (let [strongest (net/network-cell-strongest network condition-id)
        current (unwrap-compiler-value strongest)
        current (if (and (not has-else?) (false? current)) value/nothing current)]
    (when (value/unusable? current)
      (let [raw (net/network-cell-content network condition-id)
            guard (signal raw strongest)]
        (cond
          (or (event/event-protocol-value? guard)
              (and (tms/distributed-value? raw)
                   (some #(and (tms/claim? %) (event/event-protocol-value? (tms/claim-value %)))
                         (vals (tms/distributed-slots raw)))))
          (selection out-id raw guard nil nil current)
          (tms/distributed-value? raw)
          (when-let [state (tms/distributed-state-update [raw])] [(message out-id state)]))))))

(defn selected-messages
  "Publish only the selected branch, with the current guard and arm evidence."
  [network condition-id arm then? out-id]
  (let [strongest (net/network-cell-strongest network condition-id)
        condition (unwrap-compiler-value strongest)]
    (when (and (not (value/unusable? condition)) (= then? (boolean condition)))
      (let [raw (net/network-cell-content network condition-id)
            guard (signal raw strongest)]
        (cond
          (event/event-protocol-value? guard)
          (let [v (net/network-cell-strongest network arm)
                content (net/network-cell-content network arm)]
            (selection out-id raw guard content (signal content v) (unwrap-compiler-value v)))
          (tms/distributed-value? raw)
          (primitive-messages (fn [_ x] x) network [condition-id arm] out-id)
          :else (forward-sync-messages network arm out-id))))))

(defn- switch-messages
  [network value-id condition-id out-id]
  (let [condition (unwrap-compiler-value
                   (net/network-cell-strongest network condition-id))]
    (cond
      (value/contradiction? condition)
      ;; Only a permanent conflict may poison a one-time branch gate.
      (when (value/contradiction? (net/network-cell-content network condition-id))
        [(message out-id value/contradiction)])
      (value/unusable? condition) []
      condition (forward-sync-messages network value-id out-id)
      :else [])))

(defn switch-operator []
  (operator-value/propagator-operator
   {:name 'switch
    :output-selector (fn [arg-ids fallback-id]
                       (let [[_value-id _condition-id explicit-out-id] (vec arg-ids)]
                         [(or explicit-out-id fallback-id)]))
    :input-selector (fn [arg-ids fallback-id _context-id]
                      (let [[value-id condition-id _out-id] (switch-ids arg-ids fallback-id)]
                        [value-id condition-id]))
    :activate (fn [current-net inputs outputs _context-id]
                (let [[value-id condition-id] inputs
                      [out-id] outputs]
                  (switch-messages current-net value-id condition-id out-id)))}))

(defn select-operator []
  (operator-value/propagator-operator
   {:name 'select
    :output-selector (fn [arg-ids fallback-id]
                       (let [[_condition-id _then-id _else-id explicit-out-id]
                             (vec arg-ids)]
                         [(or explicit-out-id fallback-id)]))
    :input-selector (fn [arg-ids _fallback-id _context-id]
                      (when-not (<= 3 (count arg-ids) 4)
                        (throw (ex-info "select expects condition, then, else, and optional output"
                                        {:arg-ids arg-ids})))
                      (subvec (vec arg-ids) 0 3))
    :activate (fn [current-net inputs outputs _context-id]
                (let [[condition-id then-id else-id] inputs
                      [out-id] outputs
                      condition (unwrap-compiler-value
                                 (net/network-cell-strongest current-net
                                                            condition-id))]
                  (if (value/unusable? condition)
                    (or (unavailable-guard current-net condition-id out-id true)
                        (when (value/contradiction? condition)
                          [(message out-id value/contradiction)]))
                    (selected-messages current-net condition-id (if condition then-id else-id)
                                       (boolean condition) out-id))))}))

(defn branch-operator []
  (operator-value/propagator-operator
   {:name 'branch
    :output-selector (fn [arg-ids _fallback-id]
                       (let [[_condition-id _then-in then-out _else-in else-out]
                             (vec arg-ids)]
                         (when-not (and then-out else-out (= 5 (count arg-ids)))
                           (throw (ex-info "branch expects condition, then-in, then-out, else-in, and else-out"
                                           {:arg-ids arg-ids})))
                         [then-out else-out]))
    :input-selector (fn [arg-ids _fallback-id _context-id]
                      (let [[condition-id then-in _then-out else-in _else-out]
                            (vec arg-ids)]
                        [condition-id then-in else-in]))
    :activate (fn [current-net inputs outputs _context-id]
                (let [[condition-id then-in else-in] inputs
                      [then-out else-out] outputs
                      condition (unwrap-compiler-value
                                 (net/network-cell-strongest current-net
                                                            condition-id))]
                  (cond
                    (value/contradiction? condition)
                    [(message then-out value/contradiction)
                     (message else-out value/contradiction)]

                    (value/unusable? condition)
                    []

                    condition
                    (forward-sync-messages current-net then-in then-out)

                    :else
                    (forward-sync-messages current-net else-in else-out))))}))

(defn- predicate-messages
  [network pred value-id out-id]
  (let [v (net/network-cell-strongest network value-id)]
    (cond
      ;; Test the payload, keeping the support of a changing list tail.
      (and (= pred :empty-list) (not (value/contradiction? v)))
      (primitive-messages #(= list-empty-marker %) network [value-id] out-id)

      (value/nothing? v)
      []

      (value/contradiction? v)
      [(message out-id (case pred
                         :contradiction true
                         :value false
                         false))]

      :else
      [(message out-id
                (case pred
                  :nothing false
                  :contradiction false
                  :value true
                  :symbol (core/symbol? v)
                  :string (core/string? v)
                  :number (core/number? v)
                  :boolean (or (true? v) (false? v))
                  :cell (ids/node-id? v)
                  :network (net/net? v)
                  :closure ((requiring-resolve
                             'propagators.compiler.model.closure-value/closure-info?)
                            v)
                  :behavior ((requiring-resolve
                              'propagators.infra.datastructures.behavior/behavior-value?)
                             v)
                  :tms (tms/distributed-value? v)
                  false))])))

(defn predicate-operator
  [name pred]
  (operator-value/propagator-operator
   {:name name
    :output-selector (fn [arg-ids fallback-id]
                       (let [[_value-id explicit-out-id] (vec arg-ids)]
                         [(or explicit-out-id fallback-id)]))
    :input-selector (fn [arg-ids _fallback-id _context-id]
                      (let [[value-id _out-id] (vec arg-ids)]
                        (when-not (and value-id (<= 1 (count arg-ids) 2))
                          (throw (ex-info (str name " expects value and optional output")
                                          {:arg-ids arg-ids})))
                        [value-id]))
    :activate (fn [current-net inputs outputs _context-id]
                (predicate-messages current-net pred (first inputs) (first outputs)))}))

(defn bi-sync-operator []
  (operator-value/propagator-operator
   {:name '<->
    :output-selector sync-output-id
    :input-selector (fn [arg-ids _fallback-id _context-id]
                      (sync-chain-ids '<-> arg-ids))
    :activate (fn [current-net inputs _outputs _context-id]
                (chain-sync-messages current-net inputs))}))

(defn- add-default-tms-bindings
  [bindings]
  ((requiring-resolve
    'propagators.compiler.operators.tms/add-distributed-tms-bindings)
   bindings))

(defn- operator-bindings
  [operator-builder]
  (add-default-tms-bindings
   [['+ (operator-builder core/+)]
    ['- (operator-builder core/-)]
    ['* (operator-builder core/*)]
    ['/ (operator-builder core//)]
    ['< (operator-builder core/<)]
    ['<= (operator-builder core/<=)]
    ['> (operator-builder core/>)]
    ['>= (operator-builder core/>=)]
    ['= (operator-builder core/=)]
    ['not (operator-builder core/not)]
    ['str (operator-builder core/str)]
    ['switch (switch-operator)]
    ['select (select-operator)]
    ['branch (branch-operator)]
    ['nothing? (predicate-operator 'nothing? :nothing)]
    ['contradiction? (predicate-operator 'contradiction? :contradiction)]
    ['value? (predicate-operator 'value? :value)]
    ['symbol? (predicate-operator 'symbol? :symbol)]
    ['string? (predicate-operator 'string? :string)]
    ['number? (predicate-operator 'number? :number)]
    ['boolean? (predicate-operator 'boolean? :boolean)]
    ['cell? (predicate-operator 'cell? :cell)]
    ['network? (predicate-operator 'network? :network)]
    ['closure? (predicate-operator 'closure? :closure)]
    ['behavior? (predicate-operator 'behavior? :behavior)]
    ['tms? (predicate-operator 'tms? :tms)]
    ['p:cons (cons-operator)]
    ['list (list-operator)]
    ['empty-list? (predicate-operator 'empty-list? :empty-list)]
    ['p:slot (slot-operator)]
    ['p:car (accessor-operator "p:car" :car)]
    ['p:cdr (accessor-operator "p:cdr" :cdr)]
    ['cons (cons-operator)]
    ['car (accessor-operator "car" :car)]
    ['cdr (accessor-operator "cdr" :cdr)]
    ['call-graph (call-graph/call-graph-operator)]
    ['p:call-graph (call-graph/call-graph-operator)]
    ['execute-sub-env (execute-sub-env-operator)]
    ['-> (sync-operator)]
    ['<-> (bi-sync-operator)]]))

(defn default-bindings []
  (conj (vec (operator-bindings primitive-operator))
        ['apply (var-get (requiring-resolve
                         'propagators.compiler.lowering.linked-application/apply-operator))]))

(defn dependency-bindings []
  (operator-bindings contextual-primitive-operator))

(defn ^:deprecated behavior-bindings []
  (default-bindings))

(defn tms-bindings
  "Primitive and TMS bindings, without deprecated temporal behavior operators."
  []
  ((requiring-resolve
    'propagators.compiler.operators.tms/add-distributed-tms-bindings)
   (default-bindings)))

(defn ^:deprecated behavior-tms-bindings []
  ((requiring-resolve
    'propagators.compiler.operators.behavior/behavior-tms-bindings)))
