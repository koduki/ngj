---
name: yame
description: >
  Write, refactor, type-check, verify, and integrate YAME (v0.3) JVM applications, libraries, and
  formal specifications. Use whenever working with `.yame` source files, the `yamec` CLI
  (`check`, `context`, `inspect`, `obligations`, `check-patch`, `certify-spec`, `build`),
  the `dev.yame` Gradle plugin, Java interop (`@java_adapter` / `extern fn`, `@derive(JsonCodec)`,
  `@boundary_schema`, calling compiled `$Fn.invoke` from Java), or YAME Phase 2–4 features
  (`caps(...)`, `read`/`update`/`consume`, `scope`/`fork`, refinement/range types, `protocol`,
  `Budget<Kind>`, `Secret`/`Untrusted`/`Validated` IFC, `spec`/`proof`/`lemma`/`certify-spec`).
  YAME言語（.yame）での実装・修正・ビルド・Java連携・形式検証タスク全般に使用する。
---

# YAME v0.3 Development Skill

**YAME (`yamec 0.3.0-valhalla`)** is a statically typed, value-first, expression-oriented JVM language designed for AI-assisted development with deterministic verification and structured compiler diagnostics.

## 1. Progressive Disclosure — Bundled References

Load only the reference file(s) needed for the current task (via `get_skill_resources` when invoked as a saved skill, or by reading `.agents/skills/yame/references/` directly):

| Reference file | Load when... |
|---|---|
| `references/syntax-and-stdlib.md` | Writing or editing `.yame` code: canonical v0.3 grammar, literals, types, control flow, `Option`/`Result`/`List`/`Map`/`String`/numeric APIs, and v0.2→v0.3 pitfalls. |
| `references/java-interop-and-gradle.md` | Wiring Java adapters (`@java_adapter` / `extern fn`), JSON/binary codecs (`@derive(JsonCodec)`, `@boundary_schema`), calling YAME from Java (`<fn>$Fn.invoke`), configuring the `dev.yame` Gradle plugin, or choosing `--target=valhalla` vs `--target=java25`. |
| `references/advanced-types-and-proofs.md` | Using Phase 2–4 features: capabilities (`caps(...)`, `read`/`update`/`consume`), structured concurrency (`scope`/`fork`, `Arena`), refinement & range types (`Int[lo..hi]`, `{v: T where ...}`, `refine::<T>`), finite-state `protocol` (`@must_resolve`, `refines`), linear `Budget<Kind>`, IFC (`Secret`, `Untrusted`, `Validated`, Selective PC-Guard), or contracts/proofs (`spec`, `requires`/`ensures`, `invariant`, `proof`, `lemma`, `?proof_hole`). |
| `references/cli-and-diagnostics.md` | Running `yamec` CLI commands (`check`, `context`, `inspect`, `obligations`, `check-patch`, `certify-spec`, `build`), parsing `yame.*/2` JSON schemas, resolving `YAME-*` diagnostic codes, or running the agentic repair loop. |

---

## 2. Non-Negotiable YAME v0.3 Invariants

Internalize these rules before generating any `.yame` code — violating them is the primary cause of compile errors:

1. **Canonical v0.3 keywords only**: Use `package`, `public`, `record`, `enum`, `val`, `var`, `return`, `effects(...)`. **Never** emit legacy v0.2 `module`, `pub`, `data`, `let`, `let mut`, or `! {}` (`YAME-MIGRATE-*`).
2. **Explicit signatures & effects everywhere**: Every `fn` and `extern fn` (including private ones) **must** declare parameter types, return type, and `effects(...)`. Use `effects()` for pure functions.
3. **Mandatory `return <expr>;` in non-`Unit` functions**: Non-`Unit` function bodies must exit via `return <expr>;` on every path (`YAME-RETURN-001`), except a bare typed hole `{ ?hole }`. By contrast, `if`, `match`, and `for-yield` blocks evaluate to their **tail expression** (no trailing `;` on the tail expression).
4. **Mandatory semicolons on statements**: Terminate `package`, `import`, `record`, `extern fn`, `val`, `var`, assignments, `return`, `while`, and expression statements with `;` (`YAME-PARSE-008`). Non-`return` expression statements must have type `Unit` (`YAME-TYPE-016`).
5. **No `null` in core YAME (`YAME-NULL-001`)**: Use `Option<T>` (`Some(v)` / `None()`). **All constructors and constructor patterns require parentheses**, even when empty: `None()`, `Nil()`, `MyError.Invalid()`, `case None() => { ... }`.
6. **Strict `?` propagation rules**:
   - Postfix `?` works on `Result<T, E>` **only** and requires the exact same error type `E` as the enclosing function/lambda (`YAME-TYPE-019`).
   - `?` is **forbidden** on `Option<T>` (`YAME-PROP-001`) — use `match`.
   - `?` and `return` are **forbidden** inside `for` / `for-yield` bodies (`YAME-PROP-002`); use `while` if early return/propagation is needed, or yield `Result` values.
   - Capturing an outer `var` inside `for` or lambdas is **forbidden** (`YAME-CAPTURE-001`); accumulate mutable state with `while`.
7. **No implicit conversions or overloads**: No implicit numeric widening (`Int` ≠ `Long` ≠ `Double` — call `.toLong()`, `.toDouble()`, etc. explicitly). One qualified symbol per `import`; no wildcards (`*`), grouped imports, aliases, named args, or user-defined generic declarations.
8. **Java adapter boundary types**: `@java_adapter("fqcn.method")` on `extern fn` supports `Int`, `Long`, `Float`, `Double`, `Bool`, `String`, `Option<primitive-box|String>` for parameters, plus `Unit` and `Result<T, AdapterError>` for returns. Exchange rich structures across the Java boundary as JSON `String` using `@derive(JsonCodec)` or `@boundary_schema`.
9. **Never weaken safety to silence diagnostics**: Do **not** expand `effects(...)`, add `@unchecked` / unallowlisted `@trusted_pure` / `assume(...)`, weaken `requires`/`ensures`/`spec`, or expose `Secret<T>` to make compilation pass.
10. **Target & JDK awareness**: Default `--target=valhalla` requires **JDK 28 EA + `--enable-preview`** (otherwise `YAME-TARGET-002`, exit 3). For standard JDK 25 integration (e.g., libraries/servers), pass `--target=java25` (or `--target=valhalla-compat`), which emits major 69 classfiles with `ACC_IDENTITY` while preserving structural equality and sealed enums.

---

## 3. Canonical v0.3 Idiom Example

```scala
package app.pricing;

import app.common.Currency;

@derive(JsonCodec)
public record Money(amountCents: Long, currency: Currency);

public enum PricingError {
    NegativeAmount(),
    Overflow()
}

public fn applyDiscount(rawCents: Long, discountBps: Int[0..10000]) -> Result<Long, PricingError> effects() {
    if (rawCents < 0L) {
        return Err(PricingError.NegativeAmount());
    }
    val discounted: Long = rawCents - (rawCents * discountBps.toLong()) / 10000L;
    return Ok(discounted);
}

public fn priceOrZero(rawCents: Long, discountBps: Int[0..10000]) -> Long effects() {
    return match (applyDiscount(rawCents, discountBps)) {
        case Ok(v) => { v },
        case Err(_) => { 0L }
    };
}
```

---

## 4. Recommended Agentic Generation & Repair Workflow

Follow this deterministic compiler-in-the-loop cycle when building or modifying YAME code:

1. **Pin specification first**: Define `record`/`enum`/`protocol` shapes, function signatures (`effects(...)`), and (if applicable) `spec fn`/`spec predicate`/`requires`/`ensures` before filling complex bodies. Use typed holes (`?hole_name`) or proof holes (`?proof_gap`) for incremental decomposition.
2. **Run machine-readable check**:
   ```bash
   yamec check --format=json --diagnostic-detail=agent [--target=java25] [--classpath=<cp>] <files_or_dirs>
   ```
   - Exit `0`: `valid` (proceed to build/tests).
   - Exit `1`: `invalid` — read `diagnostics[].id`, `expr_snippet`, `derivation_trace`, `solver_diagnosis`, and UTF-8 `primary_span` (`start_byte`/`end_byte`). Fix root causes without violating invariant #9.
   - Exit `2`: `incomplete` (`?name`) or `incomplete_proof` (`?proof_hole`) — query hole context next.
   - Exit `3`: bad input, revision mismatch, or `YAME-TARGET-002` (wrong JDK for `--target=valhalla`).
3. **Retrieve typed context for holes**:
   ```bash
   yamec context --format=json --hole=<id> --max-bytes=16000 <files>
   yamec context --format=json --proof-hole=<id> --max-bytes=16000 <files>
   ```
   Use the returned `expected_type`, `allowed_effects`, `bindings` (with `capability_mode`), `obligations`, and `relevant_symbols` rather than guessing APIs.
4. **Verify obligations, contracts, and patches (when using Phase 2–4 gates)**:
   - List unresolved holes/obligations: `yamec obligations --format=json <files>`
   - Run Tier 2 SMT verification: `yamec check --format=json --diagnostic-detail=agent --verify=smt --smt-backend=auto <files>`
   - Certify specification strength (Surface A/B/C): `yamec certify-spec --format=json --symbol=<name> --revision=<rev> <files>`
   - Validate a unified diff without mutating disk: `yamec check-patch --format=json --policy=strict-gates --base-revision=<rev> --patch=<diff> <files>`
5. **Compile to JVM bytecode**:
   - Standalone CLI: `yamec build --target=java25 --out=build/classes [--classpath=<cp>] <src_dir>`
   - Gradle (`dev.yame` plugin): `./gradlew yameCheck compileYame check`

---

## 5. Quick Command Cheat Sheet

| Goal | Command |
|---|---|
| Check YAME sources on JDK 25 | `yamec check --format=json --diagnostic-detail=agent --target=java25 src/main/yame` |
| Build `.class` files for JDK 25 | `yamec build --target=java25 --out=build/classes/yame/main --classpath=<cp> src/main/yame` |
| Build Valhalla value classes (JDK 28 EA) | `java --enable-preview -jar yamec.jar build --target=valhalla --out=build/classes src/main/yame` |
| Export protocol state machine to Mermaid | `yamec inspect --protocol=<Name> --format=mermaid <files>` |
| Publish YAME plugin & runtime locally | `./gradlew publishToMavenLocal` (inside `koduki/yame`) |
| Run via Docker (no local JDK 25/28) | `docker run --rm -v "$(pwd):/src" yame:latest check --format=json /src/app.yame` |

---

## 6. Truthfulness & Verification Discipline

- Passing `--target=java25` (or host JDK 25 unit tests with `YAME_SKIP_JDK_CHECK=true`) proves type/effect checking and JDK 25 bytecode execution, **not** JDK 28 EA Valhalla `--enable-preview` runtime execution or container behavior.
- If a required JDK toolchain (JDK 25 or JDK 28 EA) is absent in the current environment, report `yamec` / `./gradlew check` explicitly as `NOT RUN` rather than inferring build success from syntax inspection.
