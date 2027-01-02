# Can the result of a calculation explain a local contradiction?

[Compiler issue #4](https://github.com/Semi-0/lain-compiler/issues/4) ·
[Runnable example](../examples/lain/let-repair.lain) ·
[Actual CLI transcript](../reports/let-repair.txt) ·
[Measurements](../reports/let-premises.csv)

**2 January 2027, experimental branch.** The alpha.4 CLI can show both
values when observing the conflicting cell directly. Observing a derived
sum reports only `Contradiction`. This experiment gives each initialized
`let` clause a premise and follows the evidence back from the sum.

## Repair in a live session

Run these forms in order with the branch compiler. The CLI settles the
definitions before the following commands inspect them.

```lain
(define total
  (let [x 1
        x 2]
    (+ x 1)))

(console:out total)

(console:out (let:source total 'x))

(define right (let:premise total 'x 2))

(premise-retract right 2 (let:source total 'x))

(premise-believe right 3 (let:source total 'x))

(premise-retract (let:premise total 'x 1) 4 (let:source total 'x))
```

The same two listeners stay attached throughout.

| Operation | Local `x` | Downstream `total` | Active clauses |
| --- | --- | --- | --- |
| Install both claims | 1 and 2 disagree | contradiction | 1 and 2 at revision 1 |
| Retract clause 2 | 1 | 2 | 1 at revision 1 |
| Restore clause 2 | 1 and 2 disagree | contradiction | 1 at revision 1, 2 at revision 3 |
| Retract clause 1 | 2 | 3 | 2 at revision 3 |

The initial downstream diagnostic and the direct evidence look like this.

```text
Contradiction in total
  <contradiction> [premises: x/clause-1@1, x/clause-2@1]
Contradiction in x
  1 [premises: x/clause-1@1]
  2 [premises: x/clause-2@1]
```

`let:source` returns the **existing lexical cell** responsible for that
name. `let:premise` returns the actual premise ID for the one-based pair
position in the binding vector. The `2` in the lookup selects the second
pair. The `2` in `premise-retract` is a new revision. Using a stale
revision cannot undo that retraction. The operator lets the user choose
which claim to revise. The evidence itself does not decide which is true.

## Mechanism and limits

- [Lowering](../src/propagators/compiler/compiler/handlers.clj) first
  declares the whole lexical scope. Forward references, shadowing and
  recursive definitions can still resolve. Each initializer connects
  through one existing distributed premise output propagator in place
  of compiling a synthetic `->` application. A `let-cell` reservation
  makes no claim. An explicit `nil` initializer does.
- The premise combines the actual lexical cell ID and the clause ordinal.
  The support records the local name, which can disappear from the outer
  environment after a call. Equal values still have independent premises.
  Two calls to the same network have distinct targets.
- [Inspection](../src/propagators/compiler/operators/let_premise.clj)
  queries the active and inactive claims on a settled observation. It uses
  no global registry. A future submission can restore a withdrawn clause.
  Missing or ambiguous origins fail explicitly. Use a nearer observation
  when two calls contribute the same local name. The operators run while
  compiling a later submission. They cannot inspect a result that has
  yet to propagate in the same compilation.
- The distributed TMS combines the new support with existing premises.
  Repair sends the normal versioned state update to the **origin**. It
  does not assign a replacement value to a downstream symptom. In the
  [live tests](../dev/bench/let_live.clj) an input changed from 3 to 5
  while the local clause was inactive. The listener stayed at `[8]`
  until restoration produced 12. The next update produced 14.
- A downstream support set can include derived clauses as well as the
  conflicting pair. It is not a minimal explanation. In particular a
  contradictory guard leaves `if` waiting. Its output has no claim to
  inspect. The [guard test](../test/propagators/compiler/let_premise_test.clj)
  repairs the observed predicate, then the pending branch returns 1.
- Snapshot observation reads the base value of node IDs and temporary
  `network:once` compound projections. The live cells keep the evidence.
  Whether exported snapshots should also carry a separate evidence view
  needs investigation. The experiment makes no claim about rolling back
  committed effects or removing topology that a branch already installed.

## Measurements

Compared the alpha.4 [compiler](https://github.com/Semi-0/lain-compiler/commit/cd55e52e73e1f7c2a56352eb87ec3ac50b75b3b8)
with [719d239](https://github.com/Semi-0/lain-compiler/commit/719d2396af996a8151bad422057fb35fc569dbbc).
Both use infrastructure `9d585e9883285851ca9645c052d523d84ad527ed`.
These are local warmed JVM measurements. Each pair reads **alpha.4 → branch**.
MB are cumulative current-thread allocations in decimal megabytes. Retained
heap and peak RSS were not measured.

| Compile and settle | MB | CPU ms | Elapsed ms | New environment entries |
| --- | ---: | ---: | ---: | ---: |
| Addition without a binding | 0.228 → 0.231 | 0.92 → 0.95 | 0.92 → 0.95 | 8 → 8 |
| One binding | 0.666 → 0.618 | 2.40 → 2.38 | 2.40 → 2.38 | 20 → 15 |
| Four dependent bindings | 2.325 → 2.454 | 7.23 → 8.80 | 7.26 → 8.80 | 62 → 45 |
| Eight dependent bindings | 4.808 → 5.488 | 14.17 → 19.75 | 14.27 → 19.78 | 118 → 85 |
| Bound network call | 1.960 → 1.989 | 6.12 → 7.10 | 6.12 → 7.12 | 53 → 49 |
| Two conflicting clauses and a sum | 0.937 → 0.866 | 2.91 → 2.82 | 2.90 → 2.82 | 26 → 17 |
| Explicit premises on a reserved cell | 1.240 → 1.244 | 4.04 → 3.93 | 4.04 → 3.93 | 30 → 30 |

The smaller graph offsets some of the evidence cost. To separate the two,
we replayed initial propagation from each already compiled immutable network.

| Propagation only | MB | CPU ms | Elapsed ms |
| --- | ---: | ---: | ---: |
| Two conflicting clauses and a sum | 0.401 → 0.541 | 1.14 → 1.78 | 1.14 → 1.78 |
| Four dependent bindings | 1.070 → 1.600 | 3.22 → 5.68 | 3.22 → 5.72 |
| Eight dependent bindings | 2.326 → 3.804 | 6.72 → 14.17 | 6.72 → 14.28 |

On the eight-binding chain, propagation allocated **64% more** and used
**111% more CPU**. The first and last baseline CPU medians for this case
were 6.31 and 7.13 ms. Timing was more variable than allocation. Small
timing differences do not establish a speedup.

**One live repair** started from a settled conflict and measured compilation
and propagation of the retraction command. The release needed a visible
target and an explicitly named premise (0.501 MB, 1.45 ms CPU, 1.45 ms
elapsed). The branch resolved both the source and premise from the sum
(0.987 MB, 3.37 ms CPU, 3.36 ms elapsed). These commands perform different
amounts of work. Running the same explicit command on both versions cost
0.501 → 0.504 MB and 1.58 → 1.65 ms CPU. The benchmark checks the recovered
answer, 2, on every trial.

## Verification and reproduction

Temurin 21.0.12.1, two visible processors, serial GC, tier 1 compilation,
1,250 MiB maximum heap. The [driver](../dev/bench/compare_let) starts four
JVMs in baseline, candidate, candidate, baseline order. Each runs 20 warmups
and 41 measured trials per case. The [summary](../reports/let-premises.csv)
reports each fork median and averages the two medians per version.
ThreadMXBean measures CPU time and allocated bytes. Elapsed time uses
`System.nanoTime`. The [workloads](../dev/bench/let_premises.clj) use a
prepared lexical root. Compilation includes parsing. Initial propagation
includes reading the result and counting environment entries. Startup,
root installation, terminal printing and editor work are excluded.

From the experiment checkout on Linux with Clojure CLI, Java 21 and Python 3,
choose fresh paths for the baseline and output.

```bash
git worktree add --detach ../let-alpha4 cd55e52e73e1f7c2a56352eb87ec3ac50b75b3b8
clojure -Srepro -M:test
dev/bench/compare_let ../let-alpha4 . ../let-results
```

For the CLI and live probes, set `LAIN_HOME` to an unpacked Linux
`v0.1.0-alpha.4` distribution. The following Bash session puts this
checkout's compiler in place of the release compiler on the classpath
for these processes only. It leaves the installation untouched.

```bash
set -eu
test "$(cat "$LAIN_HOME/VERSION")" = v0.1.0-alpha.4
test -d "$LAIN_HOME/lib/1/propagators/compiler"
cp="$PWD/src"
for dir in "$LAIN_HOME"/lib/*; do
  if [[ "$dir" != "$LAIN_HOME/lib/1" ]]; then cp+=":$dir"; fi
done
runner=("$LAIN_HOME/jre/bin/java" -Xmx1250m -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1 -cp "$cp" clojure.main)
"${runner[@]}" -m propagators.runtime.cli run examples/lain/let-repair.lain
"${runner[@]}" dev/bench/let_live.clj
```

| Suite | Outcome |
| --- | --- |
| Stock alpha.4 compiler and runtime | 267 compiler tests and 238 runtime tests passed |
| Original compiler tests against the experimental compiler | 10 of 1,939 assertions failed, zero errors |
| Branch compiler tests | 274 tests, 2,005 assertions passed |
| Unmodified alpha.4 runtime suite with the experimental compiler | 238 tests, 1,145 of 1,146 assertions passed, zero errors |
| Live project checks | Arithmetic repair, TTMS updates and repair through an applied network passed |

The original compiler failures compared plain values or compared two
projections from different lexical roots directly. The branch now verifies
the projection, its active support and the original payload in those cases.
The initial snapshot tracer failures were fixed at the observation and
projection boundaries. One [runtime assertion](https://github.com/Semi-0/lain-runtime-clojure/blob/5b0b8686bd96994eb728ef9208657f32fb113359/test/propagators/runtime/compile_test.clj#L1556)
still expects a bare `6` and receives a supported `6`. Host callers need
an explicit contract for comparing and observing supported values.

**Keep this experimental.** Before enabling it in a release, resolve that
contract, measure longer chains and repeated repairs, and check how a
source revision maps old premises to new clauses. The current IDs work
within a live graph. A reordered binding vector can change an ordinal.
A source edit should never silently transfer a withdrawn premise to a
different claim.
