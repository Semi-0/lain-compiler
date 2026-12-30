(ns propagators.compiler.language.reader
  "Read Lain source and report delimiter locations in the original source."
  (:require [clojure.string :as str]
            [edamame.core :as indexed]))

(def network-marker 'compiler/network)
(def ^:private marker-pattern #"(\(\s*)::(?=\s)")

(def ^:private reader-options
  {:quote true :location? (constantly false)})

(defn- delimiter-location [source incomplete?]
  ;; The compiler's :: shorthand changes width when expanded. For locations,
  ;; retain all original whitespace and substitute an equal-width symbol.
  (try
    (indexed/parse-string-all (str/replace source marker-pattern "$1zz") {:quote true})
    nil
    (catch clojure.lang.ExceptionInfo e
      (let [{reported-row :row reported-col :col opened :edamame/opened-delimiter expected :edamame/expected-delimiter
             loc :edamame/opened-delimiter-loc :as data} (ex-data e)
            lines (str/split source #"\r\n|\r|\n" -1)
            row (if incomplete? (count lines) reported-row)
            line (when (pos-int? row) (get lines (dec row)))
            col (if incomplete? (inc (count line)) reported-col)
            i (when (pos-int? col) (dec col))
            found (get line i)
            opening (when (#{"(" "[" "{"} opened)
                      {:delimiter opened :line (:row loc) :column (:col loc)})
            kind (cond
                   (and incomplete? opening) :missing-delimiter
                   (and (not incomplete?) (contains? data :edamame/expected-delimiter)
                        (contains? #{\) \] \}} found))
                   (if opening :mismatched-delimiter :unexpected-delimiter))]
        (when (and kind line i (<= i (count line)))
          (let [start (max 0 (- i 90)) end (min (count line) (+ i 65))]
            (cond-> {:kind kind :line row :column col :excerpt (subs line start end)
                     :caret (str (str/replace (subs line start i) #"[^\t]" " ") "^")}
              opening (assoc :opening opening :expected expected)
              found (assoc :found (str found)))))))))

(defn- explain [{:keys [kind line column opening expected found excerpt caret]}]
  (let [opener (when opening (format "`%s` at line %d, column %d"
                                     (:delimiter opening) (:line opening) (:column opening)))
        hint (case kind
               :missing-delimiter (format "Missing `%s` to close %s. Add `%s` at the end of the form."
                                          expected opener expected)
               :mismatched-delimiter (format "Unexpected `%s`. Expected `%s` to close %s." found expected opener)
               :unexpected-delimiter (format "Unexpected `%s` with no matching opener. Remove this delimiter." found))]
    (format "Line %d, column %d. %s\n%s\n%s" line column hint excerpt caret)))

(defn validate-source-form
  "Validate the literal syntax of a Lain reader form."
  [form]
  (doseq [item (tree-seq coll? seq form)]
    (cond
      (map? item)
      (throw (ex-info "Lain does not support map literals. Use struct."
                      {:syntax/error :map-literal :form item}))

      (keyword? item)
      (throw (ex-info (str "Lain does not support keyword literals. Use '" (symbol item) ".")
                      {:syntax/error :keyword-literal :form item}))))
  form)

(defn read-forms
  "Read one or more Lain forms, preserving reader errors for incremental input."
  [source]
  (let [normalized (str/replace source marker-pattern (str "(" network-marker))
        forms (indexed/parse-string-all normalized reader-options)]
    (when-not (seq forms)
      (throw (ex-info "empty compiler-2 source" {:source source})))
    (mapv validate-source-form forms)))

(defn read-form
  "Read exactly one source form. A delimiter error carries :diagnostic in ex-data."
  [source]
  (try
    (let [[form trailing :as forms] (read-forms source)]
      (when-not (= 1 (count forms))
        (throw (ex-info "compiler-2 source must contain exactly one form"
                        {:source source :form form :trailing trailing})))
      form)
    (catch RuntimeException e
      (let [message (or (ex-message e) "")
            incomplete? (str/starts-with? message "EOF while reading")
            detail (when (or incomplete? (str/starts-with? message "Unmatched delimiter"))
                     (delimiter-location source incomplete?))]
        (if detail
          (throw (ex-info (explain detail) {:source source :diagnostic detail} e))
          (throw e))))))
