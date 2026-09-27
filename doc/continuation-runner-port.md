# Continuation runner consumer migration

Source changes come from `Semi-0/datalog-research` at
`5a1c0be62e44c48510f69316c766ccfcaa5251af`.

The compiler keeps its existing CPS application pipeline and `:compiler-operands`
contract. It does not restore the older direct-installer/direct-compiler API.
Execution now uses the infrastructure continuation runner and declaration
patches. Existing network-builder primitives are reused for installation.

Compiler-aware relationship dataflow and experimental higher-order collection
operators belong here, not in infrastructure. Sessions, extension installation,
effects and visualization rendering remain downstream. Integration tests that
load runtime sessions or XR adapters live with those consumers.

The compiler suite retains destination-side CPS, application, lexical and public
API regressions. Verification: 55 tests, 183 assertions, zero failures/errors.
Cross-repository collection/XR assertions are additional downstream verification,
not included in that count.

The obsolete application benchmark depended on the retired retained-application
runtime and is removed; Git history retains it. The TMS chain benchmark remains.
