(ns propagators.compiler.late-call-analysis
  "Bounded, source-only callable flow for indirect calls. No Lain body is evaluated."
  (:require [propagators.compiler.late-call-environment :as lexical]
            [propagators.compiler.source-analysis :as source]
            [propagators.infra.cells.value :as value]
            [propagators.infra.datastructures.compound-object.core :as compound]
            [propagators.infra.helpers.task-queue :as queue]
            [propagators.infra.message :as message]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]
            [propagators.infra.propagator :as prop]))

(defn- edge [state source target]
  (update-in state [:edges source] (fnil conj #{}) target))

(defn- flow-input [networks context [kind id]]
  (cond
    (= kind :external) [:external id]
    (contains? context id) (context id)
    (contains? networks id) [:known id]))

(defn- prune-to-outputs [{:keys [edges outputs] :as plan}]
  (let [reverse (reduce-kv (fn [m from tos]
                             (reduce #(update %1 %2 (fnil conj #{}) from) m tos))
                           {} edges)
        live (loop [pending (seq (keys outputs)) seen #{}]
               (if-let [node (first pending)]
                 (if (contains? seen node)
                   (recur (next pending) seen)
                   (recur (concat (get reverse node) (next pending)) (conj seen node)))
                 seen))]
    (assoc plan :nodes live
           :edges (into {} (keep (fn [[from targets]]
                                   (when (contains? live from)
                                     [from (into #{} (filter live) targets)])))
                        edges)
           :inputs (into #{} (filter #(= :external (first %))) live)
           :seeds (into [] (keep (fn [[kind id :as node]]
                                   (when (= :known kind) [node id]))) live))))

(defn plan
  "Build a call-site-sensitive plan for named fixed-arity calls and forwarded symbol
   arguments. Indirect calls are outputs. Their callees are not traversed."
  [text]
  (let [{:keys [networks names calls parameter-names]} (-> text (source/build-index :map) source/call-flow-facts)
        by-network (group-by :network calls)]
    (letfn [(visit [state path context {:keys [site operator args]}]
              (let [[kind id] operator
                    path' (conj path site)
                    params (get networks id)]
                (cond
                  (contains? context id)
                  (let [output [:call path']]
                    (-> state
                        (assoc-in [:outputs output] {:site site :path path' :parameter id})
                        (edge (context id) output)))

                  (and (= kind :binding) params (= (count args) (count params)))
                  (if (>= (count path) 8)
                    (update state :truncated inc)
                    (let [child (into {} (map (fn [parameter] [parameter [:parameter path' parameter]])) params)
                          wired (reduce (fn [next [parameter arg]]
                                          (if-let [input (flow-input networks context arg)]
                                            (edge next input (child parameter))
                                            next))
                                        state (map vector params args))]
                      (reduce #(visit %1 path' child %2) wired (get by-network id))))

                  :else state)))]
      (-> (reduce #(visit %1 [] {} %2)
                  {:edges {} :outputs {} :truncated 0 :names names :parameter-names parameter-names}
                  (get by-network nil))
          prune-to-outputs))))

(defn- add-map-fact [state node target]
  (if (contains? (get state node) target)
    state
    (update state node (fnil conj #{}) target)))

(defn- map-tell [{:keys [edges]} state node target]
  (loop [pending (conj clojure.lang.PersistentQueue/EMPTY node) state state]
    (if-let [next (peek pending)]
      (if (contains? (get state next) target)
        (recur (pop pending) state)
        (recur (into (pop pending) (get edges next))
               (add-map-fact state next target)))
      state)))

(defn- copy-presence [[input] outputs network]
  (if (true? (net/network-cell-strongest network input))
    (into [] (keep #(when-not (true? (net/network-cell-strongest network %))
                      (message/message % true))) outputs)
    []))

(defn- compound-layout [{:keys [nodes edges]} targets]
  (let [slots (for [node nodes target targets] [node target])
        object (reduce #(compound/add-slot-cell %1 %2 value/nothing)
                       (compound/empty-compound-object) slots)
        id (fn [node target] (compound/slot-cell-id object [node target]))
        wired (reduce (fn [network [source children target]]
                        (second ((prop/construct-propagator
                                  :source-analysis/call-candidate
                                  copy-presence [(id source target)]
                                  (mapv #(id % target) children))
                                 network)))
                      object
                      (for [[source children] edges :when (seq children) target targets]
                        [source children target]))]
    {:network wired :targets targets}))

(defn- compound-tell [{:keys [network] :as state} node target]
  (let [id (compound/slot-cell-id network [node target])]
    (if (true? (net/network-cell-strongest network id))
      state
      (let [[seeded tasks] (nb/seed-cell! network queue/empty-queue id true)]
        (assoc state :network (nb/run-propagators seeded tasks))))))

(defn tell
  "Add a possible callable target at one input. An identical update is a no-op."
  [{:keys [layout plan state targets] :as system} node target]
  (when-not (and (#{:external :known} (first node))
                 (contains? (:nodes plan) node)
                 (contains? targets target))
    (throw (ex-info "Unknown input slot or callable target" {:node node :target target})))
  (assoc system :state (case layout
                        :map (map-tell plan state node target)
                        :compound (compound-tell state node target)
                        :lexical (lexical/tell state node target))))

(defn prepare
  "Install the dependency plan and its known seeds. Extra targets reserve slots
   for future monotone updates in both arms."
  [{:keys [seeds] :as plan} layout extra-targets]
  (let [targets (into (set extra-targets) (map second) seeds)
        initial {:layout layout :plan plan :targets targets
                 :state (case layout
                          :map {}
                          :compound (compound-layout plan targets)
                          :lexical (lexical/prepare plan targets copy-presence))}]
    (reduce (fn [system [node target]] (tell system node target)) initial seeds)))

(defn reserve-input
  "Declare an external slot without a value so the next tell can use a prepared address."
  [{:keys [layout plan state targets] :as system} node target]
  (when-not (and (contains? (:inputs plan) node) (contains? targets target))
    (throw (ex-info "Unknown external slot or target" {:node node :target target})))
  (if (= layout :lexical)
    (assoc system :state (lexical/reserve state node target))
    system))

(defn call-targets [{:keys [layout state targets]} output]
  (case layout
    :map (get state output #{})
    :lexical (lexical/call-targets state output targets)
    :compound (let [network (:network state)]
                (into #{} (filter #(true? (compound/slot-value network [output %]))) targets))))

(defn resolved-targets [{:keys [plan] :as system}]
  (update-vals (:outputs plan)
               (fn [{:keys [path] :as row}]
                 (assoc row :targets (call-targets system [:call path])))))
