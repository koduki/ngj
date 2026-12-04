# YAME Java Interop, Serialization & Gradle Integration Reference

Verified against `JavaInteropResolver.java`, `Java25CodeGenerator.java`, `YamePlugin.java`, `YameCompileTask.java`, `YameExtension.java`, and live `koduki/chaldeas` usage.

---

## 1. Calling Java from YAME (`@java_adapter` / `extern fn`)

YAME isolates all Java interoperability behind explicit `extern fn` declarations annotated with `@java_adapter("fqcn.method")`. Direct Java calls inside normal YAME functions are forbidden.

```scala
package my.app.bridge;

@java_adapter("my.app.adapters.FileBridge.readOptionalFile")
public extern fn readOptionalFile(repoRoot: String, targetPath: String)
    -> Result<Option<String>, AdapterError> effects(FsRead);

@java_adapter("my.app.adapters.FileBridge.writeFile")
public extern fn writeFile(repoRoot: String, targetPath: String, content: String)
    -> Result<Unit, AdapterError> effects(FsWrite);

@java_adapter("my.app.adapters.TimeBridge.nowMillis")
public extern fn nowMillis() -> Long effects(Clock);
```

### Target Java Method Requirements (`YAME-INTEROP-001` / `003`)
- Must be a `public static` method on the named class, visible on the compile classpath (`--classpath=<cp>` or Gradle `main` compile classpath).
- Must have exact arity and compatible types:

| YAME Parameter Type | Accepted Java Parameter Type |
|---|---|
| `Int` | `int` (preferred) or `Integer` |
| `Long` | `long` (preferred) or `Long` |
| `Float` | `float` (preferred) or `Float` |
| `Double` | `double` (preferred) or `Double` |
| `Bool` | `boolean` (preferred) or `Boolean` |
| `String` | `String` |
| `Option<T>` (`T` ∈ `Int`/`Long`/`Float`/`Double`/`Bool`/`String`) | Boxed reference (`Integer`, `Long`, `Float`, `Double`, `Boolean`, `String`), nullable (`None()` ↔ `null`) |

| YAME Return Type | Accepted Java Return Type | Runtime Marshaling |
|---|---|---|
| `Unit` | `void` | — |
| `Int` / `Long` / `Float` / `Double` / `Bool` / `String` | Matching primitive/boxed or `String` | Direct (null non-Option faults) |
| `Option<T>` | Matching boxed type or `String` (nullable) | `null` → `None()`, non-null → `Some(v)` |
| `Result<R, AdapterError>` | Same Java return type as `R` | Normal return → `Ok(r)`; any Java `Exception` caught and wrapped into `Err(AdapterError(exClass, msg))` |

- **Accessing `AdapterError` in YAME**: fields `err.errorType` (`String`) and `err.message` (`String`).
- **Pure `extern fn` restriction (`YAME-INTEROP-002`)**: An `extern fn` declaring empty `effects()` **requires** `@trusted_pure` **and** explicit allowlisting via `--trusted-allowlist=<symbol>`. Otherwise declare an explicit effect (e.g., `effects(FsRead)`, `effects(Clock)`, `effects(Net)`).
- **Recommended architecture for complex data**: Do **not** try to pass custom YAME records or `List<Record>` directly across `@java_adapter`. Serialize/deserialize via `@derive(JsonCodec)` and pass JSON `String` across the thin adapter boundary (the pattern used in `koduki/chaldeas`).

---

## 2. Reflectionless JSON & Binary Codecs

### `@derive(JsonCodec)` (on `record` and `enum`)
```scala
@derive(JsonCodec)
public record Point(x: Double, y: Double);

@derive(JsonCodec)
public enum Shape {
    Circle(radius: Double),
    Empty()
}

// Usage in YAME:
val json: String = Point(1.5, 2.5).toJson();
val parsed: Result<Point, String> = Point.fromJson(json);
```
- Generated methods:
  - Instance: `obj.toJson() -> String`
  - Static: `TypeName.fromJson(json: String) -> Result<TypeName, String>`
- Wire format rules:
  - `enum` variants include a `"$tag"` discriminator: `{"$tag":"Circle","radius":3.0}`.
  - `Option<T>` fields decode `null` or missing JSON keys as `None()`.
  - `Secret<T>` fields always serialize as `"Secret(****)"` (never plaintext).
  - `Map<K, V>` fields require `K == String` (`YAME-DERIVE-001` otherwise).
  - Non-serializable fields (e.g., capability/resource types like `Arena`, `Bytes`, `Budget`, `Task`) or recursive cycles fail with `YAME-SCHEMA-001`.

### `@boundary_schema` (on `record` / `enum`)
Extends `@derive(JsonCodec)` with runtime refinement validation and pure-JVM binary serialization:
```scala
@boundary_schema
public record ServicePayload(service: String, port: Int[1..65535], apiToken: Secret<String>);
```
- Generated methods (available in YAME and Java):
  - `toJson() -> String`, `TypeName.fromJson(String) -> Result<TypeName, String>`
  - `TypeName.decodeJson(String) -> Result<TypeName, String>`
  - `encodeBinary() -> byte[]`, `TypeName.decodeBinary(byte[]) -> Result<TypeName, String>`
- Automatically enforces field refinement constraints (e.g., `port: Int[1..65535]`) during decode, returning `Err(...)` without leaking any `Secret<T>` plaintext.

---

## 3. Calling Compiled YAME Code from Java

### Bytecode Naming & ABI Conventions
| YAME Declaration (`package a.b;`) | Generated JVM Class / Method |
|---|---|
| `public fn foo(x: Int, opt: Option<String>) -> Result<String, String> effects(...)` | Class `a.b.foo$Fn` with `public static Map.Entry<String, Object> invoke(int x, Optional<String> opt)` |
| `public record Point(x: Double, y: Double);` | Final class `a.b.Point` with constructor `(double, double)`, fields `x`, `y`, Java record-style accessors `public double x()`, `public double y()`, structural `equals`/`hashCode` |
| `public enum Shape { Circle(r: Float), Point() }` | Sealed interface `a.b.Shape` + final nested variant classes `a.b.Shape$Circle`, `a.b.Shape$Point` (each with record-style accessors) |
| `Option<T>` | `java.util.Optional<T>` |
| `Result<T, E>` | `java.util.Map.Entry<String, Object>` where `entry.getKey()` is `"Ok"` or `"Err"` and `entry.getValue()` is the payload |
| `List<T>` | `java.util.List<T>` (unmodifiable) |
| `Map<K, V>` | `java.util.Map<K, V>` (unmodifiable `LinkedHashMap`) |

### Java Caller Pattern (from `chaldeas`)
```java
import my.app.service.loadWorkspace$Fn;
import java.util.Map;
import java.util.Optional;

Object raw = loadWorkspace$Fn.invoke(repoRoot, "workspace.dsl", Optional.of("MainView"));
Map.Entry<?, ?> res = (Map.Entry<?, ?>) raw;
if ("Ok".equals(res.getKey())) {
    String json = (String) res.getValue();
} else {
    String err = String.valueOf(res.getValue());
}
```

---

## 4. Gradle Integration (`dev.yame` Plugin)

### Publishing Locally vs Composite Build
YAME publishes three Maven coordinates under group `dev.yame` (version `0.1.0-SNAPSHOT`):
- `dev.yame:yame-gradle-plugin` (plugin id `dev.yame`)
- `dev.yame:yame-compiler` (compiler + fatJar)
- `dev.yame:yame-runtime` (`yame.runtime.*` classes, auto-added to `implementation` when `java` plugin is applied)

**Option A — Composite Build (`settings.gradle.kts`, best for multi-repo / CI checkout)**:
```kotlin
pluginManagement {
    val yameDir = providers.gradleProperty("yameDir").orNull ?: System.getenv("YAME_DIR")
    if (!yameDir.isNullOrBlank() && file(yameDir).isDirectory) {
        includeBuild(yameDir)
    }
    repositories {
        mavenLocal()
        gradlePluginPortal()
        mavenCentral()
    }
}

val yameDir = providers.gradleProperty("yameDir").orNull ?: System.getenv("YAME_DIR")
if (!yameDir.isNullOrBlank() && file(yameDir).isDirectory) {
    includeBuild(yameDir)
}
```

**Option B — Local Maven cache**:
```bash
# Inside koduki/yame (requires JDK 25):
./gradlew publishToMavenLocal
```

### Module `build.gradle.kts` (`java-library` + `dev.yame`)
```kotlin
plugins {
    `java-library`
    id("dev.yame") version "0.1.0-SNAPSHOT"
}

yame {
    sourceDir.set(layout.projectDirectory.dir("src/main/yame"))        // default
    outputDir.set(layout.buildDirectory.dir("classes/yame/main"))      // default
    target.set("java25")                                               // default: "valhalla"
    // javaExecutable.set("/path/to/jdk25/bin/java")                   // optional override
}

dependencies {
    api(project(":host-adapters")) // Java @java_adapter classes on compileClasspath
}
```

> **Important for multi-module Gradle libraries**: When downstream Java subprojects (like `:server`) depend on a `:core` YAME module, expose `compileYame`'s output directory to `apiElements` and include it in `jar`:
> ```kotlin
> val yameClassesDir = tasks.named<yame.gradle.YameCompileTask>("compileYame").flatMap { it.outputDir }
> configurations.named("apiElements") {
>     outgoing.variants.named("classes") {
>         artifact(yameClassesDir) {
>             type = ArtifactTypeDefinition.JVM_CLASS_DIRECTORY
>             builtBy(tasks.named("compileYame"))
>         }
>     }
> }
> tasks.named<Jar>("jar") {
>     duplicatesStrategy = DuplicatesStrategy.EXCLUDE
>     dependsOn("compileYame")
>     from(yameClassesDir)
> }
> ```

### Plugin Tasks & Target Selection
- `yameCheck` (wired into `check`): runs `yame.cli.Main check --target=<target> [--classpath=<cp>] <sources>`.
- `compileYame` (wired into `compileJava` and `classes`): runs `yame.cli.Main build --target=<target> --out=<outputDir> [--classpath=<cp>] <sources>`.
- **JDK resolution order** in `YameCompileTask`:
  1. Explicit `yame.javaExecutable`
  2. For `valhalla`: Gradle JDK 28 toolchain → `JAVA_HOME_28` → `YAME_JAVA_HOME`
  3. For `java25` / `valhalla-compat` (or fallback): Gradle JDK 25 toolchain → `YAME_JAVA_HOME` → `/usr/lib/jvm/java-25-openjdk-amd64/bin/java`

---

## 5. Compilation Targets & Runtime Environments

| Target Flag | Classfile Version | `ACC_IDENTITY` (`0x0020`) | Runtime Requirement | Use Case |
|---|---|---|---|---|
| `--target=valhalla` *(default)* | Major `72` (or `YAME_RUNTIME_CLASS_VERSION`), minor `65535` | **Omitted** (Valhalla value classes) | JDK 28 EA Build 24+ with `--enable-preview` | Full Project Valhalla JEP 401 value types |
| `--target=java25` or `--target=valhalla-compat` | Major `69`, minor `0` | **Present** (`0x0020`) | Standard JDK 25 (no `--enable-preview` needed at runtime) | Production JDK 25 apps/servers (e.g., Chaldeas) |

- **Compiler test env vars** (used when testing compiler internals on JDK 25): `YAME_SKIP_JDK_CHECK=true` and `YAME_RUNTIME_CLASS_VERSION=69` (never treat this as proving JDK 28 EA Valhalla runtime execution).
- **Docker alternative** (when local JDK 25/28 is unavailable):
  ```bash
  docker build --target runtime -t yame:latest .
  docker run --rm -v "$(pwd):/src" yame:latest check --format=json /src/app.yame
  ```
