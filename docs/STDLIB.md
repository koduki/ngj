# YAME Standard Library — Value Type Foundation

> Status: v0.3 specification  
> Refs: [SPECIFICATION.md](SPECIFICATION.md) 2.3–2.4, Issue #7

This document defines the YAME standard library types that are redesigned around value types (Valhalla foundation). All types are **value types by default** with no object identity.

## 1. Design Principles

### 1.1 Value Types Everywhere

- All standard library types are value types (identity-free)
- `==` compares by field values, not by reference identity
- No `null` in the type system; absence is represented by `Option<T>`
- Generic types (`List<Int>`, `Option<Point>`) work naturally with value types

### 1.2 No Null API

- No standard library function returns `null`
- No standard library function accepts `null`
- Java interop boundary handles null-to-Option conversion

### 1.3 Java Interop Boundary

When calling Java APIs or receiving values from Java:

| Java Side | YAME Side |
|-----------|----------|
| `@Nullable T` | `Option<T>` |
| `@NonNull T` | `T` (null causes boundary fault) |
| Unknown nullability | `Option<T>` (defensive) |
| Primitive (`int`, `long`, `boolean`) | Value type (`Int`, `Long`, `Bool`) |
| Boxed (`Integer`, `Long`, `Boolean`) | Value type with null→None conversion |

## 2. Numeric Types

All numeric types are **value types**. There is no primitive/boxed distinction visible to users.

### 2.1 Int (32-bit signed integer)

```
// Conceptual definition (built-in)
value data Int {
    // Internal: wraps JVM int
}

// Operations
fn add(a: Int, b: Int) -> Int effects() { ... }      // Overflow: task fault
fn sub(a: Int, b: Int) -> Int effects() { ... }      // Overflow: task fault
fn mul(a: Int, b: Int) -> Int effects() { ... }      // Overflow: task fault
fn div(a: Int, b: Int) -> Int effects() { ... }      // Division by zero: task fault
fn mod(a: Int, b: Int) -> Int effects() { ... }

// Checked operations (recoverable)
fn checkedAdd(a: Int, b: Int) -> Result<Int, OverflowError> effects() { ... }
fn checkedSub(a: Int, b: Int) -> Result<Int, OverflowError> effects() { ... }
fn checkedMul(a: Int, b: Int) -> Result<Int, OverflowError> effects() { ... }

// Comparisons
fn eq(a: Int, b: Int) -> Bool effects() { ... }      // a == b
fn lt(a: Int, b: Int) -> Bool effects() { ... }      // a < b
fn le(a: Int, b: Int) -> Bool effects() { ... }      // a <= b
fn gt(a: Int, b: Int) -> Bool effects() { ... }      // a > b
fn ge(a: Int, b: Int) -> Bool effects() { ... }      // a >= b

// Conversions
fn toInt(x: Int) -> Int effects() { x }
fn toLong(x: Int) -> Long effects() { ... }
fn toString(x: Int) -> String effects() { ... }
```

### 2.2 Long (64-bit signed integer)

```
value data Long {
    // Internal: wraps JVM long
}

// Same operations as Int, with Long types
fn add(a: Long, b: Long) -> Long effects() { ... }
fn checkedAdd(a: Long, b: Long) -> Result<Long, OverflowError> effects() { ... }
// ... etc.

// Conversions
fn toInt(x: Long) -> Result<Int, OverflowError> effects() { ... }  // May truncate
fn toLong(x: Long) -> Long effects() { x }
```

### 2.3 Bool (Boolean)

```
value data Bool {
    // Internal: wraps JVM boolean
}

// Operations
fn and(a: Bool, b: Bool) -> Bool effects() { ... }   // a && b (short-circuit in syntax)
fn or(a: Bool, b: Bool) -> Bool effects() { ... }    // a || b (short-circuit in syntax)
fn not(a: Bool) -> Bool effects() { ... }            // !a

// Equality
fn eq(a: Bool, b: Bool) -> Bool effects() { ... }
```

### 2.4 Byte (8-bit unsigned)

```
value data Byte {
    // Internal: wraps JVM byte (interpreted as unsigned 0..255)
}

// Operations for binary data processing
fn toInt(x: Byte) -> Int effects() { ... }           // Always succeeds (0..255)
fn fromInt(x: Int) -> Result<Byte, RangeError> effects() { ... }
```

### 2.5 Float / Double (IEEE 754)

```scala
value data Float {
    // Internal: wraps JVM float (1-slot)
}

value data Double {
    // Internal: wraps JVM double (2-slot)
}

// Arithmetic & comparisons: +, -, *, /, %, unary -, ==, !=, <, <=, >, >=
// Note: NaN == NaN is false (IEEE 754 semantics via fcmpl/fcmpg/dcmpl/dcmpg)
// Structural equals / hashCode on records and enum variants use Float.compare / Double.compare.

// Receiver methods on Float:
x.isNaN() -> Bool
x.isInfinite() -> Bool
x.toInt() -> Int
x.toLong() -> Long
x.toFloat() -> Float
x.toDouble() -> Double
x.toString() -> String

// Receiver methods on Double:
x.isNaN() -> Bool
x.isInfinite() -> Bool
x.toInt() -> Int
x.toLong() -> Long
x.toFloat() -> Float
x.toDouble() -> Double
x.toString() -> String
```

## 3. Option Type

`Option<T>` represents the presence or absence of a value. It is an **ordinary enum**, not a special built-in.

```
public enum Option<T> {
    Some(value: T),
    None()
}
```

### 3.1 Usage

```
// Creating Options
val present: Option<Int> = Some(42)
val absent: Option<Int> = None()

// Pattern matching (required for access)
match (maybeUser) {
    case Some(user) => { processUser(user) }
    case None() => { handleMissing() }
}

// Equality (value comparison)
Some(42) == Some(42)  // true
None() == None()      // true (Option<Int>)
Some(1) == Some(2)    // false
```

### 3.2 Standard Operations

```scala
// Map: transform the inner value if present
fn map<T, U>(opt: Option<T>, f: (T) -> U) -> Option<U> effects() {
    return match (opt) {
        case Some(v) => { Some(f(v)) },
        case None() => { None() }
    };
}

// FlatMap: chain Option-returning operations
fn flatMap<T, U>(opt: Option<T>, f: (T) -> Option<U>) -> Option<U> effects() {
    return match (opt) {
        case Some(v) => { f(v) },
        case None() => { None() }
    };
}

// GetOrElse: provide a default value
fn getOrElse<T>(opt: Option<T>, default: T) -> T effects() {
    return match (opt) {
        case Some(v) => { v },
        case None() => { default }
    };
}

// IsSome / IsNone
fn isSome<T>(opt: Option<T>) -> Bool effects() {
    return match (opt) {
        case Some(_) => { true },
        case None() => { false }
    };
}

fn isNone<T>(opt: Option<T>) -> Bool effects() {
    return match (opt) {
        case Some(_) => { false },
        case None() => { true }
    };
}

// ToResult: convert to Result
fn toResult<T, E>(opt: Option<T>, err: E) -> Result<T, E> effects() {
    return match (opt) {
        case Some(v) => { Ok(v) },
        case None() => { Err(err) }
    };
}
```

## 4. Result Type

`Result<T, E>` represents success or failure. It is an **ordinary enum**.

```scala
public enum Result<T, E> {
    Ok(value: T),
    Err(error: E)
}
```

### 4.1 The `?` Operator

The `?` operator provides early return on `Err`:

```scala
fn process(input: String) -> Result<Output, ProcessError> effects() {
    val parsed = parse(input)?;      // If Err, returns Err immediately
    val validated = validate(parsed)?;
    return Ok(transform(validated));
}

// Desugars to:
fn process(input: String) -> Result<Output, ProcessError> effects() {
    val parsed = match (parse(input)) {
        case Ok(v) => { v },
        case Err(e) => { return Err(e); }   // Early return
    };
    val validated = match (validate(parsed)) {
        case Ok(v) => { v },
        case Err(e) => { return Err(e); }
    };
    return Ok(transform(validated));
}
```

**Important**: `?` is **not** supported on `Option<T>` in v0.3 (`YAME-PROP-001`). Use `match` or `toResult` explicitly.

### 4.2 Standard Operations

```scala
// Map: transform the success value
fn map<T, U, E>(res: Result<T, E>, f: (T) -> U) -> Result<U, E> effects() {
    return match (res) {
        case Ok(v) => { Ok(f(v)) },
        case Err(e) => { Err(e) }
    };
}

// MapErr: transform the error value
fn mapErr<T, E, F>(res: Result<T, E>, f: (E) -> F) -> Result<T, F> effects() {
    return match (res) {
        case Ok(v) => { Ok(v) },
        case Err(e) => { Err(f(e)) }
    };
}

// FlatMap: chain Result-returning operations
fn flatMap<T, U, E>(res: Result<T, E>, f: (T) -> Result<U, E>) -> Result<U, E> effects() {
    return match (res) {
        case Ok(v) => { f(v) },
        case Err(e) => { Err(e) }
    };
}

// IsOk / IsErr
fn isOk<T, E>(res: Result<T, E>) -> Bool effects() {
    return match (res) {
        case Ok(_) => { true },
        case Err(_) => { false }
    };
}

fn isErr<T, E>(res: Result<T, E>) -> Bool effects() {
    return match (res) {
        case Ok(_) => { false },
        case Err(_) => { true }
    };
}

// ToOption: discard error info
fn toOption<T, E>(res: Result<T, E>) -> Option<T> effects() {
    return match (res) {
        case Ok(v) => { Some(v) },
        case Err(_) => { None() }
    };
}
```

## 5. List Type

`List<T>` is an **immutable** collection. All operations return new lists without modifying the original.

```
// Conceptual definition
public value data List<T> {
    // Internal: backed by persistent data structure or copy-on-write
}
```

### 5.1 Construction

```
// Empty list
val empty: List<Int> = Nil()

// From elements
val nums: List<Int> = listOf(1, 2, 3)

// Cons (prepend)
val withZero: List<Int> = Cons(0, nums)   // [0, 1, 2, 3]
```

### 5.2 Standard Operations

`List<T>` operations are backed by `yame.runtime.ListRuntime` (null-rejecting, returning unmodifiable lists without mutating inputs).

```scala
// Receiver methods (pure; all return new values without mutating xs)
xs.length() -> Int
xs.isEmpty() -> Bool
xs.head() -> Option<T>
xs.get(index: Int) -> Option<T>
xs.contains(elem: T) -> Bool
xs.append(elem: T) -> List<T>           // append single element to end
xs.concat(other: List<T>) -> List<T>    // concatenate two lists
xs.reverse() -> List<T>                 // reverse element order
xs.filter(pred: (T) -> Bool) -> List<T> // keep elements matching pure predicate

// Static helpers
List.map(xs: List<T>, f: (T) -> U) -> List<U>
List.filter(xs: List<T>, pred: (T) -> Bool) -> List<T>
List.append(xs: List<T>, elem: T) -> List<T>
List.concat(a: List<T>, b: List<T>) -> List<T>
List.reverse(xs: List<T>) -> List<T>
```

### 5.3 Value Semantics

```scala
val a: List<Int> = listOf(1, 2, 3);
val b: List<Int> = listOf(1, 2, 3);

a == b  // true (structural equality)

val c = Cons(0, a);        // [0, 1, 2, 3]; a is unchanged
val d = a.append(4);       // [1, 2, 3, 4]; a is unchanged
val e = a.concat(listOf(4, 5)); // [1, 2, 3, 4, 5]
val f = a.reverse();       // [3, 2, 1]
val g = List.filter(a, (x: Int) => { x % 2 == 1 }); // [1, 3]
a == listOf(1, 2, 3)  // still true
```

## 6. Standard Error Types

```
public enum OverflowError {
    IntOverflow(),
    LongOverflow()
}

public enum RangeError {
    OutOfRange(message: String)
}

public enum IndexError {
    IndexOutOfBounds(index: Int, length: Int)
}
```

## 7. Java Interop Boundary

### 7.1 Null-to-Option Conversion (NULL-02)

When receiving values from Java that may be null:

```scala
// Java method: @Nullable User findUser(String id)
// YAME adapter generates:
fn findUser(id: String) -> Option<User> effects(DbRead) {
    val javaResult = JavaAdapter.findUser(id);  // May be null
    return JavaBoundary.nullToOption(javaResult); // Null -> None(), non-null -> Some(value)
}
```

### 7.2 Boxing at Boundary

When passing YAME value types to Java generics:

```
// Java method: void process(List<Integer> numbers)
// YAME call:
val nums: List<Int> = listOf(1, 2, 3)
JavaAdapter.process(nums)  // Int values boxed to Integer at boundary
```

### 7.3 Boundary Conversion Rules

| YAME Type | Java Generic | Boundary Action |
|----------|--------------|-----------------|
| `Int` | `Integer` | Auto-box |
| `Long` | `Long` | Auto-box |
| `Bool` | `Boolean` | Auto-box |
| `Option<T>` | `@Nullable T` | None→null, Some(v)→v |
| `List<Int>` | `List<Integer>` | Deep box elements |
| User value type | Java object | Direct (value class) |

## 8. Validation IDs

| ID | Description | Stage |
|----|-------------|-------|
| STDLIB-01 | Int/Long/Bool as value types with structural equality | 1 |
| STDLIB-02 | Option<T> as ordinary enum, None() with no payload | 1 |
| STDLIB-03 | Result<T,E> as ordinary enum, ? propagation | 1 |
| STDLIB-04 | List<T> value semantics (equality, immutability) | 1 |
| STDLIB-05 | No null in standard library APIs | 1 |
| NULL-02 | Java boundary null-to-Option conversion | 2 |
| STDLIB-06 | Numeric overflow detection (task fault) | 1 |
| STDLIB-07 | checkedAdd/Sub/Mul return Result on overflow | 1 |
| STDLIB-08 | List.get returns Option<T> (not null/exception) | 1 |
| STDLIB-09 | Generic collections with value type elements | 1 |

## 9. Implementation Notes

### 9.1 JVM Representation

- Numeric value types map to JVM primitives (`int`, `long`, `boolean`)
- `Option<T>` and `Result<T,E>` are sealed value class hierarchies
- `List<T>` uses `java.util.List` internally with immutability enforced by API
- At Java boundary, boxing/unboxing is automatic

### 9.2 Performance Considerations

- Value types enable stack allocation and flattening (JVM optimization)
- Immutable lists use structural sharing where possible
- Generic specialization for value types is a future optimization

## 10. String Type

`String` is an immutable UTF-8 text value type backed by `yame.runtime.StringRuntime` (locale-independent `Locale.ROOT`, null-rejecting, literal delimiter splitting).

### 10.1 Concatenation & Formatting

- `String + String -> String` performs string concatenation.
- `.toString() -> String` is supported on `Int`, `Long`, `Bool`, `Float`, `Double`, and `String` (never on `Secret<T>`).

### 10.2 Receiver Methods

```scala
s.length() -> Int
s.isEmpty() -> Bool
s.contains(sub: String) -> Bool
s.startsWith(prefix: String) -> Bool
s.endsWith(suffix: String) -> Bool
s.trim() -> String
s.toUpperCase() -> String
s.toLowerCase() -> String
s.replace(target: String, replacement: String) -> String
s.split(delimiter: String) -> List<String>          // literal delimiter (non-regex)
s.substring(start: Int, end: Int) -> Option<String> // None() on out-of-bounds
s.indexOf(sub: String) -> Option<Int>               // None() when not found
s.toString() -> String
```

### 10.3 Static Helpers

```scala
String.join(delimiter: String, parts: List<String>) -> String
String.parseInt(s: String) -> Option<Int>
String.parseLong(s: String) -> Option<Long>
String.parseDouble(s: String) -> Option<Double>
```

Unknown methods on `String` (or `Map` / primitive receivers) emit `YAME-TYPE-025`.

## 11. Map<K, V> Type

`Map<K, V>` is an **immutable** value-semantics map backed by `yame.runtime.MapRuntime` (unmodifiable `LinkedHashMap` preserving deterministic insertion order, rejecting `null` keys and values, and supporting structural `==`).

### 11.1 Construction & Operations

```scala
// Construction
val empty: Map<String, Int> = Map.empty();
val m: Map<String, Int> = Map.of("a", 1, "b", 2);

// Pure receiver methods (all return new values without mutating m)
m.get(key: K) -> Option<V>
m.put(key: K, value: V) -> Map<K, V>
m.remove(key: K) -> Map<K, V>
m.containsKey(key: K) -> Bool
m.keys() -> List<K>
m.values() -> List<V>
m.size() -> Int
m.isEmpty() -> Bool
```

## 12. Reflectionless JSON Codec (`@derive(JsonCodec)`)

`@derive(JsonCodec)` generates reflectionless JSON serialization and deserialization on `record` and `enum` declarations (extending `yame.runtime.BoundaryCodec`).

```scala
@derive(JsonCodec)
public record User(name: String, age: Int, token: Secret<String>);

// Generated methods:
user.toJson() -> String
User.fromJson(json: String) -> Result<User, String>
```

- **Enum tagging**: `enum` values serialize with a `"$tag"` discriminator field (`{"$tag":"VariantName", ...}`).
- **`Option<T>` fields**: `null` or omitted JSON fields decode to `None()`.
- **`Secret<T>` masking**: `Secret<T>` fields serialize as `"Secret(****)"` (never leaking plaintext).
- **Java `record`-style accessors**: `record`, `data`, and `enum` variant classes also emit `public T fieldName()` accessor methods for Java interop.
- **Diagnostics**: Invalid `@derive` targets/arguments or `Map<K, V>` with non-`String` keys emit `YAME-DERIVE-001`; non-serializable fields (including `Untrusted<T>` and `Validated<T>`) or cycles emit `YAME-SCHEMA-001`.

## 13. Boundary Validation Types (`Untrusted<T>`, `Validated<T>`, `ValidationError`)

`Untrusted<T>`, `Validated<T>`, and built-in `ValidationError` provide runtime-backed boundary validation with Java 25 and Valhalla bytecode lowering (`--target=java25`, `--target=valhalla-compat`, `--target=valhalla`).

### 13.1 Constructors & Accessors

`Untrusted<T>` and `Validated<T>` require exactly one type argument (`YAME-TYPE-014` on missing or mismatched arity). Built-in `ValidationError` has fields `(code: String, message: String)`; declaring or importing a user-defined `enum ValidationError` or `record ValidationError` shadows the built-in type.

```scala
// Construction
val raw: Untrusted<String> = Untrusted("input");        // or Untrusted.of("input")
val clean: Validated<String> = Validated("ok");         // or Validated.of("ok")
val err: ValidationError = ValidationError("E_EMPTY", "input must not be empty");

// Accessors (both field and 0-arg method forms are supported)
raw.raw        // -> T (preserves UNTRUSTED taint)
raw.raw()      // -> T (preserves UNTRUSTED taint)
clean.value    // -> T
clean.value()  // -> T
clean.get()    // -> T
err.code       // -> String
err.code()     // -> String
err.message    // -> String
err.message()  // -> String
```

- Wrong constructor argument counts emit `YAME-TYPE-014`; non-`String` arguments to built-in `ValidationError(code, message)` emit `YAME-TYPE-002`.
- Unknown fields or methods on `Untrusted<T>`, `Validated<T>`, or built-in `ValidationError` emit `YAME-TYPE-025`.

### 13.2 Control Flow, Pattern Matching & IFC Rules

- **`if (verified)` on `Validated<Bool>`**: Type-checks directly and unwraps to primitive `boolean` in generated bytecode.
- **Pattern matching**: `match` supports `case Validated(v)`, `case Untrusted(v)`, `case ValidationError(c, m)` (for built-in `ValidationError`), and recursive nested patterns including `case Ok(Validated(v))`, `case Err(ValidationError(c, m))`, and `case Some(Validated(v))` across both reference and primitive inner types.
- **Selective PC-Guard (`YAME-IFC-PC-001`)**:
  - `.raw` / `.raw()` and `case Untrusted(v)` preserve `UNTRUSTED` taint on the extracted value.
  - `Validated(expr)` / `Validated.of(expr)` applied to an untrusted expression and `Validated<Untrusted<T>>` remain tainted; branching on them before privileged effects (`FsWrite`, `PaymentWrite`, `DbWrite`, `Net`, `Declassify`) emits `YAME-IFC-PC-001`.
  - Unwrapping `Result<Validated<T>, ValidationError>` returned by a validation function (via `?` or `match` with a returning `case Err(...)`) promotes `Validated<T>` to a clean validated value whose `.value`/`.value()`/`.get()` or `if (verified)` permits privileged effects.
- **Serialization boundary (`YAME-SCHEMA-001`)**: `@derive(JsonCodec)` and `@boundary_schema` forbid `Untrusted<T>` and `Validated<T>` fields.

### 13.3 Runtime Backing & Java Interop (`yame.runtime.*`)

| YAME Type | JVM Runtime Class | Null-Safety & Invariants |
|-----------|-------------------|--------------------------|
| `Untrusted<T>` | `yame.runtime.UntrustedValue<T>` | Immutable Java `record`; rejects `null` `raw` (`NullPointerException`) |
| `Validated<T>` | `yame.runtime.ValidatedValue<T>` | Immutable Java `record`; rejects `null` `value` (`NullPointerException`) |
| `ValidationError` (built-in) | `yame.runtime.ValidationError` | Immutable Java `record`; rejects `null` or blank `code` (`IllegalArgumentException`); normalizes `null` `message` to `""` |

- Java callers invoking compiled `$Fn.invoke(...)` methods with `Untrusted<T>` parameters pass `yame.runtime.UntrustedValue.of(value)` (boxing primitives automatically as `Integer`, `Long`, `Boolean`, etc.).

## 14. Finite-State Protocols (`yame.runtime.ProtocolToken`)

Finite-state `protocol` types (`Proto<State>` and unparameterized `Proto`) compile to full Java 25 and Valhalla bytecode (`--target=java25`, `--target=valhalla-compat`, `--target=valhalla`) backed by `yame.runtime.ProtocolToken`. No `.class` file is emitted for a `protocol` declaration itself.

### 14.1 Factories, Transitions & State Inspection

```scala
// Static factories (0-arg; return Proto<InitialState>)
val flow: OrderFlow<Created> = OrderFlow.start(); // also .init(), .open(), .new()

// Read-only state inspection (0-arg, pure, non-consuming)
val current: String = flow.state();

// Static and instance transitions (consume receiver/handle and advance state)
val paid: OrderFlow<Paid> = OrderFlow.pay(consume flow);    // or pkg.OrderFlow.pay(consume flow)
val done: OrderFlow<Fulfilled> = paid.fulfill();
```

- **Static factories**: `Proto.start()`, `Proto.init()`, `Proto.open()`, and `Proto.new()` take 0 arguments (`YAME-TYPE-014` on non-zero arguments) and return `Proto<InitialState>`.
- **Transitions**:
  - Static form `Proto.action(consume flow)` / `pkg.Proto.action(consume flow)` takes 1 argument matching the protocol type (`YAME-TYPE-014` on wrong arity, `YAME-TYPE-002` on protocol/state mismatch).
  - Instance form `flow.action()` takes 0 arguments (`YAME-TYPE-014` on non-zero arguments).
  - Protocols using `refines` inherit transitions from their parent protocol chain.
- **State inspection (`flow.state() -> String`)**: Built-in 0-arg, pure, non-consuming method. If a protocol declares a user `transition state(...)`, the user transition shadows `.state()`. Field access `flow.state` emits `YAME-TYPE-025`; non-zero arguments emit `YAME-TYPE-014`; calling `.state()` on a consumed token emits `YAME-PROTO-004`; discarding an anonymous `@must_resolve` token (e.g., `Proto.start().state()`) emits `YAME-PROTO-002`.
- **Cross-module state imports**: `import pkg.Proto;` automatically imports `Proto`'s declared state names (`initial`, `states`, `final`) so `Proto<State>` type annotations compile across modules.
- **Diagnostics**:
  - `YAME-TYPE-025`: Unknown static/instance method or field access on a protocol type/token.
  - `YAME-TYPE-014`: Invalid type-argument count (`Proto<A, B>`) or method argument count on factory, transition, or `.state(...)`.
  - `YAME-TYPE-002`: Protocol or state type mismatch (including distinct protocols sharing a simple name in different packages).
  - `YAME-TYPE-004`: Undeclared protocol state type argument (`Proto<NoSuchState>`).
  - `YAME-PROTO-001`..`004`: Automaton well-formedness (`001`), `@must_resolve` completion (`002`), `refines` trace inclusion (`003`), and invalid transition / use-after-consume / instance-merge (`004`).
  - `YAME-SCHEMA-001`: Protocol tokens are forbidden in `@derive(JsonCodec)` and `@boundary_schema` schemas.

### 14.2 Runtime Carrier & Java Interop (`yame.runtime.ProtocolToken`)

| YAME Type | JVM Runtime Class | Invariants & Operations |
|-----------|-------------------|-------------------------|
| `Proto<State>` / `Proto` | `yame.runtime.ProtocolToken` | Immutable Java `record ProtocolToken(String protocolName, String state, long instanceId)`; rejects `null`/blank `protocolName` or `state` and `instanceId < 0L` (`IllegalArgumentException`) |

- **Factory & transition API**:
  - `ProtocolToken.start(String protocolName, String initialState)` — allocates a new token with a thread-safe monotonic `instanceId` starting at `1L`.
  - `ProtocolToken.of(String protocolName, String state, long instanceId)` — constructs a token with an explicit non-negative `instanceId`.
  - `token.transition(String expectedProtocol, String expectedFromState, String toState)` — rejects `null`/blank arguments (`IllegalArgumentException`), rejects mismatched `protocolName` or `state` (`IllegalStateException`), and returns `new ProtocolToken(protocolName, toState, instanceId)`.
  - Canonical record accessors `protocolName()`, `state()`, `instanceId()` and structural `equals`/`hashCode`/`toString`.
- **Java interop**: Java callers invoking compiled `$Fn.invoke(...)` methods with `Proto<State>` or `Proto` parameters pass `yame.runtime.ProtocolToken` directly (e.g., `ProtocolToken.start("OrderFlow", "Created")` or `ProtocolToken.of("OrderFlow", "Created", 1L)`).
- **Composite & Valhalla parity**: `ProtocolToken` values may be nested inside `record`, `enum` variants, `Option`, `Result`, tuples, `List`, lambdas, and `scope`/`fork`, preserving `--target=valhalla` (`major 72`, `minor 65535`, `ACC_IDENTITY == 0` on enclosing value types) and `--target=java25` / `valhalla-compat` (`major 69`, `minor 0`).

