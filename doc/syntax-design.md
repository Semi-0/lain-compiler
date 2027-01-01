# Lain syntax: functional networks

This document defines the production Compiler 2 surface language. It supersedes
the earlier `def-net`, explicit-output-vector, `def-constraint`, `cell-expr`,
and `::` syntax. Historical reports describe their own checkpoints.

## Boundary

The compiler reads source, traverses a slot-backed AST through named CPS
predicates and handlers, and declares topology in an immutable `Net`.
Application and lexical lookup use flat GUR in that same network.

Compilation does not execute external effects. Runtime operators emit requests;
the registered effect boundary performs them and records receipts.

The migration changes compiler syntax, declaration, application lowering, and
syntax-sensitive runtime/TUI consumers. It does not change GUR, compound-object,
cell merge, TMS, scheduling, the live environment kernel, session extensions,
or the external effect execution boundary.

## Grammar

```text
expression := literal
            | symbol
            | (quote datum)
            | (define symbol expression)
            | (network parameters expression+)
            | (let [symbol expression ...] expression+)
            | (let-cell [symbol ...] expression+)
            | (when expression expression+)
            | (if expression expression expression)
            | (cond [expression expression ... else expression])
            | (expression expression*)

parameters := (symbol* [& symbol]) | [symbol* [& symbol]]
```

`define` requires a value expression. `nil` is a concrete literal, so
`(define answer nil)` is a complete definition. A source entry point reads
exactly one form. `compile-program` compiles nonempty ordered reader forms in
a shared environment.

`'field` abbreviates `(quote field)` and creates a literal symbol without
resolving it against the current environment. Use quoted symbols for field
names and named values in Lain source. The reader rejects keyword literals
such as `:field`, including inside quoted collections. Host-language APIs can
still use their own EDN data representation. A quote can supply a data value
as an ordinary application argument. For example, `(p:slot 'field object)`
reads the symbol-keyed field of a compound value.

To migrate an existing checkout, run the scanner from the compiler checkout.

```bash
clojure -M:quote-literals --write /path/to/project
clojure -M:quote-literals --check /path/to/project
```

The scanner uses reader token locations for `.lain` files and Markdown
fences tagged `lain`. Tag older Lain snippets accordingly so the scanner can
leave Clojure, EDN, shell commands, and captured output untouched. The
`--check` option exits with status 1 when it finds a file to migrate.

There is no `do` form. Bodies contain ordered expressions and return the final
expression's cell. Definitions can be top-level program forms.

## Every expression returns a cell

| Expression | Information in its returned cell |
| --- | --- |
| Literal | Its value |
| Symbol | The value of its live lexical binding; unavailable symbols wait |
| `quote` | Its argument as data |
| `define` | A binding declaration receipt |
| `network` | A canonical first-class callable declaration |
| Application | The final expression's cell value from the applied body |
| `let` / `let-cell` | The final body result |
| `when` | The body result, after its condition becomes usable |
| `if` / `cond` | The lazily selected expression's result |
| Effect request operator | Its existing effect receipt |

```clojure
42
(define answer 42)
(network (x) (+ x 1))
((network (x) (+ x 1)) 41)
```

The second expression returns a receipt describing the source and target cells,
not the value `42`. Evaluate `answer` to observe the named value.

```clojure
(let []
  (define answer 42)
  answer)
```

## Definitions refine named cells

`define` resolves or reserves its target before compiling the source expression.
It declares a connection from the source cell to that target and returns an
inspectable receipt immediately. Propagation supplies the target's information.

```clojure
(let-cell [answer]
  (define answer 42)
  answer)
```

The definition uses the cell already declared by `let-cell`. Repeated
definitions of the same name also refer to the same target. Conflicting
information follows the existing cell/TMS merge rules.

```clojure
(let []
  (define answer 1)
  (define answer 2)
  answer)
```

This produces a conflict in the ordinary value environment. Versioned runtime
blocks retain their separate candidate-selection policy; that policy does not
change the meaning of ordinary `define` inside a network.

Use `let` for lexical shadowing:

```clojure
(let [answer 1]
  (list (let [answer 2] answer)
        answer))
```

`let-cell` declares local waiting cells. Its local declarations block parent
lookup even before values arrive.

## Network declaration and application

```clojure
(define increment
  (network (x)
    (+ x 1)))

(increment 41)
(apply increment (list 41))
```

Declaration captures a live environment cell ID and retains the body AST. It
does not compile or run the body. Application installs a flat-GUR application
immediately. A usable callable declares its stable invocation frame, argument
boundaries, body topology, and result boundary once.

Late operators, arguments, captured values, and linked-list tails refine the
existing topology. No host environment map or child applied network is needed.

```text
operator cell -> flat GUR application
argument cells -> concrete inbound -> local parameter cells
captured environment -> scope frame -> flat GUR lexical access
compiled body -> concrete outbound -> primary result
returned list structure -> positional outbound member ports
```

Both call shapes use ordinary application. `apply` traverses a finite live
linked-list spine to obtain argument cell IDs. Its members need not have values.
Malformed or cyclic spines report errors. Fixed arity is checked when the
callable's topology is declared.

Rest parameters retain their production behavior:

```clojure
(define first-extra
  (network (required & remaining)
    (car remaining)))

(first-extra 1 2 3)
```

## Returned linked lists define additional ports

The body return always remains the primary result cell. A scalar has no member
ports. An empty list has zero member ports. A returned compound linked list
declares one stable port per outer list position.

```clojure
(define constrain-+
  (network (a b c)
    (-> (+ a b) c)
    (-> (- c b) a)
    (-> (- c a) b)
    (list a b c)))

(let-cell [a b c]
  (constrain-+ a b c)
  (-> 3 b)
  (-> 5 c)
  (list a b c))
```

The returned input members make their refinements observable at the caller.
The result above is the linked list containing `2`, `3`, and `5`, rather than
an implicit last-argument scalar.

Duplicate members have distinct positional ports. A nested list is one outer
member, not a flattened collection of ports. Late tails add only missing ports.
Unknown compound return structures remain pending; unusable values wait.
Cyclic lists and non-list tails are unsupported and report precise errors.

Each discovered member port extends the application propagator's output edges
in the active immutable Net. The corresponding cell records the reciprocal
input edge. The primary return and argument write-back connections remain.

Tracing reads graph outputs directly. Names retain member order and labels;
inspection checks that each named port is actually connected. Pending/completed
structure status remains explicit because a current output set cannot prove
that no additional tail will arrive.

Output extension changes graph connectivity, not the positional output arguments
captured by the activation function. Existing primitive arity and value-routing
semantics remain unchanged. The extension itself neither activates the target
nor changes the creation parent of an existing cell.

## Higher-order construction

`define` is a binding propagator, so a constructor can fill a caller's named
cell with a network declaration:

```clojure
(define define-constraint
  (network (name definition-network)
    (define name
      (network (arguments)
        (apply definition-network arguments)
        arguments))))

(let-cell [addition a b c]
  (define-constraint addition constrain-+)
  (addition (list a b c))
  (-> 2 a)
  (-> 3 b)
  (list a b c))
```

This composes ordinary definitions, network declarations, list construction,
and application. No constraint-specific compiler form is involved.

## Conditional topology and recursion

`if` compiles its condition once and lazily declares only the selected branch.
Each branch returns a cell; an explicit projection connects it to the
conditional's result. Unknown or contradictory conditions leave both branches
waiting. `cond` lowers to nested lazy conditionals; without `else`, no matching
clause leaves the result waiting.

```clojure
(define fib
  (network (n)
    (if (<= n 1)
      n
      (+ (fib (- n 1))
         (fib (- n 2))))))
```

`when` declares body topology on availability. A usable `false` is available;
`when false ...` therefore declares its body. It returns the body's final
expression cell through an explicit projection:

```clojure
(let [answer (when trigger (+ input 1))]
  answer)
```

Recursive network construction uses flat GUR. It is on-demand topology growth,
not tail-call optimization. Branch identities are stable and declaration is
once per branch. Previously declared topology remains if a condition changes;
there is no implicit retraction, cancellation, or cleanup of earlier results.
Conflicting results follow the existing merge/TTMS semantics.

The first-class eager selector is now `select`:

```clojure
(let [choose select]
  (choose condition then-value else-value))
```

Both values are compiled for `select`. `if` is reserved syntax, with no eager
first-class alias under that name.

Compound lists expose partial information. An unfilled tail is a waiting
frontier, not evidence that the list has ended. These HOPs expose available
prefixes and extend topology when tails arrive:

```clojure
(define map-list
  (network [f xs]
    (when xs
      (cons (f (car xs)) (map-list f (cdr xs))))))

(define filter-list
  (network [predicate xs]
    (when xs
      (cons (cond [(predicate (car xs)) (car xs)])
            (filter-list predicate (cdr xs))))))
```

Neither program requires an empty-tail convention. Availability gates defer
the next traversal step while its input is unknown. They do not publish a
durable absence predicate or infer a final length from missing information.
Filter preserves a sparse spine: an unmatched or pending member remains an
unfilled cell, while the recursive tail can produce independent information.
Placing the recursive tail inside the predicate's selected branch instead
produces a compact filter that blocks later outputs at an unknown predicate.
No execution order is imposed to resolve that dependency.
Historical finite-list primitives retain their existing behavior; this change
does not alter their representation or the compound-object kernel.

Further recursive examples, their expected results, and verification boundaries
are in [lazy-conditionals.md](lazy-conditionals.md).

## Primitive and effect extensions

Primitives are canonical callable cells. Syntax-sensitive primitives use the
inspectable `:operator/compiler-operands` declaration hook. Its CPS continuation
returns a cell binding, just like ordinary handlers. Known aliases preserve
visible declaration links. A late/computed callable uses ordinary GUR
application; compile-time-only operand hooks retain that restriction.

An immutable runtime session extension supplies program bindings and effect
specifications. Programs invoke those bindings normally:

```clojure
(define send
  (network (value)
    (emit value)))

(send 42)
(apply send (list 42))
```

`emit` above is a fixture-provided extension capability, not a built-in external
action. Propagation emits requests; draining the effect boundary invokes the
registered handler, records success/failure receipts, and prevents replay.

## Migration

Removed forms fail with migration guidance. There is no runtime conversion:

```text
def / def-cell / def-cells -> define
cell-expr / ::            -> network with a body return
def-net / compound        -> define + network
explicit output vectors  -> ordinary parameters + explicit connections + list
def-constraint           -> define + network + connections + returned inputs
```

Existing files must be rewritten before loading. In particular, an old
single-output network implicitly connected its final expression to that output;
the new source must write that connection explicitly when it is still needed.

## Executable evidence

Versioned definitions compose the same closure compiler with a returned-member
projection. Ordinary application copies each returned port to its caller cell;
versioned application installs the existing `p:block-premise` at that crossing.
It does not gate every input or change TMS merge semantics.

```clojure
(application/closure-callable
 compile* name declaration-id lexical-environment-id closure-info
 (partial premise-output-boundary candidate-contexts caller-targets))
```

Candidate input cells project caller-supplied evidence while excluding claims
supported by their own definition's returned-output feedback. Outer cells keep
all claims and premise history. Other definitions' support and caller withdrawal
remain inputs. State-only content does not fill a fresh invocation cell.

This is version-selection policy inside the versioned-definition operator. The
ordinary callable and generic GUR/TMS contracts are unchanged.

Compiler tests cover named CPS dispatch, all-cell returns, definition receipts
and conflicts, lexical capture/shadowing, late information, direct/list apply,
rest parameters, scalar/empty/nested returns, member port topology, Fibonacci,
multi-stage list HOPs, and stable identities/counts. Runtime tests cover effect
requests, delayed arguments, execution receipts, failures, and replay.

These are bounded acceptance scenarios, not an all-context equivalence proof
or a claim that every compound-object traversal is supported. Publication and
complete suite outcomes are recorded in the migration verification report.

Literal `nil` and explicit `(define x nil)` are distinct from an omitted value.
They do not imply general `nil` transport through every operator: the fixed
readiness/value-projection path does not currently produce a selected `nil`
primitive branch, and `when nil` is unsupported. Changing that requires a
separate review of the shared value/readiness contract.
