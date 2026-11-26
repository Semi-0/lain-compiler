# propagators-compiler

Parser, compiler, semantic graph, behavior syntax, and lowering for the
propagator system. The project depends only on `propagators-infra`.

## Public API

```clojure
(require '[propagators.compiler.api :as compiler])

(compiler/compile-form form environment options)
(compiler/compile-source source environment options)
```

Compiler results contain the network, environment, installed propagator IDs,
application metadata, result cell, and diagnostics. Invalid options,
unsupported forms, and missing lowering support return explicit errors.

## Verify

```bash
clojure -M:test
```

The committed dependency uses a pinned Git SHA. A multi-repository workspace
may supply a local-root override without changing this file.

### Source reader diagnostics

Call `propagators.compiler.language.reader/read-form` to check one complete Lain
form without compiling it. The normal `compile-source` path uses this same
reader. On a missing, mismatched or extra bracket it throws `ExceptionInfo`.
The message includes a source excerpt, caret and suggested edit. Tools can read
`:diagnostic` in `ex-data` for the kind, one-based line and column, expected or
found delimiter, and the opening delimiter's position when available.
For example, `(f [x)` reports the unexpected `)` at column 6 and expects `]`
for the `[` at column 4. An unclosed form points to the insertion position at
end of input. EDN remains the form reader. Edamame locates delimiters only
after an EDN read failure.
