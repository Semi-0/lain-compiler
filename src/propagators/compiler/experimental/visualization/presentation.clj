(ns propagators.compiler.experimental.visualization.presentation
  "Nested declarative arrangement and optional selection controls. No I/O."
  (:require [propagators.compiler.model.operator-value :as operator]
            [propagators.infra.cells.value :as value]
            [propagators.infra.experimental.visualization.data :as data]
            [propagators.compiler.experimental.visualization.selection :as selection]
            [propagators.infra.message :refer [message]]
            [propagators.infra.network :as net]
            [propagators.infra.visualizer :as visualizer]))

(def juxtapose
  (operator/propagator-operator
   {:name ::juxtapose
    :activate (fn [_ inputs [out] _]
                [(message out (visualizer/juxtapose-declaration out inputs))])}))

(def selectable
  (operator/propagator-operator
   {:name ::selectable
    :activate (fn [network inputs [out] _]
                (when-not (= 2 (count inputs))
                  (throw (ex-info "selectable expects collection and control cell" {:inputs inputs})))
                (let [[source control] inputs
                      collection (data/payload (net/network-cell-strongest network source))
                      initial (message control (selection/initial control))]
                  (cond
                    (value/unusable? collection) [initial]
                    (data/collection? collection)
                    [initial
                     (message out
                              (data/fragment
                               (into {:collection/id out
                                      :collection/type (data/field collection :collection/type)
                                      :collection/sources #{(data/reference source)}
                                      :collection/selection-cell control
                                      :collection/graph-source (data/field collection :collection/graph-source)}
                                     (map (fn [entry] [[:element (:identity entry)] entry])
                                          (data/entries collection)))))]
                    :else (throw (ex-info "selectable expects a collection" {})))))}))
