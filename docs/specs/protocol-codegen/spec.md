# Feature Contract: `protocol` Runtime & Java 25 / Valhalla Codegen

- **Slug**: `protocol-codegen`
- **PR / Branch**: `feat/protocol-codegen`
- **Delivery Target**: `merge-only`
- **Protected Path Unlocks (`allowedProtectedPaths`)**: `[]` (none)
- **Normative References**:
  - `docs/SPECIFICATION.md` (§5.3 Finite-State Protocols)
  - `docs/EBNF.md`
  - `docs/STDLIB.md`
  - `docs/VALIDATION.md` (`PROTO-01`, `VALUE-01..03`, `TARGET-01..02`)
  - `.agents/rules/compiler-and-valhalla.md`
  - `.agents/rules/specs-fixtures-and-ci.md`

---

## 1. Goals & Non-Goals

### Goals
1. **Runtime Carrier (`yame.runtime.ProtocolToken`)**:
   - Add immutable Java `record ProtocolToken(String protocolName, String state, long instanceId)` under `compiler/src/main/java/yame/runtime/ProtocolToken.java` (automatically packaged into `yame-runtime`).
   - Compact constructor invariants:
     - Reject `protocolName == null || protocolName.isBlank()` with `IllegalArgumentException`.
     - Reject `state == null || state.isBlank()` with `IllegalArgumentException`.
     - Reject `instanceId < 0L` with `IllegalArgumentException`.
   - Thread-safe monotonic `AtomicLong` generator starting at `1L`:
     - `public static ProtocolToken start(String protocolName, String initialState)` -> `new ProtocolToken(protocolName, initialState, NEXT_INSTANCE_ID.getAndIncrement())`.
     - `public static ProtocolToken of(String protocolName, String state, long instanceId)` -> `new ProtocolToken(protocolName, state, instanceId)`.
   - State transition method:
     - `public ProtocolToken transition(String expectedProtocol, String expectedFromState, String toState)`:
       - Reject null/blank `expectedProtocol`, `expectedFromState`, or `toState` with `IllegalArgumentException`.
       - Reject mismatched `protocolName` or `state` with `IllegalStateException`.
       - Return `new ProtocolToken(protocolName, toState, instanceId)` (immutable value semantics preserving `protocolName` and `instanceId`).
   - Canonical record accessors `protocolName()`, `state()`, `instanceId()` and structural `equals`/`hashCode`/`toString`.

2. **Front-End Tightening (`NameResolver`, `TypeChecker`, `ProtocolChecker`, `CapabilityChecker`, `IfcPcChecker`)**:
   - **`NameResolver`**:
     - When importing `import pkg.Proto;` where `Proto` is a `ProtocolDecl`, import `Proto`'s state names (`initialState`, `states`, `finalStates`) via `putIfAbsent` so `Proto<State>` annotations compile across modules.
     - Skip resolving state type arguments as top-level types when `GenericTypeExpr` names a `ProtocolDecl`.
   - **`TypeChecker`**:
     - Record `typeTargets` for `ProtocolDecl` on `GenericTypeExpr` (`Proto<State>`) and `SimpleTypeExpr` (`Proto`); validate `Proto<State>` has exactly 1 type argument (`YAME-TYPE-014` otherwise) and that non-wildcard, non-type-param state arguments belong to `proto`'s declared states (`YAME-TYPE-004` otherwise).
     - Static factories `Proto.start()` / `Proto.init()` / `Proto.open()` / `Proto.new()`: require 0 args (`YAME-TYPE-014` if args supplied and no transition matches), return `GenericTypeExpr(Proto, [initialState])` with `typeTargets` recorded (if `initialState` is missing on a malformed protocol, fall back to `SimpleTypeExpr(Proto)` so `ProtocolChecker` emits `YAME-PROTO-001` cleanly without NPE).
     - Static transitions `Proto.action(consume flow)` and instance transitions `flow.action()` (walking `parentProtocol` `refines` chain with cycle guard):
       - Reject unknown static/instance methods and unknown field access on protocol tokens with `YAME-TYPE-025`.
       - Enforce 1 arg for static transitions (`YAME-TYPE-014`), matching protocol type (`YAME-TYPE-002`), and 0 args for instance transitions (`YAME-TYPE-014`).
       - Perform state-aware resolution using `knownFromState` extracted from `flow` (unwrapping `ConsumeExpr`/`ParenExpr` and aliases) so overloaded transitions sharing a name across states resolve to the exact target state.
     - Read-only state inspection **`flow.state() -> String`**: supported as a 0-arg, pure, non-consuming method whenever `proto` does not declare a user `transition state(...)` (user transitions always shadow; non-zero args emit `YAME-TYPE-014`; field access `flow.state` emits `YAME-TYPE-025`).
   - **`ProtocolChecker`**:
     - Support qualified protocol calls (`pkg.Proto.open()`, `pkg.Proto.close(consume c)`), `refines` inherited transitions, and non-consuming `flow.state()` (rejecting `flow.state()` on already-consumed tokens with `YAME-PROTO-004`, and rejecting discarded anonymous `@must_resolve` tokens like `Proto.start().state()` with `YAME-PROTO-002`).
   - **`CapabilityChecker` & `IfcPcChecker` Parity**:
     - Support qualified `pkg.Proto.action(...)`, `refines` inherited transitions, and receiver `knownFromState` matching so `YAME-EFFECT-001`, `YAME-CAP-003`, and `YAME-IFC-PC-001` are enforced uniformly across modules and refined protocols.

3. **JVM Bytecode Lowering (`Java25CodeGenerator`)**:
   - Register `ProtocolDecl` in `protocols` and `qualifiedProtocols`; keep `generateDecl` returning `null` (no `.class` emitted for `ProtocolDecl`).
   - Map BOTH `Proto<State>` and `Proto` to `yame.runtime.ProtocolToken` across `typeToClassDesc`, `typeNameToClassDesc`, `getTypeName` (using `qualifiedDeclName(proto)`), and `unboxIfNeeded`.
   - Lower static factories (`start`/`init`/`open`/`new`) -> `ProtocolToken.start(proto.name(), proto.initialState())`.
   - Lower static transitions (`Proto.action(consume flow)` / `pkg.Proto.action(consume flow)`) and instance transitions (`flow.action()`) -> `ProtocolToken.transition(proto.name(), fromState, toState)` (including runtime state dispatch when overloaded transitions are called on an unparameterized `Proto` receiver), dispatched BEFORE generic built-in name fallbacks (`split`, `spend`, `remaining`, `join`, `toJson`, `fromJson`, `map`, `filter`, `get`).
   - Lower non-consuming `flow.state()` -> `ProtocolToken.state()`.
   - Support nested `ProtocolToken` values inside `record`, `data`, `enum` variants, `Option`, `Result`, tuples, `List`, lambdas, and `scope`/`fork`.
   - Maintain `--target=valhalla` parity (`majorVersion == 72`, `minorVersion == 65535`, `ACC_IDENTITY == 0` on value `record`/`enum`/variants holding `ProtocolToken`, `minorVersion == 0` on `*$Fn`, zero `.class` for `ProtocolDecl`) and `--target=java25` / `valhalla-compat` (`majorVersion == 69`, `minorVersion == 0`).

### Non-Goals
- Parameterized transition arguments beyond `(fromState) -> toState` (no AST/EBNF syntax changes).
- `@java_adapter` `extern fn` automatic `ProtocolToken` marshaling (Java callers interact directly with `yame.runtime.ProtocolToken` via compiled `$Fn.invoke(...)`).

---

## 2. Diagnostic IDs & Public Contracts
- `YAME-TYPE-025`: Unknown static/instance method or field access on a protocol type/token.
- `YAME-TYPE-014`: Invalid type argument count (`Proto<A, B>`) or method argument count on factory/transition/`.state(...)`.
- `YAME-TYPE-002`: Protocol or state type mismatch (including colliding protocol names in disjoint packages).
- `YAME-TYPE-004`: Undeclared protocol state parameter (`Proto<NoSuchState>`).
- `YAME-PROTO-001` / `002` / `003` / `004`: Automaton validity, `@must_resolve` completion, `refines` trace inclusion, invalid transition / use-after-consume / instance-merge.
- `YAME-EFFECT-001` / `YAME-CAP-003` / `YAME-IFC-PC-001` / `YAME-SCHEMA-001`: Effect, purity, Selective PC-Guard, and JSON schema restrictions preserved.

---

## 3. Ownership Plan (Disjoint Waves)
- **Wave 1 (Parallel, Disjoint `owned_files`)**:
  - `W1-Runtime` (`standard`): `compiler/src/main/java/yame/runtime/ProtocolToken.java`
  - `W1-NameResolver` (`standard`): `compiler/src/main/java/yame/typechecker/NameResolver.java`
  - `W1-ProtocolChecker` (`complex`): `compiler/src/main/java/yame/typechecker/protocol/ProtocolChecker.java`
- **Wave 2 (Sequential Integration)**:
  - `W2a-TypeAndEffectCheckers` (`complex`): `compiler/src/main/java/yame/typechecker/TypeChecker.java`, `CapabilityChecker.java`, `IfcPcChecker.java`
  - `W2b-Codegen` (`complex`): `compiler/src/main/java/yame/codegen/Java25CodeGenerator.java`
  - `W2c-DocsAndUnitTests` (`standard`): non-oracle tests, fixtures, `docs/STDLIB.md`, `docs/MVP_COVERAGE.md`, `.agents/skills/yame/references/advanced-types-and-proofs.md`

---

## 4. Clean-Room Oracle Test Plan (`S3a`)
- **Target Oracle File**: `compiler/src/test/java/yame/oracle/ProtocolCodegenOracleTest.java`
- Covers `AC-1` through `AC-6` (`PROTO-RUNTIME-01`, `PROTO-BRANCH-01`, `PROTO-COMPOSITE-01`, `PROTO-MOD-REFINE-01`, `PROTO-DIAG-NEG-01`, `VALHALLA-TARGET-01`).
