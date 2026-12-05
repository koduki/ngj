# YAME Phase 2–4 Advanced Type System, Protocols, IFC & Formal Proofs Reference

All syntax and semantics below are verified against `Phase2To4TypeSystemAndFormalSpecOracleTest.java`, `CapabilityChecker.java`, `RefinementChecker.java`, `ProtocolChecker.java`, `IfcPcChecker.java`, and `ProofChecker.java`.

---

## 1. Tracked Capabilities, Ownership & Effects (`CAP-02`)

### Effect Subtyping
- A pure function body (`effects()`) is valid inside a function declaring broader effects (e.g., `effects(DbRead)`).
- Calling a function whose effects exceed the caller's declared `effects(...)` fails with `YAME-EFFECT-001`.
- Effect paths support both simple (`FsRead`, `DbWrite`, `Clock`) and dotted names (`Fs.Read`).

### Capability Modes (`read`, `update`, `consume`) & Capture Sets (`caps(...)`)
```scala
// Borrowed read view tied to capability `a`
public fn sliceBorrowed(
    raw: read Bytes<caps(a)>,
    offset: Long[0L..raw.len()],
    len: Long[0L..raw.len() - offset]
) -> Bytes<caps(a)> effects() {
    return raw.sliceExact(offset, len);
}

// Flow-sensitive consume revocation (exclusive branches ok; double-consume/alias/partial-branch rejected)
public fn closeBoth(flag: Bool, consume a: Arena, consume b: Arena) -> Unit effects() {
    if (flag) {
        Arena.close(consume a);
        Arena.close(consume b);
    } else {
        Arena.close(consume b);
        Arena.close(consume a);
    }
}
```
- **Escape check (`YAME-CAP-001`)**: Returning a `Bytes<caps(owner)>` view derived from a locally consumed/owned resource (e.g., `owner.asBytes()`) is rejected.
- **Revocation check (`YAME-CAP-002`)**: Using a variable, its alias (`val alias = a;`), or a partially consumed variable after `consume` is rejected.
- **Local purity (`YAME-CAP-003`)**: Closures passed to `List.map` or `Secret.map` must be pure (cannot capture capabilities like `read Bytes<caps(a)>` or invoke effectful functions). Direct `Secret.expose(sec)` without authorized declassification also triggers `YAME-CAP-003`.
- **Safe Mode (`YAME-SAFE-001`) & `@trusted_pure` (`YAME-CAP-004`)**: Bypass annotations like `@unchecked` are rejected (`YAME-SAFE-001`). `@trusted_pure` is rejected unless explicitly allowlisted via `--trusted-allowlist=<symbol>` (`YAME-CAP-004`).

---

## 2. Structured Concurrency & Separation (`SEP-01`)

```scala
public fn parallelReads(raw: read Bytes<caps(a)>) -> Result<Int, ScopeError> effects() {
    return scope {
        val t1 = fork { raw.len() };
        val t2 = fork { raw.len() };
        val r1 = t1.join();
        val r2 = t2.join();
        match (r1) {
            case Ok(_) => {
                match (r2) {
                    case Ok(_) => { 2 },
                    case Err(_) => { 1 }
                }
            },
            case Err(_) => { 0 }
        }
    };
}
```
- `scope { ... }` returns `Result<T, ScopeError>`; `fork { ... }` returns `Task<T>`; `t.join()` returns `Result<T, TaskError>`.
- Multiple `fork`s may concurrently capture `read` capabilities.
- **Separation violations (`YAME-SEP-001`)**:
  - Two concurrent `fork`s capturing the same `update` (or `consume`) capability.
  - Calling `Arena.close(consume arena)` while a `Bytes<caps(arena)>` view is still used afterwards, or while an unjoined `fork` still borrows `arena`.
- **Orphan fork (`YAME-SEP-002`)**: Using `fork { ... }` outside an enclosing `scope { ... }` is rejected.
- Note: `fork` introduces its own error-propagation boundary (`?` inside `fork` returns from the child task, not the parent function).

---

## 3. Refinement Types, Range Types & Type Aliases (`REF-01`)

### Syntax
```scala
public type Port = Int[1..65535];
public type HalfOpenIdx = Int[0..<10];
public type NonNegLong = Long[0L..];
public type EvenPos = {v: Int where v > 0 && v % 2 == 0};

// Dependent parameter bounds & shorthand refinement
public fn sliceIdx(limit: Int[1..100], idx: Int[0..<limit]) -> Int[0..<limit] effects() {
    return idx;
}

public fn positiveOnly(x: Int where x > 0) -> Int effects() {
    return x;
}
```
- Supported range forms: `Int[lo..hi]` (inclusive), `Int[lo..<hi]` (half-open), `Int[lo..]` (lower-bounded), and `Long[...]` equivalents.
- Predicates must be **pure** (`effects()`, no `var` references); impure calls or mutable `var` references emit `YAME-REF-002`.
- Cyclic `type` aliases emit `YAME-TYPE-026`.
- Unproven bounds or violated guards emit `YAME-REF-001`.

### Tier 1 Deterministic Solver Capabilities
Automatically proven without SMT overhead:
- `val` selfification (`val alias = x;` proves `alias == x`)
- E-graph congruence closure (`if (x == y) { step(x) }` proves `result == step(y)`)
- `BigInteger` QF-LIA interval arithmetic
- `if`/`else`, early-return guard, and `match` branch narrowing
- Monotonic `while` loop induction (e.g., `var i = 0; while (i < limit) { val idx: Int[0..<limit] = i; i = idx + 1; };`)

### Checked Runtime Refinement (`refine::<T>(expr)`)
```scala
public type Port = Int[1..65535];
public record Endpoint(host: String, port: Port);

public fn parsePort(raw: Int) -> Result<Port, RefinementError> effects() {
    return refine::<Port>(raw);
}
```
- Never use unchecked casts; narrow unrefined runtime values with `refine::<T>(expr)` returning `Result<T, RefinementError>` (invalid targets emit `YAME-REF-003`).
- `record` / `enum` variant constructors also enforce refined field invariants at runtime in `<init>`.

---

## 4. Finite-State Protocols (`PROTO-01`)

```scala
@must_resolve
public protocol OrderFlow {
    initial Created;
    states Paid;
    final Fulfilled, Cancelled;

    transition pay(Created) -> Paid effects();
    transition fulfill(Paid) -> Fulfilled effects();
    transition cancel(Created) -> Cancelled effects();
}

public fn completeOrder(consume flow: OrderFlow<Created>, ok: Bool) -> Result<Int, String> effects() {
    if (!ok) {
        val done = OrderFlow.cancel(consume flow);
        return Err("cancelled");
    }
    val paid = OrderFlow.pay(consume flow);
    val fulfilled = OrderFlow.fulfill(consume paid);
    return Ok(1);
}
```

### Protocol Guarantees & Diagnostics
- **Graph well-formedness (`YAME-PROTO-001`)**: Every state must be reachable from `initial`, no non-`final` dead-end traps, and at least one `final` state must exist.
- **`@must_resolve` (`YAME-PROTO-002`)**: Every exit path — including early `return`, `Err`, and `?` propagation — must drive `@must_resolve` protocol handles to a `final` state before exiting. Discarding an anonymous `@must_resolve` handle (e.g., `OrderFlow.start().state()`) also emits `YAME-PROTO-002`.
- **Instance identity (`YAME-PROTO-004`)**: Mixing two distinct protocol instances across branches (`if (...) { p1 } else { p2 }`), double-transitioning a consumed handle, or calling `.state()` on an already-consumed handle is rejected.
- **Protocol refinement (`refines`, `YAME-PROTO-003`)**:
  ```scala
  public protocol AuditedFlow refines BaseFlow {
      initial Init;
      states Logged, Approved;
      final Committed, Aborted;

      transition logStart(Init) -> Logged effects();
      transition approve(Logged) -> Approved effects();
      transition commit(Approved) -> Committed effects();
      transition abort(Init) -> Aborted effects();
  }
  ```
  Adding intermediate audit steps is allowed and child protocols inherit parent transitions; bypassing required steps of `BaseFlow` (trace-inclusion violation) emits `YAME-PROTO-003`.
- **Type, schema & effect diagnostics**:
  - `YAME-TYPE-025`: Unknown static/instance method or field access on a protocol type/token (including field access `flow.state`).
  - `YAME-TYPE-014`: Invalid type-argument count (`Proto<A, B>`) or method argument count on factories, transitions, or `.state(...)`.
  - `YAME-TYPE-002`: Protocol or state type mismatch (including colliding simple names in distinct packages).
  - `YAME-TYPE-004`: Undeclared protocol state argument (`Proto<NoSuchState>`).
  - `YAME-SCHEMA-001`: Protocol tokens are forbidden in `@derive(JsonCodec)` and `@boundary_schema` schemas.
  - `YAME-EFFECT-001` / `YAME-CAP-003` / `YAME-IFC-PC-001`: Transition effect subtyping, closure purity, and Selective PC-Guard apply uniformly across qualified calls and `refines` inherited transitions.
- **Mermaid visualization**: `yamec inspect --protocol=AuditedFlow --format=mermaid <files>` outputs deterministic `stateDiagram-v2`.

### Protocol Runtime Carrier (`yame.runtime.ProtocolToken`) & Operations
- **Static factories**: `Proto.start()`, `Proto.init()`, `Proto.open()`, and `Proto.new()` take 0 args and return `Proto<InitialState>`.
- **Static & instance transitions**: Both static (`Proto.action(consume flow)` / `pkg.Proto.action(consume flow)`) and instance (`flow.action()`) forms are supported, including inherited transitions from `refines` parents and state-aware resolution for overloaded transition names.
- **Read-only state inspection**: `flow.state() -> String` is a 0-arg, pure, non-consuming call (shadowed if the protocol declares a user `transition state(...)`).
- **Cross-module imports**: `import pkg.Proto;` also imports `Proto`'s declared state names (`initial`, `states`, `final`) so `Proto<State>` annotations compile across modules.
- **JVM runtime carrier & Java interop**:
  - Both `Proto<State>` and `Proto` lower to immutable Java `record yame.runtime.ProtocolToken(String protocolName, String state, long instanceId)` (no `.class` is emitted for `protocol` declarations; tokens nest cleanly in `record`, `enum`, `Option`, `Result`, tuples, `List`, lambdas, and `scope`/`fork` on `--target=java25`, `--target=valhalla-compat`, and `--target=valhalla`).
  - `ProtocolToken.start(proto, init)` allocates a thread-safe monotonic `instanceId` starting at `1L`; `ProtocolToken.of(proto, state, id)` constructs an explicit token; `token.transition(expectedProto, expectedFrom, to)` validates `expectedProto`/`expectedFrom` (`IllegalStateException` on mismatch) and returns a new token preserving `protocolName` and `instanceId`.
  - Compact constructor and `transition` reject `null`/blank protocol or state names and `instanceId < 0L` with `IllegalArgumentException`.
  - Java callers pass `yame.runtime.ProtocolToken` directly into compiled `$Fn.invoke(ProtocolToken, ...)` entrypoints.


---

## 5. Linear Budgets (`BUDGET-01`)

```scala
public fn allocateShare(consume b: Budget<ApiQuota>, share: Long[0L..b.remaining()]) -> Long effects() {
    val splitPair = Budget.split(consume b, share); // Pair<Budget<ApiQuota>, Budget<ApiQuota>>
    return share;
}
```
- `Budget<Kind>` is linear (consume-once):
  - `b.remaining() -> Long`
  - `Budget.split(consume b, share)` / `b.split(share)` → `Pair<Budget<Kind>, Budget<Kind>>`
  - `Budget.spend(consume b, amount)` / `b.spend(amount)` → `Budget<Kind>`
- Negative or over-remaining splits (`share < 0L` or `share > b.remaining()`) emit `YAME-BUDGET-001`.
- Unauthorized `Budget.mint::<Kind>(amount)` emits `YAME-BUDGET-002`.
- Double-consuming emits `YAME-CAP-002`; passing an unsplit budget into two concurrent `fork`s emits `YAME-SEP-001`.

---

## 6. Information Flow Control — `Secret`, `Untrusted`, `Validated` (`IFC-03`)

### Selective PC-Guard (`YAME-IFC-PC-001`)
Branching (`if`, `match`, `while`) on an `Untrusted<T>` condition forbids executing **privileged effects** inside that branch.
- Default `privileged_effects`: `PaymentWrite`, `DbWrite`, `FsWrite`, `Net`, `Declassify`.
- **Taint preservation**:
  - Reading `raw.raw` / `raw.raw()` or destructuring `case Untrusted(v)` preserves `UNTRUSTED` taint on the extracted value.
  - Constructing `Validated(untrusted)` / `Validated.of(untrusted)` directly from an untrusted expression, or nesting `Validated<Untrusted<T>>`, stays tainted and triggers `YAME-IFC-PC-001` if a privileged effect branches on it.
  - Record/data parameters containing `Untrusted<T>` fields retain field-level taint while keeping safe sibling fields clean.
- **Fix**: Validate/sanitize `Untrusted<T>` inside a validation function returning `Result<Validated<T>, ValidationError>`, unwrap with `?` or `match` (with a returning `case Err(...)`), then branch on `Validated<T>` or read `.value`/`.value()`/`.get()`:
  ```scala
  public fn validateFlag(raw: Untrusted<Bool>) -> Result<Validated<Bool>, ValidationError> effects() {
      if (raw.raw()) {
          return Ok(Validated(true));
      } else {
          return Err(ValidationError("E_FLAG", "flag must be true"));
      }
  }

  public fn safeDispatch(raw: Untrusted<Bool>) -> Result<Int, ValidationError> effects(PaymentWrite) {
      val verified: Validated<Bool> = validateFlag(raw)?;
      if (verified) {
          return Ok(chargeNow());
      } else {
          return Ok(0);
      }
  }
  ```

### `Untrusted<T>`, `Validated<T>`, and `ValidationError` Runtime & Codegen Surface
- **Constructors** (`YAME-TYPE-014` on wrong type-arg or constructor arity; `YAME-TYPE-002` on non-`String` `ValidationError` arguments):
  - `Untrusted(x)` / `Untrusted.of(x)` → `Untrusted<T>`
  - `Validated(x)` / `Validated.of(x)` → `Validated<T>`
  - Built-in `ValidationError(code, message)` → `ValidationError` (a module-local or imported `enum ValidationError` / `record ValidationError` shadows the built-in type; user-defined `fn validate(...)` likewise shadows built-in `validate(...)`).
- **Accessors** (both field and 0-arg method forms; unknown fields/methods emit `YAME-TYPE-025`):
  - `Untrusted<T>`: `.raw`, `.raw()` → `T` (preserves `UNTRUSTED` taint)
  - `Validated<T>`: `.value`, `.value()`, `.get()` → `T`
  - Built-in `ValidationError`: `.code`, `.code()`, `.message`, `.message()` → `String`
- **Control flow & pattern matching** (lowered to Java 25 and Valhalla bytecode):
  - `if (verified)` on `Validated<Bool>` unwraps cleanly to primitive `boolean`.
  - `match` supports `case Validated(v)`, `case Untrusted(v)`, `case ValidationError(c, m)`, and recursive nested patterns `case Ok(Validated(v))`, `case Err(ValidationError(c, m))`, `case Some(Validated(v))` (across reference and primitive inner types).
- **Schema restriction (`YAME-SCHEMA-001`)**: `@derive(JsonCodec)` and `@boundary_schema` forbid `Untrusted<T>` and `Validated<T>` fields.
- **Java interop & runtime null-safety (`yame.runtime.*`)**:
  - Java callers pass `yame.runtime.UntrustedValue.of(value)` into compiled `$Fn.invoke(...)` for `Untrusted<T>` parameters.
  - `yame.runtime.UntrustedValue` and `yame.runtime.ValidatedValue` reject `null` at runtime (`NullPointerException`).
  - `yame.runtime.ValidationError` rejects `null` or blank `code` (`IllegalArgumentException`) and normalizes `null` `message` to `""`.

### `Secret<T>` Rules
- Calling receiver methods directly on `Secret<T>` (including `.toString()`) is rejected (`YAME-TYPE-025`).
- Use `Secret.map(sec, (v: T) => { ... })` with a pure closure (`YAME-CAP-003` if impure or capturing capabilities).
- Direct `Secret.expose(sec)` is rejected (`YAME-CAP-003`).
- In `@derive(JsonCodec)`, `@boundary_schema`, and SMT counterexamples, `Secret<T>` is always masked as `"Secret(****)"`.

---

## 7. Formal Specifications, Proofs & Certification (`PROOF-01`, `CERT-01`)

### Ghost Specifications & Erasable Proof Hints
```scala
public spec fn absSpec(x: Int) -> Int {
    if (x < 0) { -x } else { x }
}

public spec predicate IsNonNeg(x: Int) {
    x >= 0
}

public lemma nonNegPreserve(n: Int)
    requires (n >= 0)
    ensures (absSpec(n) == n)
{
    proof {
        assert(absSpec(n) == n);
    }
}

public fn countUp(n: Int) -> Int effects()
    requires (n >= 0)
    ensures (IsNonNeg(result) && result == n)
{
    var i: Int = 0;
    while (i < n)
        invariant (0 <= i && i <= n)
    {
        i = i + 1;
    };
    proof {
        nonNegPreserve(i);
    }
    return i;
}
```
- **Zero runtime overhead**: `spec fn`, `spec predicate`, `lemma`, `invariant`, `proof { ... }`, and `MathInt` are **completely erased** from generated JVM `.class` files.
- **Ghost isolation (`YAME-PROOF-002`)**: Executable functions cannot use `MathInt` or call `spec fn` / `spec predicate` outside `requires`/`ensures`/`invariant`/`proof`.
- **Proof holes (`?proof_gap`)**: Inside `proof { ?gap }`, produces `YAME-PROOF-001` with status `incomplete_proof` (exit `2`). Rejected in `--profile=proof-required` and `yamec build`. Use `yamec context --proof-hole=<id>` to retrieve relevant `spec` and `lemma` signatures.
- **Never use `assume(...)` in finished code**: Rejected by `check-patch --policy=strict-gates` (`YAME-GATE-FORBIDDEN`) and `certify-spec` (`YAME-CERT-ASSUME-PRESENT`).

### Tier 2 SMT Verification (`--verify=smt`)
- Backends: `--smt-backend=jvm` (deterministic pure-JVM DPLL(T)/QF-LIA Simplex + Branch-and-Bound), `--smt-backend=z3`, or `--smt-backend=auto`.
- Distinguishes 5 explicit outcomes (non-`proved` outcomes emit `YAME-VERIFY-001` and never silently pass):
  - `proved`
  - `counterexample` (includes `Secret(****)`-masked `counterexample_state` and `suggested_hint_anchor`)
  - `unproven` (e.g., recursive spec without induction lemma)
  - `timeout`
  - `unsupported` (e.g., non-linear multiplication `a * b` outside QF-LIA)

### Specification Strength Certification (`yamec certify-spec`)
Validates a symbol across three surfaces (`yame.certify/2`, exit `0` only if all pass):
- **Surface A**: SMT verification status (`proved` / `runtime_checked` / `unproven`).
- **Surface B**: Rejects vacuous preconditions (`YAME-CERT-VACUOUS-PRE`, e.g., `x > 10 && x < 5`), trivially weak postconditions (`YAME-CERT-WEAK-ENSURES`, e.g., `ensures (true)`), and `assume` presence (`YAME-CERT-ASSUME-PRESENT`).
- **Surface C**: `Post2Exe` negative-test rejection + 2-call uniqueness / deterministic mutation+PBT strength witness (rejects under-specified `ensures` like `result >= 2` when exact behavior is `x * 2`).
