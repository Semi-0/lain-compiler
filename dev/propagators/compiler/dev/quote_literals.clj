(ns propagators.compiler.dev.quote-literals
  "Migrate Lain keyword literals using the same reader as the compiler."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [edamame.core :as reader])
  (:import [java.io File]))

(deftype KeywordToken [value location])

(defn- replacement
  [line-offsets ^KeywordToken token quoted?]
  (let [{:keys [row col end-row end-col]} (.-location token)
        name (symbol (.-value token))]
    [(+ (nth line-offsets (dec row)) (dec col))
     (+ (nth line-offsets (dec end-row)) (dec end-col))
     (str (when-not quoted? "'") name)]))

(defn- replacements [forms line-offsets]
  (letfn [(visit [quoted? form]
            (cond
              (instance? KeywordToken form)
              [(replacement line-offsets form quoted?)]

              (coll? form)
              (let [quoted? (or quoted? (and (seq? form) (= 'quote (first form))))]
                (mapcat #(visit quoted? %) form))

              :else []))]
    (mapcat #(visit false %) forms)))

(defn migrate-source
  "Return the original source with keyword tokens replaced by quoted symbols."
  [source]
  (let [forms (reader/parse-string-all
               source
               {:quote true
                :end-location true
                :postprocess (fn [{:keys [obj loc]}]
                               (if (keyword? obj) (KeywordToken. obj loc) obj))})
        offsets (vec (reductions + 0 (map count (str/split source #"(?<=\n)|(?<=\r)(?!\n)" -1))))]
    (reduce (fn [text [start end replacement]]
              (str (subs text 0 start) replacement (subs text end)))
            source
            (sort-by first > (replacements forms offsets)))))

(defn migrate-markdown
  "Migrate explicit Lain fences. Other fences and prose stay verbatim."
  [source]
  (loop [[line & more] (str/split source #"(?<=\n)|(?<=\r)(?!\n)" -1)
         fence nil
         language nil
         body []
         output []]
    (cond
      (nil? line)
      (apply str (into output body))

      fence
      (let [closer (re-matches #"^[ \t]{0,3}([~\x60]+)[ \t\r\n]*$" line)]
        (if (and closer
                 (>= (count (second closer)) (count fence))
                 (every? #{(first fence)} (second closer)))
          (let [original (apply str body)
                migrated (if (= "lain" language) (migrate-source original) original)]
            (recur more nil nil [] (conj output migrated line)))
          (recur more fence language (conj body line) output)))

      :else
      (if-let [[_ marker info] (re-matches #"^[ \t]{0,3}(\x60{3,}|~{3,})[ \t]*([^\s\x60~]*)[^\r\n]*[\r\n]*$" line)]
        (recur more marker info [] (conj output line))
        (recur more nil nil [] (conj output line))))))

(defn- targets [path]
  (letfn [(directory? [^File file] (.isDirectory file))
          (children [^File file]
            (remove (fn [^File child] (str/starts-with? (.getName child) "."))
                    (.listFiles file)))]
    (filter #(and (.isFile ^File %)
                  (re-find #"\.(?:lain|md|markdown)$" (.getName ^File %)))
            (let [root (io/file path)]
              (when-not (.exists root)
                (throw (ex-info "Path does not exist" {:path path})))
              (tree-seq directory? children root)))))

(defn- change [^File file]
  (let [source (slurp file)
        migrate (if (re-find #"\.(?:md|markdown)$" (.getName file)) migrate-markdown migrate-source)
        migrated (try
                   (migrate source)
                   (catch Exception e
                     (throw (ex-info (str "Could not read " file)
                                     {:file (str file)} e))))]
    (when-not (= source migrated) [file migrated])))

(defn -main [& [mode & paths]]
  (cond
    (= "--stdin" mode) (print (migrate-source (slurp *in*)))
    (and (#{"--check" "--write"} mode) (seq paths))
    (let [changes (into [] (keep change) (distinct (mapcat targets paths)))]
      (doseq [[file migrated] changes]
        (when (= "--write" mode) (spit file migrated))
        (println (.getPath ^File file)))
      (when (and (= "--check" mode) (seq changes)) (System/exit 1)))
    :else
    (throw (ex-info "Usage: --check PATH... | --write PATH... | --stdin" {}))))
