package yame.typechecker;

import yame.cli.Main;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class CrossModuleSoundnessTest {

    @TempDir
    Path tempDir;

    private record RunResult(int exitCode, String stdout, String stderr) {}

    private RunResult checkFiles(Path... files) {
        String[] args = new String[files.length + 3];
        args[0] = "check";
        args[1] = "--format=json";
        args[2] = "--diagnostic-detail=agent";
        for (int i = 0; i < files.length; i++) {
            args[i + 3] = files[i].toString();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            args,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        return new RunResult(
            code,
            out.toString(StandardCharsets.UTF_8),
            err.toString(StandardCharsets.UTF_8)
        );
    }

    @Test
    void crossModuleTypeIdentityMismatchIsRejectedForQualifiedAndImportedCalls() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;

            public record Token(x: Int);

            public fn read(t: Token) -> Int effects() {
                return t.x;
            }
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;
            import a.read;

            public record Token(x: String);

            public fn badQualified() -> Int effects() {
                return a.read(Token("bad"));
            }

            public fn badImported() -> Int effects() {
                return read(Token("bad"));
            }
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(fileA, fileB);
        assertEquals(1, res.exitCode(), "Cross-module Token mismatch must fail type checking: " + res.stdout());
        assertTrue(res.stdout().contains("YAME-TYPE-002"), "Expected YAME-TYPE-002: " + res.stdout());
    }

    @Test
    void crossModuleSameQualifiedTypeRemainsCompatible() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;

            public record Token(x: Int);

            public fn make(x: Int) -> Token effects() {
                return Token(x);
            }

            public fn read(t: Token) -> Int effects() {
                return t.x;
            }
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;
            import a.Token;
            import a.make;
            import a.read;

            public fn good() -> Int effects() {
                val t: Token = a.make(42);
                return a.read(t);
            }
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(fileA, fileB);
        assertEquals(0, res.exitCode(), "Same qualified type a.Token must be accepted: " + res.stdout());
    }

    @Test
    void qualifiedCallPreservesOwnershipAliasesAndRejectsDoubleSpend() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;

            public fn echoBudget(b: Budget<Api>) -> Budget<Api> effects() {
                return b;
            }
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;
            import a.echoBudget;

            public fn spendTwice(b: Budget<Api>) -> Int effects() {
                val c = a.echoBudget(b);
                val b2 = Budget.spend(b, 1);
                val c2 = Budget.spend(c, 1);
                return 0;
            }
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(fileA, fileB);
        assertEquals(1, res.exitCode(), "Double-spending aliased budget via qualified call must fail: " + res.stdout());
        assertTrue(
            res.stdout().contains("YAME-CAP-002") || res.stdout().contains("YAME-BUDGET-001"),
            "Expected YAME-CAP-002 or YAME-BUDGET-001: " + res.stdout()
        );
    }

    @Test
    void qualifiedCallConsumesProtocolTokenAndRejectsReuse() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;

            public protocol Conn {
                initial Open;
                states Open, Closed;
                final Closed;
                transition close(Open) -> Closed effects();
            }

            public fn closeConn(consume c: Conn<Open>) -> Conn<Closed> effects() {
                return c.close();
            }
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;
            import a.Conn;
            import a.closeConn;

            public fn useTwice() -> Int effects() {
                val c1 = Conn.open();
                val c2 = a.closeConn(c1);
                val c3 = a.closeConn(c1);
                return 0;
            }
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(fileA, fileB);
        assertEquals(1, res.exitCode(), "Reusing consumed protocol token across qualified call must fail: " + res.stdout());
        assertTrue(res.stdout().contains("YAME-PROTO-004"), "Expected YAME-PROTO-004: " + res.stdout());
    }

    @Test
    void qualifiedCallEnforcesCalleeRefinementPredicate() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;

            public fn positive(x: {v: Int where v > 0}) -> Int effects() {
                return x;
            }
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;
            import a.positive;

            public fn badQualified() -> Int effects() {
                return a.positive(0);
            }
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(fileA, fileB);
        assertEquals(1, res.exitCode(), "Qualified call violating callee refinement must fail: " + res.stdout());
        assertTrue(res.stdout().contains("YAME-REF-001"), "Expected YAME-REF-001: " + res.stdout());
    }

    @Test
    void collidingTypeAliasesAcrossPackagesEmitScopedBytecodeAndRunCleanly() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;

            public type Value = Int;

            public fn readInt(x: Value) -> Value effects() {
                return x;
            }
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;

            public type Value = String;

            public fn read(x: Value) -> Value effects() {
                return x;
            }
            """, StandardCharsets.UTF_8);

        Path fileC = tempDir.resolve("c.yame");
        Files.writeString(fileC, """
            package c;
            import b.read;

            public fn run() -> String effects() {
                return read("hello");
            }
            """, StandardCharsets.UTF_8);

        Path outDir = tempDir.resolve("classes");
        Files.createDirectories(outDir);
        String[] args = new String[] {
            "build",
            "--format=json",
            "--target=java25",
            "--out=" + outDir.toString(),
            fileA.toString(),
            fileB.toString(),
            fileC.toString()
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            args,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, code, "Build with colliding type aliases must succeed: " + out.toString(StandardCharsets.UTF_8));

        try (var loader = new java.net.URLClassLoader(new java.net.URL[] { outDir.toUri().toURL() })) {
            Class<?> bReadCls = loader.loadClass("b.read$Fn");
            var bReadMethod = bReadCls.getMethod("invoke", String.class);
            assertEquals(String.class, bReadMethod.getReturnType());
            assertEquals("hello", bReadMethod.invoke(null, "hello"));

            Class<?> cRunCls = loader.loadClass("c.run$Fn");
            var cRunMethod = cRunCls.getMethod("invoke");
            assertEquals(String.class, cRunMethod.getReturnType());
            assertEquals("hello", cRunMethod.invoke(null));
        }
    }

    @Test
    void qualifiedCallNamedMapEnforcesDeclaredEffects() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;

            @java_adapter("java.lang.Math.abs")
            public extern fn map(x: Int) -> Int effects(FsWrite);
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;
            import a.map;

            public fn pureCaller() -> Int effects() {
                return a.map(1);
            }
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(fileA, fileB);
        assertEquals(1, res.exitCode(), "Qualified call to effectful a.map from pure fn must fail: " + res.stdout());
        assertTrue(res.stdout().contains("YAME-EFFECT-001"), "Expected YAME-EFFECT-001: " + res.stdout());
    }

    @Test
    void consumedParamSummaryKeysByQualifiedFunctionIdentity() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;

            public record Api(id: Int);

            public fn use(b: Budget<Api>) -> Int effects() {
                return Budget.spend(b, 1);
            }
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;
            import a.Api;

            public fn use(b: Budget<Api>) -> Int effects() {
                return 0;
            }
            """, StandardCharsets.UTF_8);

        Path fileC = tempDir.resolve("c.yame");
        Files.writeString(fileC, """
            package c;
            import a.Api;
            import a.use;

            public fn bad(b: Budget<Api>) -> Int effects() {
                val x = a.use(b);
                return x + Budget.spend(b, 1);
            }
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(fileA, fileB, fileC);
        assertEquals(1, res.exitCode(), "Colliding b.use must not overwrite a.use consumption summary: " + res.stdout());
        assertTrue(
            res.stdout().contains("YAME-CAP-002") || res.stdout().contains("YAME-BUDGET-001"),
            "Expected YAME-CAP-002 or YAME-BUDGET-001: " + res.stdout()
        );
    }

    @Test
    void callerPrecedingCalleeResolvesUserDefinedParameterType() throws Exception {
        Path file = tempDir.resolve("forward.yame");
        Files.writeString(file, """
            package fwd;

            public record Token(x: Int);

            public fn caller() -> Int effects() {
                return read(Token(1));
            }

            public fn read(t: Token) -> Int effects() {
                return t.x;
            }
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(file);
        assertEquals(0, res.exitCode(), "Caller preceding callee with record param must succeed: " + res.stdout());
    }

    @Test
    void userDefinedNominalShadowingBuiltinRejectedInJavaAdapter() throws Exception {
        Path file = tempDir.resolve("shadow_bool.yame");
        Files.writeString(file, """
            package demo;

            public record Bool(value: Int);

            @java_adapter("java.lang.Boolean.parseBoolean")
            public extern fn parse(s: String) -> Bool effects(FsRead);
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(file);
        assertEquals(1, res.exitCode(), "User-defined record Bool must not match builtin adapter carrier: " + res.stdout());
        assertTrue(res.stdout().contains("YAME-INTEROP-003"), "Expected YAME-INTEROP-003: " + res.stdout());
    }

    @Test
    void resolvedNominalDoesNotExpandUnrelatedAlias() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;
            import b.read;

            public type Value = Int;

            public fn badCaller() -> Int effects() {
                return b.read(42);
            }
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;

            public record Value(x: Int);

            public fn read(v: Value) -> Int effects() {
                return v.x;
            }
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(fileA, fileB);
        assertEquals(1, res.exitCode(), "b.read(42) must not expand a.Value alias over b.record Value: " + res.stdout());
        assertTrue(res.stdout().contains("YAME-TYPE-002"), "Expected YAME-TYPE-002: " + res.stdout());
    }

    @Test
    void smtVerificationQualifiesPureFunctionSymbolsByPackage() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;
            import b.require;

            public fn value() -> Int effects() {
                return 1;
            }

            public fn badCaller() -> Int effects() {
                return require(value());
            }
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;

            public fn value() -> Int effects() {
                return 2;
            }

            public fn require(x: Int) -> Int effects()
                requires (x == value())
            {
                return x;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[] { "check", "--format=json", "--profile=proof-required", "--verify=smt", "--smt-backend=jvm", fileA.toString(), fileB.toString() },
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "a.value() != b.value() must not prove b.require precondition: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void nestedResultRejectedInJavaAdapter() throws Exception {
        Path file = tempDir.resolve("nested_res.yame");
        Files.writeString(file, """
            package demo;

            @java_adapter("java.lang.Integer.parseInt")
            public extern fn parse(s: String) -> Result<Result<Int, AdapterError>, AdapterError> effects(FsRead);
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(file);
        assertEquals(1, res.exitCode(), "Nested Result<Result<...>> in @java_adapter must be rejected: " + res.stdout());
        assertTrue(res.stdout().contains("YAME-INTEROP-003"), "Expected YAME-INTEROP-003: " + res.stdout());
    }

    @Test
    void builtinTypeInUnrelatedPackageDoesNotExpandOtherPackageAlias() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;

            public type String = Int;
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;

            public fn bad(x: String) -> String effects() {
                return x;
            }

            public fn caller() -> String effects() {
                return bad("hello");
            }
            """, StandardCharsets.UTF_8);

        Path outDir = tempDir.resolve("classes_builtin_alias");
        Files.createDirectories(outDir);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[] { "build", "--format=json", "--target=java25", "--out=" + outDir, fileA.toString(), fileB.toString() },
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, code, "Build with unrelated a.String alias must succeed: " + out.toString(StandardCharsets.UTF_8));
        try (var loader = new java.net.URLClassLoader(new java.net.URL[] { outDir.toUri().toURL() })) {
            Class<?> callerCls = loader.loadClass("b.caller$Fn");
            var m = callerCls.getMethod("invoke");
            assertEquals("hello", m.invoke(null));
        }
    }

    @Test
    void userDefinedRecordNamedAdapterErrorResolvesActualFieldTypes() throws Exception {
        Path file = tempDir.resolve("custom_adapter_error.yame");
        Files.writeString(file, """
            package demo;

            public record AdapterError(errorType: Int);

            public fn read(e: AdapterError) -> Int effects() {
                return e.errorType;
            }

            public fn run() -> Int effects() {
                return read(AdapterError(42));
            }
            """, StandardCharsets.UTF_8);

        Path outDir = tempDir.resolve("classes_custom_ae");
        Files.createDirectories(outDir);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[] { "build", "--format=json", "--target=java25", "--out=" + outDir, file.toString() },
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, code, "Build with user-defined record AdapterError(errorType: Int) must succeed: " + out.toString(StandardCharsets.UTF_8));
        try (var loader = new java.net.URLClassLoader(new java.net.URL[] { outDir.toUri().toURL() })) {
            Class<?> runCls = loader.loadClass("demo.run$Fn");
            assertEquals(42, runCls.getMethod("invoke").invoke(null));
        }
    }

    @Test
    void refinementEgraphQualifiesPureFunctionIdentityAcrossPackages() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;
            import b.require;

            public fn value() -> Int effects() {
                return 1;
            }

            public fn badCaller() -> Int effects() {
                return require(value());
            }
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;

            public fn value() -> Int effects() {
                return 2;
            }

            public fn require(x: {v: Int where v == value()}) -> Int effects() {
                return x;
            }
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(fileA, fileB);
        assertEquals(1, res.exitCode(), "a.value() must not satisfy b.require refinement v == b.value(): " + res.stdout());
        assertTrue(res.stdout().contains("YAME-REF-001"), "Expected YAME-REF-001: " + res.stdout());
    }

    @Test
    void parameterizedAliasPreservesNominalIdentityInJavaAdapter() throws Exception {
        Path file = tempDir.resolve("param_alias_result.yame");
        Files.writeString(file, """
            package demo;

            public enum Result<T, E> {
                Good(value: Int),
                Bad(message: String)
            }

            public type Wrapped<T> = Result<T, AdapterError>;

            @java_adapter("java.lang.Integer.parseInt")
            public extern fn parse(s: String) -> Wrapped<Int> effects(FsRead);
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(file);
        assertEquals(1, res.exitCode(), "Parameterized alias to user-defined enum Result must not match builtin adapter carrier: " + res.stdout());
        assertTrue(res.stdout().contains("YAME-INTEROP-003"), "Expected YAME-INTEROP-003: " + res.stdout());
    }

    @Test
    void qualifiedPredicateCallRejectsEffectfulAdapter() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;

            @java_adapter("java.lang.System.setProperty")
            public extern fn value(k: String, v: String) -> Option<String> effects(FsWrite);
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;
            import a.value;

            public fn bad(x: {v: Option<String> where v == a.value("key", "changed")}) -> Option<String> effects() {
                return x;
            }
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(fileA, fileB);
        assertEquals(1, res.exitCode(), "Qualified effectful call inside refinement predicate must be rejected: " + res.stdout());
        assertTrue(res.stdout().contains("YAME-REF-002"), "Expected YAME-REF-002: " + res.stdout());
    }

    @Test
    void matchExhaustivenessUsesResolvedCrossPackageEnum() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;

            public enum E {
                First(),
                Second()
            }

            public fn make() -> E effects() {
                return Second();
            }
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;
            import a.make;

            public enum E {
                First()
            }

            public fn bad() -> Int effects() {
                return match (a.make()) {
                    case First() => { 1 }
                };
            }
            """, StandardCharsets.UTF_8);

        RunResult res = checkFiles(fileA, fileB);
        assertEquals(1, res.exitCode(), "Match on a.make() returning a.E must require Second(): " + res.stdout());
        assertTrue(res.stdout().contains("YAME-MATCH-001"), "Expected YAME-MATCH-001: " + res.stdout());
    }

    @Test
    void crossModuleBuiltinOptionPreservedDespiteLocalEnumOption() throws Exception {
        Path fileA = tempDir.resolve("a.yame");
        Files.writeString(fileA, """
            package a;

            public fn make() -> Option<Int> effects() {
                return Some(42);
            }
            """, StandardCharsets.UTF_8);

        Path fileB = tempDir.resolve("b.yame");
        Files.writeString(fileB, """
            package b;
            import a.make;

            public enum Option<T> {
                LocalNone()
            }

            public fn caller() -> Int effects() {
                val x = a.make();
                return 42;
            }
            """, StandardCharsets.UTF_8);

        Path outDir = tempDir.resolve("classes_builtin_opt");
        Files.createDirectories(outDir);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[] { "build", "--format=json", "--target=java25", "--out=" + outDir, fileA.toString(), fileB.toString() },
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, code, "Build calling a.make() -> Option<Int> from module with local enum Option must succeed: " + out.toString(StandardCharsets.UTF_8));
        try (var loader = new java.net.URLClassLoader(new java.net.URL[] { outDir.toUri().toURL() })) {
            Class<?> callerCls = loader.loadClass("b.caller$Fn");
            assertEquals(42, callerCls.getMethod("invoke").invoke(null));
        }
    }
}
