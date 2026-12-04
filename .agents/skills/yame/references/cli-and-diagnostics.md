# YAME CLI (`yamec`) & Structured Diagnostics Reference

Verified against `yame.cli.Main` (`compiler_version: "0.3.0-valhalla"`) and `docs/AGENT_TOOLING.md`.

---

## 1. CLI Commands & Flags

All JSON output is written to `stdout`; progress/errors go to `stderr`. Directory arguments recursively collect `*.yame` files in deterministic sorted order.

```bash
yamec --version | --help

yamec check [--format=json] [--diagnostic-detail=human|agent] \
  [--profile=standard|restricted|proof-required] \
  [--verify=tier1|smt] [--smt-backend=jvm|z3|auto] \
  [--target=valhalla|valhalla-compat|java25] \
  [--classpath=<cp>] [--trusted-allowlist=<s1,s2>] \
  [--revision=<sha256:...>] <files_or_dirs...>

yamec context [--format=json] (--hole=<id> | --proof-hole=<id>) \
  [--max-bytes=16000] [--profile=standard|restricted|proof-required] \
  [--revision=<sha256:...>] <files_or_dirs...>

yamec inspect [--format=json|mermaid] (--symbol=<id> | --protocol=<id>) \
  [--revision=<sha256:...>] <files_or_dirs...>

yamec obligations [--format=json] [--profile=...] [--revision=<sha256:...>] <files_or_dirs...>

yamec check-patch [--format=json] --policy=strict-gates \
  --base-revision=<sha256:...> --patch=<unified_diff_file> \
  [--frozen-specs=<s1,s2>] [--require-complete] \
  [--profile=...] <files_or_dirs...>

yamec certify-spec [--format=json] --symbol=<id> \
  [--smt-backend=jvm|z3|auto] [--revision=<sha256:...>] <files_or_dirs...>

yamec build [--format=json] [--target=valhalla|valhalla-compat|java25] \
  [--out=<dir>] [--classpath=<cp>] \
  [--profile=standard|restricted|proof-required] \
  [--verify=tier1|smt] [--smt-backend=jvm|z3|auto] <files_or_dirs...>
```

### Exit Codes

| Exit | Meaning |
|---|---|
| `0` | Success (`valid` for `check`, certified for `certify-spec`, clean gates for `check-patch`, compiled for `build`) |
| `1` | `invalid` — definite compile error, `strict-gates` violation, or certification failure |
| `2` | `incomplete` (`?hole`) or `incomplete_proof` (`?proof_hole`) with no definite errors (rejected by `build` and `--profile=proof-required`) |
| `3` | Bad CLI option, missing file/symbol/hole, `--revision`/`--base-revision` mismatch, or `YAME-TARGET-002` (JDK < 28 or missing `--enable-preview` on non-`java25` commands) |
| `4` | Internal compiler error (not a passing check) |

> **JDK 25 Tip**: `check` and `build` bypass the JDK 28 Valhalla gate automatically when `--target=java25` or `--target=valhalla-compat` is passed. Other subcommands (`context`, `inspect`, `obligations`, `check-patch`, `certify-spec`) run on JDK 28 EA `--enable-preview` (or in local compiler dev environments when `YAME_SKIP_JDK_CHECK=true`).

---

## 2. JSON Wire Envelopes (`schema_version` v2)

Every JSON response carries:
- `schema_version`: `yame.diagnostics/2`, `yame.context/2`, `yame.inspect/2`, `yame.obligations/2`, `yame.patch_check/2`, or `yame.certify/2`
- `compiler_version`: `"0.3.0-valhalla"`
- `source_revision`: `"sha256:<64-hex>"` (deterministic content digest of sorted input files)
- `policy_digest`: `"sha256:<64-hex>"` (digest of `profile|policy|verifyMode|smtBackend|trustedAllowlist`)
- `target_profile`: `"valhalla/standard"`, `"valhalla/restricted"`, or `"valhalla/proof-required"`

### Using `--diagnostic-detail=agent`
Always pass `--format=json --diagnostic-detail=agent` when repairing code programmatically:
- `primary_span`: `{ "file", "start_byte", "end_byte" }` — **UTF-8 byte offsets** (half-open `[start, end)`), NOT UTF-16 char indices.
- `expr_snippet`: normalized source text of the offending expression (avoids line/column counting mistakes).
- `derivation_trace`: step-by-step constraint derivation chain.
- `solver_diagnosis` (for refinement/SMT failures): `failure_class` (`counterexample_found` | `quantifier_instantiation_gap` | `axiomatization_gap` | `loop_invariant_missing` | `timeout`), `suggested_hint_anchor`, and `Secret(****)`-masked `counterexample_state`.
- `suggestions`: items marked `"applicability": "requires_review"` indicate boundary/authority changes that must **not** be auto-applied without explicit human review.

### `check-patch --policy=strict-gates` (5 Mechanical Gates)
Evaluates a unified diff in a virtual workspace without touching files on disk:
1. `spec-drift` (`YAME-GATE-SPEC-DRIFT`): blocks AST changes to frozen `spec fn` / `spec predicate` / `protocol` / public contracts.
2. `axiom-drift` (`YAME-GATE-AXIOM-DRIFT`): blocks unallowlisted `@trusted_pure` or new external axioms.
3. `forbidden-construct` (`YAME-GATE-FORBIDDEN`): blocks `assume(...)`, bypass attributes, or unchecked casts.
4. `sibling-check` (`YAME-GATE-SIBLING`): verifies callers and sibling files still type-check and verify.
5. `obligation-monotonicity` (`YAME-GATE-OBLIGATION`): blocks increasing unresolved holes/obligations (or leaving > 0 with `--require-complete`).

---

## 3. Diagnostic ID Troubleshooting Index

### Lexer, Parser & v0.2 Migration
| ID | Cause & Fix |
|---|---|
| `YAME-LEX-001` / `003` | Invalid token or malformed string/unicode escape. |
| `YAME-LEX-002` | Malformed or overflowing `Float`/`Double` literal (e.g., `1e`, `1e500`, `1e50f`). |
| `YAME-PARSE-001`..`010` | Syntax error. Common: `001` (wildcard/grouped import or invalid syntax), `008` (missing `;` after statement or `return`). |
| `YAME-MIGRATE-001`..`009` | Legacy v0.2 syntax (`module`, `pub`, `! {}`, `data`, `let`). Replace with v0.3 (`package`, `public`, `effects()`, `record`, `val`/`var`). |
| `YAME-NULL-001` / `YAME-TYPE-020` | `null` literal used. Replace with `Option<T>` (`Some(v)` / `None()`). |

### Names, Types, Control Flow & Holes
| ID | Cause & Fix |
|---|---|
| `YAME-NAME-001`..`003` | Unknown type/symbol, duplicate declaration, or unresolved import. Never expects `Any` fallback. |
| `YAME-RETURN-001` | Non-`Unit` function missing explicit `return <expr>;` on at least one path. |
| `YAME-MATCH-001` | Non-exhaustive `match` on enum — add all missing variants listed in the message. |
| `YAME-PROP-001` | Postfix `?` applied to `Option<T>` (or non-`Result`). Use `match` instead. |
| `YAME-PROP-002` | `?` or `return` inside a `for` / `for-yield` callback body. Refactor to `while` or yield `Result`. |
| `YAME-CAPTURE-001` | `for` / lambda captures an outer mutable `var`. Use `while` or read-only `val`. |
| `YAME-HOLE-001` | Typed code hole `?name` present (`incomplete`, exit 2). Fetch context with `yamec context --hole=<name>`. |
| `YAME-TYPE-001`..`024` | Type mismatch: `001` (return type), `002`/`014` (arg type/arity), `003` (`if`/branch mismatch), `004` (`if` without `else` non-`Unit`), `005`–`008` (arithmetic/comparison operand types — check `Int`/`Long`/`Float`/`Double`), `016` (discarded non-`Unit` expression statement), `019` (`?` error type mismatch). |
| `YAME-TYPE-025` | Unknown method/field on `String`/`Map`/`List`/numeric/`Bool`/`Secret`/`record`/`enum` (or calling `.fromJson` without `@derive(JsonCodec)` / `@boundary_schema`). |
| `YAME-TYPE-026` | Cyclic `type` alias definition. |

### Java Interop, Codecs & Build
| ID | Cause & Fix |
|---|---|
| `YAME-INTEROP-001` | `@java_adapter` missing on `extern fn`, duplicated, malformed `"fqcn.method"`, or placed on non-`extern` fn. |
| `YAME-INTEROP-002` | Pure `extern fn` (`effects()`) missing `@trusted_pure` or `--trusted-allowlist` entry. |
| `YAME-INTEROP-003` | Target Java class/method not found on `--classpath`, not `public static`, wrong arity, or incompatible parameter/return type. |
| `YAME-DERIVE-001` | Invalid `@derive` target/argument, or `Map<K, V>` with non-`String` key in `JsonCodec`. |
| `YAME-SCHEMA-001` | Non-serializable field (e.g., capability/resource) or cycle in `@derive(JsonCodec)` / `@boundary_schema`. |
| `YAME-TARGET-002` | Running Valhalla-gated command without JDK 28 EA + `--enable-preview`. Use JDK 28 EA or pass `--target=java25` for `check`/`build`. |
| `YAME-BUILD-001`/`002`, `YAME-CODEGEN-001`, `YAME-IO-001` | Build/codegen/file I/O error. |

### Phase 2–4 (Capabilities, Separation, Refinements, Protocols, Budgets, IFC, Proofs, Gates)
| ID | Cause & Fix |
|---|---|
| `YAME-EFFECT-001` | Callee effect exceeds caller's `effects(...)` bound. Refactor call or review authority boundary (do not blindly widen effects). |
| `YAME-CAP-001` | Borrowed capability view escapes owner's lifetime. |
| `YAME-CAP-002` | Use after `consume` (direct, via alias, or after partial branch consume). |
| `YAME-CAP-003` | Impure/capability-capturing closure in `List.map`/`Secret.map`, or unauthorized `Secret.expose`. |
| `YAME-CAP-004` / `YAME-SAFE-001` | Unallowlisted `@trusted_pure` or forbidden Safe Mode bypass (`@unchecked`). |
| `YAME-SEP-001` / `002` | Concurrent `update`/unsplit-`consume` conflict, closing `Arena` with live view/unjoined fork (`001`); `fork` outside `scope` (`002`). |
| `YAME-REF-001` / `002` / `003` | Unproven refinement/range bound (`001`); impure or `var`-referencing predicate (`002`); invalid `refine::<T>` target (`003`). |
| `YAME-PROTO-001`..`004` | Invalid protocol graph (`001`), unresolved `@must_resolve` on exit/`?` (`002`), `refines` trace-inclusion bypass (`003`), mixed/invalid protocol instance identity (`004`). |
| `YAME-BUDGET-001` / `002` | Negative or exceeding `Budget.split` (`001`), unauthorized `Budget.mint` (`002`). |
| `YAME-IFC-PC-001` | Privileged effect (`PaymentWrite`/`DbWrite`/`FsWrite`/`Net`/`Declassify`) inside branch conditioned on `Untrusted<T>`. Validate into `Validated<T>` first. |
| `YAME-PROOF-001` / `002` | Unresolved `?proof_hole` (`001`), or `MathInt`/`spec` call leaking into executable code (`002`). |
| `YAME-VERIFY-001` | Tier 2 SMT verification failed (`counterexample`, `unproven`, `timeout`, or `unsupported`). Inspect `solver_diagnosis`. |
| `YAME-CERT-*` | `certify-spec` failure: `VACUOUS-PRE`, `WEAK-ENSURES`, or `ASSUME-PRESENT`. |
| `YAME-GATE-*` | `check-patch --policy=strict-gates` rejection: `SPEC-DRIFT`, `AXIOM-DRIFT`, `FORBIDDEN`, `SIBLING`, `OBLIGATION`. |
