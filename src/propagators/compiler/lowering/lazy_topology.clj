(ns propagators.compiler.lowering.lazy-topology
  "Availability and boolean branches declare same-network topology once."
  (:require [propagators.compiler.compiler.basis :as h]
            [propagators.compiler.compiler.dispatch :as compiler-dispatch]
            [propagators.compiler.model.env :as env]
            [propagators.compiler.model.operator-value :as operator-value]
            [propagators.compiler.lowering.declaration-effects :as core]
            [propagators.compiler.lowering.returned-outputs :as returned-outputs]
            [propagators.infra.gur :as gur]
            [propagators.infra.ids :as ids]
            [propagators.infra.message :refer [message]]))

(defn lexical-context
  [state]
  (select-keys state [:env :seed :path :context-id :application/caller]))

(defn- branch-effects
  [compile* context role body branch-key network result-id]
  (let [body-state (-> context
                       (h/child role)
                       (assoc :net (core/begin network)
                              :props [] :applications [] :compiler compile*))
        [compiled binding] (compile* body-state body)
        body-result-id (env/binding-id binding)]
    (if (ids/node-id? body-result-id)
      (update (core/result (:net compiled)) :effects into
              (if-let [guard (:guard context)]
                [(gur/declare-prop
                  (gur/stable-node-id [branch-key body-result-id result-id])
                  [:compiler-2/selected role] [guard body-result-id] [result-id]
                  (fn [_ _ n]
                    (h/selected-messages n guard body-result-id (= :then role) result-id)))]
                (returned-outputs/copy-output-boundary nil branch-key body-result-id result-id)))
      (throw (ex-info "Conditional body must return a cell"
                      {:role role :binding binding})))))

(defn branch-callable
  [compile* context role body branch-key]
  (gur/recursive-closure
   [:compiler/branch branch-key]
   (fn [{:keys [network]} _argument-ids result-id]
     (branch-effects compile* context role body branch-key network result-id))))

(defn- declare-branch
  [compile* state role condition-id body result-id guard]
  (let [key [:compiler-2/conditional (:seed state) (:path state) role result-id]
        closure-id (gur/stable-node-id [key :body-closure])
        callable (branch-callable compile* (assoc (lexical-context state) :guard guard) role body key)
        declaration {:effects [(gur/declare-cell closure-id)
                               (gur/apply-closure-effect closure-id [] result-id)]
                     :messages [(message closure-id callable)]}
        effect (gur/when-effect
                key condition-id
                (constantly declaration))
        [_ installed] (core/eval-activation-result effect (:net state))]
    (-> state (assoc :net installed) (h/add-props [(:id effect)]))))

(defn install-when-topology-with
  [compile* state condition-id body]
  (let [[prepared binding] (h/new-cell state :when-result)]
    [(declare-branch compile* prepared :body condition-id body
                     (env/binding-id binding) nil)
     binding]))

(defn install-when-topology
  [state condition-id body]
  (install-when-topology-with compiler-dispatch/default-compiler
                              state
                              condition-id
                              body))

(defn- gate-effect
  [state role operator input-ids output-id & [result-id has-else?]]
  (let [activate (operator-value/operator-activate operator)]
    (gur/declare-prop
     (h/node-id state role) [:compiler-2/conditional role]
     input-ids (cond-> [output-id] result-id (conj result-id))
     (fn [_ _ network]
       (cond-> (activate network (:context-id state) input-ids output-id)
         result-id (into (h/unavailable-guard network (first input-ids) result-id has-else?)))))))

(defn- declare-boolean-gates
  [state condition-id result-id has-else?]
  (let [true-id (h/node-id state :if-true)
        negated-id (h/node-id state :if-negated)
        then-id (h/node-id state :if-then-ready)
        else-id (h/node-id state :if-else-ready)
        gates [(gate-effect state :if-not (h/primitive-operator not)
                            [condition-id] negated-id result-id has-else?)
               (gate-effect state :if-then-gate (h/switch-operator)
                            [true-id condition-id] then-id)
               (gate-effect state :if-else-gate (h/switch-operator)
                            [true-id negated-id] else-id)]
        activation {:effects (into (mapv gur/declare-cell
                                         [true-id negated-id then-id else-id])
                                   gates)
                    :messages [(message true-id true)]}
        [_ installed] (core/eval-activation-result activation (:net state))]
    {:state (-> state (assoc :net installed) (h/add-props (mapv :id gates)))
     :then-id then-id :else-id else-id}))

(defn install-if-topology-with
  [compile* state condition-id branches]
  (if (contains? #{1 2} (count branches))
    (let [[prepared binding] (h/new-cell state :if-result)
          result-id (env/binding-id binding)
          {:keys [state then-id else-id]}
          (declare-boolean-gates prepared condition-id result-id (= 2 (count branches)))
          with-then (declare-branch compile* state :then then-id
                                    (first branches) result-id condition-id)]
      [(if (= 2 (count branches))
         (declare-branch compile* with-then :else else-id
                         (second branches) result-id condition-id)
         with-then)
       binding])
    (throw (ex-info "Conditional requires one or two branches"
                    {:branches branches}))))
