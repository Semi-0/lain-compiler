# Compiler 2 live environment API

Compiler 2 has one environment representation: a live compound-object cell
identified by a `NodeId`. Environment maps and materialized compound values are
rejected by compiler, session, closure, extension, and sub-environment entry
points.

## Modules

`propagators.compiler.model.env` is a thin facade over four modules:

| Module | Responsibility |
| --- | --- |
| `env.binding` | binding descriptors, slot keys, stable node identities |
| `env.index` | frame and binding addresses for declaration bookkeeping and inspection |
| `env.access` | live flat-GUR lookup, writable references, and read projections |
| `env.topology` | root/child frames and canonical local slot declarations |

Generic flat GUR, compound objects, cells, TMS, and scheduling remain outside
this boundary.

## Declaration

Environment construction declares topology and returns every propagator that
must be scheduled:

```clojure
(env/declare-root network environment-id bindings)
;; => {:net Net :env NodeId :props [NodeId]}

(env/declare-child network parent-id child-id bindings)
;; => {:net Net :env NodeId :props [NodeId]}
```

Bindings are declaration data:

```clojure
[['+ primitive-plus]
 ['x (env/cell-binding x-id)]]
```

Compiler bootstrap uses `default-bindings`, `dependency-bindings`,
`behavior-bindings`, or `behavior-tms-bindings`, declares one deterministic
root, then compiles with its environment ID.

## Slot topology

A frame is identified by its own node ID. Its owner is a compound object.
Nested calls can share their enclosing application's owner. Qualifying a
slot by its frame keeps two siblings' bindings of `x` independent.

| Slot on the owner | Content |
| --- | --- |
| `[frame env/frame-key]` | `{:parent-id parent :locals names}` |
| `[frame 'x]` | `(env/cell-binding x-id)` |

For reflection use the same compound slot accessor as any other value.
This reads the actual binding descriptor, including a possible conflict.

```clojure
(let [[id props n] (obj/install-slot-access network [frame 'x]
                                             (env/owner network frame)
                                             (ids/new-node-id))]
  (net/network-cell-strongest (nb/run-propagators n props) id))
```

A descriptor identifies the cell that carries the value and its evidence.
Writing to that cell wakes the original body. Follow the parent IDs to
recover ancestry. No additional chains or depth cells need synchronization.

## Lexical access

The declaration index records addresses of these same slots. A known
symbol compiles to the nearest canonical cell, even when that cell has no
value. A declared local with a pending descriptor blocks parent lookup.
A name missing from a complete chain reserves a cell for a later definition.

For a structural lookup use `env/p:lexical-access-local-first`. A live
reader follows parent frames and observes new local declarations. If an
inherited and a newly declared address reach the same reader, ordinary
cell merge exposes conflicting evidence. `access/p:binding-reference`
wires a pending reference in both directions. `env/p:binding-value`
provides a read-only projection.

When a closure body is a declaration view, it emits the slot wiring for
the invoking network to install once. Primitive calls use the original
argument cells. Their named application relations still expose each port.
Run `clojure -Srepro -M dev/bench/lexical_frames.clj` to check results and
count the settled additions above an already loaded compiler basis.

## Runtime ownership

Sessions store:

```clojure
{:program/net Net
 :program/env NodeId
 :program/props [NodeId]}
```

Session extensions and sub-environments declare deterministic child frames.
Closures capture an environment ID and compile their body below that live
frame. Behavior closures use same-network topology and include their closure
declaration tuple in stable application identities.

Delayed conditional bodies retain only lexical declaration context, including
the environment ID. Their ordinary flat-GUR closure receives the current
activation network before compiling the body. No delayed body retains a Net
snapshot. Nested and sibling lexical bodies extend their compilation paths
before declaring child scopes, then restore their enclosing path on return.

## Removed representations

The following materialized or compatibility APIs were removed after production
caller searches reached zero:

```clojure
#{extend-env
  sub-env
  enter-scope
  bind-at
  bind
  bind-local
  bind-locals
  lookup
  lookup-entry
  scope-id
  scope-chain
  externalize-env
  import-environment
  import-environment-topology
  p:sub-env
  p:lexical-access
  p:access-binding}
```

Deprecated synchronous, predicate, and legacy Compiler 2 adapters that existed
only to accept those values were removed with them. Historical documents may
describe those paths; this page is the current environment contract.

## Production migration check

Compared the preview compiler at `9f4630a` with the frame port using the
benchmark above on Java 21. Both runs started with the same set of loaded
operators. Each row measures compilation and settlement in that prepared
environment, excluding JVM startup and basis construction. Ranges cover
two JVM medians per revision, with the run order reversed. MB means one
million bytes allocated by the calling thread, including temporary objects.

| Program | Added propagators before → after | Allocated MB before → after | Thread CPU ms before → after |
| --- | --- | --- | --- |
| Arithmetic | 9 → 3 | 0.83 → 0.34 | 2.4–3.0 → 1.2–1.6 |
| One network call | 54 → 18 | 27.1–27.2 → 5.2 | 47–51 → 11–14 |
| Two nested captures | 167 → 58 | 87.7 → 23.2 | 91–92 → 38–41 |
| Late definition | 32 → 8 | 22.7 → 2.2 | 24–25 → 2.6–4.2 |

The four answers were 3, 3, 15 and 5 in every sample. These are local
compiler measurements. They say nothing about the cost of a complete
World search. The port follows the qualified frames from
`Semi-0/datalog-research@892db28` and direct primitive arguments from
`d783ab3`. It keeps live writable references and propagates conflicting
descriptors to late slot readers.
