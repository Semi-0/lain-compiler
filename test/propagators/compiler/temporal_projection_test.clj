(ns propagators.compiler.temporal-projection-test
  (:require [clojure.test :refer [deftest is]]
            [propagators.compiler.compiler.basis :as basis]
            [propagators.compiler.cps-core :as compiler]
            [propagators.compiler.functional-network-test :as fixture]
            [propagators.compiler.operators.tms :as selector]
            [propagators.infra.cells.value :as value]
            [propagators.infra.core :as core]
            [propagators.infra.datastructures.event :as event]
            [propagators.infra.datastructures.tms.core :as tms]
            [propagators.infra.message :refer [message]]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as builder]))

(defn- setup [source]
  (let [compiled (compiler/compile-source source)
        network (fixture/run compiled)]
    [network (fixture/list-ids network (:cell compiled))]))

(defn- send-to [network id content]
  (let [[tasks updated] (core/eval-cell id (message id content) network)]
    (builder/run-propagators updated tasks)))

(defn- read-value [network id]
  (let [v (#'basis/unwrap-compiler-value (net/network-cell-strongest network id))]
    (cond (value/nothing? v) :pending
          (value/contradiction? v) :conflict
          (or (number? v) (boolean? v)) v
          :else :unexpected)))

(defn- active-support [network id]
  (into #{} (map tms/support-premise)
        (tms/distributed-supports (net/network-cell-content network id))))

(defn- revisions [network id]
  (let [v (tms/distributed-base-value (net/network-cell-strongest network id))]
    (into #{} (map :timestamp) (event/evidence v))))

(deftest retained-call
  (let [[network [lag f g x y z]] (setup "(let-cell [lag]
     (define f ((hypo-net 'sensor) [n] (+ n lag)))
     (define g ((hypo-net 'read) [n] (+ n 0)))
     (define x (f 5))
     (define y (g x))
     (list lag f g x y (= y 7)))")
        initial (-> network
                    (send-to (selector/choice-id f) 'sensor)
                    (send-to (selector/choice-id g) 'read))
        one (send-to initial lag (event/active-event lag lag 1 2))
        two (send-to one lag (event/active-event lag lag 2 3))
        three (send-to two lag (event/retraction-event lag lag 3))
        four (send-to three lag (event/active-event lag lag 4 2))
        off (send-to four x (tms/distributed-premise-update [f 'sensor] 2 false))
        five (send-to off lag (event/active-event lag lag 5 4))
        on (send-to five x (tms/distributed-premise-update [f 'sensor] 3 true))
        same-time-conflict (send-to on lag (event/active-event lag lag 5 17))
        row (fn [n] (mapv #(read-value n %) [lag x y z]))]
    (is (= [2 7 7 true] (row one)))
    (is (= [3 8 8 false] (row two)))
    (is (= #{1 2} (revisions two z)))
    (is (= [:pending :pending :pending :pending] (row three)))
    (is (= [2 7 7 true] (row four)))
    (is (= #{1 2 3 4} (revisions four z)))
    (is (= [4 :pending :pending :pending] (row five)))
    (is (= [4 9 9 false] (row on)))
    (is (= #{1 2 3 4 5} (revisions on z)))
    (is (= #{[f 'sensor] [g 'read]} (active-support on z)))
    (is (= [:conflict :conflict :conflict :conflict] (row same-time-conflict)))
    (is (= [2 7 7 true] (row one)))))

(deftest agreeing-additional-support
  (let [[network [lag f y left right]] (setup "(let-cell [lag y]
      (define f ((hypo-net 'sensor) [n] (+ n 0)))
      (define x (f lag))
      (list lag f y (+ x y) (+ y x)))")
        west (-> network
                 (send-to (selector/choice-id f) 'sensor)
                 (send-to lag (event/active-event lag lag 1 2))
                 (send-to y (tms/distributed-input-update :w 5 :west 1 y)))
        both (send-to west y (tms/distributed-input-update :e 5 :east 1 y))
        later (send-to both lag (event/active-event lag lag 2 3))
        row (fn [n] (mapv #(read-value n %) [y left right]))]
    (is (= [5 7 7] (row west)))
    (is (= [5 7 7] (row both)))
    (is (= [5 8 8] (row later)))
    (is (= #{[f 'sensor] :west :east} (active-support both left)))))

(deftest independent-event-sources
  (let [[network [lag x]] (setup "(let-cell [lag] (list lag (+ lag 5)))")
        west (send-to network lag (event/active-event lag :west 1 2))
        both (send-to west lag (event/active-event lag :east 1 2))
        one (send-to both lag (event/retraction-event lag :east 2))
        later (send-to one lag (event/active-event lag :west 3 3))
        none (send-to later lag (event/retraction-event lag :west 4))]
    (is (= 7 (read-value both x)))
    (is (= #{:west} (set (map :source (event/combined-evidence
                                       [(net/network-cell-content one x)])))))
    (is (= 8 (read-value later x)))
    (is (= :pending (read-value none x)))))

(deftest conditional-revisions-retire-old-branches-through-readers
  (let [[n [g x reading copy increment predicate]]
        (setup "(let-cell [g x]
                  (define reading (if g (+ x 5) 42))
                  (define copy reading)
                  (list g x reading copy (+ reading 1) (< (+ reading 1) 10)))")
        read-all (fn [n] (mapv #(read-value n %) [reading copy increment predicate]))
        guard (fn [n t v] (send-to n g (event/active-event g :gate t v)))
        initial (guard n 1 false)
        waiting (guard initial 2 true)
        ready (send-to waiting x (event/active-event x :x 1 2))
        bad (send-to ready x (event/active-event x :x 1 3))
        other (guard bad 3 false)
        revisit (guard other 4 true)
        withdrawn (send-to ready x (event/retraction-event x :x 2))
        restored (send-to withdrawn x (event/active-event x :x 3 4))
        unstable (send-to ready g (event/active-event g :second 1 false))
        stable (send-to unstable g (event/retraction-event g :second 2))
        missing (send-to ready g (event/retraction-event g :gate 3))
        pending [:pending :pending :pending :pending]
        contradiction [:conflict :conflict :conflict :conflict]]
    (is (= [42 42 43 false] (read-all initial)))
    (is (= pending (read-all waiting)))
    (is (= [7 7 8 true] (read-all ready)))
    (is (= contradiction (read-all bad)))
    (is (= [42 42 43 false] (read-all other)))
    (is (= contradiction (read-all revisit)))
    (is (= pending (read-all withdrawn)))
    (is (= pending (read-all missing)))
    (is (= [9 9 10 false] (read-all restored)))
    (is (= contradiction (read-all unstable)))
    (is (= [7 7 8 true] (read-all stable)))
    (is (= [42 42 43 false] (read-all (guard stable 4 false))))
    (doseq [id [reading copy increment predicate]]
      (is (= #{[:x 1] [:gate 2]}
             (into #{} (map (juxt :source :timestamp))
                   (value/contradiction-provenance (net/network-cell-strongest bad id)))))
      (is (= #{[:gate 3]}
             (into #{} (map (juxt :source :timestamp))
                   (event/combined-evidence [(net/network-cell-content other id)])))))))

(deftest selecting-a-false-or-missing-value-does-not-copy-the-guard
  (let [[n [g x answer nested]]
        (setup "(let-cell [g x] (define flag (if g false x)) (list g x flag (if flag 1 2)))")
        yes (send-to n g (event/active-event g :g 1 true))
        waiting (send-to yes g (event/active-event g :g 2 false))
        no (send-to waiting x true)]
    (is (= [false 2] (mapv #(read-value yes %) [answer nested])))
    (is (= [:pending :pending] (mapv #(read-value waiting %) [answer nested])))
    (is (= [true 1] (mapv #(read-value no %) [answer nested])))))

(deftest a-disagreement-can-recover-through-a-supported-application
  (let [[n [lag f x y z u v]] (setup "(let-cell [lag]
                                        (define f ((hypo-net 'sensor) [n] (+ n 0)))
                                        (define x (f lag))
                                        (list lag f x (+ x 5) (< x 8) (+ lag 5) (< lag 8)))")
        root (send-to n (selector/choice-id f) 'sensor)
        one (send-to root lag (event/active-event lag :a 1 1))
        two (send-to one lag (event/active-event lag :b 1 2))
        restored (send-to two lag (event/retraction-event lag :b 2))
        changed (send-to restored lag (event/active-event lag :a 2 4))
        empty (send-to changed lag (event/retraction-event lag :a 3))
        row (fn [n] (mapv #(read-value n %) [lag x y z u v]))]
    (is (= [1 1 6 true 6 true] (row one)))
    (is (every? #{:conflict} (row two)))
    (is (= (row one) (row restored)))
    (is (= [4 4 9 true 9 true] (row changed)))
    (is (every? #{:pending} (row empty)))))

(deftest late-activation-can-start-in-conflict-and-recover
  (let [[n [g x subtotal result]]
        (setup "(let-cell [g x]
                  (define sense (premise-closure (network [n] (+ n 5)) 'meter 1))
                  (define subtotal (if g (sense x) 42))
                  (list g x subtotal (if (< (+ subtotal 1) 10) 1 2)))")
        conflicted (-> n
                       (send-to x (event/active-event x :a 1 2))
                       (send-to x (event/active-event x :b 1 3))
                       (send-to g (event/active-event g :gate 1 true)))
        ready (send-to conflicted x (event/retraction-event x :b 2))
        later (send-to ready x (event/active-event x :a 2 4))
        changed (send-to later g (event/active-event g :gate 2 false))
        read-pair #(mapv (partial read-value %) [subtotal result])
        supports #(set (map :support/premise (event/supports (net/network-cell-strongest % result))))]
    (is (= [:conflict :conflict] (read-pair conflicted)))
    (is (= [7 1] (read-pair ready)))
    (is (= [9 2] (read-pair later)))
    (is (= [42 2] (read-pair changed)))
    (is (= #{:meter} (supports ready)))
    (is (empty? (supports changed)))))

(deftest reconverging-inputs-accept-one-tick-through-both-paths
  (let [[n [x total downstream]]
        (setup "(let-cell [x]
                  (define a (+ x 1))
                  (define total (+ x a))
                  (list x total (+ total 1)))")
        tick #(event/active-event x :same %1 %2)
        worlds (reductions #(send-to %1 x %2) n
                           [(tick 1 1) (tick 2 4) (event/retraction-event x :same 3)
                            (tick 4 2) (event/active-event x :other 1 5)
                            (event/retraction-event x :other 2)])]
    (is (= [[:pending :pending] [3 4] [9 10] [:pending :pending] [5 6]
            [:conflict :conflict] [5 6]]
           (mapv (fn [w] (mapv #(read-value w %) [total downstream])) worlds)))))

(deftest unmatched-cond-withdraws-and-select-follows-the-current-arm
  (let [[n [g h x one nested eager]]
        (setup "(let-cell [g h x]
                  (list g h x (cond [g x]) (cond [g x h 42]) (select g x 42)))")
        timeline [[g 1 false] [h 1 false] [x 1 7] [g 2 true]
                  [g 3 false] [h 2 true] [h 3 false] [x 2 8] [g 4 true]]
        states (reductions (fn [w [cell t v]]
                             (send-to w cell (event/active-event cell cell t v)))
                           n timeline)]
    (is (= [[:pending :pending :pending] [:pending :pending 42]
            [:pending :pending 42] [:pending :pending 42] [7 7 7]
            [:pending :pending 42] [:pending 42 42] [:pending :pending 42]
            [:pending :pending 42] [8 8 8]]
           (mapv (fn [w] (mapv #(read-value w %) [one nested eager])) states)))))

(defn- expected-reading [history k]
  (let [latest (for [[_ rows] (group-by second (filter #(= k (first %)) history))]
                 (last (apply max-key #(nth % 2) rows)))
        values (disj (set latest) :off)]
    (case (count values)
      0 :pending
      1 (first values)
      :conflict)))

(defn- check-prefixes [network cells path remaining]
  ;; Compare every intermediate snapshot with a scalar reference model.
  ;; Fork the settled network to try every order, including older arrivals.
  (let [[g x & results] cells
        gate (expected-reading path :g)
        input (expected-reading path :x)
        arm (case gate false 42 true (if (number? input) (+ input 5) input) gate)
        expected (if (number? arm)
                   [arm (inc arm) (< (inc arm) 10) (if (< (inc arm) 10) 1 2)]
                   (repeat 4 arm))]
    (is (= expected (mapv #(read-value network %) results)) (pr-str path))
    (doseq [[k source tick v :as step] remaining]
      (let [cell (if (= k :g) g x)
            delta (if (= v :off)
                    (event/retraction-event cell source tick)
                    (event/active-event cell source tick v))]
        (check-prefixes (send-to network cell delta) cells (conj path step)
                        (disj remaining step))))))

(deftest all-arrival-orders-preserve-the-selected-reading
  (doseq [builder ["(network [n] (+ n 5))"
                   "(premise-closure (network [n] (+ n 5)) 'meter 1)"]]
    (let [[n cells] (setup (str "(let-cell [g x]
                                 (define reading " builder ")
                                 (define q (if g (reading x) 42))
                                 (define next (+ q 1))
                                 (define cmp (< next 10))
                                 (list g x q next cmp (if cmp 1 2)))"))]
      (doseq [history [#{[:g :g 1 false] [:g :g 2 true] [:x :x 1 2] [:x :x 2 4] [:x :x 3 :off]}
                       #{[:g :g 1 true] [:x :a 1 2] [:x :b 1 3] [:x :b 2 :off]}
                       #{[:g :g 1 true] [:g :b 1 false] [:x :x 1 2] [:g :b 2 :off]}]]
        (check-prefixes n cells [] history)))))

(deftest disagreement-does-not-permanently-disable-an-unseen-branch
  (let [[n [g x chosen total]]
        (setup "(let-cell [g x]
                  (define flag (premise-closure (network [n] (= n true)) 'meter 1))
                  (define chosen (if (flag g) x 42))
                  (list g x chosen (+ chosen 1)))")
        start (send-to n x (event/active-event x :x 1 4))
        worlds (reductions #(send-to %1 g %2) start
                           [(event/active-event g :a 1 true)
                            (event/active-event g :b 1 true)
                            (event/active-event g :a 2 false)
                            (event/active-event g :b 2 false)
                            (event/retraction-event g :a 3)
                            (event/retraction-event g :b 3)
                            (event/active-event g :a 4 true)])]
    (is (= [[:pending :pending] [4 5] [4 5] [:conflict :conflict] [42 43]
            [42 43] [:pending :pending] [4 5]]
           (mapv (fn [w] (mapv #(read-value w %) [chosen total])) worlds)))))
