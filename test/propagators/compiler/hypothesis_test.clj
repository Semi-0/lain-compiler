(ns propagators.compiler.hypothesis-test
  (:require [clojure.test :refer [deftest is]]
            [propagators.compiler.language.ast :as ast]
            [propagators.compiler.language.parser :as parser]))

(deftest hypotheses-are-applications-over-a-shared-cell-and-ordinary-networks
  (let [one (parser/parse-string "(define f ((hypo-net 'one) [x] (+ x offset)))")
        two (parser/parse-string "(define f ((hypo-net 'two) [x] (* x 2)))")]
    (is (= 'hypo-net (ast/name (ast/operator one))))
    (is (= ['f 'f] (mapv #(ast/name (first (ast/args %))) [one two])))
    (is (= ['one 'two] (mapv #(ast/value (second (ast/args %))) [one two])))
    (doseq [[application op] [[one '+] [two '*]]]
      (let [closure (last (ast/args application))]
        (is (= :network (ast/type closure)))
        (is (= '[x] (ast/inputs closure)))
        (is (= op (ast/name (ast/operator (ast/body closure))))))))
  (doseq [form ["(define f ((hypo-net x) [v] v))"
                "(define f ((hypo-net 'a 'b) [x] x))"
                "(define f ((hypo-net 'a) [x]))"
                "(define f ((hypo-net 'a) [x 3] x))"]]
    (is (thrown? clojure.lang.ExceptionInfo (parser/parse-string form)))))
