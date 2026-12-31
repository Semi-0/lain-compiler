(ns propagators.compiler.live-environment-test
  (:require [propagators.infra.runner :as runner]
            [propagators.compiler.cps-core :as main]
            [propagators.compiler.lowering.application :as app]
            [propagators.infra.datastructures.compound-object :as obj]
            [propagators.compiler.model.env.index :as index]
            [clojure.test :refer [deftest is]]
            [propagators.infra.cells.value :as value]
            [propagators.compiler.model.env :as env]
            [propagators.infra.core :as core]
            [propagators.infra.ids :as ids]
            [propagators.infra.message :refer [message]]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]))

(defn- run [declared extra-props]
  (nb/run-propagators (:net declared) (into (:props declared) extra-props)))

(deftest root-and-child-frames-use-live-slot-topology
  (let [root (ids/new-node-id)
        child (ids/new-node-id)
        value-id (ids/new-node-id)
        root-declaration (env/declare-root net/empty-net root
                                           [['x (env/cell-binding value-id)]])
        child-declaration (env/declare-child (:net root-declaration)
                                             root child [])]
    (is (= root (:env root-declaration)))
    (is (= child (:env child-declaration)))
    (is (= value-id
           (env/lexical-binding-id (:net child-declaration) 'x child)))))

(deftest flat-lookup-waits-for-and-observes-late-parent-value
  (let [root (ids/new-node-id)
        child (ids/new-node-id)
        value-id (ids/new-node-id)
        binding-answer (ids/new-node-id)
        value-answer (ids/new-node-id)
        root-declaration (env/declare-root net/empty-net root
                                           [['x (env/cell-binding value-id)]])
        child-declaration (env/declare-child (:net root-declaration)
                                             root child [])
        [lookup-props with-lookup]
        ((env/p:lexical-access-local-first 'x child binding-answer)
         (:net child-declaration))
        [value-props installed]
        ((env/p:binding-value binding-answer value-answer) with-lookup)
        props (into (into (:props child-declaration) lookup-props) value-props)
        before (nb/run-propagators installed props)
        [tasks updated] (core/eval-cells [(message value-id 9)] before)
        after (runner/completed-network (runner/run-network tasks updated))]
    (is (value/nothing? (net/network-cell-strongest before value-answer)))
    (is (= 9 (net/network-cell-strongest after value-answer)))))

(deftest declared-local-shadows-parent
  (let [root (ids/new-node-id)
        child (ids/new-node-id)
        parent-value (ids/new-node-id)
        child-value (ids/new-node-id)
        answer (ids/new-node-id)
        root-declaration (env/declare-root net/empty-net root
                                           [['x (env/cell-binding parent-value)]])
        child-declaration (env/declare-child (:net root-declaration)
                                             root child
                                             [['x (env/cell-binding child-value)]])
        [props installed]
        ((env/p:lexical-access-local-first 'x child answer)
         (:net child-declaration))
        settled (run (assoc child-declaration :net installed) props)]
    (is (= (env/cell-binding child-value)
           (net/network-cell-strongest settled answer)))))

(deftest undefined-symbol-remains-unavailable
  (let [root (ids/new-node-id)
        answer (ids/new-node-id)
        declared (env/declare-root net/empty-net root [])
        [props installed]
        ((env/p:lexical-access-local-first 'missing root answer) (:net declared))
        settled (run (assoc declared :net installed) props)]
    (is (value/nothing? (net/network-cell-strongest settled answer)))))

(deftest equivalent-redeclaration-is-stable
  (let [root (ids/new-node-id)
        value-id (ids/new-node-id)
        bindings [['x (env/cell-binding value-id)]]
        first-declaration (env/declare-root net/empty-net root bindings)
        second-declaration (env/declare-root (:net first-declaration)
                                             root bindings)]
    (is (= (count (net/net-env (:net first-declaration)))
           (count (net/net-env (:net second-declaration)))))
    (is (= (count (net/net-graph (:net first-declaration)))
           (count (net/net-graph (:net second-declaration)))))))

(deftest materialized-environment-is-rejected
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #"live environment cell"
       (env/declare-bindings net/empty-net {} [['x 1]]))))

(deftest nearest-cell-resolves-before-candidate-enumeration
  (let [[parent child outer inner] (repeatedly 4 ids/new-node-id)
        n (-> net/empty-net
              (index/declare-binding-address parent 'x outer)
              (index/declare-frame-addresses child parent nil false)
              (index/declare-binding-address child 'x inner)
              (nb/install-cell inner))]
    (is (value/nothing? (net/network-cell-strongest n inner)))
    (with-redefs-fn {#'index/local-binding-ids
                     (fn [& _] (throw (AssertionError. "unexpected candidate scan")))}
      #(do (is (= inner (env/lexical-binding-id n 'x child)))
           (is (= inner (env/local-binding-id n child 'x)))))))

(deftest lexical-candidates-are-checked-once-per-unresolved-frame
  (let [[parent child outer a b] (repeatedly 5 ids/new-node-id)
        n (index/declare-binding-address net/empty-net parent 'x outer)
        base {[:frame child :parent-id] parent}
        one (assoc base [:binding child 'x a] a)
        many (assoc one [:binding child 'x b] b)
        scans (atom [])
        enumerate @#'index/local-binding-ids
        lookup (fn [runtime]
                 (with-redefs-fn
                   {#'index/runtime-topology (constantly runtime)
                    #'index/local-binding-ids
                    (fn [rt frame sym declared]
                      (swap! scans conj frame)
                      (enumerate rt frame sym declared))}
                   #(env/lexical-binding-status n 'x child)))]
    (is (= {:status :found :binding/id outer} (lookup base)))
    (is (= [child] @scans))
    (is (= {:status :found :binding/id a} (lookup one)))
    (is (= {:status :ambiguous} (lookup many)))
    (is (= {:status :found :binding/id b}
           (lookup (assoc many [:current-binding child 'x] b))))
    (is (= [child child child] @scans))))

(defn- reflected [network frame slot]
  (let [[id props installed] (obj/install-slot-access network [frame slot]
                                                      (env/owner network frame)
                                                      (ids/new-node-id))]
    (net/network-cell-strongest (nb/run-propagators installed props) id)))

(deftest sibling-frames-share-a-parent-and-keep-their-own-addresses
  (let [[root left right a b] (repeatedly 5 ids/new-node-id)
        r (env/declare-root net/empty-net root [])
        l (env/declare-child (:net r) root left [['x (env/cell-binding a)]])
        h (env/declare-child (:net l) root right [['x (env/cell-binding b)]])]
    (doseq [order [[r l h] [h l r]]]
      (let [n (nb/run-propagators (:net h) (vec (mapcat :props order)))]
        (doseq [[child id] [[left a] [right b]]]
          (let [info (reflected n child env/frame-key)]
            (is (= root (:parent-id info)))
            (is (= #{'x} (:locals info)))
            (is (= id (env/binding-id (reflected n child 'x))))
            (is (= id (env/lexical-binding-id n 'x child)))))))))

(deftest descendants-observe-a-root-declared-after-they-settle
  (let [[root child grand answer] (repeatedly 4 ids/new-node-id)
        c (env/declare-child (nb/ensure-cell net/empty-net root) root child [])
        g (env/declare-child (:net c) child grand [])
        [props installed] ((env/p:lexical-access-local-first 'x grand answer) (run g (:props c)))
        before (nb/run-propagators installed props)
        after (run (env/declare-root before root [['x 42]]) [])
        id (env/binding-id (net/network-cell-strongest after answer))]
    (is (value/nothing? (net/network-cell-strongest before answer)))
    (is (= child (:parent-id (reflected after grand env/frame-key))))
    (is (= root (:parent-id (reflected after child env/frame-key))))
    (is (= id (env/binding-id (reflected after root 'x))))
    (is (= 42 (net/network-cell-strongest after id)))))

(deftest descriptor-reader-before-local-declaration-observes-the-real-cell
  (let [[root child answer local] (repeatedly 4 ids/new-node-id)
        r (run (env/declare-root net/empty-net root [['x 1]]) [])
        [frame n] ((env/p:scope-frame root child '[x]) r)
        [lookup n] ((env/p:lexical-access-local-first 'x child answer) n)
        before (nb/run-propagators n (into frame lookup))
        after (run (env/declare-bindings before child [['x (env/cell-binding local)]]) [])]
    (is (value/nothing? (net/network-cell-strongest before answer)))
    (is (nil? (env/resolve-binding-id before child 'x)))
    (is (= local (env/resolve-binding-id after child 'x)))
    (is (= (env/cell-binding local) (net/network-cell-strongest after answer)))
    (is (= local (env/binding-id (reflected after child 'x))))))

(defn- application-frames [network sym]
  (for [{:keys [frame-id]} (app/application-topologies network)
        :when (and frame-id (env/local-binding-id network frame-id sym))]
    frame-id))

(deftest shared-application-owner-preserves-siblings-captures-and-shadowing
  (let [compiled (main/compile-source
                  "((network [x]
                      (+ ((network [y] (+ x y)) 4)
                         ((network [x y] (+ x y)) 8 1))) 2)")
        n (run compiled [])
        [a b :as children] (application-frames n 'y)
        parent (:parent-id (reflected n a env/frame-key))]
    (is (= 15 (net/network-cell-strongest n (:cell compiled))))
    (is (= 2 (count children)))
    (is (not= a b))
    (is (= parent (:parent-id (reflected n b env/frame-key))))
    (is (= parent (env/owner n a) (env/owner n b)))
    (is (= #{4 1} (set (map #(net/network-cell-strongest n (env/binding-id (reflected n % 'y)))
                            children))))
    (is (= #{8 2}
           (set (for [child children]
                  (let [ref (ids/new-node-id)
                        [props g] ((env/p:lexical-access-local-first 'x child ref) n)
                        settled (nb/run-propagators g props)
                        id (env/binding-id (net/network-cell-strongest settled ref))]
                    (net/network-cell-strongest settled id))))))))

(deftest write-through-application-descriptor-wakes-the-body
  (let [compiled (main/compile-source "(let-cell [a] ((network [x] (+ x 1)) a))")
        n (run compiled [])
        f (first (application-frames n 'x))
        id (env/binding-id (reflected n f 'x))
        [tasks g] (core/eval-cells [(message id 9)] n)
        updated (nb/run-propagators g tasks)]
    (is (= id (env/local-binding-id n f 'x)))
    (is (value/nothing? (net/network-cell-strongest n (:cell compiled))))
    (is (= 9 (net/network-cell-strongest updated id)))
    (is (= 10 (net/network-cell-strongest updated (:cell compiled))))
    (is (= id (env/binding-id (reflected updated f 'x))))))

(deftest repeated-declarations-keep-identity-and-conflicting-descriptors-visible
  (let [[root a b] (repeatedly 3 ids/new-node-id)
        declare-x (fn [n id] (run (env/declare-bindings n root [['x (env/cell-binding id)]]) []))
        initial (run (env/declare-root net/empty-net root [['x (env/cell-binding a)]]) [])
        duplicate (declare-x initial a)
        multiple (declare-x duplicate b)]
    (is (= a (env/binding-id (reflected duplicate root 'x))))
    (is (= b (env/local-binding-id multiple root 'x)))
    (is (value/contradiction? (reflected multiple root 'x)))))

(deftest application-waits-for-free-values-and-operators-declared-after-it-runs
  (let [initial (main/compile-source "((network [x] (later (+ x bonus))) 10)")
        frame (:env initial)
        result (:cell initial)
        append (fn [n source] (run (main/compile-source source frame {:net n}) []))
        pending (run initial [])
        names (fn [n] (into #{} (keep #(env/reference-name n (:operator-id %)))
                            (app/application-topologies n)))
        partial (append pending "(define bonus 6)")
        settled (append partial "(define later (network [x] (+ x 4)))")]
    (is (value/nothing? (net/network-cell-strongest pending result)))
    (is (contains? (names pending) 'later))
    (is (contains? (names settled) 'later))
    (is (value/nothing? (net/network-cell-strongest partial result)))
    (is (= 20 (net/network-cell-strongest settled result)))
    (is (value/nothing? (net/network-cell-strongest pending result)))))
