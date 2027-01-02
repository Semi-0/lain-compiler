;; Run against the pinned alpha.4 runtime with the experimental compiler first
;; on the classpath. Each submission reuses the same project and observer.
(require '[propagators.runtime.project :as project]
         '[propagators.runtime.session.file-loader :as loader]
         '[propagators.infra.cells.value :as value])

(defn check [scenario steps]
  (let [events (atom [])
        s (project/open-project
           {:console-writer (fn [{:keys [value]}]
                              (swap! events conj (if (value/contradiction? value) :conflict value)))})]
    (try
      (doseq [[source expected] steps]
        (loader/load-source! s source)
        (println scenario source "=>" @events)
        (assert (empty? (:runtime/errors @s)))
        (assert (= expected @events)))
      (finally (project/close! s)))))

(check :repair
       [["(define total (let [x 1 x 2 y (+ x 1)] (+ y 10))) (console:out total)" [:conflict]]
        ["(premise-retract (let:premise total 'x 2) 2 (let:source total 'x))" [:conflict 12]]
        ["(premise-believe (let:premise total 'x 2) 3 (let:source total 'x))" [:conflict 12 :conflict]]
        ["(premise-retract (let:premise total 'x 1) 4 (let:source total 'x))" [:conflict 12 :conflict 13]]])

(check :temporal
       [["(load-lain \"lain:ttms\") (define inp (ttms:init 3 0))
          (define total (let [x inp y (+ x 1)] (* y 2))) (console:out total)" [8]]
        ["(premise-retract (let:premise total 'x 1) 2 (let:source total 'x))" [8]]
        ["(ttms:send inp 1 5)" [8]]
        ["(premise-believe (let:premise total 'x 1) 3 (let:source total 'x))" [8 12]]
        ["(ttms:send inp 2 6)" [8 12 14]]])

(check :call
       [["(define f (network [n] (let [x n x 2] (+ x 1))))
          (define result (f 1)) (console:out result)" [:conflict]]
        ["(premise-retract (let:premise result 'x 2) 2 (let:source result 'x))" [:conflict 2]]])
(shutdown-agents)
