# Lazy expression results and concurrent partial traversal

Compiler ownership: `lain-compiler`, based on HEAD
`fcffabb0ebca527b99c9a0e95617dd8867124367`. This document accompanies the
lazy conditional implementation commit.
The parser/AST, named CPS predicates and handlers, conditional lowering,
primitive bindings, inspection traversal, tests, and documentation own this
change. Environment topology, application lowering, flat GUR, compound objects,
TTMS, scheduling, and external effect execution remain fixed.

## Composition

```clojure
condition-cell
  -> concrete boolean gates
  -> flat-GUR availability declaration
  -> compile selected expression with the existing CPS compiler
  -> recorded declaration effects in the active Net
  -> explicit body-result projection
  -> conditional-result-cell
```

`when` uses availability directly: usable `false` declares its body. `if`
uses existing `not` and `switch` primitive behavior to select its availability
gate. `cond` builds nested lazy `if` AST nodes; its final unmatched clause
leaves its result waiting. `select` retains the old eager first-class selector.

Each branch has a stable semantic identity and declares once. Declared branches
are retained; changing a condition does not retract earlier topology, erase
evidence, or cancel effects. Ordinary contradictory observations wait. Branch
retention is tested directly through the availability cells, not by pretending
that replacement of one raw input retracts all dependent observations.

There is no added scheduler ordering, host-recursive evaluator, list-specialized
compiler rule, or tail-call optimization. Compiler declaration recording remains
the existing authoring adapter, not a child runtime network or a network diff.

## Five executable programs

The matching definitions and assertions are in
`test/propagators/compiler/lazy_conditionals_test.clj`, using the production
parser and CPS dispatcher, without source translation.

```clojure
(define sum-to
  (network [n acc]
    (if (= n 0) acc
      (sum-to (- n 1) (+ acc n)))))
(sum-to 8 0) ; 36

(define factorial
  (network [n acc]
    (cond [(= n 0) acc
           else (factorial (- n 1) (* acc n))])))
(factorial 5 1) ; 120

(define gcd
  (network [a b]
    (if (= a b) a
      (if (> a b)
        (gcd (- a b) b)
        (gcd a (- b a))))))
(gcd 48 18) ; 6

(define map-list
  (network [f xs]
    (when xs
      (cons (f (car xs))
            (map-list f (cdr xs))))))

(define filter-list
  (network [predicate xs]
    (when xs
      (cons (cond [(predicate (car xs)) (car xs)])
            (filter-list predicate (cdr xs))))))
```

The last two programs traverse partial compound data. An unknown tail is a
waiting frontier; no empty marker is introduced for termination. The existing
finite-list primitives and historical tests are not redesigned in this change.

With `xs = (cons pending-head (cons 2 pending-tail))`, mapping `(+ x 1)`
produces addressable members `[nothing, 3]`. Filtering with `(> x 1)` produces
`[nothing, 2]`. Filling the first head with `3` refines the filtered members to
`[3, 2]`. Filling an unknown tail declares the next missing spine and output
ports. Rejected positions remain unfilled; filtering does not compact them.

The compact alternative below has a verified dependency limitation:

```clojure
(if (predicate (car xs))
  (cons (car xs) (filter-list predicate (cdr xs)))
  (filter-list predicate (cdr xs)))
```

Its recursive application is inside a selected branch. If the first predicate
is unavailable, later known members do not become observable at its result.
The tests record this fact separately from sparse-filter acceptance. No queue
ordering or forced evaluation is used to make that expression succeed.

## Migration finding

Returning `when`'s body result exposed invalid connections in older recursive
examples: they connected a `when` result containing `(list out)` to the numeric
`out` cell. The old discarded result hid that connection. A controlled baseline
run with the previous lowering passed the affected tests. Removing those
list-to-number connections preserves explicit numeric write-back and the
networks' returned output lists. The bundled variadic example is migrated too.

## Architecture evidence preparation

This is an implementation change within the existing compiler component;
there are no new components, boundary assignments, or hierarchy changes.
Current declaration/evaluation separation, propagator composition, explicit
projections, and on-demand GUR constraints remain applicable.

Prepare these candidate meanings for later KIROSHI review:

```clojure
{:component :component/compiler-2
 :model-mutation :none
 :candidates
 [{:id :decision/compiler-conditionals-declare-selected-topology
   :type :decision
   :created-at #inst "2026-10-08T14:51:01.000Z"
   :scope :component/compiler-2
   :evidence-state :needs-verification
   :meaning {:if :lazy-boolean-selection
             :cond :nested-lazy-selection
             :when :availability
             :select :eager-first-class}}
  {:id :constraint/compiler-conditionals-project-body-results
   :type :constraint
   :created-at #inst "2026-10-08T14:51:01.000Z"
   :scope :component/compiler-2
   :evidence-state :needs-verification}
  {:id :constraint/compiler-conditionals-retain-declared-branches
   :type :constraint
   :created-at #inst "2026-10-08T14:51:01.000Z"
   :scope :component/compiler-2
   :evidence-state :needs-verification}
  {:id :evidence/compiler-lazy-conditionals-and-partial-traversal
   :type :evidence
   :created-at #inst "2026-10-08T14:51:01.000Z"
   :scope :component/compiler-2
   :evidence-state :needs-verification
   :implemented-in
   ["src/propagators/compiler/lowering/lazy_topology.clj"
    "src/propagators/compiler/compiler/handlers.clj"
    "test/propagators/compiler/lazy_conditionals_test.clj"]}]}
```

These are prepared meanings, not submitted or approved model facts. They need
verified Git snapshots after commit and human review before synchronization.
The original late-first-definition gap is preserved below as historical evidence,
followed by the live-environment correction. Tests do not constitute approval or
exhaustive proof. The separately reviewed live-slot constraint was atomically
transacted as an unapproved candidate on 2026-10-08; the conditional proposals
above have not been submitted or approved.

## Verification results at `18dcf7c`

Checked on 2026-10-08 against the uncommitted compiler changes at the HEAD
listed above. Tests used local sibling infrastructure; runtime integration used
the edited local compiler. No pinned dependency files were changed.

| Check | Result |
| --- | --- |
| Focused conditional and recursive examples | 26 test vars passed |
| Entire compiler suite, including pre-existing source-loader WIP | 187 tests, 627 assertions passed |
| Runtime effect and session-extension suites | 25 tests, 82 assertions passed |
| Opt-in direct lazy/effect integration | 2 tests, 7 assertions passed |
| Individual test threshold | Every test below 3 seconds; precommit compiler maximum 1.87 seconds |
| Fixed compiler environment/application files | No diff |
| Diff whitespace audit | Passed |
| Compact filtering with an unknown first predicate | Limitation reproduced: result remains unavailable |
| First lexical definition after delayed-body capture | Result remains unavailable; unresolved gap |

The controlled runtime checks live in `dev/check_lazy_runtime.clj`. From the
sibling runtime checkout, run:

```sh
clojure -Sdeps '{:paths ["src" "test" "dev"] :deps {io.github.Semi-0/lain-infrastructure {:local/root "../infrastructure"} io.github.Semi-0/lain-compiler {:local/root "../compiler"}}}' -M ../compiler/dev/check_lazy_runtime.clj
```

They prove that selected requests execute at the existing boundary without
replay and that an effect visitor can emit a later member before an earlier
head receives a value. There is no imposed traversal order.

### Historical late first-definition gap at `18dcf7c`

This additional probe did not produce the expected `5`:

```clojure
(let-cell [trigger]
  (define answer (when trigger (+ bias 1)))
  (define bias 4)
  (-> true trigger)
  answer)
;; observed: nothing
```

This differs from filling a previously declared lexical cell, which is covered
by passing tests. Delayed compilation uses a captured compiler declaration
view; first-definition-after-capture requires separate diagnosis of lexical
reservation and dependency connections. No evaluation ordering is introduced
to hide the missing information. Full support for this case is not claimed.

A baseline process loaded the original `when` lowering from HEAD and used an
explicit connection to a predeclared answer cell, so the old discarded return
did not affect the observation. It also returned `nothing` when `bias` was first
defined after capture, and returned `5` when a lexical reservation for
`bias` preceded capture.
This confirms a pre-existing lexical reservation/capture gap rather than an
exception or a newly imposed scheduler sequence.

The existing runner observation combinator traced the exact program above.
The `->` propagator received `[true, nothing]` and refined `trigger` to `true`.
The availability gate first waited, then declared five body propagators after
receiving `true`. Two distinct `bias` binding cells were present: one contained
`4`, while the other remained `nothing`. Thus the failure is a lexical binding
identity/dependency gap, not a failure to activate the connection or gate.

### Live environment correction

The program above now returns `5`. Equivalent `if` and `cond` regressions also
return `5`, and a definition introduced inside a delayed body reaches an
already-compiled outside reader. These checks live in
`test/propagators/compiler/live_lexical_compilation_test.clj`.

Availability declares an ordinary flat-GUR application. Its closure retains only
declaration context and the body AST:

```clojure
(select-keys state [:env :seed :path :context-id :application/caller])
```

The closure body receives the current activation network and starts declaration
recording with `(core/begin network)`. It does not reuse a Net captured when the
conditional was compiled. Recording an immutable view during that one activation
remains valid.

Symbol compilation uses the current environment's actual slot topology. Existing
local slots reuse their accessors; missing locals install a live local-first
gate and recursive parent lookup. Reserved unfilled locals continue to shadow
parents. Binding indexes remain declaration/inspection data. Writable expression
references copy full cell evidence in both directions, including contradiction;
the separate binding-value projection stays read-only.

Lexical bodies receive a `:body` compilation path before creating nested frames,
and restore the enclosing environment and path when they return. This prevents
the nested `let`/`let-cell` self-parent identity collision. Equivalent declarations
continue to use stable semantic IDs; parent lookups share environment-and-symbol
answer IDs.

Full-suite acceptance and delivery status are recorded separately in the live
lexical compilation report. Passing the gap regressions does not imply that all
larger programs satisfy the three-second per-test limit.
