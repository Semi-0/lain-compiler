(ns propagators.compiler.model.env.access
  (:require [propagators.infra.cells.value :as value]
            [propagators.compiler.model.env.binding :as binding]
            [propagators.compiler.model.env.index :as index]
            [propagators.infra.core :as core]
            [propagators.infra.datastructures.compound-object :as obj]
            [propagators.infra.graph :as graph]
            [propagators.infra.gur :as gur]
            [propagators.infra.ids :as ids]
            [propagators.infra.install :as i]
            [propagators.infra.message :refer [message]]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]
            [propagators.infra.propagator :as prop]
            [propagators.infra.runner :as runner]
            [propagators.infra.stdlib.prop :as stdlib-prop]))

(defn- reference-copy [scope source target]
  (gur/declare-prop
   (binding/stable-node-id scope source target)
   [:lexical-access/reference scope]
   [source] [target]
   (fn [_ _ network]
     (let [content (net/network-cell-content network source)]
       (if (value/nothing? content) [] [(message target content)])))))

(defn- follow [network sym frame out seen]
  (when (seen frame)
    (throw (ex-info "Cyclic lexical environment" {:frame frame})))
  (let [owner (index/owner network frame)
        key [:lexical-access frame sym out]
        activate
        (fn [_ _ g]
          (let [{:keys [parent-id locals]} (index/frame-info g frame)
                object (obj/as-accessor-network (net/network-cell-strongest g owner))
                descriptors (obj/accessor-parent-ids object [frame sym])
                local (when-not (seq descriptors) (index/local-binding-id g frame sym))]
            (cond
              (seq descriptors)
              {:effects (mapv #(reference-copy key % out) descriptors)}
              local [(message out (binding/cell-binding local))]
              (and parent-id (not (contains? locals sym)))
              {:effects [(follow g sym parent-id out (conj seen frame))]}
              :else [])))]
    ;; A read must not create a missing slot. Keep observing the owner for a
    ;; newly declared local, even after an ancestor has supplied an answer.
    (gur/declare-prop (binding/stable-node-id key) [:lexical-access/route sym]
                      [owner] [out] activate)))

(defn p:lexical-access-local-first [sym env-id out-id]
  (fn [network]
    (let [g (reduce nb/ensure-cell network [env-id out-id])
          effect (follow g sym env-id out-id #{})
          [_ installed] (core/eval-activation-result {:effects [effect]} g)]
      [[(:id effect)] installed])))

(defn reference-name
  "Recover the lexical name even before a pending reference has a binding."
  [network reference-id]
  (let [g (net/net-graph network)
        inputs #(graph/node-input-ids (get g %))
        label #(prop/prop-name (net/network-env-lookup network %))]
    (first (for [reader (inputs reference-id)
                 :when (= :lexical-access/binding-reference (label reader))
                 answer (inputs reader)
                 route (inputs answer)
                 :let [tag (label route)]
                 :when (and (vector? tag) (= :lexical-access/route (first tag)))]
             (second tag)))))

(defn p:binding-reference
  "A writable reference to the canonical binding; preserve full cell evidence."
  [binding-answer-id reference-id]
  (let [key [:compiler-2 :binding-reference binding-answer-id reference-id]
        activate (fn [_ _ network]
                   (if-let [bound-id (some-> (net/network-cell-strongest network binding-answer-id)
                                            binding/binding-id)]
                     (if (= bound-id reference-id)
                       []
                       {:effects [(reference-copy [key :read] bound-id reference-id)
                                  (reference-copy [key :write] reference-id bound-id)]})
                     []))]
    (fn [network]
      (let [network (reduce nb/ensure-cell network [binding-answer-id reference-id])
            [id installed] ((prop/construct-propagator
                             (binding/stable-node-id key :prop)
                             :lexical-access/binding-reference activate [binding-answer-id] [reference-id]) network)]
        [[id] installed]))))

(defn p:binding-value [binding-answer-id value-answer-id]
  (let [key [:compiler-2 :binding-value binding-answer-id value-answer-id]
        activate
        (fn [_ _ network]
          (if-let [bound-id (some-> (net/network-cell-strongest
                                     network binding-answer-id)
                                    binding/binding-id)]
            {:effects (-> (i/context network [key bound-id])
                          (i/install :binding-value stdlib-prop/id
                                     bound-id value-answer-id)
                          i/effects)}
            []))]
    (fn [network]
      (let [network (reduce nb/ensure-cell network
                            [binding-answer-id value-answer-id])
            [prop-id installed]
            ((prop/construct-propagator
              (binding/stable-node-id key :prop)
              :lexical-access/binding-value
              activate [binding-answer-id] [])
             network)]
        [[prop-id] installed]))))

(defn resolve-binding [network environment-id sym]
  (when-not (ids/node-id? environment-id)
    (throw (ex-info "Compiler environment must be a live environment cell"
                    {:environment environment-id})))
  (if-let [id (index/lexical-binding-id network sym environment-id)]
    (binding/cell-binding id)
    (let [answer-id (binding/stable-node-id :resolve-binding environment-id sym)
          [props installed]
          ((p:lexical-access-local-first sym environment-id answer-id)
           (nb/ensure-cell network answer-id))
          settled (runner/completed-network
                   (runner/run-network props installed))
          answer (net/network-cell-strongest settled answer-id)]
      (when-not (value/unusable? answer) answer))))

(defn resolve-binding-id [network environment-id sym]
  (or (index/lexical-binding-id network sym environment-id)
      (some-> (resolve-binding network environment-id sym)
              binding/binding-id)))
