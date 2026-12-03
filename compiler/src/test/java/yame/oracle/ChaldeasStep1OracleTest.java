package yame.oracle;

import yame.cli.ExitCode;
import yame.cli.Main;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.attribute.PermittedSubclassesAttribute;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Clean-room spec-derived black-box E2E and contract oracle suite for YAME Step 1
 * (chaldeas-step1: @java_adapter extern fn, Java interop runtime boundary,
 *  effects(...) & IfcPcChecker integration, cross-module resolution/codegen,
 *  CLI enhancements, and --target=java25 / valhalla-compat).
 *
 * Strictly derived from:
 * - docs/specs/chaldeas-step1/spec.md
 * - docs/specs/chaldeas-step1/acceptance.json
 * - docs/SPECIFICATION.md, docs/EBNF.md, docs/AGENT_TOOLING.md, docs/VALIDATION.md, docs/STDLIB.md
 */
public class ChaldeasStep1OracleTest {

    private static final int ACC_IDENTITY = 0x0020;
    private static final int ACC_INTERFACE = 0x0200;
    private static final int JAVA_25_MAJOR = 69;
    private static final int VALHALLA_MAJOR = 72;
    private static final int PREVIEW_MINOR = 65535;

    private Path tempDir;
    private final Set<Path> cleanupPaths = new HashSet<>();

    @BeforeEach
    void setUp() throws Exception {
        tempDir = Files.createTempDirectory("yame-chaldeas-step1-oracle-");
    }

    @AfterEach
    void tearDown() throws Exception {
        for (Path p : cleanupPaths) {
            deleteRecursively(p);
        }
        cleanupPaths.clear();
        deleteRecursively(tempDir);
    }

    // =========================================================================
    // [AC-1] INTEROP-01: @java_adapter extern fn parsing, typing, YAME-INTEROP-001, YAME-INTEROP-003
    // =========================================================================

    @Test
    @DisplayName("[AC-1] Parse and typecheck @java_adapter extern fn against dir/JAR --classpath and system classpath alongside holes")
    void ac1_acceptsValidJavaAdapterExternDeclarations() throws Exception {
        Path dirCp = tempDir.resolve("cp-dir");
        Path jarClassesDir = tempDir.resolve("cp-jar-classes");
        Path jarFile = tempDir.resolve("interop-lib.jar");

        compileJavaSources(dirCp, Map.of(
            "oracle.interop.ac1.DirBridge", """
                package oracle.interop.ac1;
                import java.io.IOException;
                public final class DirBridge {
                    private DirBridge() {}
                    public static int addInts(int a, int b) { return a + b; }
                    public static long scaleLong(long v) { return v * 2L; }
                    public static boolean isPositive(int x) { return x > 0; }
                    public static String findTag(String key) { return "hit".equals(key) ? "TAG" : null; }
                    public static void emitLog(String msg) {}
                    public static String riskyRead(String path) throws IOException { return path; }
                }
                """
        ));

        compileJavaSources(jarClassesDir, Map.of(
            "oracle.interop.jar.JarBridge", """
                package oracle.interop.jar;
                public final class JarBridge {
                    private JarBridge() {}
                    public static String normalize(String s) { return s == null ? "EMPTY" : s.trim(); }
                }
                """
        ));
        createJar(jarClassesDir, jarFile);
        assertTrue(Files.exists(jarFile));

        String combinedCp = dirCp + File.pathSeparator + jarFile;

        String yameSource = """
            package oracle.ac1.pos;

            @java_adapter("java.lang.Math.abs")
            @trusted_pure
            public extern fn sysAbs(x: Int) -> Int effects();

            @java_adapter("oracle.interop.ac1.DirBridge.addInts")
            public extern fn dirAdd(a: Int, b: Int) -> Int effects(Clock);

            @java_adapter("oracle.interop.ac1.DirBridge.scaleLong")
            extern fn pkgScale(v: Long) -> Long effects(Clock);

            @java_adapter("oracle.interop.ac1.DirBridge.isPositive")
            public extern fn dirPos(x: Int) -> Bool effects(Clock);

            @java_adapter("oracle.interop.ac1.DirBridge.findTag")
            public extern fn findTag(key: String) -> Option<String> effects(EnvRead);

            @java_adapter("oracle.interop.ac1.DirBridge.emitLog")
            public extern fn emitLog(msg: String) -> Unit effects(FsWrite);

            @java_adapter("oracle.interop.ac1.DirBridge.riskyRead")
            public extern fn riskyRead(path: String) -> Result<String, AdapterError> effects(FsRead);

            @java_adapter("oracle.interop.jar.JarBridge.normalize")
            public extern fn jarNormalize(input: Option<String>) -> Option<String> effects(EnvRead);

            public fn exerciseAll(a: Int, b: Int, v: Long) -> Result<Int, AdapterError> effects(Clock, EnvRead, FsWrite, FsRead) {
                val sum = dirAdd(a, b);
                val scaled = pkgScale(v);
                val pos = dirPos(sum);
                emitLog("ok");
                val unused = riskyRead("x")?;
                val tag = match (findTag("hit")) {
                    case Some(_) => { 1 },
                    case None() => { 0 }
                };
                val norm = match (jarNormalize(Some(" hi "))) {
                    case Some(_) => { 1 },
                    case None() => { 0 }
                };
                if (pos && scaled > 0L) {
                    return Ok(sysAbs(sum) + tag + norm);
                }
                return Ok(tag + norm);
            }
            """;

        Path srcFile = writeFile("Ac1Valid.yame", yameSource);
        CliRun checkRes = runCli(
            "check", "--format=json",
            "--classpath=" + combinedCp,
            "--trusted-allowlist=oracle.ac1.pos.sysAbs",
            srcFile.toString()
        );
        assertEquals(ExitCode.SUCCESS, checkRes.exitCode,
            "Valid @java_adapter extern fn suite must check cleanly: " + checkRes.stdout + "\n" + checkRes.stderr);
        assertEquals("valid", parseJsonObject(checkRes.stdout).get("status"));

        Path outDir = tempDir.resolve("ac1-out");
        CliRun buildRes = runCli(
            "build", "--format=json",
            "--target=java25",
            "--classpath=" + combinedCp,
            "--trusted-allowlist=oracle.ac1.pos.sysAbs",
            "--out=" + outDir,
            srcFile.toString()
        );
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "Valid @java_adapter extern fn suite must build cleanly: " + buildRes.stdout + "\n" + buildRes.stderr);
        assertEquals(Boolean.TRUE, parseJsonObject(buildRes.stdout).get("success"));

        // Verify bodyless extern fn (body == null) does not crash HoleFinder/AstDigest/SymbolFinder
        String withSiblingHole = """
            package oracle.ac1.hole;

            @java_adapter("oracle.interop.ac1.DirBridge.addInts")
            public extern fn dirAdd(a: Int, b: Int) -> Int effects(Clock);

            public fn incompleteCaller(x: Int) -> Int effects(Clock) {
                return ?missing_body;
            }
            """;
        Path holeFile = writeFile("Ac1Hole.yame", withSiblingHole);
        CliRun holeCheck = runCli("check", "--format=json", "--classpath=" + combinedCp, holeFile.toString());
        assertEquals(ExitCode.INCOMPLETE, holeCheck.exitCode,
            "File with extern fn and sibling ?hole must return exit 2 (incomplete), not NPE exit 4: " + holeCheck.stderr);

        CliRun ctxRes = runCli("context", "--format=json", "--classpath=" + combinedCp, "--hole=missing_body", holeFile.toString());
        assertEquals(ExitCode.SUCCESS, ctxRes.exitCode,
            "context on file containing bodyless extern fn must succeed: " + ctxRes.stderr);

        CliRun oblRes = runCli("obligations", "--format=json", "--classpath=" + combinedCp, holeFile.toString());
        assertEquals(ExitCode.SUCCESS, oblRes.exitCode,
            "obligations on file containing bodyless extern fn must succeed: " + oblRes.stderr);
    }

    @Test
    @DisplayName("[AC-1] Reject missing/malformed @java_adapter and non-extern @java_adapter with YAME-INTEROP-001")
    void ac1_rejectsMissingOrMalformedJavaAdapterAnnotation() throws Exception {
        String missingAnn = """
            package oracle.ac1.neg.missing;
            public extern fn missingAdapter(x: Int) -> Int effects(Clock);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_missing_ann.yame", missingAnn), "YAME-INTEROP-001");

        String emptyTarget = """
            package oracle.ac1.neg.empty;
            @java_adapter("")
            public extern fn emptyAdapter(x: Int) -> Int effects(Clock);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_empty_target.yame", emptyTarget), "YAME-INTEROP-001");

        String noDotTarget = """
            package oracle.ac1.neg.nodot;
            @java_adapter("JustMethod")
            public extern fn noDotAdapter(x: Int) -> Int effects(Clock);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_nodot_target.yame", noDotTarget), "YAME-INTEROP-001");

        String trailingDotTarget = """
            package oracle.ac1.neg.trailing;
            @java_adapter("java.lang.Math.")
            public extern fn trailingAdapter(x: Int) -> Int effects(Clock);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_trailing_target.yame", trailingDotTarget), "YAME-INTEROP-001");

        String leadingDotTarget = """
            package oracle.ac1.neg.leading;
            @java_adapter(".abs")
            public extern fn leadingAdapter(x: Int) -> Int effects(Clock);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_leading_target.yame", leadingDotTarget), "YAME-INTEROP-001");

        String onRegularFn = """
            package oracle.ac1.neg.nonextern;
            @java_adapter("java.lang.Math.abs")
            public fn notExtern(x: Int) -> Int effects() {
                return x;
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_non_extern.yame", onRegularFn), "YAME-INTEROP-001");
    }

    @Test
    @DisplayName("[AC-1] Reject missing Java class, missing/non-public/non-static method, and signature mismatch on --classpath with YAME-INTEROP-003")
    void ac1_rejectsMissingOrIncompatibleJavaTargetOnClasspath() throws Exception {
        Path cpDir = tempDir.resolve("ac1-strict-cp");
        compileJavaSources(cpDir, Map.of(
            "oracle.interop.ac1.StrictTarget", """
                package oracle.interop.ac1;
                public final class StrictTarget {
                    public StrictTarget() {}
                    public static int takesInt(int x) { return x; }
                    public static String returnsString() { return "ok"; }
                    public String instanceMethod(String s) { return s; }
                    static String packagePrivateMethod(String s) { return s; }
                }
                """
        ));
        String cpFlag = "--classpath=" + cpDir;

        String missingClass = """
            package oracle.ac1.neg.noclass;
            @java_adapter("oracle.interop.ac1.NoSuchClass.call")
            public extern fn missingCls(x: Int) -> Int effects(Clock);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_noclass.yame", missingClass), "YAME-INTEROP-003", cpFlag);

        String missingMethod = """
            package oracle.ac1.neg.nomethod;
            @java_adapter("oracle.interop.ac1.StrictTarget.missing")
            public extern fn missingMeth(x: Int) -> Int effects(Clock);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_nomethod.yame", missingMethod), "YAME-INTEROP-003", cpFlag);

        String instanceMethod = """
            package oracle.ac1.neg.instance;
            @java_adapter("oracle.interop.ac1.StrictTarget.instanceMethod")
            public extern fn instMeth(s: String) -> String effects(Clock);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_instance.yame", instanceMethod), "YAME-INTEROP-003", cpFlag);

        String nonPublicMethod = """
            package oracle.ac1.neg.pkgpriv;
            @java_adapter("oracle.interop.ac1.StrictTarget.packagePrivateMethod")
            public extern fn pkgMeth(s: String) -> String effects(Clock);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_pkgpriv.yame", nonPublicMethod), "YAME-INTEROP-003", cpFlag);

        String wrongArity = """
            package oracle.ac1.neg.arity;
            @java_adapter("oracle.interop.ac1.StrictTarget.takesInt")
            public extern fn badArity(a: Int, b: Int) -> Int effects(Clock);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_arity.yame", wrongArity), "YAME-INTEROP-003", cpFlag);

        String wrongParamType = """
            package oracle.ac1.neg.param;
            @java_adapter("oracle.interop.ac1.StrictTarget.takesInt")
            public extern fn badParam(s: String) -> Int effects(Clock);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_param.yame", wrongParamType), "YAME-INTEROP-003", cpFlag);

        String wrongReturnType = """
            package oracle.ac1.neg.ret;
            @java_adapter("oracle.interop.ac1.StrictTarget.returnsString")
            public extern fn badRet() -> Int effects(Clock);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_ret.yame", wrongReturnType), "YAME-INTEROP-003", cpFlag);

        String wrongResultInner = """
            package oracle.ac1.neg.resret;
            @java_adapter("oracle.interop.ac1.StrictTarget.returnsString")
            public extern fn badResRet() -> Result<Int, AdapterError> effects(Clock);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_resret.yame", wrongResultInner), "YAME-INTEROP-003", cpFlag);
    }

    // =========================================================================
    // [AC-2] INTEROP-02: Boundary runtime execution & bytecode semantics
    // =========================================================================

    @Test
    @DisplayName("[AC-2] Execute compiled @java_adapter bytecode for null->None, non-null->Some, Option<T> unwrapping, primitives, Unit, and short-circuit/eval order")
    void ac2_executesOptionMappingUnwrappingPrimitivesAndEvalOrder() throws Exception {
        Path cpDir = tempDir.resolve("ac2-cp");
        compileJavaSources(cpDir, Map.of(
            "oracle.interop.ac2.BoundaryBridge", """
                package oracle.interop.ac2;
                import java.util.ArrayList;
                import java.util.Collections;
                import java.util.List;
                public final class BoundaryBridge {
                    public static final List<String> TRACE = Collections.synchronizedList(new ArrayList<>());
                    private BoundaryBridge() {}
                    public static void resetTrace() { TRACE.clear(); }
                    public static String lookupOrNull(String key) {
                        return "hit".equals(key) ? "FOUND_VAL" : null;
                    }
                    public static String echoOptArg(String maybe) {
                        return maybe == null ? null : "ECHO:" + maybe;
                    }
                    public static String detectNullArg(String maybe) {
                        return maybe == null ? "SAW_NULL" : "SAW_VAL:" + maybe;
                    }
                    public static int combineNums(int a, long b, boolean add) {
                        return add ? (int) (a + b) : (int) (a - b);
                    }
                    public static long scaleLong(long v) {
                        return v * 2L;
                    }
                    public static Integer boxedIntOrNull(boolean present) {
                        return present ? Integer.valueOf(77) : null;
                    }
                    public static void emitVoid(String tag) {
                        TRACE.add("void:" + tag);
                    }
                    public static boolean recordStep(String tag, boolean result) {
                        TRACE.add(tag);
                        return result;
                    }
                    public static boolean bothArgs(boolean left, boolean right) {
                        TRACE.add("both");
                        return left && right;
                    }
                }
                """
        ));

        String yameSource = """
            package oracle.ac2.opt;

            @java_adapter("oracle.interop.ac2.BoundaryBridge.lookupOrNull")
            public extern fn lookupOrNull(key: String) -> Option<String> effects(EnvRead);

            @java_adapter("oracle.interop.ac2.BoundaryBridge.echoOptArg")
            public extern fn echoOptArg(maybe: Option<String>) -> Option<String> effects(EnvRead);

            @java_adapter("oracle.interop.ac2.BoundaryBridge.detectNullArg")
            public extern fn detectNullArg(maybe: Option<String>) -> String effects(EnvRead);

            @java_adapter("oracle.interop.ac2.BoundaryBridge.combineNums")
            public extern fn combineNums(a: Int, b: Long, add: Bool) -> Int effects(Clock);

            @java_adapter("oracle.interop.ac2.BoundaryBridge.scaleLong")
            public extern fn scaleLong(v: Long) -> Long effects(Clock);

            @java_adapter("oracle.interop.ac2.BoundaryBridge.boxedIntOrNull")
            public extern fn boxedIntOrNull(present: Bool) -> Option<Int> effects(Clock);

            @java_adapter("oracle.interop.ac2.BoundaryBridge.emitVoid")
            public extern fn emitVoid(tag: String) -> Unit effects(FsWrite);

            @java_adapter("oracle.interop.ac2.BoundaryBridge.recordStep")
            public extern fn recordStep(tag: String, result: Bool) -> Bool effects(Clock);

            @java_adapter("oracle.interop.ac2.BoundaryBridge.bothArgs")
            public extern fn bothArgs(left: Bool, right: Bool) -> Bool effects(Clock);

            public fn matchLookup(key: String) -> String effects(EnvRead) {
                return match (lookupOrNull(key)) {
                    case Some(v) => { v },
                    case None() => { "NONE" }
                };
            }

            public fn roundtripOption(present: Bool) -> String effects(EnvRead) {
                val arg: Option<String> = if (present) { Some("alpha") } else { None() };
                return match (echoOptArg(arg)) {
                    case Some(v) => { v },
                    case None() => { "WAS_NONE" }
                };
            }

            public fn checkNullArgObserved(present: Bool) -> String effects(EnvRead) {
                val arg: Option<String> = if (present) { Some("beta") } else { None() };
                return detectNullArg(arg);
            }

            public fn callPrimitives(a: Int, b: Long, add: Bool) -> Int effects(Clock) {
                return combineNums(a, b, add);
            }

            public fn callScaleLong(v: Long) -> Long effects(Clock) {
                return scaleLong(v);
            }

            public fn callBoxedInt(present: Bool) -> Int effects(Clock) {
                return match (boxedIntOrNull(present)) {
                    case Some(v) => { v },
                    case None() => { -1 }
                };
            }

            public fn callVoid(tag: String) -> Unit effects(FsWrite) {
                emitVoid(tag);
            }

            public fn shortCircuitAnd(runLeft: Bool) -> Bool effects(Clock) {
                if (runLeft && recordStep("rhs", true)) {
                    return true;
                }
                return false;
            }

            public fn evalArgsLeftToRight() -> Bool effects(Clock) {
                return bothArgs(recordStep("arg1", true), recordStep("arg2", true));
            }
            """;

        Path yameFile = writeFile("Ac2Opt.yame", yameSource);
        Path outDir = tempDir.resolve("ac2-opt-out");
        CliRun buildRes = runCli(
            "build", "--format=json", "--target=java25",
            "--classpath=" + cpDir,
            "--out=" + outDir,
            yameFile.toString()
        );
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-2 Option/primitive build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(
            new URL[]{ outDir.toUri().toURL(), cpDir.toUri().toURL() },
            getClass().getClassLoader()
        )) {
            Class<?> bridgeClass = loader.loadClass("oracle.interop.ac2.BoundaryBridge");
            Method resetTrace = bridgeClass.getMethod("resetTrace");
            Field traceField = bridgeClass.getField("TRACE");

            assertEquals("FOUND_VAL", invokeFn(loader, "oracle.ac2.opt.matchLookup$Fn", new Class<?>[]{String.class}, "hit"));
            assertEquals("NONE", invokeFn(loader, "oracle.ac2.opt.matchLookup$Fn", new Class<?>[]{String.class}, "miss"));

            assertEquals("ECHO:alpha", invokeFn(loader, "oracle.ac2.opt.roundtripOption$Fn", new Class<?>[]{boolean.class}, true));
            assertEquals("WAS_NONE", invokeFn(loader, "oracle.ac2.opt.roundtripOption$Fn", new Class<?>[]{boolean.class}, false));

            assertEquals("SAW_VAL:beta", invokeFn(loader, "oracle.ac2.opt.checkNullArgObserved$Fn", new Class<?>[]{boolean.class}, true));
            assertEquals("SAW_NULL", invokeFn(loader, "oracle.ac2.opt.checkNullArgObserved$Fn", new Class<?>[]{boolean.class}, false));

            assertEquals(15, invokeFn(loader, "oracle.ac2.opt.callPrimitives$Fn", new Class<?>[]{int.class, long.class, boolean.class}, 10, 5L, true));
            assertEquals(5, invokeFn(loader, "oracle.ac2.opt.callPrimitives$Fn", new Class<?>[]{int.class, long.class, boolean.class}, 10, 5L, false));
            assertEquals(6_000_000_000L, invokeFn(loader, "oracle.ac2.opt.callScaleLong$Fn", new Class<?>[]{long.class}, 3_000_000_000L));

            assertEquals(77, invokeFn(loader, "oracle.ac2.opt.callBoxedInt$Fn", new Class<?>[]{boolean.class}, true));
            assertEquals(-1, invokeFn(loader, "oracle.ac2.opt.callBoxedInt$Fn", new Class<?>[]{boolean.class}, false));

            resetTrace.invoke(null);
            invokeFn(loader, "oracle.ac2.opt.callVoid$Fn", new Class<?>[]{String.class}, "evt1");
            assertEquals(List.of("void:evt1"), traceField.get(null));

            resetTrace.invoke(null);
            assertEquals(Boolean.FALSE, invokeFn(loader, "oracle.ac2.opt.shortCircuitAnd$Fn", new Class<?>[]{boolean.class}, false));
            assertEquals(List.of(), traceField.get(null), "Short-circuit && must not invoke RHS @java_adapter");

            resetTrace.invoke(null);
            assertEquals(Boolean.TRUE, invokeFn(loader, "oracle.ac2.opt.evalArgsLeftToRight$Fn", new Class<?>[]{}));
            assertEquals(List.of("arg1", "arg2", "both"), traceField.get(null),
                "Multi-argument @java_adapter call must evaluate arguments left-to-right");
        }
    }

    @Test
    @DisplayName("[AC-2] Execute Result<T, AdapterError>, Result<Option<T>, AdapterError>, AdapterError methods/equality, non-null IllegalStateException, Error/InterruptedException rethrow, and ? propagation")
    void ac2_executesResultExceptionsAdapterErrorAndBoundaryFaults() throws Exception {
        Path cpDir = tempDir.resolve("ac2-err-cp");
        compileJavaSources(cpDir, Map.of(
            "oracle.interop.ac2.ErrorBridge", """
                package oracle.interop.ac2;
                import java.io.IOException;
                import java.util.ArrayList;
                import java.util.Collections;
                import java.util.List;
                public final class ErrorBridge {
                    public static final List<String> CALLS = Collections.synchronizedList(new ArrayList<>());
                    private ErrorBridge() {}
                    public static void resetCalls() { CALLS.clear(); }
                    public static String mayFail(String mode) throws IOException, InterruptedException {
                        CALLS.add("mayFail:" + mode);
                        return switch (mode) {
                            case "ok" -> "SUCCESS";
                            case "io" -> throw new IOException("io offline");
                            case "runtime" -> throw new IllegalArgumentException("bad argument");
                            case "null" -> null;
                            case "error" -> throw new AssertionError("fatal jvm error");
                            case "interrupt" -> throw new InterruptedException("interrupted call");
                            default -> "OTHER";
                        };
                    }
                    public static String mayFailNullable(String mode) throws IOException {
                        return switch (mode) {
                            case "some" -> "PRESENT";
                            case "null" -> null;
                            case "io" -> throw new IOException("nullable io fail");
                            default -> "OTHER";
                        };
                    }
                    public static String requireNonNull(boolean returnNull) {
                        return returnNull ? null : "NON_NULL_OK";
                    }
                }
                """
        ));

        String yameSource = """
            package oracle.ac2.err;

            @java_adapter("oracle.interop.ac2.ErrorBridge.mayFail")
            public extern fn mayFail(mode: String) -> Result<String, AdapterError> effects(Net);

            @java_adapter("oracle.interop.ac2.ErrorBridge.mayFailNullable")
            public extern fn mayFailNullable(mode: String) -> Result<Option<String>, AdapterError> effects(Net);

            @java_adapter("oracle.interop.ac2.ErrorBridge.requireNonNull")
            public extern fn requireNonNull(returnNull: Bool) -> String effects(Net);

            public fn callMayFail(mode: String) -> Result<String, AdapterError> effects(Net) {
                return mayFail(mode);
            }

            public fn chainMayFail(firstMode: String, secondMode: String) -> Result<String, AdapterError> effects(Net) {
                val a = mayFail(firstMode)?;
                val b = mayFail(secondMode)?;
                return Ok(b);
            }

            public fn callMayFailNullable(mode: String) -> Result<Option<String>, AdapterError> effects(Net) {
                return mayFailNullable(mode);
            }

            public fn matchMayFailNullable(mode: String) -> String effects(Net) {
                return match (mayFailNullable(mode)) {
                    case Ok(opt) => {
                        match (opt) {
                            case Some(v) => { v },
                            case None() => { "INNER_NONE" }
                        }
                    },
                    case Err(_) => { "ADAPTER_ERR" }
                };
            }

            public fn callRequireNonNull(returnNull: Bool) -> String effects(Net) {
                return requireNonNull(returnNull);
            }
            """;

        Path yameFile = writeFile("Ac2Err.yame", yameSource);
        Path outDir = tempDir.resolve("ac2-err-out");
        CliRun buildRes = runCli(
            "build", "--format=json", "--target=java25",
            "--classpath=" + cpDir,
            "--out=" + outDir,
            yameFile.toString()
        );
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-2 Result/AdapterError build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(
            new URL[]{ outDir.toUri().toURL(), cpDir.toUri().toURL() },
            getClass().getClassLoader()
        )) {
            Class<?> bridgeClass = loader.loadClass("oracle.interop.ac2.ErrorBridge");
            Method resetCalls = bridgeClass.getMethod("resetCalls");
            Field callsField = bridgeClass.getField("CALLS");

            // 1. Result.Ok
            Object okRes = invokeFn(loader, "oracle.ac2.err.callMayFail$Fn", new Class<?>[]{String.class}, "ok");
            assertEquals("SUCCESS", unwrapOkOrFail(okRes));

            // 2. Checked IOException -> Result.Err(AdapterError)
            Object ioErrRes1 = invokeFn(loader, "oracle.ac2.err.callMayFail$Fn", new Class<?>[]{String.class}, "io");
            Object ioErr1 = unwrapErrOrFail(ioErrRes1);
            assertEquals("yame.runtime.AdapterError", ioErr1.getClass().getName());
            assertEquals("java.io.IOException", ioErr1.getClass().getMethod("errorType").invoke(ioErr1));
            assertEquals("io offline", ioErr1.getClass().getMethod("message").invoke(ioErr1));

            Object ioErrRes2 = invokeFn(loader, "oracle.ac2.err.callMayFail$Fn", new Class<?>[]{String.class}, "io");
            Object ioErr2 = unwrapErrOrFail(ioErrRes2);

            // 3. RuntimeException -> Result.Err(AdapterError) + structural equals/hashCode/toString
            Object rtErrRes = invokeFn(loader, "oracle.ac2.err.callMayFail$Fn", new Class<?>[]{String.class}, "runtime");
            Object rtErr = unwrapErrOrFail(rtErrRes);
            assertEquals("java.lang.IllegalArgumentException", rtErr.getClass().getMethod("errorType").invoke(rtErr));
            assertEquals("bad argument", rtErr.getClass().getMethod("message").invoke(rtErr));

            assertEquals(ioErr1, ioErr2, "AdapterError must implement structural equals()");
            assertEquals(ioErr1.hashCode(), ioErr2.hashCode(), "AdapterError must implement structural hashCode()");
            assertNotEquals(ioErr1, rtErr, "Distinct AdapterError instances must not be equal");
            String ioStr = ioErr1.toString();
            assertNotNull(ioStr);
            assertTrue(ioStr.contains("java.io.IOException") && ioStr.contains("io offline"),
                "AdapterError.toString() must include errorType and message: " + ioStr);

            // 4. Postfix ? short-circuiting with AdapterError
            resetCalls.invoke(null);
            Object chainedErr = invokeFn(loader, "oracle.ac2.err.chainMayFail$Fn",
                new Class<?>[]{String.class, String.class}, "io", "ok");
            Object chainedErrVal = unwrapErrOrFail(chainedErr);
            assertEquals("java.io.IOException", chainedErrVal.getClass().getMethod("errorType").invoke(chainedErrVal));
            assertEquals(List.of("mayFail:io"), callsField.get(null),
                "Short-circuit ? on Result<String, AdapterError> must not invoke second adapter call");

            Object chainedOk = invokeFn(loader, "oracle.ac2.err.chainMayFail$Fn",
                new Class<?>[]{String.class, String.class}, "ok", "ok");
            assertEquals("SUCCESS", unwrapOkOrFail(chainedOk));

            // 5. Result<Option<String>, AdapterError> inner null -> Ok(None())
            assertEquals("PRESENT", invokeFn(loader, "oracle.ac2.err.matchMayFailNullable$Fn", new Class<?>[]{String.class}, "some"));
            assertEquals("INNER_NONE", invokeFn(loader, "oracle.ac2.err.matchMayFailNullable$Fn", new Class<?>[]{String.class}, "null"));
            assertEquals("ADAPTER_ERR", invokeFn(loader, "oracle.ac2.err.matchMayFailNullable$Fn", new Class<?>[]{String.class}, "io"));

            // 6. Non-null contract violation inside Result<String, AdapterError> -> IllegalStateException (NOT Result.Err)
            InvocationTargetException resNullEx = assertThrows(InvocationTargetException.class, () ->
                invokeFn(loader, "oracle.ac2.err.callMayFail$Fn", new Class<?>[]{String.class}, "null"));
            assertInstanceOf(IllegalStateException.class, resNullEx.getCause(),
                "Java null for non-Option Result<String, AdapterError> must throw IllegalStateException, not Result.Err");

            // 7. Non-null contract violation on direct return -> IllegalStateException
            assertEquals("NON_NULL_OK", invokeFn(loader, "oracle.ac2.err.callRequireNonNull$Fn", new Class<?>[]{boolean.class}, false));
            InvocationTargetException directNullEx = assertThrows(InvocationTargetException.class, () ->
                invokeFn(loader, "oracle.ac2.err.callRequireNonNull$Fn", new Class<?>[]{boolean.class}, true));
            assertInstanceOf(IllegalStateException.class, directNullEx.getCause(),
                "Java null for direct non-Option reference return must throw IllegalStateException");

            // 8. java.lang.Error must NOT be caught as Result.Err
            InvocationTargetException errorEx = assertThrows(InvocationTargetException.class, () ->
                invokeFn(loader, "oracle.ac2.err.callMayFail$Fn", new Class<?>[]{String.class}, "error"));
            assertInstanceOf(AssertionError.class, errorEx.getCause(),
                "java.lang.Error must propagate untouched, not convert to Result.Err");

            // 9. InterruptedException must restore interrupt flag and propagate untouched
            try {
                InvocationTargetException intEx = assertThrows(InvocationTargetException.class, () ->
                    invokeFn(loader, "oracle.ac2.err.callMayFail$Fn", new Class<?>[]{String.class}, "interrupt"));
                assertInstanceOf(InterruptedException.class, intEx.getCause(),
                    "InterruptedException must propagate untouched, not convert to Result.Err");
                assertTrue(Thread.currentThread().isInterrupted(),
                    "InterruptedException boundary must set Thread.currentThread().interrupt()");
            } finally {
                Thread.interrupted(); // Always clear interrupt status for JUnit runner thread
            }
        }
    }

    // =========================================================================
    // [AC-3] INTEROP-EFFECT-01: effects(...), @trusted_pure, allowlist, IfcPcChecker
    // =========================================================================

    @Test
    @DisplayName("[AC-3] Enforce @trusted_pure + --trusted-allowlist (YAME-INTEROP-002/YAME-CAP-004/YAME-SAFE-001), effect propagation (YAME-EFFECT-001), dotted paths, and IfcPcChecker (YAME-IFC-PC-001)")
    void ac3_enforcesExternEffectsTrustedPureDottedPathsAndIfcPcGuard() throws Exception {
        Path cpDir = tempDir.resolve("ac3-cp");
        compileJavaSources(cpDir, Map.of(
            "oracle.interop.ac3.EffectBridge", """
                package oracle.interop.ac3;
                public final class EffectBridge {
                    private EffectBridge() {}
                    public static int abs(int x) { return Math.abs(x); }
                    public static int readVal() { return 1; }
                    public static int writeVal() { return 2; }
                    public static int chargeCard() { return 3; }
                }
                """
        ));
        String cpFlag = "--classpath=" + cpDir;

        // 1. Empty effects() without @trusted_pure -> YAME-INTEROP-002
        String emptyNoPure = """
            package oracle.ac3.nopure;
            @java_adapter("oracle.interop.ac3.EffectBridge.abs")
            public extern fn unsafePure(x: Int) -> Int effects();
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac3_nopure.yame", emptyNoPure), "YAME-INTEROP-002", cpFlag);

        // 2. @trusted_pure without --trusted-allowlist -> rejected (YAME-INTEROP-002 / YAME-CAP-004, and YAME-SAFE-001 under restricted)
        String pureMissingAllow = """
            package oracle.ac3.noallow;
            @trusted_pure
            @java_adapter("oracle.interop.ac3.EffectBridge.abs")
            public extern fn pureAbs(x: Int) -> Int effects();

            public fn usePure(x: Int) -> Int effects() {
                return pureAbs(x);
            }
            """;
        Path pureMissingFile = writeFile("ac3_noallow.yame", pureMissingAllow);

        CliRun stdNoAllow = runCli("check", "--format=json", cpFlag, pureMissingFile.toString());
        assertEquals(ExitCode.INVALID, stdNoAllow.exitCode,
            "Unallowlisted @trusted_pure extern fn must be rejected: " + stdNoAllow.stdout);
        Map<String, Object> stdNoAllowJson = parseJsonObject(stdNoAllow.stdout);
        assertTrue(hasDiagnostic(stdNoAllowJson, "YAME-INTEROP-002") || hasDiagnostic(stdNoAllowJson, "YAME-CAP-004"),
            "Expected YAME-INTEROP-002 or YAME-CAP-004, got: " + stdNoAllow.stdout);

        CliRun restrictedNoAllow = runCli("check", "--format=json", "--profile=restricted", cpFlag, pureMissingFile.toString());
        assertEquals(ExitCode.INVALID, restrictedNoAllow.exitCode,
            "Unallowlisted @trusted_pure under --profile=restricted must be rejected: " + restrictedNoAllow.stdout);
        Map<String, Object> restrictedJson = parseJsonObject(restrictedNoAllow.stdout);
        assertTrue(
            hasDiagnostic(restrictedJson, "YAME-INTEROP-002")
                || hasDiagnostic(restrictedJson, "YAME-CAP-004")
                || hasDiagnostic(restrictedJson, "YAME-SAFE-001"),
            "Expected YAME-INTEROP-002/YAME-CAP-004/YAME-SAFE-001 under --profile=restricted, got: " + restrictedNoAllow.stdout);

        // Mismatched allowlist entry must still reject
        CliRun wrongAllow = runCli(
            "check", "--format=json", "--profile=restricted", cpFlag,
            "--trusted-allowlist=oracle.ac3.noallow.unrelatedFn",
            pureMissingFile.toString()
        );
        assertEquals(ExitCode.INVALID, wrongAllow.exitCode,
            "Mismatched --trusted-allowlist must still reject @trusted_pure extern fn: " + wrongAllow.stdout);

        // 3. Matching @trusted_pure + --trusted-allowlist -> passes even in pure fn & List.map
        String pureAllowed = """
            package oracle.ac3.allowed;
            @trusted_pure
            @java_adapter("oracle.interop.ac3.EffectBridge.abs")
            public extern fn pureAbs(x: Int) -> Int effects();

            public fn mapAbs(xs: List<Int>) -> List<Int> effects() {
                return List.map(xs, (n: Int) => { pureAbs(n) });
            }
            """;
        CliRun okAllow = runCli(
            "check", "--format=json", "--profile=restricted", cpFlag,
            "--trusted-allowlist=oracle.ac3.allowed.pureAbs",
            writeFile("ac3_allowed.yame", pureAllowed).toString()
        );
        assertEquals(ExitCode.SUCCESS, okAllow.exitCode,
            "Allowlisted @trusted_pure extern fn must succeed even inside List.map: " + okAllow.stdout);

        // 4. Effect propagation (YAME-EFFECT-001) including via closure and fork
        String effectMismatch = """
            package oracle.ac3.efffail;
            @java_adapter("oracle.interop.ac3.EffectBridge.writeVal")
            public extern fn writeVal() -> Int effects(DbWrite);

            public fn readOnlyCaller() -> Int effects(DbRead) {
                return writeVal();
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac3_efffail.yame", effectMismatch), "YAME-EFFECT-001", cpFlag);

        String effectInListMap = """
            package oracle.ac3.effclosure;
            @java_adapter("oracle.interop.ac3.EffectBridge.readVal")
            public extern fn readClock() -> Int effects(Clock);

            public fn badMap(xs: List<Int>) -> List<Int> effects(Clock) {
                return List.map(xs, (n: Int) => { n + readClock() });
            }
            """;
        CliRun closureFail = runCli("check", "--format=json", cpFlag, writeFile("ac3_effclosure.yame", effectInListMap).toString());
        assertEquals(ExitCode.INVALID, closureFail.exitCode,
            "Effectful extern fn inside List.map pure closure must be rejected: " + closureFail.stdout);
        Map<String, Object> closureJson = parseJsonObject(closureFail.stdout);
        assertTrue(hasDiagnostic(closureJson, "YAME-CAP-003") || hasDiagnostic(closureJson, "YAME-EFFECT-001"),
            "Expected YAME-CAP-003 or YAME-EFFECT-001 for effectful extern closure: " + closureFail.stdout);

        String effectInFork = """
            package oracle.ac3.efffork;
            @java_adapter("oracle.interop.ac3.EffectBridge.readVal")
            public extern fn readClock() -> Int effects(Clock);

            public fn launderViaFork() -> Result<Int, ScopeError> effects() {
                return scope {
                    val t = fork { readClock() };
                    val r = t.join();
                    1
                };
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac3_efffork.yame", effectInFork), "YAME-EFFECT-001", cpFlag);

        // 5. Dotted effect paths in effects(...)
        String dottedValid = """
            package oracle.ac3.dotted.ok;
            @java_adapter("oracle.interop.ac3.EffectBridge.readVal")
            public extern fn fsRead() -> Int effects(Fs.Read);

            public fn caller() -> Int effects(Fs.Read, Net.Http) {
                return fsRead();
            }
            """;
        CliRun dottedOk = runCli("check", "--format=json", cpFlag, writeFile("ac3_dotted_ok.yame", dottedValid).toString());
        assertEquals(ExitCode.SUCCESS, dottedOk.exitCode,
            "Dotted effect paths like effects(Fs.Read) must be accepted: " + dottedOk.stdout);

        String dottedMismatch = """
            package oracle.ac3.dotted.fail;
            @java_adapter("oracle.interop.ac3.EffectBridge.writeVal")
            public extern fn fsWrite() -> Int effects(Fs.Write);

            public fn readerOnly() -> Int effects(Fs.Read) {
                return fsWrite();
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac3_dotted_fail.yame", dottedMismatch), "YAME-EFFECT-001", cpFlag);

        // 6. IfcPcChecker privileged effects on extern fn (including via type alias)
        String taintedIfExtern = """
            package oracle.ac3.ifcpc.direct;
            @java_adapter("oracle.interop.ac3.EffectBridge.chargeCard")
            public extern fn chargeCard() -> Int effects(PaymentWrite);

            public fn payIfTainted(flag: Untrusted<Bool>) -> Int effects(PaymentWrite) {
                if (flag) {
                    return chargeCard();
                }
                return 0;
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac3_ifcpc_direct.yame", taintedIfExtern), "YAME-IFC-PC-001", cpFlag);

        String taintedAliasExtern = """
            package oracle.ac3.ifcpc.alias;
            public type TaintedFlag = Untrusted<Bool>;

            @java_adapter("oracle.interop.ac3.EffectBridge.writeVal")
            public extern fn writeDisk() -> Int effects(FsWrite);

            public fn writeViaAlias(flag: TaintedFlag) -> Int effects(FsWrite) {
                if (flag) {
                    return writeDisk();
                }
                return 0;
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac3_ifcpc_alias.yame", taintedAliasExtern), "YAME-IFC-PC-001", cpFlag);

        String validatedOkExtern = """
            package oracle.ac3.ifcpc.ok;
            public enum ValidationError { Invalid() }

            @java_adapter("oracle.interop.ac3.EffectBridge.chargeCard")
            public extern fn chargeCard() -> Int effects(PaymentWrite);

            public fn validate(raw: Untrusted<Bool>) -> Result<Validated<Bool>, ValidationError> effects() {
                return Ok(Validated(true));
            }

            public fn paySafely(raw: Untrusted<Bool>) -> Result<Int, ValidationError> effects(PaymentWrite) {
                val safe: Validated<Bool> = validate(raw)?;
                if (safe) {
                    return Ok(chargeCard());
                }
                return Ok(0);
            }
            """;
        CliRun validatedOk = runCli("check", "--format=json", cpFlag, writeFile("ac3_ifcpc_ok.yame", validatedOkExtern).toString());
        assertEquals(ExitCode.SUCCESS, validatedOk.exitCode,
            "Validated<T> branch calling privileged extern fn must succeed: " + validatedOk.stdout);
    }

    // =========================================================================
    // [AC-4] MODULE-01: Cross-package resolution, collision avoidance & visibility
    // =========================================================================

    @Test
    @DisplayName("[AC-4] Resolve and execute cross-package fn, extern fn, record, and enum without flat-name collisions, honoring same-package visibility")
    void ac4_crossModuleResolutionCodegenAndNoFlatCollisions() throws Exception {
        Path cpDir = tempDir.resolve("ac4-cp");
        compileJavaSources(cpDir, Map.of(
            "oracle.interop.ac4.ModuleBridge", """
                package oracle.interop.ac4;
                public final class ModuleBridge {
                    private ModuleBridge() {}
                    public static int alphaPing() { return 101; }
                    public static int betaPing() { return 202; }
                }
                """
        ));

        Path modRoot = tempDir.resolve("ac4-src");
        Path alpha1 = writeRelFile(modRoot, "pkg/alpha/AlphaA.yame", """
            package pkg.alpha;

            public type PositivePort = Int[1..65535];

            public record Box(value: Int);

            public enum Tag {
                Num(n: Int),
                Empty()
            }

            public fn makeVal() -> Int effects() {
                return 10;
            }

            @java_adapter("oracle.interop.ac4.ModuleBridge.alphaPing")
            public extern fn adapterPing() -> Int effects(Net);

            fn samePkgHelper() -> Int effects() {
                return 5;
            }
            """);
        Path alpha2 = writeRelFile(modRoot, "pkg/alpha/AlphaB.yame", """
            package pkg.alpha;

            public fn useSamePkgHelper() -> Int effects() {
                return samePkgHelper() + makeVal();
            }
            """);
        Path beta1 = writeRelFile(modRoot, "pkg/beta/Beta.yame", """
            package pkg.beta;

            public record Box(label: String);

            public enum Tag {
                Text(s: String),
                Empty()
            }

            public fn makeVal() -> Int effects() {
                return 20;
            }

            @java_adapter("oracle.interop.ac4.ModuleBridge.betaPing")
            public extern fn adapterPing() -> Int effects(Net);

            public fn runBeta() -> Int effects(Net) {
                val b = Box("hi");
                val t = Tag.Text(b.label);
                val matched = match (t) {
                    case Text(_) => { 1 },
                    case Empty() => { 0 }
                };
                return makeVal() + adapterPing() + matched;
            }
            """);
        Path consumer = writeRelFile(modRoot, "pkg/app/Consumer.yame", """
            package pkg.app;

            import pkg.alpha.PositivePort;
            import pkg.alpha.Box;
            import pkg.alpha.Tag;
            import pkg.alpha.makeVal;
            import pkg.alpha.adapterPing;
            import pkg.alpha.useSamePkgHelper;

            public fn checkPort(p: PositivePort) -> Int effects() {
                return p;
            }

            public fn runAlphaConsumer() -> Int effects(Net) {
                val b = Box(7);
                val t = Tag.Num(b.value);
                val extracted = match (t) {
                    case Num(n) => { n },
                    case Empty() => { 0 }
                };
                return extracted + makeVal() + adapterPing() + useSamePkgHelper() + checkPort(80);
            }
            """);

        String cpFlag = "--classpath=" + cpDir;
        Path outDir = tempDir.resolve("ac4-out");

        CliRun checkRes = runCli(
            "check", "--format=json", cpFlag,
            alpha1.toString(), alpha2.toString(), beta1.toString(), consumer.toString()
        );
        assertEquals(ExitCode.SUCCESS, checkRes.exitCode,
            "Cross-package compilation with colliding symbol names in distinct packages must pass check: " + checkRes.stdout);

        CliRun buildRes = runCli(
            "build", "--format=json", "--target=java25", cpFlag, "--out=" + outDir,
            alpha1.toString(), alpha2.toString(), beta1.toString(), consumer.toString()
        );
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "Cross-package build with colliding symbol names must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        // Verify distinct package classfiles exist without overwriting each other
        assertTrue(Files.exists(outDir.resolve("pkg/alpha/Box.class")), "Missing pkg/alpha/Box.class");
        assertTrue(Files.exists(outDir.resolve("pkg/beta/Box.class")), "Missing pkg/beta/Box.class");
        assertTrue(Files.exists(outDir.resolve("pkg/alpha/Tag.class")), "Missing pkg/alpha/Tag.class");
        assertTrue(Files.exists(outDir.resolve("pkg/beta/Tag.class")), "Missing pkg/beta/Tag.class");

        try (URLClassLoader loader = new URLClassLoader(
            new URL[]{ outDir.toUri().toURL(), cpDir.toUri().toURL() },
            getClass().getClassLoader()
        )) {
            // 7 + 10 + 101 + (5 + 10) + 80 = 213
            assertEquals(213, invokeFn(loader, "pkg.app.runAlphaConsumer$Fn", new Class<?>[]{}),
                "Alpha consumer must resolve pkg.alpha Box/Tag/makeVal/adapterPing without colliding with pkg.beta");
            // 20 + 202 + 1 = 223
            assertEquals(223, invokeFn(loader, "pkg.beta.runBeta$Fn", new Class<?>[]{}),
                "Beta runner must resolve pkg.beta Box/Tag/makeVal/adapterPing without colliding with pkg.alpha");
        }

        // Cross-package refinement type alias must still enforce YAME-REF-001
        Path badRefConsumer = writeRelFile(modRoot, "pkg/badref/BadRef.yame", """
            package pkg.badref;
            import pkg.alpha.PositivePort;
            public fn badPort() -> PositivePort effects() {
                return 0;
            }
            """);
        assertCheckInvalidWithDiagnostic(badRefConsumer, "YAME-REF-001", cpFlag, alpha1.toString());
    }

    @Test
    @DisplayName("[AC-4] Reject unimported and private cross-package access for fn, extern fn, record, and enum")
    void ac4_rejectsUnimportedAndPrivateCrossPackageAccess() throws Exception {
        Path cpDir = tempDir.resolve("ac4-neg-cp");
        compileJavaSources(cpDir, Map.of(
            "oracle.interop.ac4.VisBridge", """
                package oracle.interop.ac4;
                public final class VisBridge {
                    private VisBridge() {}
                    public static int ping() { return 1; }
                }
                """
        ));
        String cpFlag = "--classpath=" + cpDir;

        Path provider = writeFile("ac4_provider.yame", """
            package pkg.prov;

            public record PubRec(x: Int);
            record PrivRec(x: Int);

            public enum PubEnum { A(), B() }
            enum PrivEnum { X(), Y() }

            public fn pubFn() -> Int effects() { return 1; }
            fn privFn() -> Int effects() { return 2; }

            @java_adapter("oracle.interop.ac4.VisBridge.ping")
            public extern fn pubExtern() -> Int effects(Net);

            @java_adapter("oracle.interop.ac4.VisBridge.ping")
            extern fn privExtern() -> Int effects(Net);
            """);

        // Unimported cross-package accesses
        String[] unimportedCases = new String[]{
            "package pkg.cons1;\npublic fn f() -> Int effects() { return pubFn(); }\n",
            "package pkg.cons2;\npublic fn f() -> Int effects(Net) { return pubExtern(); }\n",
            "package pkg.cons3;\npublic fn f() -> Int effects() { val r = PubRec(1); return r.x; }\n",
            "package pkg.cons4;\npublic fn f() -> Int effects() { val e = PubEnum.A(); return 1; }\n"
        };
        for (int i = 0; i < unimportedCases.length; i++) {
            Path f = writeFile("ac4_unimported_" + i + ".yame", unimportedCases[i]);
            CliRun res = runCli("check", "--format=json", cpFlag, provider.toString(), f.toString());
            assertEquals(ExitCode.INVALID, res.exitCode,
                "Unimported cross-package access case #" + i + " must fail with exit 1: " + res.stdout);
            assertFalse(hasDiagnosticPrefix(parseJsonObject(res.stdout), "YAME-PARSE-"),
                "Unimported cross-package access must fail resolution/visibility, not parsing: " + res.stdout);
        }

        // Imported private (non-public) cross-package accesses
        String[] privateCases = new String[]{
            "package pkg.p1;\nimport pkg.prov.privFn;\npublic fn f() -> Int effects() { return privFn(); }\n",
            "package pkg.p2;\nimport pkg.prov.privExtern;\npublic fn f() -> Int effects(Net) { return privExtern(); }\n",
            "package pkg.p3;\nimport pkg.prov.PrivRec;\npublic fn f() -> Int effects() { val r = PrivRec(1); return r.x; }\n",
            "package pkg.p4;\nimport pkg.prov.PrivEnum;\npublic fn f() -> Int effects() { val e = PrivEnum.X(); return 1; }\n"
        };
        for (int i = 0; i < privateCases.length; i++) {
            Path f = writeFile("ac4_private_" + i + ".yame", privateCases[i]);
            CliRun res = runCli("check", "--format=json", cpFlag, provider.toString(), f.toString());
            assertEquals(ExitCode.INVALID, res.exitCode,
                "Private cross-package access case #" + i + " must fail with exit 1: " + res.stdout);
            assertFalse(hasDiagnosticPrefix(parseJsonObject(res.stdout), "YAME-PARSE-"),
                "Private cross-package access must fail visibility check, not parsing: " + res.stdout);
        }
    }

    // =========================================================================
    // [AC-5] CLI-01: --out=<dir>, --classpath=<cp>, recursive *.yame directories
    // =========================================================================

    @Test
    @DisplayName("[AC-5] yamec build supports --out=<dir>, --classpath=<cp>, and recursive *.yame directories deterministically; yamec check supports recursive directories")
    void ac5_cliOutClasspathAndRecursiveDirectoryInput() throws Exception {
        Path cpDir1 = tempDir.resolve("ac5-cp1");
        Path cpJarClasses = tempDir.resolve("ac5-jar-classes");
        Path cpJar = tempDir.resolve("ac5-extra.jar");

        compileJavaSources(cpDir1, Map.of(
            "oracle.interop.ac5.BaseApi", """
                package oracle.interop.ac5;
                public final class BaseApi {
                    private BaseApi() {}
                    public static int baseOffset() { return 100; }
                }
                """
        ));
        compileJavaSources(cpJarClasses, Map.of(
            "oracle.interop.ac5.ExtraApi", """
                package oracle.interop.ac5;
                public final class ExtraApi {
                    private ExtraApi() {}
                    public static int bonus() { return 23; }
                }
                """
        ));
        createJar(cpJarClasses, cpJar);

        Path srcTree = tempDir.resolve("src-tree");
        Path fileA = writeRelFile(srcTree, "a/sub/ModA.yame", """
            package tree.a;

            @java_adapter("oracle.interop.ac5.BaseApi.baseOffset")
            public extern fn baseOffset() -> Int effects(EnvRead);

            public fn valueA() -> Int effects(EnvRead) {
                return baseOffset();
            }
            """);
        Path fileZ = writeRelFile(srcTree, "z/ModZ.yame", """
            package tree.z;
            import tree.a.valueA;

            @java_adapter("oracle.interop.ac5.ExtraApi.bonus")
            public extern fn bonus() -> Int effects(EnvRead);

            public fn total() -> Int effects(EnvRead) {
                return valueA() + bonus();
            }
            """);
        writeRelFile(srcTree, "notes.txt", "this non-yame file must be ignored\n");
        writeRelFile(srcTree, "a/README.md", "# ignore me\n");

        String multiCp = cpDir1 + File.pathSeparator + cpJar;

        // 1. Recursive yamec check determinism
        CliRun dirCheck1 = runCli("check", "--format=json", "--classpath=" + multiCp, srcTree.toString());
        CliRun dirCheck2 = runCli("check", "--format=json", "--classpath=" + multiCp, srcTree.toString());
        assertEquals(ExitCode.SUCCESS, dirCheck1.exitCode,
            "yamec check on recursive directory must succeed: " + dirCheck1.stdout + "\n" + dirCheck1.stderr);
        assertEquals(dirCheck1.stdout, dirCheck2.stdout, "Recursive directory yamec check must be deterministic");

        CliRun explicitCheck = runCli("check", "--format=json", "--classpath=" + multiCp, fileA.toString(), fileZ.toString());
        assertEquals(ExitCode.SUCCESS, explicitCheck.exitCode);
        assertEquals(
            parseJsonObject(explicitCheck.stdout).get("source_revision"),
            parseJsonObject(dirCheck1.stdout).get("source_revision"),
            "Recursive directory revision must match sorted explicit *.yame file list"
        );

        // 2. Recursive yamec build with --out=<dir> and multi-entry --classpath=<cp>
        Path outDir1 = tempDir.resolve("custom-out-1").resolve("nested");
        Path outDir2 = tempDir.resolve("custom-out-2");

        CliRun build1 = runCli(
            "build", "--format=json", "--target=java25",
            "--classpath=" + multiCp,
            "--out=" + outDir1,
            srcTree.toString()
        );
        assertEquals(ExitCode.SUCCESS, build1.exitCode,
            "Recursive directory yamec build with --out and --classpath must succeed: " + build1.stdout + "\n" + build1.stderr);
        Map<String, Object> build1Json = parseJsonObject(build1.stdout);
        List<Path> outFiles1 = extractOutputPaths(build1Json);
        assertFalse(outFiles1.isEmpty());

        Path normOut1 = outDir1.toAbsolutePath().normalize();
        List<String> rels1 = new ArrayList<>();
        for (Path p : outFiles1) {
            Path normP = p.toAbsolutePath().normalize();
            assertTrue(normP.startsWith(normOut1),
                "Generated .class file must be placed under --out=" + normOut1 + ", got " + normP);
            rels1.add(normOut1.relativize(normP).toString().replace('\\', '/'));
        }

        CliRun build2 = runCli(
            "build", "--format=json", "--target=java25",
            "--classpath=" + multiCp,
            "--out=" + outDir2,
            srcTree.toString()
        );
        assertEquals(ExitCode.SUCCESS, build2.exitCode);
        List<Path> outFiles2 = extractOutputPaths(parseJsonObject(build2.stdout));
        Path normOut2 = outDir2.toAbsolutePath().normalize();
        List<String> rels2 = outFiles2.stream()
            .map(p -> normOut2.relativize(p.toAbsolutePath().normalize()).toString().replace('\\', '/'))
            .toList();
        assertEquals(rels1, rels2, "Build output ordering from recursive directory input must be deterministic");

        // Verify generated classes from --out execute with --classpath dependencies
        try (URLClassLoader loader = new URLClassLoader(
            new URL[]{ outDir1.toUri().toURL(), cpDir1.toUri().toURL(), cpJar.toUri().toURL() },
            getClass().getClassLoader()
        )) {
            assertEquals(123, invokeFn(loader, "tree.z.total$Fn", new Class<?>[]{}));
        }

        // 3. Empty directory (zero *.yame files) -> exit 3 (BAD_INPUT)
        Path emptyDir = tempDir.resolve("empty-dir");
        Files.createDirectories(emptyDir);
        writeRelFile(emptyDir, "not-yame.txt", "ignored");
        CliRun emptyCheck = runCli("check", emptyDir.toString());
        assertEquals(ExitCode.BAD_INPUT, emptyCheck.exitCode, "Directory with no *.yame files must exit 3");
        CliRun emptyBuild = runCli("build", "--target=java25", emptyDir.toString());
        assertEquals(ExitCode.BAD_INPUT, emptyBuild.exitCode, "Build on directory with no *.yame files must exit 3");
    }

    // =========================================================================
    // [AC-6] TARGET-01 / TARGET-02: --target=java25 / valhalla-compat vs valhalla
    // =========================================================================

    @Test
    @DisplayName("[AC-6] --target=java25 and --target=valhalla-compat bypass checkValhallaJdk() without YAME_SKIP_JDK_CHECK, emit major 69 minor 0 ACC_IDENTITY, preserve structural equals/hashCode & sealed enums, and run on standard JDK 25")
    void ac6_java25AndValhallaCompatBypassJdkCheckAndRunWithoutPreview() throws Exception {
        String source = """
            package oracle.ac6.compat;

            public record Point(x: Int, y: Int);

            public enum Shape {
                Circle(radius: Int),
                Dot()
            }

            public fn makePoint(x: Int, y: Int) -> Point effects() {
                return Point(x, y);
            }

            public fn pointsEqual(a: Point, b: Point) -> Bool effects() {
                return a == b;
            }

            public fn makeCircle(r: Int) -> Shape effects() {
                return Shape.Circle(r);
            }

            public fn makeDot() -> Shape effects() {
                return Shape.Dot();
            }

            public fn shapesEqual(a: Shape, b: Shape) -> Bool effects() {
                return a == b;
            }

            public fn shapeScore(s: Shape) -> Int effects() {
                return match (s) {
                    case Circle(r) => { r * 10 },
                    case Dot() => { 1 }
                };
            }
            """;

        Path yameFile = writeFile("Ac6Compat.yame", source);

        // Compile plain Java 25 runner (NO --enable-preview) to execute emitted classes on standard JDK 25
        Path runnerDir = tempDir.resolve("ac6-runner");
        compileJavaSources(runnerDir, Map.of(
            "oracle.ac6.runner.VerifyJava25", """
                package oracle.ac6.runner;
                import java.lang.reflect.Method;
                public final class VerifyJava25 {
                    public static void main(String[] args) throws Exception {
                        Class<?> makePt = Class.forName("oracle.ac6.compat.makePoint$Fn");
                        Method mkPt = makePt.getMethod("invoke", int.class, int.class);
                        Object p1 = mkPt.invoke(null, 3, 4);
                        Object p2 = mkPt.invoke(null, 3, 4);
                        Object p3 = mkPt.invoke(null, 3, 5);
                        if (!p1.equals(p2) || p1.hashCode() != p2.hashCode() || p1.equals(p3)) {
                            throw new AssertionError("Record structural equals/hashCode failed");
                        }
                        Class<?> ptEq = Class.forName("oracle.ac6.compat.pointsEqual$Fn");
                        Class<?> pointCls = Class.forName("oracle.ac6.compat.Point");
                        if (!Boolean.TRUE.equals(ptEq.getMethod("invoke", pointCls, pointCls).invoke(null, p1, p2))) {
                            throw new AssertionError("YAME == on Point(3,4) failed");
                        }
                        if (!Boolean.FALSE.equals(ptEq.getMethod("invoke", pointCls, pointCls).invoke(null, p1, p3))) {
                            throw new AssertionError("YAME != on Point failed");
                        }

                        Class<?> shapeCls = Class.forName("oracle.ac6.compat.Shape");
                        Class<?>[] permitted = shapeCls.getPermittedSubclasses();
                        if (!shapeCls.isSealed() || permitted == null || permitted.length != 2) {
                            throw new AssertionError("Shape must remain a sealed hierarchy with 2 permitted subclasses");
                        }

                        Object c1 = Class.forName("oracle.ac6.compat.makeCircle$Fn").getMethod("invoke", int.class).invoke(null, 5);
                        Object c2 = Class.forName("oracle.ac6.compat.makeCircle$Fn").getMethod("invoke", int.class).invoke(null, 5);
                        Object c3 = Class.forName("oracle.ac6.compat.makeCircle$Fn").getMethod("invoke", int.class).invoke(null, 6);
                        Object d1 = Class.forName("oracle.ac6.compat.makeDot$Fn").getMethod("invoke").invoke(null);
                        Object d2 = Class.forName("oracle.ac6.compat.makeDot$Fn").getMethod("invoke").invoke(null);
                        if (!c1.equals(c2) || c1.hashCode() != c2.hashCode() || c1.equals(c3) || !d1.equals(d2) || c1.equals(d1)) {
                            throw new AssertionError("Enum variant structural equals/hashCode failed");
                        }

                        Method shapeScore = Class.forName("oracle.ac6.compat.shapeScore$Fn").getMethod("invoke", shapeCls);
                        if (((Integer) shapeScore.invoke(null, c1)) != 50 || ((Integer) shapeScore.invoke(null, d1)) != 1) {
                            throw new AssertionError("Enum match dispatch failed");
                        }
                        System.out.println("JAVA25_RUNTIME_OK");
                    }
                }
                """
        ));

        for (String target : List.of("java25", "valhalla-compat")) {
            Path outDir = tempDir.resolve("ac6-out-" + target);

            // Execute yamec build in child JVM WITHOUT YAME_SKIP_JDK_CHECK and WITHOUT YAME_RUNTIME_CLASS_VERSION
            CliRun buildProc = runYamecSubprocess(
                Map.of(),
                Set.of("YAME_SKIP_JDK_CHECK", "YAME_RUNTIME_CLASS_VERSION"),
                "build", "--format=json", "--target=" + target, "--out=" + outDir, yameFile.toString()
            );
            assertEquals(ExitCode.SUCCESS, buildProc.exitCode,
                "yamec build --target=" + target + " must bypass checkValhallaJdk() without YAME_SKIP_JDK_CHECK: "
                    + buildProc.stdout + "\n" + buildProc.stderr);

            List<Path> classFiles = extractOutputPaths(parseJsonObject(buildProc.stdout));
            assertFalse(classFiles.isEmpty(), "Expected emitted class files for --target=" + target);

            boolean sawPoint = false;
            boolean sawShape = false;
            for (Path cf : classFiles) {
                ClassModel cm = ClassFile.of().parse(Files.readAllBytes(cf));
                assertEquals(JAVA_25_MAJOR, cm.majorVersion(),
                    "--target=" + target + " must emit major version 69 for " + cf.getFileName());
                assertEquals(0, cm.minorVersion(),
                    "--target=" + target + " must emit minor version 0 for " + cf.getFileName());

                int flags = cm.flags().flagsMask();
                boolean isInterface = (flags & ACC_INTERFACE) != 0;
                if (!isInterface) {
                    assertNotEquals(0, flags & ACC_IDENTITY,
                        "--target=" + target + " non-interface class must set ACC_IDENTITY (0x0020): " + cf.getFileName());
                }

                String fileName = cf.getFileName().toString();
                if (fileName.equals("Point.class")) {
                    sawPoint = true;
                } else if (fileName.equals("Shape.class")) {
                    sawShape = true;
                    Optional<PermittedSubclassesAttribute> psa = cm.findAttribute(Attributes.permittedSubclasses());
                    assertTrue(psa.isPresent(), "Sealed enum Shape.class must retain PermittedSubclasses attribute");
                    List<String> permittedNames = psa.get().permittedSubclasses().stream()
                        .map(ClassEntry::asInternalName)
                        .toList();
                    assertTrue(permittedNames.stream().anyMatch(n -> n.endsWith("Circle")),
                        "Shape PermittedSubclasses must include Circle: " + permittedNames);
                    assertTrue(permittedNames.stream().anyMatch(n -> n.endsWith("Dot")),
                        "Shape PermittedSubclasses must include Dot: " + permittedNames);
                }
            }
            assertTrue(sawPoint && sawShape, "Expected Point.class and Shape.class in build outputs: " + classFiles);

            // Execute emitted classes in a clean JDK 25 process WITHOUT --enable-preview
            CliRun execRun = runPlainJavaSubprocess(
                List.of(runnerDir, outDir),
                "oracle.ac6.runner.VerifyJava25"
            );
            assertEquals(0, execRun.exitCode,
                "Generated --target=" + target + " bytecode must execute on standard JDK without --enable-preview:\n"
                    + execRun.stdout + "\n" + execRun.stderr);
            assertTrue(execRun.stdout.contains("JAVA25_RUNTIME_OK"));
        }
    }

    @Test
    @DisplayName("[AC-6] Default --target=valhalla emits major 72 minor 65535 without ACC_IDENTITY and preserves TARGET-02 (exit 3) while --version/--help bypass JDK check")
    void ac6_valhallaTargetFormatAndTarget02Preserved() throws Exception {
        String source = """
            package oracle.ac6.valhalla;
            public record Pair(a: Int, b: Int);
            public enum Choice { One(v: Int), NoneTag() }
            public fn sum(p: Pair) -> Int effects() { return p.a + p.b; }
            """;
        Path yameFile = writeFile("Ac6Valhalla.yame", source);

        // 1. --version and --help bypass checkValhallaJdk() without YAME_SKIP_JDK_CHECK
        CliRun verRun = runYamecSubprocess(Map.of(), Set.of("YAME_SKIP_JDK_CHECK"), "--version");
        assertEquals(ExitCode.SUCCESS, verRun.exitCode,
            "--version must succeed without YAME_SKIP_JDK_CHECK: " + verRun.stderr);
        assertTrue(verRun.stdout.contains("yamec"), "--version stdout must include yamec: " + verRun.stdout);

        CliRun helpRun = runYamecSubprocess(Map.of(), Set.of("YAME_SKIP_JDK_CHECK"), "--help");
        assertEquals(ExitCode.SUCCESS, helpRun.exitCode,
            "--help must succeed without YAME_SKIP_JDK_CHECK: " + helpRun.stderr);
        assertTrue(helpRun.stdout.contains("Usage"), "--help stdout must include Usage: " + helpRun.stdout);

        // 2. TARGET-02: yamec check and yamec build (default / --target=valhalla) fail with exit 3 on non-Valhalla JDK
        if (Runtime.version().feature() < 28) {
            CliRun checkNoSkip = runYamecSubprocess(Map.of(), Set.of("YAME_SKIP_JDK_CHECK"), "check", yameFile.toString());
            assertEquals(ExitCode.BAD_INPUT, checkNoSkip.exitCode,
                "TARGET-02: yamec check without YAME_SKIP_JDK_CHECK must exit 3 on non-Valhalla JDK: " + checkNoSkip.stderr);
            assertTrue(checkNoSkip.stderr.contains("YAME-TARGET-002") || checkNoSkip.stderr.contains("YAME-TARGET-02"),
                "TARGET-02 diagnostic must appear on stderr: " + checkNoSkip.stderr);

            CliRun buildDefaultNoSkip = runYamecSubprocess(Map.of(), Set.of("YAME_SKIP_JDK_CHECK"), "build", yameFile.toString());
            assertEquals(ExitCode.BAD_INPUT, buildDefaultNoSkip.exitCode,
                "TARGET-02: default yamec build without YAME_SKIP_JDK_CHECK must exit 3 on non-Valhalla JDK");

            CliRun buildValhallaNoSkip = runYamecSubprocess(Map.of(), Set.of("YAME_SKIP_JDK_CHECK"),
                "build", "--target=valhalla", yameFile.toString());
            assertEquals(ExitCode.BAD_INPUT, buildValhallaNoSkip.exitCode,
                "TARGET-02: yamec build --target=valhalla without YAME_SKIP_JDK_CHECK must exit 3 on non-Valhalla JDK");
        }

        // 3. --target=valhalla with YAME_SKIP_JDK_CHECK=true and NO YAME_RUNTIME_CLASS_VERSION emits major 72, minor 65535 on value types, no ACC_IDENTITY
        Path valhallaOut = tempDir.resolve("ac6-valhalla-out");
        CliRun valhallaBuild = runYamecSubprocess(
            Map.of("YAME_SKIP_JDK_CHECK", "true"),
            Set.of("YAME_RUNTIME_CLASS_VERSION"),
            "build", "--format=json", "--target=valhalla", "--out=" + valhallaOut, yameFile.toString()
        );
        assertEquals(ExitCode.SUCCESS, valhallaBuild.exitCode,
            "yamec build --target=valhalla with YAME_SKIP_JDK_CHECK=true must succeed: " + valhallaBuild.stderr);

        List<Path> valhallaClasses = extractOutputPaths(parseJsonObject(valhallaBuild.stdout));
        assertFalse(valhallaClasses.isEmpty());
        Set<String> valhallaVariantInternalNames = new HashSet<>();
        Map<String, RawClassInfo> rawModelsByInternalName = new LinkedHashMap<>();
        for (Path cf : valhallaClasses) {
            RawClassInfo info = parseRawClassInfo(Files.readAllBytes(cf));
            assertEquals(VALHALLA_MAJOR, info.majorVersion(),
                "--target=valhalla without YAME_RUNTIME_CLASS_VERSION must emit major 72: " + cf.getFileName());
            rawModelsByInternalName.put(info.internalName(), info);
            if (cf.getFileName().toString().equals("Choice.class")) {
                assertTrue(info.hasPermittedSubclasses(), "Valhalla Choice.class must emit PermittedSubclasses");
                valhallaVariantInternalNames.addAll(info.permittedSubclasses());
            }
            if (cf.getFileName().toString().endsWith("$Fn.class")) {
                assertEquals(0, info.minorVersion(),
                    "Helper $Fn class must emit minor version 0: " + cf.getFileName());
            }
        }
        RawClassInfo pairInfo = rawModelsByInternalName.get("oracle/ac6/valhalla/Pair");
        assertNotNull(pairInfo, "Expected Pair.class in valhalla build outputs");
        assertEquals(PREVIEW_MINOR, pairInfo.minorVersion(),
            "--target=valhalla record Pair must emit preview minor 65535");
        assertEquals(0, pairInfo.accessFlags() & ACC_IDENTITY,
            "--target=valhalla record Pair must NOT set ACC_IDENTITY");

        RawClassInfo choiceInfo = rawModelsByInternalName.get("oracle/ac6/valhalla/Choice");
        assertNotNull(choiceInfo, "Expected Choice.class in valhalla build outputs");
        assertEquals(PREVIEW_MINOR, choiceInfo.minorVersion(),
            "--target=valhalla enum Choice must emit preview minor 65535");
        assertEquals(0, choiceInfo.accessFlags() & ACC_IDENTITY,
            "--target=valhalla enum Choice must NOT set ACC_IDENTITY");

        assertFalse(valhallaVariantInternalNames.isEmpty(), "Expected Choice permitted variant subclasses");
        for (String variantName : valhallaVariantInternalNames) {
            RawClassInfo vm = rawModelsByInternalName.get(variantName);
            assertNotNull(vm, "Missing emitted variant class for " + variantName);
            assertEquals(PREVIEW_MINOR, vm.minorVersion(),
                "--target=valhalla enum variant must emit preview minor 65535: " + variantName);
            assertEquals(0, vm.accessFlags() & ACC_IDENTITY,
                "--target=valhalla enum variant must NOT set ACC_IDENTITY: " + variantName);
        }

        // 4. --target=valhalla with YAME_RUNTIME_CLASS_VERSION=69 can also be parsed via JDK 25 ClassFile API
        Path valhalla69Out = tempDir.resolve("ac6-valhalla69-out");
        CliRun valhalla69Build = runYamecSubprocess(
            Map.of("YAME_SKIP_JDK_CHECK", "true", "YAME_RUNTIME_CLASS_VERSION", "69"),
            Set.of(),
            "build", "--format=json", "--target=valhalla", "--out=" + valhalla69Out, yameFile.toString()
        );
        assertEquals(ExitCode.SUCCESS, valhalla69Build.exitCode,
            "yamec build --target=valhalla with YAME_RUNTIME_CLASS_VERSION=69 must succeed: " + valhalla69Build.stderr);

        List<Path> valhalla69Classes = extractOutputPaths(parseJsonObject(valhalla69Build.stdout));
        assertFalse(valhalla69Classes.isEmpty());
        Map<String, ClassModel> models69ByName = new LinkedHashMap<>();
        for (Path cf : valhalla69Classes) {
            ClassModel cm = ClassFile.of().parse(Files.readAllBytes(cf));
            assertEquals(JAVA_25_MAJOR, cm.majorVersion(),
                "YAME_RUNTIME_CLASS_VERSION=69 must emit major 69: " + cf.getFileName());
            models69ByName.put(cm.thisClass().asInternalName(), cm);
        }
        ClassModel pair69 = models69ByName.get("oracle/ac6/valhalla/Pair");
        assertNotNull(pair69);
        assertEquals(PREVIEW_MINOR, pair69.minorVersion());
        assertEquals(0, pair69.flags().flagsMask() & ACC_IDENTITY);
    }

    // =========================================================================
    // Helper utilities
    // =========================================================================

    private Path writeFile(String name, String content) throws IOException {
        Path p = tempDir.resolve(name);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p;
    }

    private Path writeRelFile(Path root, String relPath, String content) throws IOException {
        Path p = root.resolve(relPath);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p;
    }

    private CliRun runCli(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            args,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        return new CliRun(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private CliRun runYamecSubprocess(
        Map<String, String> envOverrides,
        Set<String> envRemovals,
        String... args
    ) throws Exception {
        Path javaBin = Path.of(System.getProperty("java.home"), "bin", "java");
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin.toString());
        if (mainClassRequiresPreview() && Runtime.version().feature() < 28) {
            cmd.add("--enable-preview");
        }
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add("yame.cli.Main");
        cmd.addAll(List.of(args));

        ProcessBuilder pb = new ProcessBuilder(cmd);
        for (String key : envRemovals) {
            pb.environment().remove(key);
        }
        pb.environment().putAll(envOverrides);
        return executeProcess(pb);
    }

    private CliRun runPlainJavaSubprocess(List<Path> classpathEntries, String mainClass, String... args) throws Exception {
        Path javaBin = Path.of(System.getProperty("java.home"), "bin", "java");
        String cp = classpathEntries.stream()
            .map(Path::toString)
            .reduce((a, b) -> a + File.pathSeparator + b)
            .orElse("");
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin.toString());
        // Intentionally NO --enable-preview! Standard JDK 25 execution verification.
        cmd.add("-cp");
        cmd.add(cp);
        cmd.add(mainClass);
        cmd.addAll(List.of(args));

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().remove("YAME_SKIP_JDK_CHECK");
        pb.environment().remove("YAME_RUNTIME_CLASS_VERSION");
        return executeProcess(pb);
    }

    private static boolean mainClassRequiresPreview() throws IOException {
        try (var is = Main.class.getResourceAsStream("/yame/cli/Main.class")) {
            if (is == null) {
                return false;
            }
            return ClassFile.of().parse(is.readAllBytes()).minorVersion() == PREVIEW_MINOR;
        }
    }

    private static CliRun executeProcess(ProcessBuilder pb) throws Exception {
        Process proc = pb.start();
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread tOut = Thread.ofVirtual().start(() -> {
            try (var in = proc.getInputStream()) {
                in.transferTo(outBuf);
            } catch (IOException ignored) {
            }
        });
        Thread tErr = Thread.ofVirtual().start(() -> {
            try (var in = proc.getErrorStream()) {
                in.transferTo(errBuf);
            } catch (IOException ignored) {
            }
        });
        boolean finished = proc.waitFor(60, java.util.concurrent.TimeUnit.SECONDS);
        if (!finished) {
            proc.destroyForcibly();
            fail("Subprocess timed out after 60s: " + pb.command());
        }
        tOut.join(5000);
        tErr.join(5000);
        return new CliRun(
            proc.exitValue(),
            outBuf.toString(StandardCharsets.UTF_8),
            errBuf.toString(StandardCharsets.UTF_8)
        );
    }

    private void assertCheckInvalidWithDiagnostic(Path file, String expectedDiagId, String... extraFlags) {
        List<String> args = new ArrayList<>();
        args.add("check");
        args.add("--format=json");
        args.add("--diagnostic-detail=agent");
        args.addAll(List.of(extraFlags));
        args.add(file.toString());
        CliRun run = runCli(args.toArray(String[]::new));
        assertEquals(ExitCode.INVALID, run.exitCode,
            "Expected exit code 1 (INVALID) with " + expectedDiagId + " for " + file.getFileName()
                + ", got " + run.exitCode + "\nstdout:\n" + run.stdout + "\nstderr:\n" + run.stderr);
        Map<String, Object> root = parseJsonObject(run.stdout);
        assertTrue(hasDiagnostic(root, expectedDiagId),
            "Expected diagnostic " + expectedDiagId + " in output:\n" + run.stdout);
    }

    private static boolean hasDiagnosticPrefix(Map<String, Object> root, String prefix) {
        Object raw = root.get("diagnostics");
        if (!(raw instanceof List<?> list)) {
            return false;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                Object id = map.get("id");
                if (id != null && String.valueOf(id).startsWith(prefix)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void compileJavaSources(Path destDir, Map<String, String> fqcnToSource) throws IOException {
        Files.createDirectories(destDir);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "System JavaCompiler must be available");

        Path srcRoot = Files.createTempDirectory(destDir.getParent(), "java-src-");
        try {
            List<Path> javaFiles = new ArrayList<>();
            for (var entry : fqcnToSource.entrySet()) {
                String rel = entry.getKey().replace('.', '/') + ".java";
                Path f = srcRoot.resolve(rel);
                Files.createDirectories(f.getParent());
                Files.writeString(f, entry.getValue(), StandardCharsets.UTF_8);
                javaFiles.add(f);
            }
            try (StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
                var units = fm.getJavaFileObjectsFromPaths(javaFiles);
                ByteArrayOutputStream diagOut = new ByteArrayOutputStream();
                JavaCompiler.CompilationTask task = compiler.getTask(
                    new java.io.OutputStreamWriter(diagOut, StandardCharsets.UTF_8),
                    fm,
                    null,
                    List.of("-d", destDir.toString()),
                    null,
                    units
                );
                assertTrue(Boolean.TRUE.equals(task.call()),
                    "Helper Java fixture compilation failed: " + diagOut.toString(StandardCharsets.UTF_8));
            }
        } finally {
            deleteRecursively(srcRoot);
        }
    }

    private static void createJar(Path classesDir, Path jarFile) throws IOException {
        Files.createDirectories(jarFile.getParent());
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarFile));
             var walk = Files.walk(classesDir)) {
            List<Path> files = walk.filter(Files::isRegularFile).sorted().toList();
            for (Path f : files) {
                String entryName = classesDir.relativize(f).toString().replace('\\', '/');
                jos.putNextEntry(new JarEntry(entryName));
                jos.write(Files.readAllBytes(f));
                jos.closeEntry();
            }
        }
    }

    private static Object invokeFn(ClassLoader loader, String fnClassName, Class<?>[] paramTypes, Object... args) throws Exception {
        Class<?> fnClass = loader.loadClass(fnClassName);
        Method invoke = fnClass.getMethod("invoke", paramTypes);
        return invoke.invoke(null, args);
    }

    private static Object unwrapOkOrFail(Object resultObj) throws Exception {
        assertNotNull(resultObj, "Result must not be null");
        if (resultObj instanceof Map.Entry<?, ?> entry) {
            if ("Ok".equals(entry.getKey())) {
                return entry.getValue();
            }
            fail("Expected Result.Ok(...), got Map.Entry(" + entry.getKey() + "=" + entry.getValue() + ")");
        }
        String simpleName = resultObj.getClass().getSimpleName();
        if (simpleName.equals("Ok") || simpleName.endsWith("$Ok")) {
            for (Field f : resultObj.getClass().getFields()) {
                return f.get(resultObj);
            }
            for (Method m : resultObj.getClass().getMethods()) {
                if (m.getParameterCount() == 0 && (m.getName().equals("value") || m.getName().equals("getValue"))) {
                    return m.invoke(resultObj);
                }
            }
        }
        fail("Expected Result.Ok(...), got: " + resultObj);
        return null;
    }

    private static Object unwrapErrOrFail(Object resultObj) throws Exception {
        assertNotNull(resultObj, "Result must not be null");
        if (resultObj instanceof Map.Entry<?, ?> entry) {
            if ("Err".equals(entry.getKey())) {
                return entry.getValue();
            }
            fail("Expected Result.Err(...), got Map.Entry(" + entry.getKey() + "=" + entry.getValue() + ")");
        }
        String simpleName = resultObj.getClass().getSimpleName();
        if (simpleName.equals("Err") || simpleName.endsWith("$Err")) {
            for (Field f : resultObj.getClass().getFields()) {
                return f.get(resultObj);
            }
            for (Method m : resultObj.getClass().getMethods()) {
                if (m.getParameterCount() == 0 && (m.getName().equals("error") || m.getName().equals("getError")
                    || m.getName().equals("value") || m.getName().equals("getValue"))) {
                    return m.invoke(resultObj);
                }
            }
        }
        fail("Expected Result.Err(...), got: " + resultObj);
        return null;
    }

    private record RawClassInfo(
        int minorVersion,
        int majorVersion,
        int accessFlags,
        String internalName,
        boolean hasPermittedSubclasses,
        List<String> permittedSubclasses
    ) {}

    private static RawClassInfo parseRawClassInfo(byte[] bytes) throws IOException {
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int magic = dis.readInt();
            assertEquals(0xCAFEBABE, magic, "Invalid classfile magic");
            int minor = dis.readUnsignedShort();
            int major = dis.readUnsignedShort();
            int cpCount = dis.readUnsignedShort();

            Map<Integer, String> utf8s = new HashMap<>();
            Map<Integer, Integer> classNameIdx = new HashMap<>();
            for (int i = 1; i < cpCount; i++) {
                int tag = dis.readUnsignedByte();
                switch (tag) {
                    case 1 -> {
                        int len = dis.readUnsignedShort();
                        utf8s.put(i, new String(dis.readNBytes(len), StandardCharsets.UTF_8));
                    }
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> dis.skipNBytes(4);
                    case 5, 6 -> {
                        dis.skipNBytes(8);
                        i++;
                    }
                    case 7 -> classNameIdx.put(i, dis.readUnsignedShort());
                    case 8, 16, 19, 20 -> dis.skipNBytes(2);
                    case 15 -> dis.skipNBytes(3);
                    default -> fail("Unsupported constant pool tag " + tag + " at index " + i);
                }
            }

            int accessFlags = dis.readUnsignedShort();
            int thisClassCp = dis.readUnsignedShort();
            String internalName = utf8s.get(classNameIdx.get(thisClassCp));
            dis.readUnsignedShort(); // super_class

            int interfacesCount = dis.readUnsignedShort();
            dis.skipNBytes(interfacesCount * 2L);

            int fieldsCount = dis.readUnsignedShort();
            for (int i = 0; i < fieldsCount; i++) {
                dis.skipNBytes(6);
                int attrCount = dis.readUnsignedShort();
                for (int a = 0; a < attrCount; a++) {
                    dis.skipNBytes(2);
                    int len = dis.readInt();
                    dis.skipNBytes(len);
                }
            }

            int methodsCount = dis.readUnsignedShort();
            for (int i = 0; i < methodsCount; i++) {
                dis.skipNBytes(6);
                int attrCount = dis.readUnsignedShort();
                for (int a = 0; a < attrCount; a++) {
                    dis.skipNBytes(2);
                    int len = dis.readInt();
                    dis.skipNBytes(len);
                }
            }

            boolean hasPermittedSubclasses = false;
            List<String> permitted = new ArrayList<>();
            int classAttrCount = dis.readUnsignedShort();
            for (int a = 0; a < classAttrCount; a++) {
                int attrNameCp = dis.readUnsignedShort();
                int len = dis.readInt();
                byte[] attrBytes = dis.readNBytes(len);
                if ("PermittedSubclasses".equals(utf8s.get(attrNameCp))) {
                    hasPermittedSubclasses = true;
                    try (DataInputStream attrIn = new DataInputStream(new ByteArrayInputStream(attrBytes))) {
                        int num = attrIn.readUnsignedShort();
                        for (int k = 0; k < num; k++) {
                            int clsCp = attrIn.readUnsignedShort();
                            String name = utf8s.get(classNameIdx.get(clsCp));
                            if (name != null) {
                                permitted.add(name);
                            }
                        }
                    }
                }
            }
            return new RawClassInfo(minor, major, accessFlags, internalName, hasPermittedSubclasses, List.copyOf(permitted));
        }
    }

    private List<Path> extractOutputPaths(Map<String, Object> buildJson) {
        Object raw = buildJson.get("output_files");
        assertInstanceOf(List.class, raw, "build JSON must include output_files list");
        List<Path> paths = new ArrayList<>();
        for (Object item : (List<?>) raw) {
            Path p = Path.of(String.valueOf(item));
            assertTrue(Files.exists(p), "Reported build output file does not exist: " + p);
            paths.add(p);
            cleanupPaths.add(p);
        }
        return paths;
    }

    private static boolean hasDiagnostic(Map<String, Object> root, String diagId) {
        Object raw = root.get("diagnostics");
        if (!(raw instanceof List<?> list)) {
            return false;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> map && diagId.equals(map.get("id"))) {
                return true;
            }
        }
        return false;
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (path != null && Files.exists(path)) {
            try (var walk = Files.walk(path)) {
                walk.sorted(Comparator.reverseOrder())
                    .map(Path::toFile)
                    .forEach(File::delete);
            }
        }
    }

    private static Map<String, Object> parseJsonObject(String text) {
        Object parsed = new JsonParser(text).parseRoot();
        return asObject(parsed);
    }

    private static Map<String, Object> asObject(Object val) {
        assertInstanceOf(Map.class, val, "Expected JSON object, got: " + val);
        Map<?, ?> raw = (Map<?, ?>) val;
        Map<String, Object> result = new LinkedHashMap<>();
        for (var e : raw.entrySet()) {
            result.put(String.valueOf(e.getKey()), e.getValue());
        }
        return result;
    }

    private record CliRun(int exitCode, String stdout, String stderr) {}

    /**
     * Minimal strict RFC 8259 JSON parser for black-box CLI stdout verification.
     */
    private static final class JsonParser {
        private final String input;
        private int pos;

        JsonParser(String input) {
            this.input = input == null ? "" : input;
        }

        Object parseRoot() {
            skipWhitespace();
            Object val = parseValue();
            skipWhitespace();
            if (pos != input.length()) {
                fail("Unexpected trailing content in JSON at pos " + pos + ": " + input.substring(pos));
            }
            return val;
        }

        private Object parseValue() {
            skipWhitespace();
            if (pos >= input.length()) {
                fail("Unexpected end of JSON input:\n" + input);
            }
            char c = input.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield parseNumber();
                    }
                    fail("Unexpected JSON token '" + c + "' at pos " + pos + " in:\n" + input);
                    yield null;
                }
            };
        }

        private Map<String, Object> parseObject() {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (peek('}')) {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                String key = parseString();
                skipWhitespace();
                expect(':');
                Object value = parseValue();
                map.put(key, value);
                skipWhitespace();
                if (peek(',')) {
                    pos++;
                } else if (peek('}')) {
                    pos++;
                    return map;
                } else {
                    fail("Expected ',' or '}' in JSON object at pos " + pos);
                }
            }
        }

        private List<Object> parseArray() {
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (peek(']')) {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWhitespace();
                if (peek(',')) {
                    pos++;
                } else if (peek(']')) {
                    pos++;
                    return list;
                } else {
                    fail("Expected ',' or ']' in JSON array at pos " + pos);
                }
            }
        }

        private String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < input.length()) {
                char c = input.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= input.length()) fail("Unterminated escape");
                    char esc = input.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            String hex = input.substring(pos, pos + 4);
                            pos += 4;
                            sb.append((char) Integer.parseInt(hex, 16));
                        }
                        default -> fail("Invalid JSON escape \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            fail("Unterminated JSON string");
            return "";
        }

        private Number parseNumber() {
            int start = pos;
            if (peek('-')) pos++;
            while (pos < input.length() && Character.isDigit(input.charAt(pos))) pos++;
            boolean isFloat = false;
            if (peek('.')) {
                isFloat = true;
                pos++;
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) pos++;
            }
            if (peek('e') || peek('E')) {
                isFloat = true;
                pos++;
                if (peek('+') || peek('-')) pos++;
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) pos++;
            }
            String num = input.substring(start, pos);
            return isFloat ? Double.parseDouble(num) : Long.parseLong(num);
        }

        private Object parseLiteral(String literal, Object val) {
            if (!input.startsWith(literal, pos)) {
                fail("Expected '" + literal + "' at pos " + pos);
            }
            pos += literal.length();
            return val;
        }

        private void expect(char expected) {
            if (pos >= input.length() || input.charAt(pos) != expected) {
                fail("Expected '" + expected + "' at pos " + pos);
            }
            pos++;
        }

        private boolean peek(char c) {
            return pos < input.length() && input.charAt(pos) == c;
        }

        private void skipWhitespace() {
            while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) {
                pos++;
            }
        }
    }
}
