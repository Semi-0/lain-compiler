(ns propagators.compiler.model.env.topology
  (:require [propagators.compiler.model.env.binding :as binding]
            [propagators.compiler.model.env.index :as index]
            [propagators.compiler.lowering.declaration-effects :as de]
            [propagators.infra.datastructures.compound-object.network-slot :as slot]
            [propagators.infra.gur :as gur]
            [propagators.infra.ids :as ids]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]
            [propagators.infra.propagator :as prop]))

(defn- deferred? [network]
  (:defer-lexical-slots? (net/network-dict-entry network de/buffer-key)))

(defn- install-entry [network frame key source candidate]
  (let [owner (index/owner network frame)
        address [frame key]
        id (binding/stable-node-id :slot address source)
        ports [source owner]
        name [:compound-object/network-slot address]
        activate (slot/network-slot-activation address source owner)
        record? (deferred? network)
        prepared (-> network (de/ensure-cell frame)
                     (cond-> (or record? (not= frame owner)) (de/register-frame frame))
                     (de/ensure-cell source) (de/seed-cell source candidate))]
    ;; A closure body is a declaration view. Its caller installs the effects.
    (if record?
      [[] (de/emit-effect prepared (gur/declare-prop id name ports ports activate))]
      [[id] (second ((prop/construct-propagator id name activate ports ports) prepared))])))

(defn p:scope-frame
  ([parent child] (p:scope-frame parent child #{}))
  ([parent child names]
   (when (= parent child)
     (throw (ex-info "An environment frame cannot parent itself" {:environment child})))
   (fn [network]
     (let [info (binding/stable-node-id :frame child)
           indexed (index/declare-frame-addresses network child parent info (deferred? network))]
       (install-entry indexed child binding/frame-key info
                      {:parent-id parent :locals (set names)})))))

(defn p:root-frame
  ([env-id] (p:root-frame env-id #{}))
  ([env-id names] (p:scope-frame nil env-id names)))

(defn p:declare-canonical-local [sym env-id binding-id]
  (fn [network]
    (install-entry (index/declare-binding-address network env-id sym binding-id)
                   env-id sym (binding/stable-node-id :descriptor env-id sym binding-id)
                   (binding/cell-binding binding-id))))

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
