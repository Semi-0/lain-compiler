(ns propagators.compiler.model.env.topology
  (:require [propagators.infra.cells.value :as value]
            [propagators.compiler.model.env.binding :as binding]
            [propagators.compiler.model.env.index :as index]
            [propagators.infra.datastructures.compound-object.slot :as slot]
            [propagators.infra.ids :as ids]
            [propagators.infra.install :as i]
            [propagators.infra.network-builder :as nb]
            [propagators.infra.network-patch :as patch]
            [propagators.infra.propagator :as prop]))

(defn p:environment-slot
  "Name the actual compound slot relationship, including its outer endpoints."
  [slot-key element-id collection-id]
  (prop/construct-propagator
   (binding/stable-node-id :environment-slot slot-key element-id collection-id)
   [:lexical-access/slot slot-key element-id collection-id]
   (slot/slot-activation slot-key element-id collection-id)
   [element-id collection-id] [element-id collection-id]))

(defn- environment-slot [ctx slot-key element collection]
  (let [scope (:scope ctx)
        element-id (i/cell-id ctx element)
        collection-id (i/cell-id ctx collection)]
    (-> (assoc ctx :scope [:compiler-2 :environment-slot slot-key element-id collection-id])
        (i/install [:environment-slot slot-key]
                   (partial p:environment-slot slot-key) element-id collection-id)
        (assoc :scope scope))))

(defn- metadata-id [environment-id role]
  (binding/stable-node-id :environment-metadata environment-id role))

(defn- declared-prop-ids [effects]
  (->> effects
       (tree-seq sequential? seq)
       (filter #(= :network/declare-propagator (:op %)))
       (mapv :id)))

(defn- commit [ctx]
  (let [{:keys [effects messages]} (i/result ctx)
        network (reduce (fn [current declaration]
                          (second (patch/apply-root-patch declaration current)))
                        (:net ctx)
                        (concat effects messages))]
    [(declared-prop-ids effects) network]))

(defn- p:extend-chain [chain-id scope-id out-id]
  ((prop/primitive-propagator
    :lexical-access/extend-chain
    (fn [chain scope]
      (if (or (value/unusable? chain) (value/unusable? scope))
        value/nothing
        (conj (vec chain) scope))))
   chain-id scope-id out-id))

(defn- p:inc-depth [depth-id out-id]
  ((prop/primitive-propagator
    :lexical-access/inc-depth
    (fn [depth]
      (if (value/unusable? depth) value/nothing (inc depth))))
   depth-id out-id))

(defn p:scope-frame
  ([parent-id child-id]
   (p:scope-frame parent-id child-id #{}))
  ([parent-id child-id local-names]
   (when (= parent-id child-id)
     (throw (ex-info "An environment frame cannot parent itself"
                     {:environment child-id})))
   (let [key [:compiler-2 :sub-env parent-id child-id]
         scope-id (metadata-id child-id :scope)
         parent-chain-id (metadata-id parent-id :chain)
         child-chain-id (metadata-id child-id :chain)
         parent-depth-id (metadata-id parent-id :depth)
         child-depth-id (metadata-id child-id :depth)
         local-names-id (metadata-id child-id :local-bindings)]
     (fn [network]
       (let [[props installed]
             (-> (i/context network key)
                 (environment-slot binding/env-parent-key parent-id child-id)
                 (environment-slot binding/env-scope-key scope-id child-id)
                 (environment-slot binding/env-local-bindings-key local-names-id child-id)
                 (environment-slot binding/env-scope-chain-key parent-chain-id parent-id)
                 (i/install :chain-extend p:extend-chain
                            parent-chain-id scope-id child-chain-id)
                 (environment-slot binding/env-scope-chain-key child-chain-id child-id)
                 (environment-slot binding/env-depth-key parent-depth-id parent-id)
                 (i/install :depth-inc p:inc-depth parent-depth-id child-depth-id)
                 (environment-slot binding/env-depth-key child-depth-id child-id)
                 (i/tell scope-id [:env/child child-id])
                 (i/tell local-names-id (set local-names))
                 commit)]
         [props (index/declare-frame-addresses installed child-id scope-id
                                                child-chain-id parent-id)])))))

(defn p:root-frame
  ([env-id] (p:root-frame env-id #{}))
  ([env-id local-names]
   (let [key [:compiler-2 :root-env env-id]
         scope-id (metadata-id env-id :scope)
         chain-id (metadata-id env-id :chain)
         depth-id (metadata-id env-id :depth)
         local-names-id (metadata-id env-id :local-bindings)
         root-scope [:env/root env-id]]
     (fn [network]
       (let [[props installed]
             (-> (i/context (nb/ensure-cell network env-id) key)
                 (environment-slot binding/env-scope-key scope-id env-id)
                 (environment-slot binding/env-scope-chain-key chain-id env-id)
                 (environment-slot binding/env-depth-key depth-id env-id)
                 (environment-slot binding/env-local-bindings-key local-names-id env-id)
                 (i/tell scope-id root-scope)
                 (i/tell chain-id [root-scope])
                 (i/tell depth-id 0)
                 (i/tell local-names-id (set local-names))
                 commit)]
         [props (index/declare-frame-addresses installed env-id scope-id
                                                chain-id)])))))

(defn p:declare-canonical-local [sym env-id binding-id]
  (let [key [:compiler-2 :canonical-local env-id sym binding-id]
        slot-id (binding/stable-node-id key :slot)
        descriptor-id (binding/stable-node-id key :descriptor)]
    (fn [network]
      (let [[props installed]
            (-> (i/context network key)
                (environment-slot sym slot-id env-id)
                (i/tell descriptor-id (binding/cell-binding binding-id))
                (environment-slot binding/binding-value-key descriptor-id slot-id)
                commit)]
        [props (index/declare-binding-address installed env-id sym binding-id)]))))

(defn p:reserve-canonical-local
  ([sym env-id binding-id]
   (p:reserve-canonical-local sym env-id binding-id nil))
  ([sym env-id binding-id owner]
   (fn [network]
     (let [[props declared]
           ((p:declare-canonical-local sym env-id binding-id) network)]
       [props (index/reserve-binding-address declared env-id sym
                                             binding-id owner)]))))

(defn- declared-binding-id [env-id sym candidate]
  (or (binding/binding-id candidate)
      (binding/stable-node-id :declared-binding env-id sym)))

(defn declare-bindings [network env-id bindings]
  (when-not (ids/node-id? env-id)
    (throw (ex-info "Compiler environment must be a live environment cell"
                    {:environment env-id})))
  (reduce
   (fn [{:keys [net props] :as result} [sym candidate]]
     (let [id (declared-binding-id env-id sym candidate)
           net (if (binding/binding-id candidate)
                 (nb/ensure-cell net id)
                 (nb/seed-cell (nb/ensure-cell net id) id candidate))
           [new-props net] ((p:declare-canonical-local sym env-id id) net)]
       (assoc result :net net :props (into props new-props))))
   {:net (nb/ensure-cell network env-id) :env env-id :props []}
   bindings))

(defn declare-root [network env-id bindings]
  (let [bindings (vec bindings)
        [scope-props scoped]
        ((p:root-frame env-id (set (map first bindings))) network)
        declared (declare-bindings scoped env-id bindings)]
    {:net (:net declared) :env env-id
     :props (into (vec scope-props) (:props declared))}))

(defn declare-child [network parent-id child-id bindings]
  (when-not (and (ids/node-id? parent-id) (ids/node-id? child-id))
    (throw (ex-info "Child environments require live environment cells"
                    {:parent parent-id :child child-id})))
  (let [bindings (vec bindings)
        [scope-props scoped]
        ((p:scope-frame parent-id child-id (set (map first bindings))) network)
        declared (declare-bindings scoped child-id bindings)]
    {:net (:net declared) :env child-id
     :props (into (vec scope-props) (:props declared))}))
