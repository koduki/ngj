# Feature Contract: `Untrusted<T>`, `Validated<T>`, and `ValidationError` Runtime & Java 25 Codegen (Slice 1)

- **Slug**: `untrusted-validated-codegen`
- **PR / Branch**: `feat/untrusted-validated-codegen`
- **Delivery Target**: `merge-only`
- **Protected Path Unlocks (`allowedProtectedPaths`)**: `[]` (none)
- **Normative References**:
  - `docs/SPECIFICATION.md` (§6 Information Flow Control & Selective PC-Guard)
  - `docs/EBNF.md`
  - `docs/STDLIB.md`
  - `docs/VALIDATION.md` (`IFC-03`, `VALUE-01..03`, `TARGET-01..02`)

---

## 1. Goals & Non-Goals

### Goals (Slice 1)
1. **Runtime Null-Safety & Immutability (`yame.runtime.*`)**:
   - `yame.runtime.UntrustedValue<T>(T raw)`: immutable Java `record`; compact constructor enforces `Objects.requireNonNull(raw, "raw must not be null")`; retains `of(T)`, `validate(Predicate<? super T>, String)`, `sanitize(Function<? super T, ? extends R>)`.
   - `yame.runtime.ValidatedValue<T>(T value)`: immutable Java `record`; compact constructor enforces `Objects.requireNonNull(value, "value must not be null")`; retains `of(T)` and `get()`.
   - `yame.runtime.ValidationError(String code, String message)`: immutable Java `record`; rejects null/blank `code` with `IllegalArgumentException`; normalizes null `message` to `""`.
2. **Type System & Surface Syntax (`TypeNormalizer`, `TypeChecker`)**:
   - `Untrusted<T>` and `Validated<T>` require exactly 1 type argument (`YAME-TYPE-014` on missing or `!= 1` type argument).
   - Built-in `ValidationError` is registered as `Kind.DATA` with fields `(code: String, message: String)`, while **preserving module-local shadowing** whenever a compilation unit (or imported module) declares `enum ValidationError` or `record ValidationError`.
   - **Construction**:
     - `Untrusted(x)` and `Untrusted.of(x)` -> `Untrusted<T>` (`YAME-TYPE-014` if arity `!= 1`).
     - `Validated(x)` and `Validated.of(x)` -> `Validated<T>` (`YAME-TYPE-014` if arity `!= 1`).
     - `ValidationError(code, message)` -> `ValidationError` (`YAME-TYPE-014` if arity `!= 2`; `YAME-TYPE-002` if either argument is not `String`) when not shadowed by a user declaration.
   - **Accessors (both field and 0-arg method forms)**:
     - `Untrusted<T>`: `.raw` and `.raw()` -> `T`.
     - `Validated<T>`: `.value`, `.value()`, and `.get()` -> `T`.
     - Built-in `ValidationError`: `.code`, `.code()`, `.message`, and `.message()` -> `String`.
     - Unknown fields or methods on `Untrusted<T>`, `Validated<T>`, or built-in `ValidationError` emit `YAME-TYPE-025`.
   - **Control Flow & Pattern Matching**:
     - `if (verified)` where `verified: Validated<Bool>` type-checks cleanly and unwraps to primitive `boolean` in bytecode (zero `VerifyError`).
     - `match` supports `case Validated(p)`, `case Untrusted(p)`, `case ValidationError(c, m)` (for built-in `ValidationError`), and recursive nested patterns including `case Ok(Validated(v))`, `case Err(ValidationError(c, m))`, and `case Some(Validated(v))`.
3. **IFC / Selective PC-Guard Soundness (`IfcPcChecker`)**:
   - Accessing `.raw` or `.raw()` on `Untrusted<T>` or destructuring `case Untrusted(v)` propagates `UNTRUSTED` taint to the extracted value (taint is never laundered).
   - `Validated<Untrusted<T>>` is rejected/treated as untrusted (`containsUntrustedType` = `true`, `isValidatedValueType` = `false`).
   - Calling `Validated(expr)` or `Validated.of(expr)` on an untrusted `expr` preserves `UNTRUSTED` taint (`YAME-IFC-PC-001` if a privileged effect `FsWrite`, `PaymentWrite`, `DbWrite`, `Net`, `Declassify` branches on it).
   - Unwrapping `Result<Validated<T>, ValidationError>` returned by a validation function (via `?` or `match` with returning `case Err(...)`) promotes `Validated<T>` to `VALIDATED_SUCCESS`; accessing `.value`/`.value()`/`.get()` or `if (verified)` on `VALIDATED_SUCCESS` is clean and permits privileged effects.
   - `RecordDecl`/`DataDecl` parameters containing `Untrusted<T>` fields preserve field-level `ValueTree.Fields` taint (while keeping safe sibling fields clean).
   - `@derive(JsonCodec)` and `@boundary_schema` continue rejecting `Untrusted`/`Validated` fields with `YAME-SCHEMA-001`.
   - User-defined `fn validate(...)` functions continue shadowing built-in `validate(...)`.
4. **JVM Bytecode Lowering (`Java25CodeGenerator`)**:
   - Map built-in `ValidationError` to `yame.runtime.ValidationError` only when not shadowed by a user-declared `enum`/`record`/`data ValidationError`.
   - Lower `Untrusted(x)` / `Untrusted.of(x)` -> box primitive (`Int`/`Long`/`Float`/`Double`/`Bool`) if needed + `UntrustedValue.of(Object)`.
   - Lower `Validated(x)` / `Validated.of(x)` -> box primitive if needed + `ValidatedValue.of(Object)`.
   - Lower built-in `ValidationError(code, msg)` -> `new yame.runtime.ValidationError(code, msg)`.
   - Lower `.raw` / `.raw()` -> `UntrustedValue.raw()` + `checkcast` / `unboxIfNeeded` to `T`.
   - Lower `.value` / `.value()` / `.get()` -> `ValidatedValue.value()` + `checkcast` / `unboxIfNeeded` to `T`.
   - Lower `.code` / `.code()` / `.message` / `.message()` -> `ValidationError.code()` / `ValidationError.message()`.
   - Lower `if (verified)` for `Validated<Bool>` -> `ValidatedValue.value()` + `((Boolean)...).booleanValue()` before branch instruction.
   - Lower `match` for `Validated(p)`, `Untrusted(p)`, `ValidationError(c, m)` and nested patterns (`Ok(Validated(v))`, `Err(ValidationError(c, m))`, `Some(Validated(v))`) with proper primitive unboxing and reference casts.
   - Maintain `inferTypeName` and `recordBindingWrappedMetadata` across `--target=java25`, `--target=valhalla-compat`, and `--target=valhalla`.

### Non-Goals (Deferred to Slice 2)
- Lambda predicate `validate(raw, pred)` purity enforcement (`CapabilityChecker` `YAME-CAP-003`), `validate::<RefinementType>(raw)` lowering, `while (validatedBool)`, `&&`/`||`/`!` operators directly on `Validated<Bool>`, and `@java_adapter` `extern fn` automatic `Untrusted`/`Validated`/`ValidationError` parameter/return marshaling.

---

## 2. Diagnostic IDs & Public Contracts
- `YAME-TYPE-014`: Wrong type argument count on `Untrusted<T>` / `Validated<T>`, or wrong constructor argument count on `Untrusted(...)` / `Validated(...)` / `ValidationError(...)`.
- `YAME-TYPE-002`: Type mismatch (e.g., non-`String` argument to `ValidationError(code, msg)`).
- `YAME-TYPE-025`: Unknown field or method on `Untrusted<T>`, `Validated<T>`, or built-in `ValidationError`.
- `YAME-IFC-PC-001`: Privileged effect (`FsWrite`, `PaymentWrite`, `DbWrite`, `Net`, `Declassify`) under control flow conditioned on `Untrusted<T>`, tainted `.raw`/`.raw()`, `Validated(untrusted)`, or `Validated<Untrusted<T>>`.
- `YAME-SCHEMA-001`: `Untrusted<T>` or `Validated<T>` field inside `@derive(JsonCodec)` or `@boundary_schema`.

---

## 3. Ownership Plan (Disjoint Waves)
- **Wave 1 (Parallel, Disjoint `owned_files`)**:
  - `W1-Runtime` (`standard`): `compiler/src/main/java/yame/runtime/UntrustedValue.java`, `ValidatedValue.java`, `ValidationError.java`.
  - `W1-TypeNormalizer` (`standard`): `compiler/src/main/java/yame/typechecker/TypeNormalizer.java` (only if needed, preserving user-declared `ValidationError` shadowing).
- **Wave 2 (Sequential Integration)**:
  - `W2a-Checkers` (`complex`): `compiler/src/main/java/yame/typechecker/TypeChecker.java`, `compiler/src/main/java/yame/typechecker/IfcPcChecker.java`.
  - `W2b-Codegen` (`complex`): `compiler/src/main/java/yame/codegen/Java25CodeGenerator.java`.
  - `W2c-DocsAndUnitTests` (`standard`): non-oracle tests, `docs/STDLIB.md`, `docs/MVP_COVERAGE.md`, `.agents/skills/yame/references/advanced-types-and-proofs.md`.

---

## 4. Clean-Room Oracle Test Plan (`S3a`)
- **Target Oracle File**: `compiler/src/test/java/yame/oracle/UntrustedValidatedCodegenOracleTest.java`
- Covers `AC-1` through `AC-7`:
  - `AC-1`: Round-trip compilation & in-process JVM execution (`--target=java25`) for `Untrusted(x)`/`Untrusted.of(x)`, `.raw`/`.raw()`, `Validated(x)`/`Validated.of(x)`, `.value`/`.value()`/`.get()`, and built-in `ValidationError(code, msg)` (`.code`/`.code()`/`.message`/`.message()`) across `String`, `Int`, `Long`, `Bool`, and `record`, plus runtime null-safety checks on `yame.runtime.*`.
  - `AC-2`: End-to-end boundary validation flow (`fn validateInput(raw: Untrusted<String>) -> Result<Validated<String>, ValidationError> effects()` + privileged `effects(FsWrite)` caller using `?` and `match`) compiles and executes both `Ok` and `Err` outcomes.
  - `AC-3`: `if (verified)` on `Validated<Bool>` compiles and executes both `true` and `false` branches without `VerifyError`.
  - `AC-4`: Nested `match` destructuring (`case Ok(Validated(v))`, `case Err(ValidationError(c, m))`, `case Some(Validated(v))`, `case Validated(v)`, `case Untrusted(v)`) compiles and executes across reference and primitive inner types.
  - `AC-5`: User-defined `enum ValidationError` and user-defined `fn validate(...)` shadow built-ins cleanly and compile/execute without regression.
  - `AC-6`: Security & type negative diagnostics: `YAME-IFC-PC-001` on `.raw`/`.raw()`, `Validated(raw.raw())`, and `Validated<Untrusted<Bool>>`; `YAME-SCHEMA-001` on `@derive(JsonCodec)` with `Untrusted`/`Validated`; `YAME-TYPE-025` on unknown fields/methods; `YAME-TYPE-014` on invalid type/constructor arity.
  - `AC-7`: `--target=valhalla` emits major-72 preview classfiles without compiler errors (JDK 28 EA `--enable-preview` runtime execution verified in CI, `NOT RUN` locally).
