# Feature Contract: YAME Step 2 — Float/Double, Map/String Stdlib, `@derive(JsonCodec)` & Gradle Integration

- **Slug**: `chaldeas-step2`
- **PR / Branch**: `feat/chaldeas-step2`
- **Delivery Target**: `release-tag` (after merge to `main`, tag `v0.3.0` and verify GitHub Release / CI)
- **Protected Path Unlocks (`allowedProtectedPaths`)**: `docs/EBNF.md`, `docs/VALIDATION.md`, `docs/AGENT_TOOLING.md` (Note: `Dockerfile`, `.github/workflows/**`, `scripts/guards/**`, `.agents/**` remain locked and untouched)
- **Normative References**:
  - `docs/SPECIFICATION.md`
  - `docs/EBNF.md`
  - `docs/STDLIB.md` (§2.5, §5, §7)
  - `docs/VALIDATION.md`

---

## 1. Goals & Non-Goals

### Goals (Step 2 MVP)
1. **`Double` & `Float` Literals, Arithmetic, IEEE 754 Semantics & Interop**:
   - Lexical tokens `FLOAT_LITERAL` (`3.14f`, `1e-5f`) and `DOUBLE_LITERAL` (`3.14`, `1e-5`, `3.14d`); disambiguate `.` in `Lexer.scanNumber()` only when followed by a digit so `1..10` and `1..<10` remain intact; emit `YAME-LEX-002` on malformed float/double literals.
   - Support `+`, `-`, `*`, `/`, `%`, unary `-`, comparisons (`==`, `!=`, `<`, `<=`, `>`, `>=` with strict same-type check and IEEE 754 `NaN == NaN -> false` via `fcmpl`/`fcmpg`/`dcmpl`/`dcmpg`), `Float.compare`/`Double.compare` in structural `equals` and `Float.hashCode`/`Double.hashCode`, `isNaN()`, `isInfinite()`, `toString()`, and explicit conversions (`toInt()`, `toLong()`, `toFloat()`, `toDouble()`).
   - Handle 1-slot `Float` (`fload`/`fstore`/`freturn`/`fadd`...) and 2-slot `Double` (`dload`/`dstore`/`dreturn`/`dadd`..., `pop2`) across `Java25CodeGenerator` and add `Float`/`Double` support to `JavaInteropResolver` (`@java_adapter`).
   - Keep `Float`/`Double` opaque in Tier 1 SMT (`VcGenerator`/`ProofChecker` return `UnsupportedExpr`/`EvalResult.unsupported`) and `RefinementChecker` (`Interval.top()`).
2. **`String` Stdlib Methods & `+` Concatenation**:
   - Add `yame.runtime.StringRuntime` (locale-independent `Locale.ROOT`, null-rejecting, literal delimiter splitting).
   - Receiver methods: `.length() -> Int`, `.isEmpty() -> Bool`, `.contains(String) -> Bool`, `.startsWith(String) -> Bool`, `.endsWith(String) -> Bool`, `.trim() -> String`, `.toUpperCase() -> String`, `.toLowerCase() -> String`, `.replace(String, String) -> String`, `.split(String) -> List<String>`, `.substring(Int, Int) -> Option<String>`, `.indexOf(String) -> Option<Int>`.
   - Static helpers: `String.join(String, List<String>) -> String`, `String.parseInt(String) -> Option<Int>`, `String.parseLong(String) -> Option<Long>`, `String.parseDouble(String) -> Option<Double>`.
   - Support `+` concatenation for `String + String -> String` and `.toString()` on `Int`/`Long`/`Bool`/`Float`/`Double`/`String` (never on `Secret<T>`).
   - Dispatch `.split` / `.length` / `.isEmpty` / `.get` / `.contains` by receiver type in `Java25CodeGenerator` (preserving `Budget.split`), and type-cast/unbox `List<E>` elements in `generateFor`.
3. **`Map<K, V>` Immutable Value-Semantics Map**:
   - Register `Map` as `GENERIC_VALUE(K, V)` in `NameResolver` and `TypeChecker`; add `yame.runtime.MapRuntime` backed by unmodifiable `LinkedHashMap` (rejecting `null` keys/values, deterministic iteration order, structural `equals`).
   - Support `Map.empty()`, `Map.of(k1, v1, ...)`, and pure receiver methods `get(k) -> Option<V>`, `put(k, v) -> Map<K, V>`, `remove(k) -> Map<K, V>`, `containsKey(k) -> Bool`, `keys() -> List<K>`, `values() -> List<V>`, `size() -> Int`, `isEmpty() -> Bool`.
4. **Reflectionless JSON Codec (`@derive(JsonCodec)` / `@boundary_schema` Extensions & Record Accessors)**:
   - Support `@derive(JsonCodec)` on `record` and `enum` declarations (invalid targets/args or non-`String` `Map` keys emit `YAME-DERIVE-001`; non-serializable fields or cycles emit `YAME-SCHEMA-001`).
   - Generate `toJson() -> String`, `TypeName.fromJson(String) -> Result<TypeName, String>` (returning standard `AbstractMap$SimpleImmutableEntry("Ok"/"Err", ...)`), and `decodeJsonMap(Map<String, Object>)` for `@derive(JsonCodec)` `record` and `enum` (tagged `{"$tag":"VariantName", ...}`).
   - Extend `BoundaryCodec` and codegen to support `EnumDecl`, `List<T>`, `Map<String, V>`, `Option<T>` (`null` or omitted field decodes to `None()`), `Float`, `Double`, and `Secret<T>` (`"Secret(****)"` masking), while keeping existing `@boundary_schema` `$Ok`/`$Err` behavior backward-compatible.
   - Emit Java `record`-compatible accessor methods (`public T fieldName()`) on `record`, `data`, and `enum` variant classes.
5. **Gradle Build Integration (`mavenLocal` & `gradle-plugin`)**:
   - In `compiler/build.gradle.kts`, apply `maven-publish` and add `runtimeJar` (`yame/runtime/**`) to publish `dev.yame:yame-compiler` and `dev.yame:yame-runtime` to `mavenLocal()`.
   - Conditionally include `gradle-plugin/` in `settings.gradle.kts` (`if (file("gradle-plugin").isDirectory) include("gradle-plugin")`) so `Dockerfile` remains untouched and passes all guards.
   - Implement `gradle-plugin/` (`dev.yame:yame-gradle-plugin`, plugin ID `dev.yame`, Java 21 Gradle daemon compatible) providing `YameExtension` (default `target = "valhalla"`, configurable to `"java25"` / `"valhalla-compat"`), `yameCheck`, and `compileYame` tasks passing `compileClasspath` via `--classpath` and wiring compiled YAME classes + `yame-runtime` into Java projects, verified with Gradle TestKit.

### Non-Goals
- Arbitrary user-defined generics beyond built-ins, regex-based `String.split`, or `Float`/`Double` SMT linear arithmetic proofs.

---

## 2. Diagnostic IDs & Public Contracts
- `YAME-LEX-002`: Malformed or overflowing float/double literal.
- `YAME-DERIVE-001`: Invalid `@derive` target/argument or unsupported `Map<K, V>` non-`String` key in `JsonCodec`.
- `YAME-SCHEMA-001`: Non-serializable field or cycle in `@derive(JsonCodec)` / `@boundary_schema`.
- `YAME-TYPE-025`: Unknown method on `String` / `Map` / primitive receiver.

---

## 3. Ownership Plan (Disjoint Waves)
- **Wave 1 (Parallel, Disjoint `owned_files`)**:
  - `W1-SyntaxAndAst` (`complex`): `TokenType.java`, `Lexer.java`, `Parser.java`, `LiteralExpr.java`, `AstDigest.java`.
  - `W1-Runtime` (`standard`): `StringRuntime.java` (new), `MapRuntime.java` (new), `BoundaryCodec.java`.
  - `W1-GradlePlugin` (`standard`): `settings.gradle.kts`, `build.gradle.kts`, `compiler/build.gradle.kts`, `gradle-plugin/build.gradle.kts`, `gradle-plugin/src/main/java/yame/gradle/*`.
- **Wave 2 (Sequential Integration)**:
  - `W2a-FrontEndAndAnalysis` (`complex`): `NameResolver.java`, `TypeChecker.java`, `JavaInteropResolver.java`, `RefinementChecker.java`, `CapabilityChecker.java`, `IfcPcChecker.java`, `VcGenerator.java`, `ProofChecker.java`, `Post2ExeVerifier.java`.
  - `W2b-Codegen` (`complex`): `Java25CodeGenerator.java`.
  - `W2c-DocsAndGradleTests` (`standard`): `docs/EBNF.md`, `docs/STDLIB.md`, `docs/VALIDATION.md`, `docs/AGENT_TOOLING.md`, `docs/MVP_COVERAGE.md`, `gradle-plugin/src/test/java/...`.

---

## 4. Clean-Room Oracle Test Plan
- **Target Oracle File**: `compiler/src/test/java/yame/oracle/ChaldeasStep2OracleTest.java`
- Covers `AC-1` through `AC-5` (`Float`/`Double`, `String`, `Map`, `@derive(JsonCodec)` + `record` accessors, `mavenLocal` + `gradle-plugin` TestKit); `AC-6` verified in CI.
