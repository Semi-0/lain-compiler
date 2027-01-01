(ns propagators.compiler.model.env.binding
  (:require [propagators.infra.ids :as ids]))

(def frame-key :env/frame)

(defn cell-binding [id] {:binding/type :cell :binding/id id})
(defn cell-binding? [x] (= :cell (:binding/type x)))

(defn compound-binding
  ([id] {:binding/type :compound :binding/id id})
  ([id _captures] (compound-binding id)))

(defn compound-binding? [x] (= :compound (:binding/type x)))

(defn binding-id [x]
  (cond
    (ids/node-id? x) x
    (cell-binding? x) (:binding/id x)
    (compound-binding? x) (:binding/id x)
    :else nil))

(defn stable-node-id [& seed]
  (ids/derived-id (into [:compiler-2/env] seed)))
