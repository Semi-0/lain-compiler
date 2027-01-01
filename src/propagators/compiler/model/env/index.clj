(ns propagators.compiler.model.env.index
  (:require [propagators.infra.gur.flat :as fvm]
            [propagators.infra.ids :as ids]
            [propagators.infra.network :as net]))

(def lexical-topology-key ::lexical-topology)
(def lexical-topology-scope [:compiler-2 :lexical-topology])

(defn runtime-topology [network]
  (get (net/network-dict-entry network fvm/name-bindings-key)
       lexical-topology-scope {}))

(defn runtime-topology-value [network key]
  (get (runtime-topology network) key))

(defn- frame-address [network frame field]
  (or (get-in (net/network-dict-entry network lexical-topology-key) [:frames frame field])
      (runtime-topology-value network [:frame frame field])))

(defn owner [network frame]
  (or (frame-address network frame :owner) frame))

(defn frame-info [network frame]
  (when-let [source (frame-address network frame :source)]
    (net/network-cell-content network source)))

(defn declare-frame-addresses [network env-id parent-id source shared?]
  ;; Each top-level application owns its DAG. Nested scopes qualify their
  ;; slots by frame id so siblings can share storage without sharing bindings.
  (let [id (when shared? (or (frame-address network parent-id :owner) env-id))]
    (net/update-net-dict-entry network lexical-topology-key
                               update-in [:frames env-id] assoc :owner id :parent-id parent-id :source source)))

(defn declare-binding-address [network env-id sym binding-id]
  (net/update-net-dict-entry
   network lexical-topology-key
   #(-> (or % {})
        (update-in [:frames env-id :bindings sym] (fnil conj #{}) binding-id)
        (assoc-in [:frames env-id :current-bindings sym] binding-id))))

(defn reserve-binding-address [network env-id sym binding-id owner]
  (net/update-net-dict-entry
   network lexical-topology-key
   #(assoc-in (or % {}) [:reservations env-id sym]
              {:binding/id binding-id :reservation/owner owner})))

(defn- reservation-id [reservation]
  (if (ids/node-id? reservation) reservation (:binding/id reservation)))

(defn reserved-binding-id
  ([network env-id sym]
   (some-> (get-in (net/network-dict-entry network lexical-topology-key)
                   [:reservations env-id sym])
           reservation-id))
  ([network env-id sym owner]
   (let [reservation (get-in (net/network-dict-entry network lexical-topology-key)
                             [:reservations env-id sym])]
     (when (= owner (:reservation/owner reservation))
       (reservation-id reservation)))))

(defn consume-reserved-binding
  ([network env-id sym binding-id]
   (consume-reserved-binding network env-id sym binding-id nil))
  ([network env-id sym binding-id owner]
   (net/update-net-dict-entry
    network lexical-topology-key
    (fn [topology]
      (let [reservation (get-in topology [:reservations env-id sym])]
        (if (and (= binding-id (reservation-id reservation))
                 (or (nil? owner) (= owner (:reservation/owner reservation))))
          (update-in topology [:reservations env-id] dissoc sym)
          topology))))))

(defn- local-binding-ids [runtime env-id sym declared]
  ;; Runtime candidate keys include the cell id, so only the fallback needs
  ;; enumeration. Two distinct cells suffice to establish ambiguity.
  (reduce-kv
   (fn [ids k id]
     (if (and (= :binding (nth k 0 nil))
              (= env-id (nth k 1 nil))
              (= sym (nth k 2 nil)))
       (let [found (conj ids id)]
         (if (> (count found) 1) (reduced found) found))
       ids))
   (or declared #{}) runtime))

(defn- local-binding-status [frame runtime env-id sym]
  ;; An empty cell still shadows its parent. Resolve the address only.
  (if-let [id (or (get-in frame [:current-bindings sym])
                  (get runtime [:current-binding env-id sym]))]
    {:status :found :binding/id id}
    (let [ids (local-binding-ids runtime env-id sym (get-in frame [:bindings sym]))]
      (case (count ids)
        0 nil
        1 {:status :found :binding/id (first ids)}
        {:status :ambiguous}))))

(defn local-binding-id [network env-id sym]
  (let [frame (get-in (net/network-dict-entry network lexical-topology-key)
                      [:frames env-id])]
    (:binding/id (local-binding-status frame (runtime-topology network) env-id sym))))

(defn lexical-binding-status [network sym env-id]
  (let [frames (:frames (net/network-dict-entry network lexical-topology-key))
        runtime (runtime-topology network)]
    (loop [frame-id env-id seen #{}]
      (when-not (contains? seen frame-id)
        (let [frame (get frames frame-id)]
          (or (local-binding-status frame runtime frame-id sym)
              (let [source (or (:source frame) (get runtime [:frame frame-id :source]))
                    parent (or (:parent-id frame) (get runtime [:frame frame-id :parent-id]))]
                (cond
                  ;; A predeclared local shadows its parent before its slot arrives.
                  (and source (contains? (:locals (net/network-cell-content network source)) sym))
                  {:status :pending}
                  parent (recur parent (conj seen frame-id))
                  (or frame source) {:status :missing}
                  :else {:status :unknown}))))))))

(defn lexical-binding-id [network sym env-id]
  (let [{:keys [status binding/id]} (lexical-binding-status network sym env-id)]
    (when (= :found status) id)))

(defn binding-names [network]
  (let [frames (:frames (net/network-dict-entry network lexical-topology-key))]
    (into {}
          (mapcat (fn [[_ {:keys [bindings]}]]
                    (for [[sym ids] bindings id ids] [id sym])))
          frames)))

(defn lexical-topology-effects [network]
  (let [{:keys [frames]} (net/network-dict-entry network lexical-topology-key)]
    (vec
     (mapcat
      (fn [[env-id {:keys [owner source parent-id bindings current-bindings]}]]
        (concat
         (keep identity
               [(when source (fvm/bind-name lexical-topology-scope [:frame env-id :source] source))
                (when owner
                  (fvm/bind-name lexical-topology-scope [:frame env-id :owner] owner))
                (when parent-id
                  (fvm/bind-name lexical-topology-scope
                                 [:frame env-id :parent-id] parent-id))])
         (for [[sym ids] bindings id ids]
           (fvm/bind-name lexical-topology-scope [:binding env-id sym id] id))
         (for [[sym id] current-bindings]
           (fvm/bind-name lexical-topology-scope
                          [:current-binding env-id sym] id))))
      frames))))
