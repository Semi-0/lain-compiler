(ns propagators.compiler.source-analysis
  "Source navigation facts. This pass never lowers or evaluates a Lain form."
  (:require [edamame.core :as reader]
            [propagators.compiler.common.cps :as cps]
            [propagators.compiler.cps-core :as compiler]))

(defn- offsets [^String source]
  (into [0] (keep-indexed (fn [i ch] (when (= ch \newline) (inc i)))) source))

(defn- source-range [lines form]
  (let [{:keys [row col end-row end-col]} (meta form)]
    (when (and row col end-row end-col)
      [(+ (lines (dec row)) (dec col))
       (+ (lines (dec end-row)) (dec end-col))])))

(defn- item [form scope owner & [direct]]
  {:form form :scope scope :owner owner :direct (boolean direct)})

(defn- enqueue [state items]
  (update state :todo into (rseq (vec items))))

(defn- register-declaration [state scope owner name kind expr]
  (if-let [[at end] (and (symbol? name) (source-range (:lines state) name))]
    (-> state
        (update-in [:scopes scope :names name] (fnil conj []) at)
        (assoc-in [:declarations at] {:word (str name) :at at :end end :kind kind
                                      :global (zero? scope) :scope scope
                                      :expr-range (source-range (:lines state) expr)
                                      :params-range (when (and (seq? expr) (= 'network (first expr)))
                                                      (source-range (:lines state) (second expr)))})
        (assoc-in [:initializers at] {:form expr :scope scope}))
    state))

(defn- new-scope [state parent]
  (let [id (count (:scopes state))]
    [(update state :scopes conj {:parent parent :names {}}) id]))

(defn- children [state {:keys [form scope owner]}]
  (enqueue state (map #(item % scope owner) form)))

(defn- definition [state {:keys [form scope]}]
  (let [[_ name expr] form
        owner (first (source-range (:lines state) name))]
    (cond-> (register-declaration state scope owner name (if (zero? scope) "definition" "local") expr)
      expr (enqueue [(item expr scope owner)]))))

(defn- closure [state {:keys [form scope owner]}]
  (let [[_ parameters & body] form
        [state inner] (new-scope state scope)]
    (-> (reduce #(register-declaration %1 inner owner %2 "parameter" nil)
                state (filter #(not= '& %) parameters))
        (enqueue (map #(item % inner owner) body)))))

(defn- locals [state {:keys [form scope owner]}]
  (let [[head bindings & body] form
        [state inner] (new-scope state scope)
        cell? (= head 'let-cell)
        pairs (if cell? (map vector bindings) (partition-all 2 bindings))]
    (-> (reduce (fn [s [name value]] (register-declaration s inner owner name (if cell? "local cell" "local") value))
                state pairs)
        (enqueue (concat (keep (fn [[_ value]] (when (some? value) (item value inner owner))) pairs)
                         (map #(item % inner owner) body))))))

(defn- reference [state {:keys [form scope owner direct context]}]
  (if-let [[at end] (source-range (:lines state) form)]
    (assoc-in state [:references at] {:word (str form) :symbol form :at at :end end
                                      :scope scope :owner owner :direct direct :context context})
    state))

(defn- quoted-symbol [form]
  (when (and (seq? form) (= 'quote (first form)) (= 2 (count form)) (symbol? (second form)))
    (second form)))

(defn- application [state {:keys [form scope owner]}]
  (let [[head & args] form
        operands (into [] (keep (fn [arg]
                                 (when-let [[at end] (and (symbol? arg) (source-range (:lines state) arg))]
                                   {:at at :end end :word (str arg)}))) args)
        context (cond-> {:operands operands}
                  (identical? form (get-in state [:initializers owner :form]))
                  (assoc :assigned owner))
        stage? (= '|> head)
        hypo? (and (seq? head) (= 'hypo-net (first head)) (vector? (first args)))]
    (if hypo?
      (closure state (item (cons 'network args) scope owner))
      (-> state
          (update :applications conj {:form form :scope scope})
          (enqueue (cons (assoc (item head scope owner true) :context context)
                         (map-indexed #(item %2 scope owner (and stage? (pos? %1))) args)))))))

(defn- head-is [name]
  (fn [{:keys [form]}] (and (seq? form) (= name (first form)))))

(defn- route [f]
  (fn [_ state task k] (cps/continue k (f state task) nil)))

(defn- source-dispatch []
  (let [handlers {:literal [(constantly false) (route (fn [state _] state))]
                  :symbol [(comp symbol? :form) (route reference)]
                  :sequence [(comp vector? :form) (route children)]
                  :let-cell [(head-is 'let-cell) (route locals)]
                  :let [(head-is 'let) (route locals)]
                  :when-topology [(head-is 'when) (route (fn [state task] (children state (update task :form rest))))]
                  :if-topology [(head-is 'if) (route (fn [state task] (children state (update task :form rest))))]
                  :network [(head-is 'network) (route closure)]
                  :definition [(head-is 'define) (route definition)]
                  :application [(constantly true)
                                (route (fn [state {:keys [form] :as task}]
                                         (if (and (seq? form) (seq form) (not= 'quote (first form)))
                                           (application state task)
                                           state)))]}]
    (compiler/derive-dispatch (fn [{:keys [id]}] (handlers id)))))

(def ^:private dispatch (source-dispatch))

(defn- walk [state]
  (when-let [task (peek (:todo state))]
    (dispatch nil (update state :todo pop) task
              (fn [next-state _] (if (seq (:todo next-state)) #(walk next-state) next-state)))))

(defn- resolve-name [scopes scope name]
  (loop [id scope]
    (when (some? id)
      (let [{:keys [parent names]} (scopes id)]
        (or (get names name) (recur parent))))))

(defn- field-declarations [state object scope seen]
  (loop [form object scope scope seen seen]
    (cond
      (and (seq? form) (= 'struct (first form))
           (not (resolve-name (:scopes state) scope 'struct)))
      (let [operands (rest form)
            pairs (partition 2 operands)
            keys (mapv (comp quoted-symbol first) pairs)]
        (when (and (even? (count operands)) (every? some? keys)
                   (= (count keys) (count (set keys))))
          (into {} (keep (fn [key]
                           (when-let [[at end] (source-range (:lines state) key)]
                             [key {:word (str key) :at at :end end}])))
                keys)))

      (symbol? form)
      (let [ids (resolve-name (:scopes state) scope form)
            id (first ids)]
        (when (and (= 1 (count ids)) (not (contains? seen id)))
          (let [{:keys [form scope]} (get-in state [:initializers id])]
            (recur form scope (conj seen id))))))))

(defn- field-access [state {:keys [form scope]}]
  (let [[head & args] form
        scopes (:scopes state)
        [stage object] (cond
                         (and (seq? head) (= 1 (count args))) [head (first args)]
                         (and (= '|> head) (not (resolve-name scopes scope head)))
                         [(second args) (first args)])]
    (when (and (seq? stage) (= 'slot (first stage)) (= 2 (count stage))
               (not (resolve-name scopes scope 'slot)))
      (let [key (quoted-symbol (second stage))
            target (get (field-declarations state object scope #{}) key)]
        (when-let [[at end] (and target (source-range (:lines state) key))]
          {:word (str key) :at at :end end :target target})))))

(defn analyze-source
  "Index a complete source buffer. Ranges are zero-based, end-exclusive UTF-16 offsets.
   Reader errors propagate so interactive clients can keep their recovery path."
  [source]
  (let [forms (reader/parse-string-all source {:quote true :location? #(or (symbol? %) (coll? %))})
        initial {:lines (offsets source) :scopes [{:names {}}] :declarations {} :references {}
                 :initializers {} :applications [] :todo (mapv #(item % 0 nil) (rseq forms))}
        {:keys [scopes declarations references] :as state}
        (if (seq forms) (trampoline walk initial) initial)
        refs (mapv (fn [[_ {:keys [scope symbol] :as row}]]
                     (-> row (dissoc :scope :symbol)
                         (assoc :declarations (or (resolve-name scopes scope symbol) []))))
                   references)]
    {:declarations (mapv (fn [{:keys [scope word] :as row}]
                           (-> row (dissoc :scope)
                               (assoc :binding-ids (get-in scopes [scope :names (symbol word)]))))
                         (vals declarations))
     :references refs :fields (into [] (keep (partial field-access state)) (:applications state))}))
