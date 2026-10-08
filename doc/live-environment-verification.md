# Live environment access and delayed compilation

Implementation base: `18dcf7c29c665c6b72849e1b1469e1890df79aeb` in
`Semi-0/lain-compiler`. This change stays within compiler handlers, lexical
environment access/topology, and lazy lowering. Component identities and
parentage are unchanged.

## Behavior

```clojure
(let-cell [trigger]
  (define answer (when trigger (+ bias 1)))
  (define bias 4)
  (-> true trigger)
  answer)
;; => 5
```

The equivalent `if` and `cond` programs also return `5`. A delayed body retains
the environment ID, seed, path, context ID, caller, and AST. Its ordinary flat-GUR
closure compiles with the activation's current network. Availability callbacks
emit a static closure/application declaration; they do not retain compiler Net
snapshots.

Symbol reads inspect real slot declarations. Existing locals reuse accessor
endpoints. Missing locals install complete live local-first lookup, including
parent recursion. Reserved locals block ancestor selection before their
descriptor or value arrives. Undefined references declare a deterministic local
binding that a later definition can fill. The lexical index remains declaration
bookkeeping and inspection data, not the symbol-resolution authority.

Writable binding references declare their destination and copy full cell content
in both directions. Supported claims and contradiction are preserved. Definition
targets and connection operators reach the canonical binding. Read-only
`p:binding-value` remains available for observers.

Lexical bodies extend the compilation path with `:body` and restore the enclosing
path/environment on return. Self-parent frames are rejected. Parent depth/chain
accessors and recursive lexical answers use shared semantic identities; each
child retains its own scope and computations.

## Independent required checks

| Check | Result and evidence |
| --- | --- |
| `:check/delayed-live-network` | Passed: original late-definition program returns `5` under `when`, `if`, and `cond`; nested delayed reads also pass. |
| `:check/delayed-definition` | Passed: a definition introduced in a delayed body reaches an existing outside reader. |
| `:check/live-local-slot` | Passed: lookup installed before a slot declaration observes its later value. |
| `:check/late-parent` | Passed: late parent slots and values wake existing lookup. |
| `:check/local-shadowing` | Passed: populated parents are blocked by unfilled locals and by local reservations without descriptors. Writing the local leaves the parent unchanged. |
| `:check/writable-references` | Passed: reference writes, definition targets, reciprocal constraints, and reference destination graph edges. |
| `:check/scope-identities` | Passed: nested/sibling scopes have distinct IDs; no self-parent frame is produced; explicit self-parent declarations are rejected. |
| `:check/late-binding` | Passed: undefined symbols wait; later definitions share their canonical slot; late operators and arguments retain behavior. |
| `:check/callable-composition` | Passed: primitives, ordinary/returned closures, nested calls, recursive Fibonacci, and linked-list HOP composition. |
| `:check/competing-evidence` | Passed: late competing bindings preserve both sources and expose descriptor contradiction under existing merge policy. |
| `:check/provenance-retraction` | Passed: writable references preserve claim support and contradiction; generic TMS conflict/retraction checks pass. |
| `:check/stable-topology` | Passed: equivalent declaration, repeat activation, linked-list tail growth, and shared parent metadata checks. |
| `:check/focused-suites` | Passed: per-suite results are retained in the compiler evidence file. |
| `:check/compiler-suite` | Passed: clean compiler candidate, 209 tests and 657 assertions. |
| `:check/runtime-effects` | Passed: 25 runtime/effect-extension tests and 82 assertions; two direct lazy/effect checks and seven assertions. |
| `:check/test-budget` | Passed: each var has its own 3,000 ms limit; the clean compiler maximum was 1,282 ms. Startup is outside the individual test timer. |
| `:check/fixed-boundary` | Passed: no application-lowering, dependency-pin, GUR, install, compound-object, cell, TMS, scheduler, or effect-runtime changes are included. |
| `:check/callback-audit` | Passed: delayed expression compilation receives the activation network; parent-slot identity selection occurs in the current flat-GUR activation. Deferred accessor installers compose declarations from IDs. |
| `:check/index-authority-audit` | Passed: handlers, lazy lowering, and environment access contain no `lexical-binding-status` or `lexical-binding-id` dispatch. |
| `:check/reference-connectivity-audit` | Passed: writable references declare their destination; definitions target canonical cells rather than disconnected read-result cells. |

Machine-readable evidence records each test var's real name, counters, UTC
timestamps, duration, timeout status, and a separate summary for each suite:

- [Compiler checks](../reports/live-environment-compiler-checks.edn)
- [Runtime checks](../reports/live-environment-runtime-checks.edn)
- [TMS checks](../reports/live-environment-tms-checks.edn)

Generic TMS ran separately: 13 tests, 46 assertions, 139 ms maximum. The runtime
checks ran against a clean snapshot of committed runtime code and the compiler
candidate; unrelated source-loader edits were excluded. The additional direct
effect check proves selected execution/replay and a later sparse-list member's
effect arriving before an earlier head is filled.

## Diagnosis and verification history

The initial eight regression vars were run against the six original compiler
modules loaded from `18dcf7c`; the late-definition and scope failures were
reproduced before replacing the implementation. The original gap and activation
trace remain in [lazy conditionals](lazy-conditionals.md).

Intermediate list/pipeline checks reached the three-second limit. Bounded runner
observations identified repeated lexical declarations and repeated parent
metadata slots. A twelve-stage probe recorded 2,169 environment-slot activations,
with 2.13 seconds of inclusive slot time; local gates accounted for 33 ms. These
are bounded diagnostic samples, not completed-program totals or exclusive timings.

The fix reuses actual parent metadata cells/slot relationships and one lexical
answer per environment/symbol. The generic slot activation and scheduling were
unchanged. All previous assertions remain: seven independent rest/pipeline
programs were split into individual test vars so each receives its own budget.

The final audit also reproduced two additional defects before fixing them:
reference copying dropped contradiction, and compilation through an undeclared
reserved local selected and modified its parent. Both are now covered directly.
The working checkout additionally passed source-loader WIP tests; those files
and their evidence are excluded from this commit.

This does not resolve the separate compact-filtering limitation for an unknown
first predicate, nor does it change retraction or absence semantics.

## Reproduction and review

Run `dev/check_live_lexical.clj` from the compiler checkout with `src`, `test`, and
`dev` on the classpath. With no namespace arguments it discovers every compiler
test; explicit namespace arguments select focused or sibling integration suites.
It uses `clojure.test/test-vars`, includes fixtures in each timer, and exits with
failure on a failed assertion, error, or individual timeout. The canonical
compiler runner also discovers the new test file automatically.

The reviewed KIROSHI successor
`:constraint/compiler-lexical-access-uses-live-slots` was atomically created as an
active **candidate**, with **needs-verification** evidence. The old constraint is
retained as superseded history. The model remains at 96 active facts. No candidate
was approved and no verification receipt was submitted. Committed snapshots and
a receipt draft are prepared separately for review in the compiler repository;
the database remains in the original monorepo worktree.
