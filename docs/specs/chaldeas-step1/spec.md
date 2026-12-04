# Feature Contract: YAME Step 1 — Java Adapter Boundary, Cross-Module Codegen, Effects & Java 25 Target

- **Slug**: `chaldeas-step1`
- **PR / Branch**: `feat/chaldeas-step1-2`
- **Delivery Target**: `merge-only`
- **Protected Path Unlocks (`allowedProtectedPaths`)**: `docs/EBNF.md`, `docs/VALIDATION.md`, `docs/AGENT_TOOLING.md`
- **Normative References**:
  - `docs/SPECIFICATION.md` (§2.4.7, §9.1–9.2, §10.1)
  - `docs/EBNF.md` (§1–4)
  - `docs/STDLIB.md` (§1.3, §7)
  - `docs/VALIDATION.md` (`TARGET-02`, `NULL-02`, `CAP-02`)

---

## 1. Goals & Non-Goals

### Goals (Step 1)
1. **Static Java Adapter Boundary (`@java_adapter` / `extern fn`)**:
   - Introduce bodyless external function declarations `@java_adapter("fqcn.method") [public] extern fn name(params) -> ReturnType effects(...);`.
   - Enforce Safe Mode, effect propagation (`CapabilityChecker`, `IfcPcChecker`), `@trusted_pure` + `--trusted-allowlist` for pure adapters (`effects()`), and `--classpath=<cp>` Java class/method signature verification.
   - Emit bytecode boundary wrappers in `Java25CodeGenerator`: `null -> Option.None()` (`NULL-02`), `Option<T> -> @Nullable` argument unwrapping, recoverable Java exceptions -> `Result.Err(AdapterError)`, and non-null contract violation -> boundary fault (`IllegalStateException`), while preserving `Error` and `InterruptedException`.
2. **Cross-Module Resolution, Codegen & CLI Enhancements**:
   - Resolve `record`, `enum`, `fn`, and `extern fn` by qualified symbol (`package.Symbol`) across `NameResolver`, `TypeChecker`, and `Java25CodeGenerator`, honoring `import pkg.Sym;` and same-package declarations without flat-name collisions.
   - Support `--out=<dir>`, `--classpath=<cp>`, and deterministic recursive `.yame` directory input in `yamec` CLI (`build`, `check`, etc.).
3. **`effects(...)` Alignment**:
   - Align `Parser.parseEffectBound()` with `docs/EBNF.md` (`path` in `effects(...)`) and wire `extern fn` effects into `CapabilityChecker` and `IfcPcChecker`.
4. **`--target=java25` / `valhalla-compat` Practicalization**:
   - Allow `yamec build --target=java25` and `--target=valhalla-compat` (plus `--version`/`--help`) to run on JDK 25+ without `YAME_SKIP_JDK_CHECK=true`, emitting classfile major version `69`, minor version `0`, and `ACC_IDENTITY` (`0x0020`) while preserving structural `equals`/`hashCode` and sealed enum hierarchies.
   - Keep `TARGET-02` intact: default `--target=valhalla` and `yamec check` continue to require JDK 28 EA + `--enable-preview` (exit `3` otherwise) and emit major `72`, minor `65535`, without `ACC_IDENTITY`.

### Non-Goals (Deferred to Step 2 PR)
- `Map<K, V>`, `String` stdlib methods, `Double`/`Float` literals & arithmetic, `@derive(JsonCodec)`, and `mavenLocal` / Gradle plugin publishing are **explicitly deferred** to a subsequent PR.
- No arbitrary Java object/constructor calls or `unsafe` blocks outside `@java_adapter` `extern fn`.

---

## 2. Public Contracts & Specifications

### 2.1 Syntax & AST (`@java_adapter` / `extern fn` & `effects`)
- **Token/Grammar**:
  - Add `extern` keyword (`TokenType.EXTERN`).
  - `functionDecl = [ "public" ] ( "fn" ... block | "extern" "fn" IDENT "(" [ parameters ] ")" "->" type effects ";" )`
  - `effects = "effects" "(" [ path { "," path } ] ")" ;` (supports both `FsRead` and dotted `Fs.Read`).
- **AST (`FnDecl`)**:
  - Represent `extern fn` via `FnDecl` with `isExtern = true` and `body = null` (all passes iterating `FnDecl` must guard `fn.body() != null` for extern declarations).
  - `@java_adapter("<fqcn>.<method>")` annotation is required on `extern fn`; missing or malformed target string produces `YAME-INTEROP-001`.

### 2.2 Static Verification & Diagnostic IDs
- `YAME-INTEROP-001`: `@java_adapter("fqcn.method")` missing, malformed, or used on a non-`extern` function.
- `YAME-INTEROP-002`: `extern fn` declared with empty `effects()` without `@trusted_pure` (or missing `--trusted-allowlist` entry, also emitting `YAME-CAP-004` / `YAME-SAFE-001` under `--profile=restricted`).
- `YAME-INTEROP-003`: Target Java class or `public static` method not found on `--classpath` / system classpath, or incompatible parameter/return type signature.
- `YAME-EFFECT-001`: Calling an `extern fn` whose `effects(...)` exceed the caller's `effects(...)` bound.
- `YAME-IFC-PC-001`: Calling an `extern fn` with a privileged effect (e.g., `FsWrite`, `Net`, `DbWrite`, `PaymentWrite`, `Declassify`) inside an `Untrusted<T>`-controlled branch.
- `YAME-TARGET-02`: Preserved for `--target=valhalla` (default) and `yamec check` on non-Valhalla JDKs (exit `3`). Bypassed ONLY for `--target=java25`, `--target=valhalla-compat`, `--version`, and `--help`.

### 2.3 Boundary Runtime & Bytecode Semantics
- **Runtime type**: `yame.runtime.AdapterError` (`public final class AdapterError` with `errorType()` and `message()`, structural `equals`/`hashCode`/`toString`).
- **Return mapping**:
  - `Option<T>`: Java `null` -> `Optional.empty()`; non-null -> `Optional.of(val)`.
  - `Result<T, AdapterError>`: wraps Java invocation in `try { ... } catch (Error e) { throw e; } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw e; } catch (Throwable t) { ... }` (mapped to `Result.Err(new AdapterError(t.getClass().getName(), msg))`).
    - If `T` is `Option<U>`, inner `null` becomes `Optional.empty()`.
    - If `T` is a non-`Option` reference type and Java returns `null`, throw `IllegalStateException` (boundary fault, NOT caught as `Result.Err`).
  - Direct `T` (non-`Result`, non-`Option` return): if Java returns `null` for a reference type, throw `IllegalStateException` (boundary fault).
- **Parameter mapping**:
  - `Int` -> `int` (or `Integer`), `Long` -> `long` (or `Long`), `Bool` -> `boolean` (or `Boolean`), `String` -> `String`, `Option<T>` -> `T` (`Optional.orElse(null)`).

### 2.4 Cross-Module Resolution & CLI Flags
- `NameResolver`, `TypeChecker`, and `Java25CodeGenerator` resolve types and functions by `package.Symbol`, respecting `import pkg.Sym;` and same-package visibility (`public` required for cross-package access).
- `yamec build` accepts:
  - `--out=<dir>`: output directory for generated `.class` files (default: `build/classes`).
  - `--classpath=<cp>`: OS path-separated classpath entries (JARs or class directories) for resolving `@java_adapter` Java classes.
  - `--target=valhalla|valhalla-compat|java25`:
    - `valhalla`: classfile major `72` (or `YAME_RUNTIME_CLASS_VERSION` if set), minor `65535`, no `ACC_IDENTITY`.
    - `java25` / `valhalla-compat`: classfile major `69`, minor `0`, `ACC_IDENTITY` (`0x0020`) set; classes are loadable and executable on standard JDK 25 without `--enable-preview`.
- Directory arguments passed to `yamec check` or `yamec build` are recursively walked for `*.yame` files in deterministic sorted path order.
- `--target`, `--classpath`, and `--out` (where applicable to policy/target) are reflected cleanly without breaking `source_revision` / `policy_digest` determinism.

---

## 3. Compiler Layer & Ownership Plan
- **Wave 1 (Parallel, Disjoint `owned_files`)**:
  - `W1-SyntaxAndAst` (`complex`): `TokenType.java`, `Lexer.java`, `Parser.java`, `yame/ast/FnDecl.java`, `yame/ast/AstDigest.java`, `yame/ast/HoleFinder.java`, `yame/ast/SymbolFinder.java`.
  - `W1-Runtime` (`standard`): `yame/runtime/AdapterError.java`.
- **Wave 2 (Sequential Integration)**:
  - `W2a-FrontEndAndCheckers` (`complex`): `NameResolver.java`, `TypeNormalizer.java`, `TypedProgram.java`, `TypeChecker.java`, `CapabilityChecker.java`, `IfcPcChecker.java`, `RefinementChecker.java`, `ProofChecker.java`, `ProtocolChecker.java`, `VcGenerator.java`, `ObligationCollector.java`, `PatchGateEvaluator.java`, plus Java classpath inspector helper (`JavaInteropResolver.java`).
  - `W2b-CodegenAndCli` (`complex`): `Java25CodeGenerator.java`, `Compiler.java`, `BuildResult.java`, `yame/cli/Main.java`.
  - `W2c-DocsAndFixtures` (`standard`): `docs/EBNF.md`, `docs/VALIDATION.md`, `docs/AGENT_TOOLING.md`, `docs/MVP_COVERAGE.md`, unit tests & fixtures.

---

## 4. Clean-Room Oracle Test Plan
- **Target Oracle File**: `compiler/src/test/java/yame/oracle/ChaldeasStep1OracleTest.java`
- Covers `AC-1` through `AC-7` via `Compiler` / `Main.run` / `URLClassLoader` bytecode execution on JDK 25 (`--target=java25`).
