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
            [propagators.infra.gur :as gur]
            [propagators.infra.ids :as ids]
            [propagators.infra.layered :as layered]
            [propagators.infra.message :refer [message]]
            [propagators.infra.network :as net]
            [propagators.compiler.lowering.declaration-effects :as nb]
            [propagators.infra.propagator :as prop]
            [propagators.infra.datastructures.behavior.core :as behavior]
            [propagators.infra.datastructures.behavior.arithmetic :as behavior-arithmetic])
  (:import [java.nio.charset StandardCharsets]
           [java.util UUID]))

(defn stable-node-id [& seed]
  (ids/->NodeId
   (UUID/nameUUIDFromBytes
    (.getBytes (pr-str seed) StandardCharsets/UTF_8))))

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

(defn- concrete-copy-activation
  [[source-id] [target-id] network]
  [(message target-id (net/network-cell-content network source-id))])

(defn- live-accessor-link-effects
  [network slot-key value-id collection]
  (vec
   (mapcat
    (fn [parent-id]
      (cond
        (= parent-id value-id)
        []

        (not (ids/node-id? parent-id))
        []

        (not (contains? (net/net-env network) parent-id))
        []

        :else
        [(gur/declare-prop
          (stable-node-id :compiler-2 :live-accessor-link
                          slot-key parent-id value-id :inbound)
          [parent-id]
          [value-id]
          (prop/concrete-propagator concrete-copy-activation))]))
    (obj/accessor-parent-ids collection slot-key))))

(defn- live-accessor-activation
  [slot-key value-id collection-id]
  (prop/concrete-propagator
   (fn [_inputs _outputs network]
     (let [collection
           (-> network
               (net/network-cell-strongest collection-id)
               obj/as-accessor-network)]
       (cond
         (value/contradiction? collection)
         []

         :else
         {:effects
          (live-accessor-link-effects network slot-key value-id collection)})))))

(defn- install-live-accessor
  [network slot-key installer value-id collection-id result-id]
  (let [[slot-prop with-slot]
        ((installer value-id collection-id) network)
        watcher-id
        (stable-node-id :compiler-2 :live-accessor
                        slot-key value-id collection-id)
        [watcher-prop installed]
        ((prop/construct-propagator
          watcher-id
          [:compiler-2/live-accessor slot-key]
          (live-accessor-activation slot-key value-id collection-id)
          [collection-id]
          [])
         with-slot)]
    [installed [slot-prop watcher-prop] result-id]))

(defn- accessor-plan
  [name arg-ids out-id]
  (let [arguments (vec arg-ids)]
    (case (count arguments)
      1 {:value-id out-id
         :collection-id (first arguments)
         :result-id out-id}
      2 {:value-id (first arguments)
         :collection-id (second arguments)
         :result-id (second arguments)}
      (throw
       (ex-info (str name " expects collection or value+collection")
                {:arg-ids arguments})))))

(defn- concrete-copy-activation
  [[source-id] [target-id] network]
  [(message target-id (net/network-cell-content network source-id))])

(defn- live-accessor-link-effects
  [network slot-key value-id collection]
  (vec
   (mapcat
    (fn [parent-id]
      (cond
        (= parent-id value-id)
        []

        (not (ids/node-id? parent-id))
        []

        (not (contains? (net/net-env network) parent-id))
        []

        :else
        [(gur/declare-prop
          (stable-node-id :compiler-2 :live-accessor-link
                          slot-key parent-id value-id :inbound)
          [parent-id]
          [value-id]
          (prop/concrete-propagator concrete-copy-activation))]))
    (obj/accessor-parent-ids collection slot-key))))

(defn- live-accessor-activation
  [slot-key value-id collection-id]
  (prop/concrete-propagator
   (fn [_inputs _outputs network]
     (let [collection
           (-> network
               (net/network-cell-strongest collection-id)
               obj/as-accessor-network)]
       (cond
         (value/contradiction? collection)
         []

         :else
         {:effects
          (live-accessor-link-effects network slot-key value-id collection)})))))

(defn- install-live-accessor
  [network slot-key installer value-id collection-id result-id]
  (let [[slot-prop with-slot]
        ((installer value-id collection-id) network)
        watcher-id
        (stable-node-id :compiler-2 :live-accessor
                        slot-key value-id collection-id)
        [watcher-prop installed]
        ((prop/construct-propagator
          watcher-id
          [:compiler-2/live-accessor slot-key]
          (live-accessor-activation slot-key value-id collection-id)
          [collection-id]
          [])
         with-slot)]
    [installed [slot-prop watcher-prop] result-id]))

(defn- accessor-plan
  [name arg-ids out-id]
  (let [arguments (vec arg-ids)]
    (case (count arguments)
      1 {:value-id out-id
         :collection-id (first arguments)
         :result-id out-id}
      2 {:value-id (first arguments)
         :collection-id (second arguments)
         :result-id (second arguments)}
      (throw
       (ex-info (str name " expects collection or value+collection")
                {:arg-ids arguments})))))

(defn- accessor-operator
  [slot-key installer name]
  (operator-value/operator-closure
   {:name name
    :output-selector
    (fn [arg-ids fallback-id]
      (cond
        (= 2 (count arg-ids))
        (second (vec arg-ids))

        :else
        fallback-id))
    :install
    (fn [network arg-ids out-id]
      (let [{:keys [value-id collection-id result-id]}
            (accessor-plan name arg-ids out-id)]
        (install-live-accessor network slot-key installer
                               value-id collection-id result-id)))
    :activate
    (fn [network _context-id arg-ids out-id]
      (let [{:keys [value-id collection-id]}
            (accessor-plan name arg-ids out-id)]
        (slot-messages slot-key value-id collection-id network)))}))

(defn- slot-key-messages
  [network slot-key-id value-id collection-id]
  (let [slot-key (net/network-cell-strongest network slot-key-id)]
    (cond
      (value/nothing? slot-key) []
      (value/contradiction? slot-key) [(message value-id value/contradiction)
                                       (message collection-id value/contradiction)]
      :else (slot-messages slot-key value-id collection-id network))))

(defn slot-operator
  "Generic compiler-2 `p:slot`.

  `(p:slot 'field coll)` reads a symbol-keyed field into the expression result.
  `(p:slot 'field value coll)` connects the cell and field bidirectionally.
  Existing compound protocols may use other key values."
  []
  (letfn [(plan [arg-ids out-id]
            (let [arg-ids (vec arg-ids)
                  [slot-key-id value-id collection-id result-id read?]
                  (case (count arg-ids)
                    2 [(first arg-ids) out-id (second arg-ids) out-id true]
                    3 [(first arg-ids) (second arg-ids) (nth arg-ids 2) (nth arg-ids 2) false]
                    (throw (ex-info "p:slot expects key+collection or key+value+collection"
                                    {:arg-ids arg-ids})))]
              {:slot-key-id slot-key-id
               :value-id value-id
               :collection-id collection-id
               :result-id result-id
               :read? read?}))]
    (operator-value/operator-closure
     {:name 'p:slot
      :output-selector (fn [arg-ids fallback-id]
                         (if (= 3 (count arg-ids))
                           (nth (vec arg-ids) 2)
                           fallback-id))
      :install (fn [network arg-ids out-id]
                 (let [{:keys [slot-key-id value-id collection-id result-id read?]}
                       (plan arg-ids out-id)
                       slot-key (net/network-cell-strongest network slot-key-id)]
                   (if (value/unusable? slot-key)
                     [network [] result-id]
                     (if read?
                       (let [[cell-id prop-ids network']
                             (obj/install-slot-access network
                                                      slot-key
                                                      collection-id
                                                      value-id)]
                         [network' prop-ids cell-id])
                       (let [[id network'] ((obj/p:slot slot-key
                                                       value-id
                                                       collection-id)
                                            network)]
                         [network' [id] result-id])))))
      :activate (fn [network _context-id arg-ids out-id]
                  (let [{:keys [slot-key-id value-id collection-id]}
                        (plan arg-ids out-id)]
                    (slot-key-messages network slot-key-id value-id collection-id)))})))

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

(defn- unwrap-event-current
  [v]
  (cond
    (event/event-projection? v)
    (let [values (vals (event/active-values v))]
      (cond
        (empty? values) value/nothing
        (apply = values) (first values)
        :else value/contradiction))

    (or (event/event-content? v)
        (event/event-fact? v))
    (unwrap-event-current (event/strongest-value v))

    :else v))

(defn- unwrap-compiler-value
  [v]
  (-> v
      tms/distributed-base-value
      dependency/unwrap
      unwrap-event-current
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

(defn- event-lift-message
  [claim-id f arg-contents bases]
  (when-let [update (event/lift claim-id f arg-contents bases)]
    (when-not (value/nothing? update)
      update)))

(defn- primitive-messages
  [f current-net arg-ids out-id]
  (let [arg-values (mapv #(net/network-cell-strongest current-net %) arg-ids)
        arg-contents (mapv #(net/network-cell-content current-net %) arg-ids)
        bases (mapv unwrap-compiler-value arg-values)
        support-version
        (->> arg-contents
             (filter tms/distributed-value?)
             (mapcat tms/distributed-supports)
             (map (fn [support]
                     [(tms/premise support)
                      (tms/support-source support)
                     (tms/support-kind-value support)]))
             set)
        claim-id [:compiler-2/primitive out-id support-version]]
    (cond
      (some value/contradiction? bases)
      []

      (some value/contradiction? arg-contents)
      []

      (some #(or (event/event-content? %)
                 (event/event-fact? %)
                 (event/event-projection? %))
            arg-contents)
      (if-let [update (event-lift-message claim-id f arg-contents bases)]
        [(message out-id update)]
        [])

      (some value/nothing? bases)
      (if-let [update (tms/distributed-state-update arg-contents)]
        [(message out-id update)]
        [])

      :else
      [(message out-id
                (wrap-primitive-result claim-id
                                       (apply f bases)
                                       arg-values
                                       arg-contents))])))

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

      ((requiring-resolve 'propagators.infra.datastructures.behavior/behavior-value?)
       content)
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

(defn selected-messages
  "Only the selected branch can publish. Its condition and current value
  contribute evidence together, even when the value is a literal."
  [network condition-id arm then? out-id]
  (let [read-value #(unwrap-compiler-value (net/network-cell-strongest network %))
        condition (read-value condition-id)
        guard (net/network-cell-content network condition-id)]
    (cond
      (or (value/unusable? condition) (not= then? (boolean condition))) []
      (event/event-content? guard)
      (let [selected (net/network-cell-content network arm)
            result (read-value arm)
            evidence (event/combined-evidence [guard selected])]
        ;; A nested expression may still be catching up to the new input.
        (when (and (not (value/unusable? result)) (event/compatible? [guard selected]))
          [(message out-id
                    (event/event-fact
                     {:input-id out-id :source [:event/derived :conditional out-id]
                      :timestamp {:guard (event/combined-evidence [guard])
                                  :selected (event/combined-evidence [selected])}
                      :evidence evidence :value result}))]))
      (tms/distributed-value? guard)
      (primitive-messages (fn [_ x] x) network [condition-id arm] out-id)
      :else (forward-sync-messages network arm out-id))))

(defn- switch-messages
  [network value-id condition-id out-id]
  (let [condition (unwrap-compiler-value
                   (net/network-cell-strongest network condition-id))]
    (cond
      (value/contradiction? condition) [(message out-id value/contradiction)]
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
                  (cond
                    (value/contradiction? condition)
                    [(message out-id value/contradiction)]

                    (value/unusable? condition)
                    []

                    condition
                    (forward-sync-messages current-net then-id out-id)

                    :else
                    (forward-sync-messages current-net else-id out-id))))}))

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
    ['p:slot (slot-operator)]
    ['p:car (accessor-operator :car obj/p:car "p:car")]
    ['p:cdr (accessor-operator :cdr obj/p:cdr "p:cdr")]
    ['cons (cons-operator)]
    ['car (accessor-operator :car obj/p:car "car")]
    ['cdr (accessor-operator :cdr obj/p:cdr "cdr")]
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
