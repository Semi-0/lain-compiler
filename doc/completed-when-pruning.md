# Completed flat-GUR availability pruning experiment

`dev/propagators/compiler/experimental/completed_when_pruning.clj` retires
completed `when-effect` controls after their bodies have been declared. It does
not collapse cells, redirect ports, reconstruct activations, or alter kernels.
Surviving activation functions retain their exact identities.

Eligibility requires a persistent flat-GUR completion marker, the deterministic
control ID, actual constructor provenance with matching installed activation,
exact condition input, and zero outputs. Waiting controls remain installed.
Ownership through retired controls is subsumed to original surviving ancestors.
Cell evidence and the entire dictionary are preserved. Export/import validation
uses the existing complete network-facts representation.

This is a trusted-constructor experiment, not generic opaque-reference proof.
It requires persistent completion markers: clearing markers or rollback to
pre-declaration state is unsupported. TTMS retraction/premise replacement safety
is unverified. It cannot reduce compilation work already performed.

## Running the focused tests

The `:experimental` alias adds `dev` and pins the already published
infrastructure commit containing network-facts. Default production dependencies
are unchanged. Run:

```sh
clojure -M:experimental -e "(require '[clojure.test :as t] 'propagators.compiler.experimental.completed-when-pruning-test) (t/run-tests 'propagators.compiler.experimental.completed-when-pruning-test)"
```

Each test var must independently complete within 3000 ms. Coverage includes
completed retirement, waiting/late activation, stale/missing constructor evidence,
inert completed controls under unavailable/contradictory inputs, and idempotence.

## Actual tracing workload

The separate wired workspace experiment used `live-cell-traces.lain` with the
TTMS visualization extensions: **405 cells / 363 propagators → 405 / 350**.
Thirteen completed controls were removed in 211 ms (one sample; startup excluded).
Six evidence/reactivation comparisons took 180–193 ms each. A new waiting guard
remained installed and returned 9 after late input in 338 ms. Surviving ownership
ancestor sets matched after removing retired boundaries. Displayed tracer graphs
matched, while their evidence frames reflected the rewrite. No latency benefit
or generic TTMS optimization support is claimed.

The measurement depends on the separately recorded wired working-tree source;
it is not a clean-production-checkout benchmark. The original LAN session was
not replaced, and comparison performed no external I/O effects.

## Verification receipt

Focused checks ran with the published infrastructure dependency
`cc5c706ebea1656a39bcccfb3e2da3cdc70e0213`: **5 tests, 16 assertions, zero failures
or errors**. Each test var had a 3000 ms deadline; the slowest completed in 287 ms.
The full compiler suite was not run because this experiment is development-only
and changes no production compiler path.
