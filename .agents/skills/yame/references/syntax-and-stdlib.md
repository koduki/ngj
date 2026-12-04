# YAME v0.3 Canonical Syntax & Standard Library Reference

Normative reference aligned with `yamec 0.3.0-valhalla` (`docs/EBNF.md`, `docs/STDLIB.md`, `docs/SYNTAX_MIGRATION.md`, and `TypeChecker.java`).

---

## 1. File Structure, Packages, Imports & Declarations

Every `.yame` file starts with exactly one `package` declaration followed by single-symbol `import` declarations and top-level declarations.

```scala
package my.app.orders;

import my.app.common.OrderId;
import my.app.common.formatId;

public type Quantity = Int[1..10000];

@derive(JsonCodec)
public record Order(id: OrderId, qty: Quantity, note: Option<String>);

public enum OrderStatus {
    Pending(),
    Shipped(trackingCode: String),
    Cancelled(reason: String)
}

public fn describe(status: OrderStatus) -> String effects() {
    return match (status) {
        case Pending() => { "pending" },
        case Shipped(code) => { "shipped:" + code },
        case Cancelled(reason) => { "cancelled:" + reason }
    };
}
```

### Module & Import Rules
- Visibility: `public` exports a symbol; omitting `public` makes it package-private.
- Imports: `import pkg.sub.Symbol;` — **one symbol per line**. Wildcards (`*`), grouped imports (`{A, B}`), and import aliases are rejected (`YAME-PARSE-001`).
- Multi-file builds: pass all files or a source directory (`src/main/yame`) to `yamec check`/`build`; directories are walked recursively in deterministic sorted order.
- Positional fields & arguments only: named arguments, default values, and variadic user functions are not supported.
- No trailing commas in parameter lists, argument lists, record field lists, enum variants, or `match` arms.

---

## 2. Primitive & Built-in Types

All core types are **value types** (immutable, structural `==`, no `null`).

| Type | JVM Representation | Literals & Notes |
|---|---|---|
| `Int` | `int` (32-bit signed) | `0`, `42`, `-2147483648`. Arithmetic (`+`, `-`, `*`, `/`, `%`) uses exact overflow checks (overflow faults). |
| `Long` | `long` (64-bit signed) | Uppercase `L` suffix: `0L`, `100L`, `-9223372036854775808L`. Exact overflow checks. |
| `Float` | `float` (IEEE 754, 1-slot) | `f`/`F` suffix: `3.14f`, `1e-2f`, `2F`. `NaN == NaN` is `false` in expressions; structural record/enum `equals` uses `Float.compare`. Malformed/overflow literals emit `YAME-LEX-002`. |
| `Double` | `double` (IEEE 754, 2-slot) | Fractional or exponent or `d`/`D`: `3.14`, `1e-5`, `2.5d`. `.` starts a decimal only when followed by an ASCII digit (preserving `1..10` and `0..<10` ranges). |
| `Bool` | `boolean` | `true`, `false`. Short-circuit `&&`, `||`, unary `!`. |
| `String` | `java.lang.String` | Double-quoted UTF-8; escapes `\n`, `\r`, `\t`, `\\`, `\"`, `\uXXXX`. No multiline raw strings or string interpolation. Concatenation: `String + String`. |
| `Unit` | `void` / `()` | Empty parens `()`. |
| `Option<T>` | `java.util.Optional<T>` | Constructors: `Some(v)`, `None()`. |
| `Result<T, E>` | `Map.Entry<"Ok"\|"Err", Object>` | Constructors: `Ok(v)`, `Err(e)`. |
| `List<T>` | Unmodifiable `java.util.List<T>` | Constructors: `Nil()`, `listOf(a, b, ...)`, `Cons(head, tail)`. |
| `Map<K, V>` | Unmodifiable `LinkedHashMap<K, V>` | Constructors: `Map.empty()`, `Map.of(k1, v1, ...)`. Deterministic insertion order; null-rejecting. |

### Numeric & Bool Conversion Methods (No Implicit Widening)
- On `Int` and `Long`: `.toInt()`, `.toLong()`, `.toFloat()`, `.toDouble()`, `.toString()`
- On `Float` and `Double`: `.toInt()`, `.toLong()`, `.toFloat()`, `.toDouble()`, `.isNaN()`, `.isInfinite()`, `.toString()`
- On `Bool`: `.toString()`
- Calling any unknown method on primitives, `String`, `Map`, `List`, `Bool`, or `Secret<T>` emits `YAME-TYPE-025`.

---

## 3. Control Flow, Statements & Expressions

### Bindings & Mutation
```scala
val count: Int = 10;     // immutable local (type annotation optional when inferrable)
val inferred = count + 1;
var idx: Int = 0;        // mutable local (allowed in sequential functions & while loops)
idx = idx + 1;           // assignment is a statement (ends with ;)
```
- Local shadowing of active locals/parameters/imports is disallowed.
- Non-`return` expression statements must have type `Unit` (`YAME-TYPE-016`) so values and `Result`s cannot be silently dropped.

### Functions & `return`
```scala
public fn clamp(x: Int, lo: Int, hi: Int) -> Int effects() {
    if (x < lo) {
        return lo;
    }
    if (x > hi) {
        return hi;
    }
    return x;
}
```
- Non-`Unit` functions **must** `return <expr>;` on every path (`YAME-RETURN-001`).
- `Unit` functions may omit `return`, use `return;`, or `return ();`.
- Guard-clause `if (...) { ... }` (and `match`) statements may appear without a trailing `;` (though trailing `;` is also accepted). `while (...) { ... };` should end with `;`.

### `if` / `else` and `match` Expressions
```scala
val label: String = if (score >= 80) {
    "high"
} else if (score >= 50) {
    "mid"
} else {
    "low"
};

val extracted: Int = match (opt) {
    case Some(v) => { v },
    case None() => { 0 }
};
```
- Braces `{ ... }` are mandatory on all branches and match arms.
- Arms in `match` are comma-separated with **no trailing comma** after the last arm.
- Enum matches must be **exhaustive** (`YAME-MATCH-001` names missing variants).
- Patterns supported: `_`, bare identifier binding `x`, `Int`/`Long`/`String`/`Bool` literals, negated `Int`/`Long` literals, and constructor patterns `Type.Variant(p1, p2)` / `Some(x)` / `None()` / `Ok(v)` / `Err(e)`. Pattern guards and `|` alternatives are not supported.

### Error Propagation (`?`)
```scala
public fn loadAndDouble(id: String) -> Result<Int, AppError> effects(DbRead) {
    val raw: Int = fetchCount(id)?;   // returns Err(e) immediately if fetchCount returns Err
    return Ok(raw * 2);
}
```
- Precedence: postfix chain (`.field`, `(...)`, `?`) binds tighter than unary and arithmetic ops: `f()?.field` parses as `(f()?).field`, `a + f()?` parses as `a + (f()?)`.
- Only works on `Result<T, E>` where `E` matches the enclosing function's `Result<_, E>` error type (`YAME-TYPE-019`).
- Forbidden on `Option<T>` (`YAME-PROP-001`) — convert explicitly via `match`.

### Loops & Lambdas
```scala
// List comprehension (produces List<Int>, eager)
val doubled: List<Int> = for (x <- nums) yield { x * 2 };

// Side-effecting list iteration (body must be Unit)
for (x <- nums) { logItem(x); };

// While loop (can mutate local var and use return / ?)
var acc: Int = 0;
var i: Int = 0;
while (i < items.length()) {
    val v: Int = match (items.get(i)) {
        case Some(x) => { x },
        case None() => { 0 }
    };
    acc = acc + v;
    i = i + 1;
};

// Typed lambda (parameter types are always explicit)
val evens: List<Int> = List.filter(nums, (x: Int) => { x % 2 == 0 });
```
- **Callback restrictions**: Inside `for` / `for-yield` (and `while` nested inside `for`):
  - `?` and `return` are **rejected** (`YAME-PROP-002`).
  - Mutating/capturing an outer `var` is **rejected** (`YAME-CAPTURE-001`). Read-only `val` captures and local `var` inside the body are allowed.
  - `for-yield` calling a `Result`-returning function yields `List<Result<T, E>>`.
- `break` and `continue` are not supported; encode termination in the `while` condition or early `return` from a helper function.

---

## 4. Standard Library API Cheat Sheet

### `String` (backed by `yame.runtime.StringRuntime`, `Locale.ROOT`, null-rejecting)
- Receiver methods:
  - `s.length() -> Int`
  - `s.isEmpty() -> Bool`
  - `s.contains(sub: String) -> Bool`
  - `s.startsWith(prefix: String) -> Bool`
  - `s.endsWith(suffix: String) -> Bool`
  - `s.trim() -> String`
  - `s.toUpperCase() -> String`
  - `s.toLowerCase() -> String`
  - `s.replace(target: String, replacement: String) -> String`
  - `s.split(delimiter: String) -> List<String>` *(literal delimiter, NOT regex)*
  - `s.substring(start: Int, end: Int) -> Option<String>` *(`None()` on out-of-bounds)*
  - `s.indexOf(sub: String) -> Option<Int>` *(`None()` when not found)*
  - `s.toString() -> String`
- Static helpers:
  - `String.join(delimiter: String, parts: List<String>) -> String`
  - `String.parseInt(s: String) -> Option<Int>`
  - `String.parseLong(s: String) -> Option<Long>`
  - `String.parseDouble(s: String) -> Option<Double>`

### `List<T>` (immutable, backed by `yame.runtime.ListRuntime`)
- Constructors: `Nil()`, `listOf(e1, e2, ...)`, `Cons(head, tail)`
- Receiver methods (all pure; return new lists without mutating receiver):
  - `xs.length() -> Int`
  - `xs.isEmpty() -> Bool`
  - `xs.head() -> Option<T>`
  - `xs.get(index: Int) -> Option<T>`
  - `xs.contains(elem: T) -> Bool`
  - `xs.append(elem: T) -> List<T>`
  - `xs.concat(other: List<T>) -> List<T>`
  - `xs.reverse() -> List<T>`
  - `xs.filter(pred: (T) -> Bool) -> List<T>`
- Static helpers:
  - `List.map(xs, (x: T) => { ... }) -> List<U>` *(pure closure required — no capability capture / effects, `YAME-CAP-003`)*
  - `List.filter(xs, (x: T) => { ... }) -> List<T>`
  - `List.append(xs, elem) -> List<T>`
  - `List.concat(a, b) -> List<T>`
  - `List.reverse(xs) -> List<T>`

### `Map<K, V>` (immutable insertion-ordered, backed by `yame.runtime.MapRuntime`)
- Constructors: `Map.empty()`, `Map.of(k1, v1, ...)`
- Receiver methods (all pure; return new maps without mutating receiver):
  - `m.get(key: K) -> Option<V>`
  - `m.put(key: K, value: V) -> Map<K, V>`
  - `m.remove(key: K) -> Map<K, V>`
  - `m.containsKey(key: K) -> Bool`
  - `m.keys() -> List<K>`
  - `m.values() -> List<V>`
  - `m.size() -> Int`
  - `m.isEmpty() -> Bool`

---

## 5. Common Pitfalls & Legacy v0.2 Migration Table

| Avoid (rejected in v0.3) | Use instead | Diagnostic |
|---|---|---|
| `module foo.bar` | `package foo.bar;` | `YAME-MIGRATE-001` |
| `pub fn ...` | `public fn ...` | `YAME-MIGRATE-003` |
| `data Point { x: Int }` | `record Point(x: Int);` | `YAME-MIGRATE-005` |
| `let x = 1` / `let mut x = 1` | `val x = 1;` / `var x = 1;` | `YAME-MIGRATE-006` |
| `fn f() -> Int ! {}` | `fn f() -> Int effects()` | `YAME-MIGRATE-004` |
| `Point { x: 1, y: 2 }` | `Point(1, 2)` | Parse / type error |
| `Status::Pending` / `None` | `Status.Pending()` / `None()` | Missing parens / parse error |
| `fn f() -> Int effects() { 42 }` | `fn f() -> Int effects() { return 42; }` | `YAME-RETURN-001` |
| `val x = maybeOpt?;` | `match (maybeOpt) { case Some(v) => ..., case None() => ... }` | `YAME-PROP-001` |
| `for (x <- xs) { val y = parse(x)?; }` | Use `while` loop or yield `Result` | `YAME-PROP-002` |
| `import a.b.*;` / `import a.{B, C};` | One `import a.b.Sym;` per line | `YAME-PARSE-001` |
| `null` | `Option<T>` (`Some(v)` / `None()`) | `YAME-NULL-001` / `YAME-TYPE-020` |
| `record Box<T>(v: T);` (user generics) | Concrete records or built-in `Option`/`Result`/`List`/`Map` | Unsupported |
| `f<T>(x)` in expression position | `f::<T>(x)` (e.g., `refine::<Port>(x)`) | Parse rule |
