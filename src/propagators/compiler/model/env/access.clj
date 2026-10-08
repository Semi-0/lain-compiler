(ns propagators.compiler.model.env.access
  (:require [propagators.infra.cells.value :as value]
            [propagators.compiler.model.env.binding :as binding]
            [propagators.infra.core :as core]
            [propagators.infra.datastructures.compound-object :as obj]
            [propagators.infra.gur :as gur]
            [propagators.infra.ids :as ids]
            [propagators.infra.install :as i]
            [propagators.infra.message :refer [message]]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]
            [propagators.infra.propagator :as prop]
            [propagators.infra.runner :as runner]
            [propagators.infra.stdlib.prop :as stdlib-prop]))

(defn- declared-slot-ids
  [network sym frame-id]
  (set (keep (fn [id]
                          (let [name (prop/prop-name (net/network-lookup-propagator network id))]
                            (when (and (vector? name) (= 4 (count name))
                                       (= [:lexical-access/slot sym] (subvec name 0 2))
                                       (= frame-id (nth name 3)))
                              (nth name 2))))
             (nb/neighbor-propagator-ids network frame-id))))

(defn local-slot-ids
  "Outer endpoints of a slot declaration, including unfilled slots."
  [network sym frame-id]
  (let [declared (declared-slot-ids network sym frame-id)]
    (if (seq declared)
      declared
      (into (set (keys (get (obj/slot-declarations-for network frame-id) sym)))
            (when-let [id (obj/existing-slot-cell-id network sym frame-id)] [id])))))

(defn- reserved-local? [network sym frame-id]
  (some (fn [id]
          (let [names (net/network-cell-strongest network id)]
            (and (set? names) (contains? names sym))))
        (local-slot-ids network binding/env-local-bindings-key frame-id)))

(defn- declared-local? [network sym frame-id frame]
  (or (obj/accessor-source-slot-present? frame sym)
      (seq (declared-slot-ids network sym frame-id))
      (let [names (obj/accessor-source-slot-value frame binding/env-local-bindings-key)]
        (and (set? names) (contains? names sym)))))

(defn- p:local-slot-gates [sym]
  (fn [frame-id local-id parent-id]
    (prop/construct-propagator
     (binding/stable-node-id :local-slot-gate sym frame-id local-id parent-id)
     [:lexical-access/local-slot sym]
     (fn [_ _ network]
       (let [candidate (net/network-cell-strongest network frame-id)]
         (if (value/unusable? candidate)
           []
           (let [frame (obj/as-accessor-network candidate)
                 target (if (declared-local? network sym frame-id frame) local-id parent-id)]
             [(message target true)]))))
     [frame-id] [local-id parent-id])))

(defn- local-binding [sym frame out]
  (fn [ctx]
    (-> ctx
        (i/slot sym :binding-slot frame)
        (i/slot binding/binding-value-key :binding :binding-slot)
        (i/copy :binding out))))

(defn- existing-local-binding [network sym frame-id out-id]
  (let [slots (local-slot-ids network sym frame-id)
        descriptors (set (mapcat #(local-slot-ids network binding/binding-value-key %) slots))]
    (when (= 1 (count descriptors))
      (-> (i/context network [:compiler-2 :local-access sym frame-id out-id])
          (i/$ {:descriptor (first descriptors) :out out-id})
          (i/copy :descriptor :out)))))

(defn lexical-answer-id [environment-id sym]
  (binding/stable-node-id :compiler-2 :lexical-access environment-id sym :binding))

(defn- parent-binding [sym parent-id frame out]
  (fn [ctx]
    (let [parent-context (if parent-id
                           (i/$ ctx {:parent parent-id})
                           (i/slot ctx binding/env-parent-key :parent frame))
          answer-id (lexical-answer-id (i/cell-id parent-context :parent) sym)]
      (-> parent-context
          (i/$ {:parent-answer answer-id})
          (i/recur [:parent] :parent-answer)
          (i/copy :parent-answer out)))))

(defn lexical-access-declaration [sym]
  (gur/recursive-declaration
   (symbol (str "compiler-2-lexical-access-" sym))
   (fn [ctx [frame-id] out-id]
     (let [parents (local-slot-ids (:net ctx) binding/env-parent-key frame-id)
           parent-id (when (= 1 (count parents)) (first parents))]
      (if-let [local (existing-local-binding (:net ctx) sym frame-id out-id)]
       local
       (-> ctx
         (i/$ {:frame frame-id :out out-id})
         (i/install :local-or-parent (p:local-slot-gates sym)
                    :frame :local-present :local-missing)
         (i/when-named :local-binding :local-present
                       (local-binding sym :frame :out))
         (i/when-named :parent-frame :local-missing
                       (parent-binding sym parent-id :frame :out))))))))

(defn lexical-access-id [sym]
  (gur/stable-node-id [:compiler-2 :lexical-access sym]))

(defn- ensure-closure [network sym closure-id]
  (let [candidate (net/network-cell-strongest network closure-id)]
    (cond
      (value/nothing? candidate)
      (nb/seed-cell network closure-id (lexical-access-declaration sym))
      (gur/recursive-closure? candidate) network
      (value/contradiction? candidate) network
      :else
      (throw (ex-info "Lexical access closure cell contains an unsupported value"
                      {:symbol sym :closure-id closure-id :value candidate})))))

(defn p:lexical-access-local-first [sym env-id out-id]
  (fn [network]
    (if (seq (local-slot-ids network sym env-id))
      (let [ctx (or (existing-local-binding network sym env-id out-id)
                    (-> (i/context network [:compiler-2 :local-access sym env-id out-id])
                        (i/$ {:frame env-id :out out-id})
                        ((local-binding sym :frame :out))))
            result (i/result ctx)
            [_ installed] (core/eval-activation-result result network)]
        [(mapv :id (filter #(= :network/declare-propagator (:op %)) (:effects result))) installed])
      (let [closure-id (lexical-access-id sym)
          prepared (reduce nb/ensure-cell network [closure-id env-id out-id])
          seeded (ensure-closure prepared sym closure-id)
          effect (gur/apply-closure-effect closure-id [env-id] out-id)
          [_ installed] (core/eval-activation-result effect seeded)]
        [[(:id effect)] installed]))))

(defn existing-binding-id
  "Inspect declared slot endpoints, never the lexical address index."
  [network sym environment-id]
  (loop [frame-id environment-id seen #{}]
    (if (contains? seen frame-id)
      (throw (ex-info "Lexical environment has a cyclic parent" {:environment frame-id}))
      (let [slots (local-slot-ids network sym frame-id)
            descriptors (mapcat #(local-slot-ids network binding/binding-value-key %) slots)
            bindings (set (keep #(some-> (net/network-cell-strongest network %) binding/binding-id)
                                descriptors))]
        (if (seq slots)
          (when (= 1 (count bindings)) (first bindings))
          (if (reserved-local? network sym frame-id)
            nil
            (let [parents (local-slot-ids network binding/env-parent-key frame-id)]
              (if (= 1 (count parents))
                (recur (first parents) (conj seen frame-id))
                nil))))))))

(defn- reference-copy [scope source target]
  (gur/declare-prop
   (binding/stable-node-id scope source target)
   [:lexical-access/reference scope]
   [source] [target]
   (fn [_ _ network]
     (let [content (net/network-cell-content network source)]
       (if (value/nothing? content) [] [(message target content)])))))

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
  (if-let [id (existing-binding-id network sym environment-id)]
    (binding/cell-binding id)
    (let [answer-id (lexical-answer-id environment-id sym)
          [props installed]
          ((p:lexical-access-local-first sym environment-id answer-id)
           (nb/ensure-cell network answer-id))
          settled (runner/completed-network
                   (runner/run-network props installed))
          answer (net/network-cell-strongest settled answer-id)]
      (when-not (value/unusable? answer) answer))))

(defn resolve-binding-id [network environment-id sym]
  (or (existing-binding-id network sym environment-id)
      (some-> (resolve-binding network environment-id sym)
              binding/binding-id)))
