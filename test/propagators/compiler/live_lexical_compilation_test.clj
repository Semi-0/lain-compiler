(ns propagators.compiler.live-lexical-compilation-test
  (:require [clojure.test :refer [deftest is]]
            [propagators.compiler.let-assertions :refer [supported-value]]
            [propagators.compiler.cps-core :as compiler]
            [propagators.compiler.functional-network-test :as fixture]
            [propagators.compiler.model.env :as env]
            [propagators.infra.datastructures.compound-object :as obj]
            [propagators.infra.cells.value :as value]
            [propagators.infra.datastructures.tms.distributed :as tms]
            [propagators.infra.ids :as ids]
            [propagators.infra.network :as net]
            [propagators.infra.network-builder :as nb]))

(defn scalar [source]
  (let [compiled (compiler/compile-source source)]
    (net/network-cell-strongest (fixture/run compiled) (:cell compiled))))

(deftest when-observes-a-first-definition-after-capture
  (is (= 5 (scalar "(let-cell [trigger]
                     (define answer (when trigger (+ bias 1)))
                     (define bias 4) (-> true trigger) answer)"))))

(deftest if-observes-a-first-definition-after-capture
  (is (= 5 (scalar "(let-cell [trigger]
                     (define answer (if trigger (+ bias 1) 0))
                     (define bias 4) (-> true trigger) answer)"))))

(deftest cond-observes-a-first-definition-after-capture
  (is (= 5 (scalar "(let-cell [trigger]
                     (define answer (cond [trigger (+ bias 1)]))
                     (define bias 4) (-> true trigger) answer)"))))

(deftest delayed-definition-reaches-an-existing-reader
  (is (= 5 (scalar "(let-cell [trigger]
                     (when trigger (define bias 4))
                     (define answer (+ bias 1)) (-> true trigger) answer)"))))

(deftest nested-scopes-have-distinct-identities
  (let [compiled (compiler/compile-source
                  "(let [] (let-cell [bias]
                     (define answer (+ bias 1)) (-> 4 bias) answer))")
        frames (:frames (net/network-dict-entry (:net compiled) env/lexical-topology-key))]
    (is (every? (fn [[id frame]] (not= id (:parent-id frame))) frames))
    (is (= 5 (net/network-cell-strongest (fixture/run compiled) (:cell compiled))))))

(deftest nested-delayed-body-observes-a-predeclared-binding
  (is (= 5 (scalar "(let [] (let-cell [trigger bias]
                     (define answer (when trigger (+ bias 1)))
                     (-> 4 bias) (-> true trigger) answer))"))))

(deftest sibling-scopes-have-distinct-identities
  (let [compiled (compiler/compile-source
                  "(let [] (let [x 2] x) (let [x 3] x))")
        frames (:frames (net/network-dict-entry (:net compiled) env/lexical-topology-key))
        children (filter (comp :parent-id val) frames)]
    (is (= 3 (count children)))
    (is (every? (fn [[id frame]] (not= id (:parent-id frame))) children))
    (is (= 3 (supported-value (net/network-cell-strongest (fixture/run compiled) (:cell compiled)))))))

(deftest self-parent-frame-is-rejected
  (let [id (ids/new-node-id)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot parent itself"
                         (env/p:scope-frame id id)))))

(deftest sibling-frames-read-one-parent-descriptor
  (let [root (ids/new-node-id)
        left (ids/new-node-id) right (ids/new-node-id)
        declared (env/declare-root net/empty-net root [])
        left-frame (env/declare-child (:net declared) root left [])
        right-frame (env/declare-child (:net left-frame) root right [])
        n (nb/run-propagators (:net right-frame) (mapcat :props [declared left-frame right-frame]))
        source (obj/existing-slot-cell-id n [root env/frame-key] root)]
    (is (ids/node-id? source))
    (is (= {:parent-id nil :locals #{}} (net/network-cell-strongest n source)))))

(deftest lookup-observes-a-slot-introduced-after-installation
  (let [root (ids/new-node-id) descriptor (ids/new-node-id) result (ids/new-node-id)
        declared (env/declare-root net/empty-net root [])
        [lookup-props n] ((env/p:lexical-access-local-first 'x root descriptor) (:net declared))
        [value-props n] ((env/p:binding-value descriptor result) n)
        before (nb/run-propagators n (concat (:props declared) lookup-props value-props))
        added (env/declare-bindings before root [['x 4]])
        after (nb/run-propagators (:net added) (:props added))]
    (is (value/nothing? (net/network-cell-strongest before result)))
    (is (= 4 (net/network-cell-strongest after result)))))

(deftest binding-reference-is-writable
  (let [root (ids/new-node-id) canonical (ids/new-node-id)
        descriptor (ids/new-node-id) reference (ids/new-node-id)
        declared (env/declare-root net/empty-net root [['x (env/cell-binding canonical)]])
        [lookup-props n] ((env/p:lexical-access-local-first 'x root descriptor) (:net declared))
        installer (requiring-resolve 'propagators.compiler.model.env.access/p:binding-reference)
        [reference-props n] ((installer descriptor reference) n)
        settled (nb/run-propagators n (concat (:props declared) lookup-props reference-props))
        updated (fixture/wake (nb/seed-cell settled reference 7) [reference])]
    (is (contains? (get-in (net/net-graph settled) [(first reference-props) :outputs]) reference))
    (is (= 7 (net/network-cell-strongest updated canonical)))))

(deftest lookup-observes-a-parent-slot-introduced-later
  (let [root (ids/new-node-id) child (ids/new-node-id)
        descriptor (ids/new-node-id) result (ids/new-node-id)
        declared-root (env/declare-root net/empty-net root [])
        declared-child (env/declare-child (:net declared-root) root child [])
        [lookup-props n] ((env/p:lexical-access-local-first 'x child descriptor) (:net declared-child))
        [value-props n] ((env/p:binding-value descriptor result) n)
        before (nb/run-propagators n (concat (:props declared-root) (:props declared-child)
                                             lookup-props value-props))
        added (env/declare-bindings before root [['x 9]])
        after (nb/run-propagators (:net added) (:props added))]
    (is (value/nothing? (net/network-cell-strongest before result)))
    (is (= 9 (net/network-cell-strongest after result)))
    (let [again (fixture/wake after [root child])]
      (is (= (count (net/net-env after)) (count (net/net-env again))))
      (is (= (count (net/net-graph after)) (count (net/net-graph again)))))))

(deftest unfilled-local-value-blocks-populated-parent
  (let [root (ids/new-node-id) child (ids/new-node-id) local (ids/new-node-id)
        descriptor (ids/new-node-id) result (ids/new-node-id)
        declared-root (env/declare-root net/empty-net root [['x 4]])
        declared-child (env/declare-child (:net declared-root) root child [['x (env/cell-binding local)]])
        [lookup-props n] ((env/p:lexical-access-local-first 'x child descriptor) (:net declared-child))
        [value-props n] ((env/p:binding-value descriptor result) n)
        before (nb/run-propagators n (concat (:props declared-root) (:props declared-child)
                                             lookup-props value-props))
        after (fixture/wake (nb/seed-cell before local 9) [local])]
    (is (value/nothing? (net/network-cell-strongest before result)))
    (is (= 9 (net/network-cell-strongest after result)))))

(deftest reserved-local-without-a-descriptor-blocks-parent-at-compilation
  (let [root (ids/new-node-id) child (ids/new-node-id)
        parent (env/declare-root net/empty-net root [['x 4]])
        [scope-props scoped] ((env/p:scope-frame root child #{'x}) (:net parent))
        compiled (compiler/compile-source "x" child
                                         {:net scoped
                                          :environment-props (into (:props parent) scope-props)})
        before (fixture/run compiled)
        after (fixture/wake (nb/seed-cell before (:cell compiled) 9) [(:cell compiled)])]
    (is (value/nothing? (net/network-cell-strongest before (:cell compiled))))
    (is (= 9 (net/network-cell-strongest after (:cell compiled))))
    (is (= 4 (net/network-cell-strongest after (env/lexical-binding-id after 'x root))))))

(deftest undefined-reference-and-late-definition-share-one-slot
  (is (= 5 (scalar "(let [] (define answer (+ bias 1)) (define bias 4) answer)"))))

(deftest writable-symbol-and-definition-target-remain-connected
  (is (= 42 (scalar "(let-cell [destination]
                      (define bind-value (network [target value] (define target value)))
                      (bind-value destination 42) destination)"))))

(deftest late-competing-local-binding-preserves-both-sources
  (let [root (ids/new-node-id) child (ids/new-node-id)
        parent-value (ids/new-node-id) local-value (ids/new-node-id)
        descriptor (ids/new-node-id) result (ids/new-node-id)
        root-declaration (env/declare-root (nb/seed-cell (nb/ensure-cell net/empty-net parent-value) parent-value 4)
                                           root [['x (env/cell-binding parent-value)]])
        child-declaration (env/declare-child (:net root-declaration) root child [])
        [lookup-props n] ((env/p:lexical-access-local-first 'x child descriptor) (:net child-declaration))
        [value-props n] ((env/p:binding-value descriptor result) n)
        before (nb/run-propagators n (concat (:props root-declaration) (:props child-declaration)
                                             lookup-props value-props))
        added (env/declare-bindings (nb/seed-cell (nb/ensure-cell before local-value) local-value 9)
                                    child [['x (env/cell-binding local-value)]])
        after (nb/run-propagators (:net added) (:props added))]
    (is (= 4 (net/network-cell-strongest before result)))
    (is (= 4 (net/network-cell-strongest after parent-value)))
    (is (= 9 (net/network-cell-strongest after local-value)))
    (is (value/contradiction? (net/network-cell-strongest after descriptor)))))

(deftest writable-reference-preserves-claim-support
  (let [canonical (ids/new-node-id) descriptor (ids/new-node-id) reference (ids/new-node-id)
        claim (tms/claim :claim/live-reference :proposition/x 7
                         [(tms/support :premise/source :source/input :test)])
        n (-> (reduce nb/ensure-cell net/empty-net [canonical descriptor reference])
              (nb/seed-cell canonical claim)
              (nb/seed-cell descriptor (env/cell-binding canonical)))
        installer (requiring-resolve 'propagators.compiler.model.env.access/p:binding-reference)
        [props n] ((installer descriptor reference) n)
        after (nb/run-propagators n props)
        received (net/network-cell-strongest after reference)]
    (is (= 7 (tms/claim-value received)))
    (is (= #{:premise/source} (tms/supports received)))
    (is (= (net/network-cell-content after canonical)
           (net/network-cell-content after reference)))))

(deftest writable-reference-preserves-contradiction
  (let [canonical (ids/new-node-id) descriptor (ids/new-node-id) reference (ids/new-node-id)
        n (-> (reduce nb/ensure-cell net/empty-net [canonical descriptor reference])
              (nb/seed-cell canonical value/contradiction)
              (nb/seed-cell descriptor (env/cell-binding canonical)))
        installer (requiring-resolve 'propagators.compiler.model.env.access/p:binding-reference)
        [props n] ((installer descriptor reference) n)
        after (nb/run-propagators n props)]
    (is (value/contradiction? (net/network-cell-strongest after reference)))))
