(ns propagators.compiler.compiler.handlers
  "Active continuation-based compiler-2 handlers."
  (:require [propagators.compiler.language.ast :as ast]
            [propagators.compiler.compiler.declarations :as declarations]
            [propagators.compiler.operators.tms :as tms]
            [propagators.compiler.operators.let-premise :as let-premise]
            [propagators.compiler.model.env :as env]
            [propagators.compiler.model.env.access :as access]
            [propagators.compiler.compiler.basis :as h]
            [propagators.compiler.lowering.lazy-topology :as lazy-topology]
            [propagators.compiler.model.operator-value :as operator-value]
            [propagators.compiler.common.cps :as cps]
            [propagators.compiler.common.core :as common]
            [propagators.compiler.lowering.declaration-effects :as nb]))

(defn- finish
  [k [state binding]]
  (cps/continue k state binding))

(defn compile-literal
  [_compile-k state expr k]
  (let [candidate (ast/value expr)]
    (let [[declared binding] (h/new-cell state :literal candidate)]
      (finish k (declarations/declare-operator-description declared binding candidate)))))

(defn- compile-accessed-symbol
  [state sym reference-id k]
  (let [binding-id (h/stable-node-id :lexical-access (:env state) sym)
        network (-> (:net state)
                    (nb/ensure-cell binding-id)
                    (nb/ensure-cell reference-id))
        [access-props with-access]
        ((env/p:lexical-access-local-first sym (:env state) binding-id) network)
        [value-props compiled]
        ((access/p:binding-reference binding-id reference-id) with-access)
        declared (-> state (assoc :net compiled)
                     (h/add-props (into (vec access-props) value-props)))]
    (finish k (declarations/declare-operator-description
               declared (env/cell-binding reference-id)
               (h/strongest-or-nothing compiled reference-id)))))

(defn compile-symbol
  [_compile-k state expr k]
  (let [sym (ast/name expr)
        {:keys [status binding/id]} (env/lexical-binding-status (:net state) sym (:env state))
        target (or id (h/stable-node-id :compiler-2 :binding (:env state) sym))]
    (case status
      :found (finish k (declarations/declare-operator-description
                        (update state :net nb/ensure-cell id) (env/cell-binding id)
                        (h/strongest-or-nothing (:net state) id)))
      :missing
      (if (and (:application/caller state) (not= :definition-target (peek (:path state))))
        ;; An application reading a free name must keep listening to its
        ;; captured frame. Reserving a local here would shadow a later binding.
        (compile-accessed-symbol state sym target k)
        (cps/continue k (-> state
                            (update :net nb/ensure-cell target)
                            (declarations/reserve-fixed-local sym target))
                      (env/cell-binding target)))
      (compile-accessed-symbol state sym target k))))

(defn compile-sequence
  [compile-k state expr k]
  (cps/compile-seq compile-k state (ast/body expr) k))

(defn- install-initializer [state target sym source ordinal]
  (let [premise [target (let-premise/clause ordinal)]
        installer (tms/p:distributed-premise-output
                   premise (let-premise/source-tag target sym) [] premise 1
                   (env/binding-id source) target)
        [id n] (installer (:net state))]
    (h/add-props (assoc state :net n) [id])))

(defn compile-let
  [compile-k state expr k]
  (let [bindings (ast/bindings expr)
        names (mapv first bindings)
        [scope locals] (declarations/declare-local-cells state :let-env names)
        ;; let-cell reserves names without making a claim. A literal nil is an AST node.
        entries (filterv second bindings)
        finish (fn [s binding]
                 (cps/continue k (assoc s :env (:env state) :path (:path state)) binding))]
    (cps/compile-args
     compile-k scope (mapv second entries)
     (fn [s sources]
       (let [wired (reduce-kv
                    (fn [s i source]
                      (let [sym (first (entries i))
                            target (env/binding-id (locals sym))]
                        (install-initializer s target sym source (inc i))))
                    s sources)]
         (cps/call compile-k (h/child wired :body) (ast/body expr) finish))))))

(defn compile-when-topology
  [compile-k state expr k]
  (let [base-path (:path state)]
    (cps/call
     compile-k (h/child state :condition) (ast/condition expr)
     (fn [state' condition-binding]
       (let [condition-id (env/binding-id condition-binding)]
         (when-not condition-id
           (throw (ex-info "when condition must compile to a cell"
                           {:condition condition-binding})))
         (finish k
                 (lazy-topology/install-when-topology-with
                  (:compiler state')
                  (assoc state' :path base-path)
                  condition-id
                  (ast/body expr))))))))

(defn compile-if-topology
  [compile-k state expr k]
  (let [base-path (:path state)]
    (cps/call
     compile-k (h/child state :condition) (ast/condition expr)
     (fn [compiled condition-binding]
       (if-let [condition-id (env/binding-id condition-binding)]
         (finish k
                 (lazy-topology/install-if-topology-with
                  (:compiler compiled)
                  (assoc compiled :path base-path)
                  condition-id
                  (ast/args expr)))
         (throw (ex-info "if condition must compile to a cell"
                         {:condition condition-binding})))))))

(defn compile-network
  [_compile-k state expr k]
  (finish k (declarations/declare-closure state
                                          (ast/inputs expr)
                                          (ast/output expr)
                                          (ast/body expr))))

(defn compile-def
  [compile-k state expr k]
  (let [body (ast/body expr)
        name (ast/name expr)
        path (:path state)]
    (cps/call
     compile-k (h/child state :definition-target) (ast/sym name)
     (fn [target-state target]
       (let [value-state (h/child (assoc target-state :path path) :definition-value)]
         (if body
           (cps/call compile-k value-state body
                     (fn [compiled source]
                       (finish k (declarations/declare-definition
                                  (assoc compiled :path path) name target source))))
           (let [[declared source] (h/new-cell value-state :unfilled)]
             (finish k (declarations/declare-definition
                        (assoc declared :path path) name target source)))))))))

(defn compile-operator
  [compile-k state expression continuation]
  (let [base-path (:path state)]
    (cps/call
     compile-k
     (h/child (common/with-path state base-path) :operator)
     (ast/operator expression)
     (fn [compiled-state operator-binding]
       (continuation
        (common/with-path compiled-state base-path)
        operator-binding)))))

(defn compile-argument-cells
  [compile-k state operand-forms continuation]
  (cps/compile-args compile-k state operand-forms continuation))

(defn- continue-with-application-topology
  [continuation application-context operator-binding fallback-result-id
   state argument-bindings]
  (let [[declared result-binding]
        (declarations/declare-application-topology
         (merge state application-context)
         operator-binding argument-bindings fallback-result-id)]
    (cps/continue continuation declared result-binding)))

(defn dispatch-application
  [compile-k continuation state operator-binding
   operand-forms fallback-result-id]
  (let [compiler-operands
        (operator-value/operator-compiler-operands
         (declarations/known-operator-declaration state operator-binding))
        application-context
        (select-keys state
                     [:context-id
                      :application/app-id
                      :application/operator-ast])]
    (if (fn? compiler-operands)
      (compiler-operands
       compile-k state operand-forms fallback-result-id continuation)
      (compile-argument-cells
       compile-k state operand-forms
       (partial continue-with-application-topology
                continuation application-context
                operator-binding fallback-result-id)))))

(defn compile-application
  [compile-k state expr k]
  (compile-operator
   compile-k state expr
   (fn [operator-state operator-binding]
     (let [[application-state fallback-result-id]
           (declarations/declare-application-context operator-state expr)]
       (dispatch-application
        compile-k k application-state operator-binding
        (ast/args expr) fallback-result-id)))))

(defn continue-with-cell [continuation state binding]
  (if (env/binding-id binding)
    (cps/continue continuation state binding)
    (throw (ex-info "Compiler handler did not return a cell" {:binding binding}))))
