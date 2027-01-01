(ns propagators.compiler.lowering.list-interface
  "Observe list structure without waiting for member values."
  (:require [propagators.infra.cells.value :as value]
            [propagators.infra.datastructures.compound-object.network-slot :as slot]
            [propagators.infra.datastructures.compound-object :as obj]
            [propagators.infra.datastructures.tms.distributed :as tms]
            [propagators.infra.gur :as gur]
            [propagators.infra.message :refer [message]]
            [propagators.infra.network :as net]))

(defn- list-view [network list-id]
  (let [current (net/network-cell-strongest network list-id)
        base (tms/distributed-base-value current)
        head (slot/slot-parent-id network :car base)
        tail (slot/slot-parent-id network :cdr base)]
    (cond
      (value/unusable? base) {:shape :wait}
      (and head tail) {:shape :cons :head head :tail tail :source head
                       :supported? (tms/distributed-value? current)}
      (or head tail (obj/accessor-network? base)) {:shape :wait}
      (= :compiler-2/list-empty base) {:shape :empty}
      :else {:shape :scalar})))

(defn list-shape [network list-id]
  (:shape (list-view network list-id)))

(defn- project-member [list-id key id]
  [(gur/declare-cell id)
   (gur/declare-prop
    (gur/stable-node-id [id :read])
    [:compound-object/network-slot key] [id list-id] [id list-id]
    (slot/network-slot-activation key id list-id))])

(defn list-segment
  "Keep the original ports for routing and cycle detection. Supported list
  members need live slots so reads and applications retain their premises."
  [network list-id]
  (let [{:keys [supported? head tail] :as view} (list-view network list-id)]
    (if supported?
      (let [car (gur/stable-node-id [list-id :car])
            cdr (gur/stable-node-id [list-id :cdr])]
        (assoc view :head car :tail cdr :segment [head tail]
               :effects (into (project-member list-id :car car)
                              (project-member list-id :cdr cdr))))
      (assoc view :segment list-id :effects []))))

(defn list-readiness-effects [key list-id condition-id]
  [(gur/declare-cell condition-id)
   (gur/declare-prop
    (gur/stable-node-id [key :readiness])
    [:compiler-2/list-readiness key] [list-id] [condition-id]
    (fn [_ _ network]
      (let [shape (list-shape network list-id)]
        (if (= :wait shape)
          []
          [(message condition-id shape)]))))])


