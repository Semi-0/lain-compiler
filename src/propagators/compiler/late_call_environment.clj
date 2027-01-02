(ns propagators.compiler.late-call-environment
  "Alpha.4 compiler lexical frames as a backend for abstract call facts."
  (:require [propagators.compiler.model.env :as env]
            [propagators.compiler.model.env.access :as access]
            [propagators.compiler.model.env.binding :as binding]
            [propagators.infra.helpers.task-queue :as queue]
            [propagators.infra.ids :as ids]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]
            [propagators.infra.propagator :as prop]))

(defn read-symbol
  "The compiler's indexed fast path and live fallback for a free or pending name.
   The analyzer only reads the resulting reference."
  [network frame sym]
  (if-let [canonical (env/lexical-binding-id network sym frame)]
    {:network network :props [] :cell canonical}
    (let [answer (binding/stable-node-id :lexical-access frame sym)
          reference (binding/stable-node-id :late-call-reference frame sym)
          [routes routed] ((env/p:lexical-access-local-first sym frame answer) network)
          [copies wired] ((access/p:binding-reference answer reference) routed)]
      {:network wired :props (into (vec routes) copies) :cell reference})))

(defn- allocate-binding [sym]
  [sym (env/cell-binding (ids/new-node-id))])

(defn- declarations [state frame {:keys [net props]}]
  (-> state
      (assoc :network net)
      (update :props into props)
      (assoc-in [:frames (:key frame)] (:id frame))))

(defn- frames-for-target [{:keys [names parameter-names nodes]} state target]
  (let [root (ids/new-node-id)
        root-bindings (into [] (keep (fn [[kind id]]
                                       (when (= :known kind)
                                         (allocate-binding (symbol (names id))))))
                            nodes)
        framed (-> (declarations state {:key [:root target] :id root}
                                  (env/declare-root (:network state) root root-bindings))
                   (assoc-in [:roots target] root))
        by-path (group-by second (filter #(= :parameter (first %)) nodes))]
    (reduce-kv
     (fn [next path parameters]
       (let [id (ids/new-node-id)
             slots (mapv #(allocate-binding (parameter-names (nth % 2))) parameters)]
         (declarations next {:key [path target] :id id}
                       (env/declare-child (:network next) root id slots))))
     framed by-path)))

(defn- reader-for [{:keys [names parameter-names]} state [kind id parameter :as node] target]
  (let [root (get-in state [:roots target])
        {:keys [network props cell]}
        (case kind
          :call (let [id (ids/new-node-id)]
                  {:network (nb/ensure-cell (:network state) id) :props [] :cell id})
          :known (read-symbol (:network state) root (symbol (names id)))
          :external (read-symbol (:network state) root id)
          :parameter (read-symbol (:network state) (get-in state [:frames [id target]])
                                  (parameter-names parameter)))]
    (-> state
        (assoc :network network)
        (update :props into props)
        (assoc-in [:readers [node target]] cell))))

(defn prepare
  "Install real lexical frames. Each candidate has its own presence lane so two
   possible callables can coexist without changing Lain's scalar merge rules."
  [{:keys [nodes edges names] :as plan} targets copy-presence]
  (let [framed (reduce (partial frames-for-target plan)
                       {:network net/empty-net :props [] :frames {} :roots {}
                        :readers {} :names names} targets)
        indexed (reduce (fn [state [node target]] (reader-for plan state node target))
                        framed (for [node nodes target targets] [node target]))
        wired (reduce
               (fn [{:keys [network readers] :as state} [source outputs target]]
                 (let [[id net] ((prop/construct-propagator
                                  :source-analysis/call-candidate
                                  copy-presence [(readers [source target])]
                                  (mapv #(readers [% target]) outputs))
                                 network)]
                   (-> state (assoc :network net) (update :props conj id))))
               indexed (for [[source outputs] edges :when (seq outputs) target targets]
                         [source outputs target]))]
    (-> wired
        (assoc :network (nb/run-propagators (:network wired) (:props wired)))
        (dissoc :props))))

(defn- target-binding [{:keys [network roots names]} [kind name] target]
  (let [root (roots target)
        sym (if (= :known kind) (symbol (names name)) name)]
    [root sym (env/lexical-binding-id network sym root)]))

(defn- declare-missing [network root sym]
  (let [id (ids/new-node-id)
        {:keys [net props]} (env/declare-bindings network root [[sym (env/cell-binding id)]])]
    [net props id]))

(defn reserve [{:keys [network] :as state} node target]
  (let [[root sym cell] (target-binding state node target)]
    (if cell
      state
      (let [[declared tasks] (declare-missing network root sym)]
        (assoc state :network (nb/run-propagators declared tasks))))))

(defn tell [{:keys [network] :as state} node target]
  (let [[root sym cell] (target-binding state node target)]
    (if (and cell (true? (net/network-cell-strongest network cell)))
      state
      (let [[prepared declarations id] (if cell [network [] cell]
                                           (declare-missing network root sym))
            [seeded wakes] (nb/seed-cell! prepared queue/empty-queue id true)]
        (assoc state :network (nb/run-propagators seeded (queue/merge-queues (queue/into-queue declarations) wakes)))))))

(defn call-targets [{:keys [network readers]} node targets]
  (into #{} (filter #(true? (net/network-cell-strongest network (readers [node %])))) targets))
