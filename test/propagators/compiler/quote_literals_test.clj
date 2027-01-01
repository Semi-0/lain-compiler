(ns propagators.compiler.quote-literals-test
  (:require [clojure.test :refer [deftest is]]
            [propagators.compiler.dev.quote-literals :as migration]))

(deftest token-based-migration
  (let [original "; :comment\n(str \":message\" :ready console:out :ns/value)\r\n#_:ignored :kept\n'[(:field)] (quote :already-quoted)"
        expected "; :comment\n(str \":message\" 'ready console:out 'ns/value)\r\n#_:ignored 'kept\n'[(field)] (quote already-quoted)"]
    (is (= expected (migration/migrate-source original)))
    (is (= expected (migration/migrate-source expected)))))

(deftest markdown-migrates-explicit-lain-fences
  (is (= (str "`(struct :label 7)` is an old example.\n"
              "```lain\n(struct 'label 7)\n```\n"
              "~~~lain\n(slot 'label)\n~~~\n"
              "```clojure\n{:label 7}\n```\n"
              "```text\n:help\n```\n")
         (migration/migrate-markdown
          (str "`(struct :label 7)` is an old example.\n"
               "```lain\n(struct :label 7)\n```\n"
               "~~~lain\n(slot :label)\n~~~\n"
               "```clojure\n{:label 7}\n```\n"
               "```text\n:help\n```\n")))))
