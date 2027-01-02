(ns propagators.compiler.let-assertions
  (:require [clojure.test :refer [is]]
            [propagators.infra.datastructures.tms.distributed :as tms]))

(defn supported-value
  "Check the live support before comparing values across different binders."
  [v]
  (is (tms/distributed-projection? v))
  (is (seq (tms/distributed-supports v)))
  (tms/distributed-base-value v))
