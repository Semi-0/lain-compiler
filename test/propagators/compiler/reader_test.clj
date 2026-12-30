(ns propagators.compiler.reader-test
  (:require [clojure.test :refer [deftest is]]
            [propagators.compiler.api :as api]
            [propagators.compiler.language.reader :as reader]))

(defn- failure [f source]
  (try (f source) nil (catch Exception e e)))

(deftest delimiter-locations
  (doseq [[s kind line col open expected]
          [["(f [x]" :missing-delimiter 1 7 {:delimiter "(" :line 1 :column 1} ")"]
           ["(::\r\n [x)" :mismatched-delimiter 2 4 {:delimiter "[" :line 2 :column 2} "]"]
           ["(a) ; (\r\n\t )" :unexpected-delimiter 2 3 nil nil]
           ["(f \"[)\" \\] ; {\n [x" :missing-delimiter 2 4 {:delimiter "[" :line 2 :column 2} "]"]
           ["{:a 1" :missing-delimiter 1 6 {:delimiter "{" :line 1 :column 1} "}"]]]
    (let [read-error (failure reader/read-form s)
          diagnostic (:diagnostic (ex-data read-error))]
      (is (= [kind line col open expected]
             (mapv diagnostic [:kind :line :column :opening :expected])))
      (is (= diagnostic (:diagnostic (ex-data (failure #(api/compile-source % {} {}) s)))))
      (is (.contains (ex-message read-error) (str (:excerpt diagnostic) "\n" (:caret diagnostic)))))))

(deftest existing-reader-contract
  (is (= (list reader/network-marker '[x] 'x) (reader/read-form "(:: [x] x)")))
  (is (= [1 2] (reader/read-form "[1 2] ; ]")))
  (is (= "compiler-2 source must contain exactly one form" (ex-message (failure reader/read-form "(a)(b)"))))
  (is (= "empty compiler-2 source" (ex-message (failure reader/read-form "; empty"))))
  (is (nil? (:diagnostic (ex-data (failure reader/read-form "(1bad ["))))))

(deftest quote-is-ordinary-source-syntax
  (is (= '(quote temperature) (reader/read-form "'temperature")))
  (is (= '[(struct (quote temperature) 42) (quote ready)]
         (reader/read-forms "(struct 'temperature 42) 'ready")))
  (is (some? (failure reader/read-form "#=(+ 1 2)")))
  (is (= :map-literal (:syntax/error (ex-data (failure reader/read-form "'{:key 42}")))))
  (is (= :map-literal (:syntax/error (ex-data (failure reader/read-form "'#{{:key 42}}"))))))

(deftest bare-keywords-are-rejected
  (doseq [text [":field" "(list :field)" "':field" "'[:field]"]]
    (is (= :keyword-literal (:syntax/error (ex-data (failure reader/read-form text))))))
  (doseq [form [:field '(list :field) '(quote :field) #{:field}]]
    (is (= :keyword-literal
           (:syntax/error (ex-data (failure #(api/compile-form % nil {}) form)))))))
