(ns propagators.compiler.derived-addresses-test
  (:require [clojure.test :refer [deftest is]]
            [propagators.compiler.compiler.basis :as basis]
            [propagators.compiler.model.env.binding :as binding]
            [propagators.compiler.operators.call-graph :as calls]
            [propagators.infra.ids :as ids]))

(defn- original-address [seed]
  (ids/->NodeId (java.util.UUID/nameUUIDFromBytes (.getBytes (pr-str seed) "UTF-8"))))

(deftest lexical-and-reflected-addresses-keep-their-original-encoding
  (let [parent (ids/new-node-id)
        path [:body 0 :operator]]
    (is (= (original-address (list parent path :operator))
           (basis/node-id {:seed parent :path path} :operator)))
    (is (= (original-address [:compiler-2/env parent 'x])
           (binding/stable-node-id parent 'x)))
    (is (= (original-address [:compiler-2/call-graph :closure parent :graph])
           (calls/graph-cell-id parent)))))
