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

A canonical local is represented only by compound-object slots:

```text
environment cell
  -- symbol slot --> binding slot compound
  -- :value slot --> binding descriptor cell
  -- :binding/id --> canonical value cell
```

A child frame adds live parent, scope, chain, depth, and declared-local slots.
The initial local-name set reserves the frame's declared locals. A reservation
blocks parent traversal even while its descriptor or value is unavailable.
Later slot declarations are observed through the live environment; the original
name set and lexical address index do not determine slot absence.

## Lexical access

Symbol compilation composes two propagators:

```clojure
(env/p:lexical-access-local-first
 symbol environment-id binding-answer-id)

(access/p:binding-reference
 binding-answer-id expression-cell-id)
```

An already-declared local slot reuses its real accessor endpoints. Otherwise
`p:lexical-access-local-first` installs a complete flat-GUR lookup whose gate
observes the current activation network: local slot existence selects the local
accessor; absence permits recursive parent access. An unfilled local stays
local. Late local slots, parent slots, and values wake that topology.

Recursive parent lookup and compiler symbol lookup share one stable answer ID
per environment and symbol. The index remains useful for declaration and
inspection, but is not the authority for symbol reads. If local and inherited
bindings arrive after both routes have been declared, their evidence meets at
the answer cell under the existing merge/contradiction policy.

`p:binding-reference` connects the canonical binding and expression cell in both
directions using full cell content, including supported claims and contradiction.
Definitions and connection operators therefore write to the canonical binding.
`p:binding-value` remains the read-only projection for observation consumers.

The operator path uses the same slot access. There is no strongest-value
environment lookup before application.

An operator that already knows a compound key and does not need lexical parent
selection installs the slot propagator directly:

```clojure
(obj/p:slot 'bias value-id environment-id)
```

This direct access still waits for missing compound information and wakes when
the slot arrives. Compiler symbol lookup uses direct accessor topology only when
a local slot exists; otherwise it installs the recursive gate before following
`:env/parent`.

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
