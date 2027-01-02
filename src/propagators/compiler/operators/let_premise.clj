(ns propagators.compiler.operators.let-premise
  "Resolve initialized lexical bindings from the evidence on a settled observation."
  (:require [propagators.compiler.compiler.basis :as h]
            [propagators.compiler.common.cps :as cps]
            [propagators.compiler.language.ast :as ast]
            [propagators.compiler.model.env :as env]
            [propagators.compiler.model.operator-value :as operator]
            [propagators.infra.datastructures.tms.distributed :as tms]
            [propagators.infra.network :as net]))

(defn source-tag [target sym] [::binding target sym])
(defn clause [ordinal] (symbol (str "clause-" ordinal)))

(defn- source [network observation sym]
  ;; Include inactive support so a later command can restore a premise.
  (let [content (net/network-cell-content network observation)
        view (tms/tms-view (tms/distributed-slots content))
        claims (concat (vals (tms/active-claims view)) (vals (:tms/inactive-claims view)))
        matches (set (for [claim claims
                           support (tms/support-objects claim)
                           :let [p (tms/support-premise support)]
                           :when (and (vector? p) (= 2 (count p))
                                      (= (source-tag (first p) sym) (tms/support-source support))
                                      (contains? (net/net-env network) (first p)))]
                       (first p)))]
    (when-not (= 1 (count matches))
      (throw (ex-info "Expected one supporting let scope. Inspect a nearer settled observation."
                      {:binding sym :matches (count matches)})))
    [(first matches) (:tms/premises view)]))

(defn inspect [premise?]
  (operator/operator-closure
   {:name (if premise? 'let:premise 'let:source)
    :compiler-operands
    (fn [compile-k state [observed name ordinal :as args] _ k]
      (when-not (and (= (if premise? 3 2) (count args))
                     (symbol? (ast/value name))
                     (or (not premise?) (pos-int? (ast/value ordinal))))
        (throw (ex-info "Expected an observation, a quoted name and, for let:premise, an ordinal." {})))
      (cps/call
       compile-k (h/child state :observation) observed
       (fn [s binding]
         (let [[target premises] (source (:net s) (env/binding-id binding) (ast/value name))
               s (assoc s :path (:path state))]
           (if premise?
             (let [p [target (clause (ast/value ordinal))]]
               (when-not (contains? premises p)
                 (throw (ex-info "No such let clause on this observation." {})))
               (let [[s id] (h/new-cell s :let-premise p)] (cps/continue k s id)))
             (cps/continue k s (env/cell-binding target)))))))}))
