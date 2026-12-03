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
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Clean-room spec-derived black-box E2E and contract oracle suite for YAME Step 2
 * (chaldeas-step2: Float/Double, String/Map stdlib, @derive(JsonCodec) & record accessors,
 *  mavenLocal publication & dev.yame Gradle plugin integration).
 *
 * Strictly derived from:
 * - docs/specs/chaldeas-step2/spec.md
 * - docs/specs/chaldeas-step2/acceptance.json
 * - docs/SPECIFICATION.md, docs/EBNF.md, docs/STDLIB.md, docs/AGENT_TOOLING.md, docs/VALIDATION.md
 */
public class ChaldeasStep2OracleTest {

    private static final int ACC_IDENTITY = 0x0020;
    private static final int JAVA_21_MAJOR = 65;
    private static final int JAVA_25_MAJOR = 69;
    private static final int PREVIEW_MINOR = 65535;

    private Path tempDir;
    private final Set<Path> cleanupPaths = new HashSet<>();

    @BeforeEach
    void setUp() throws Exception {
        tempDir = Files.createTempDirectory("yame-chaldeas-step2-oracle-");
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
    // [AC-1] FLOAT-01: Float & Double literals, arithmetic, IEEE 754,
    //        structural equals/hashCode, @java_adapter marshaling, opaque SMT
    // =========================================================================

    @Test
    @DisplayName("[AC-1] Lex, parse, typecheck, and execute Float/Double literals without breaking 1..10 ranges; reject malformed literals with YAME-LEX-002")
    void ac1_floatDoubleLiteralsRangesAndMalformedLexing() throws Exception {
        String source = """
            package oracle.step2.ac1.lit;

            public type SmallRange = Int[1..10];
            public type HalfOpen = Int[0..<10];
            public type LongRange = Long[1L..10L];

            public fn sumFloats() -> Float effects() {
                val a: Float = 3.14f;
                val b: Float = 1e-2f;
                val c = 0.5F;
                val d = 2e1f;
                return a + b + c + d;
            }

            public fn sumDoubles() -> Double effects() {
                val a: Double = 3.14;
                val b: Double = 1e-5;
                val c = 2.5d;
                val d = 1.25e+2D;
                return a + b + c + d;
            }

            public fn checkRangeWithFloats(i: SmallRange, h: HalfOpen, l: LongRange) -> Double effects() {
                return i.toDouble() + h.toDouble() + l.toDouble();
            }
            """;

        Path yameFile = writeFile("Ac1Literals.yame", source);
        CliRun checkRes = runCli("check", "--format=json", yameFile.toString());
        assertEquals(ExitCode.SUCCESS, checkRes.exitCode,
            "Float/Double literals alongside 1..10 / 0..<10 ranges must pass check: " + checkRes.stdout + "\n" + checkRes.stderr);

        Path outDir = tempDir.resolve("ac1-lit-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "Float/Double literal build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            Object fSum = invokeFn(loader, "oracle.step2.ac1.lit.sumFloats$Fn", new Class<?>[]{});
            assertInstanceOf(Float.class, fSum);
            assertEquals(3.14f + 1e-2f + 0.5f + 20.0f, (Float) fSum, 1e-5f);

            Object dSum = invokeFn(loader, "oracle.step2.ac1.lit.sumDoubles$Fn", new Class<?>[]{});
            assertInstanceOf(Double.class, dSum);
            assertEquals(3.14 + 1e-5 + 2.5 + 125.0, (Double) dSum, 1e-9);

            Object rSum = invokeFn(loader, "oracle.step2.ac1.lit.checkRangeWithFloats$Fn",
                new Class<?>[]{int.class, int.class, long.class}, 1, 9, 10L);
            assertEquals(20.0, (Double) rSum, 1e-9);
        }

        // Negative: malformed / overflowing float and double literals -> YAME-LEX-002
        String[] badLiterals = {
            "package oracle.step2.ac1.lex1;\npublic fn f() -> Double effects() { return 1e; }\n",
            "package oracle.step2.ac1.lex2;\npublic fn f() -> Double effects() { return 1.5e+; }\n",
            "package oracle.step2.ac1.lex3;\npublic fn f() -> Float effects() { return 3.14e-f; }\n",
            "package oracle.step2.ac1.lex4;\npublic fn f() -> Double effects() { return 1e500; }\n",
            "package oracle.step2.ac1.lex5;\npublic fn f() -> Float effects() { return 1e50f; }\n"
        };
        for (int i = 0; i < badLiterals.length; i++) {
            assertCheckInvalidWithDiagnostic(
                writeFile("ac1_bad_lex_" + i + ".yame", badLiterals[i]),
                "YAME-LEX-002"
            );
        }
    }

    @Test
    @DisplayName("[AC-1] Execute Float/Double arithmetic, IEEE 754 NaN/Infinity/-0.0 semantics, conversions, multi-slot locals, structural equals/hashCode, and Valhalla value flags")
    void ac1_floatDoubleArithmeticIeee754ConversionsAndEquality() throws Exception {
        String source = """
            package oracle.step2.ac1.exec;

            public type Meter = Double;
            public type Gram = Float;

            public record Vec2D(x: Float, y: Double);

            public enum Measurement {
                Sample(f: Float, d: Double),
                Empty()
            }

            public fn floatArith(a: Float, b: Float) -> Float effects() {
                val neg = -a;
                return (a + b) * 2.0f - (a / 2.0f) + (a % b) + neg;
            }

            public fn doubleArith(a: Double, b: Double) -> Double effects() {
                val neg = -a;
                return (a + b) * 2.0 - (a / 2.0) + (a % b) + neg;
            }

            public fn multiSlotLoop(a: Float, b: Double, n: Int, l: Long, c: Double) -> Double effects() {
                var idx: Int = 0;
                var accD: Double = b + c;
                var accF: Float = a;
                while (idx < n) {
                    accD = accD + 1.5;
                    accF = accF + 0.5f;
                    idx = idx + 1;
                };
                return accD + accF.toDouble() + l.toDouble();
            }

            public fn ieeeDoubleChecks(x: Double, y: Double) -> List<Bool> effects() {
                val nan = 0.0 / 0.0;
                val inf = 1.0 / 0.0;
                val negZero = -0.0;
                val posZero = 0.0;
                return listOf(
                    nan == nan,
                    nan != nan,
                    nan < 1.0,
                    nan <= 1.0,
                    nan > 1.0,
                    nan >= 1.0,
                    nan.isNaN(),
                    nan.isInfinite(),
                    inf.isInfinite(),
                    inf.isNaN(),
                    negZero == posZero,
                    x < y,
                    x <= y,
                    x > y,
                    x >= y
                );
            }

            public fn ieeeFloatChecks() -> List<Bool> effects() {
                val nanF = 0.0f / 0.0f;
                val infF = -1.0f / 0.0f;
                val negZeroF = -0.0f;
                val posZeroF = 0.0f;
                return listOf(
                    nanF == nanF,
                    nanF != nanF,
                    nanF < 1.0f,
                    nanF > 1.0f,
                    nanF.isNaN(),
                    nanF.isInfinite(),
                    infF.isInfinite(),
                    infF.isNaN(),
                    negZeroF == posZeroF
                );
            }

            public fn convertAndFormat(i: Int, l: Long, f: Float, d: Double) -> List<String> effects() {
                return listOf(
                    i.toFloat().toString(),
                    i.toDouble().toString(),
                    l.toFloat().toString(),
                    l.toDouble().toString(),
                    f.toInt().toString(),
                    f.toLong().toString(),
                    f.toDouble().toString(),
                    d.toInt().toString(),
                    d.toLong().toString(),
                    d.toFloat().toString(),
                    f.toString(),
                    d.toString()
                );
            }

            public fn makeVec(x: Float, y: Double) -> Vec2D effects() {
                return Vec2D(x, y);
            }

            public fn vecEquals(a: Vec2D, b: Vec2D) -> Bool effects() {
                return a == b;
            }

            public fn makeSample(f: Float, d: Double) -> Measurement effects() {
                return Measurement.Sample(f, d);
            }

            public fn measurementScore(m: Measurement) -> Double effects() {
                return match (m) {
                    case Sample(f, d) => { f.toDouble() + d },
                    case Empty() => { 0.0 }
                };
            }

            public fn mapAliasDoubles(xs: List<Meter>) -> List<Meter> effects() {
                return List.map(xs, (m: Meter) => { m * 2.0 });
            }

            public fn forAliasFloats(xs: List<Gram>) -> List<Gram> effects() {
                return for (g <- xs) yield { g + 0.5f };
            }

            public fn optionFloatMatch(opt: Option<Float>) -> Float effects() {
                return match (opt) {
                    case Some(v) => { v },
                    case None() => { -1.0f }
                };
            }

            public fn runOptionFloatMatch(present: Bool) -> Float effects() {
                val opt: Option<Float> = if (present) { Some(3.25f) } else { None() };
                return optionFloatMatch(opt);
            }
            """;

        Path yameFile = writeFile("Ac1Exec.yame", source);

        // Verify Valhalla classfile format for record/enum with Float/Double fields
        Path valhallaOut = tempDir.resolve("ac1-valhalla-out");
        CliRun valhallaBuild = runYamecSubprocess(
            Map.of("YAME_SKIP_JDK_CHECK", "true"),
            Set.of("YAME_RUNTIME_CLASS_VERSION"),
            "build", "--format=json", "--target=valhalla", "--out=" + valhallaOut, yameFile.toString()
        );
        assertEquals(ExitCode.SUCCESS, valhallaBuild.exitCode,
            "Valhalla build with Float/Double record & enum must succeed: " + valhallaBuild.stdout + "\n" + valhallaBuild.stderr);
        for (Path cf : extractOutputPaths(parseJsonObject(valhallaBuild.stdout))) {
            String name = cf.getFileName().toString();
            if (name.equals("Vec2D.class") || name.equals("Measurement.class") || name.contains("Measurement$")) {
                ClassHeader hdr = parseClassHeader(Files.readAllBytes(cf));
                assertEquals(PREVIEW_MINOR, hdr.minorVersion(), "Valhalla value type must set preview minor 65535: " + name);
                assertEquals(0, hdr.accessFlags() & ACC_IDENTITY, "Valhalla value type must omit ACC_IDENTITY: " + name);
            }
        }

        // Build java25 and execute runtime semantics
        Path outDir = tempDir.resolve("ac1-exec-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-1 java25 build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            float fRes = (Float) invokeFn(loader, "oracle.step2.ac1.exec.floatArith$Fn",
                new Class<?>[]{float.class, float.class}, 7.0f, 3.0f);
            assertEquals((7.0f + 3.0f) * 2.0f - (7.0f / 2.0f) + (7.0f % 3.0f) - 7.0f, fRes, 1e-5f);

            double dRes = (Double) invokeFn(loader, "oracle.step2.ac1.exec.doubleArith$Fn",
                new Class<?>[]{double.class, double.class}, 7.0, 3.0);
            assertEquals((7.0 + 3.0) * 2.0 - (7.0 / 2.0) + (7.0 % 3.0) - 7.0, dRes, 1e-9);

            double slotRes = (Double) invokeFn(loader, "oracle.step2.ac1.exec.multiSlotLoop$Fn",
                new Class<?>[]{float.class, double.class, int.class, long.class, double.class},
                1.0f, 2.5, 3, 10L, 4.0);
            assertEquals(2.5 + 4.0 + (3 * 1.5) + (1.0f + 3 * 0.5f) + 10.0, slotRes, 1e-9);

            List<?> dFlags = (List<?>) invokeFn(loader, "oracle.step2.ac1.exec.ieeeDoubleChecks$Fn",
                new Class<?>[]{double.class, double.class}, 1.5, 2.5);
            assertEquals(
                List.of(false, true, false, false, false, false, true, false, true, false, true, true, true, false, false),
                dFlags
            );

            List<?> fFlags = (List<?>) invokeFn(loader, "oracle.step2.ac1.exec.ieeeFloatChecks$Fn", new Class<?>[]{});
            assertEquals(
                List.of(false, true, false, false, true, false, true, false, true),
                fFlags
            );

            List<?> convs = (List<?>) invokeFn(loader, "oracle.step2.ac1.exec.convertAndFormat$Fn",
                new Class<?>[]{int.class, long.class, float.class, double.class},
                5, 6L, 3.5f, 4.25);
            assertEquals(
                List.of("5.0", "5.0", "6.0", "6.0", "3", "3", "3.5", "4", "4", "4.25", "3.5", "4.25"),
                convs
            );

            // Structural equals / hashCode on Vec2D and Measurement (including Float.compare / Double.compare for NaN)
            Class<?> vecCls = loader.loadClass("oracle.step2.ac1.exec.Vec2D");
            Object v1 = invokeFn(loader, "oracle.step2.ac1.exec.makeVec$Fn",
                new Class<?>[]{float.class, double.class}, 1.5f, 2.25);
            Object v2 = invokeFn(loader, "oracle.step2.ac1.exec.makeVec$Fn",
                new Class<?>[]{float.class, double.class}, 1.5f, 2.25);
            Object v3 = invokeFn(loader, "oracle.step2.ac1.exec.makeVec$Fn",
                new Class<?>[]{float.class, double.class}, 1.5f, 2.50);
            Object vNan1 = invokeFn(loader, "oracle.step2.ac1.exec.makeVec$Fn",
                new Class<?>[]{float.class, double.class}, Float.NaN, Double.NaN);
            Object vNan2 = invokeFn(loader, "oracle.step2.ac1.exec.makeVec$Fn",
                new Class<?>[]{float.class, double.class}, Float.NaN, Double.NaN);

            assertEquals(Boolean.TRUE, invokeFn(loader, "oracle.step2.ac1.exec.vecEquals$Fn",
                new Class<?>[]{vecCls, vecCls}, v1, v2));
            assertEquals(v1.hashCode(), v2.hashCode(), "Equal Vec2D must share hashCode()");
            assertEquals(Boolean.FALSE, invokeFn(loader, "oracle.step2.ac1.exec.vecEquals$Fn",
                new Class<?>[]{vecCls, vecCls}, v1, v3));
            assertEquals(vNan1, vNan2, "Record structural equals must use Float.compare/Double.compare for NaN");
            assertEquals(vNan1.hashCode(), vNan2.hashCode(), "Record hashCode must match Float.hashCode/Double.hashCode for NaN");

            Object s1 = invokeFn(loader, "oracle.step2.ac1.exec.makeSample$Fn",
                new Class<?>[]{float.class, double.class}, 1.25f, 2.75);
            Object s2 = invokeFn(loader, "oracle.step2.ac1.exec.makeSample$Fn",
                new Class<?>[]{float.class, double.class}, 1.25f, 2.75);
            assertEquals(s1, s2);
            assertEquals(s1.hashCode(), s2.hashCode());
            Class<?> measCls = loader.loadClass("oracle.step2.ac1.exec.Measurement");
            assertEquals(4.0, (Double) invokeFn(loader, "oracle.step2.ac1.exec.measurementScore$Fn",
                new Class<?>[]{measCls}, s1), 1e-9);

            List<?> mappedDoubles = (List<?>) invokeFn(loader, "oracle.step2.ac1.exec.mapAliasDoubles$Fn",
                new Class<?>[]{List.class}, List.of(1.5, 2.5));
            assertEquals(List.of(3.0, 5.0), mappedDoubles);

            List<?> forFloats = (List<?>) invokeFn(loader, "oracle.step2.ac1.exec.forAliasFloats$Fn",
                new Class<?>[]{List.class}, List.of(1.0f, 2.0f));
            assertEquals(List.of(1.5f, 2.5f), forFloats);

            assertEquals(3.25f, (Float) invokeFn(loader, "oracle.step2.ac1.exec.runOptionFloatMatch$Fn",
                new Class<?>[]{boolean.class}, true), 1e-5f);
            assertEquals(-1.0f, (Float) invokeFn(loader, "oracle.step2.ac1.exec.runOptionFloatMatch$Fn",
                new Class<?>[]{boolean.class}, false), 1e-5f);
        }
    }

    @Test
    @DisplayName("[AC-1] Enforce strict Float/Double type rules (YAME-TYPE-005/006/008), @java_adapter Float/Double marshaling, eval order, and opaque SMT/refinement behavior")
    void ac1_strictNumericTypesAdapterInteropAndOpaqueSmt() throws Exception {
        // 1. Strict same-type arithmetic & comparisons (including via type aliases)
        String[] mixedTypeCases = {
            "package oracle.step2.ac1.mix1;\npublic fn f(a: Int, b: Float) -> Float effects() { return a + b; }\n",
            "package oracle.step2.ac1.mix2;\npublic fn f(a: Int, b: Double) -> Double effects() { return a + b; }\n",
            "package oracle.step2.ac1.mix3;\npublic fn f(a: Float, b: Double) -> Double effects() { return a + b; }\n",
            "package oracle.step2.ac1.mix4;\npublic fn f(a: Float, b: Double) -> Bool effects() { return a == b; }\n",
            "package oracle.step2.ac1.mix5;\npublic fn f(a: Float, b: Double) -> Bool effects() { return a < b; }\n",
            "package oracle.step2.ac1.mix6;\npublic type M = Double;\npublic type G = Float;\npublic fn f(a: M, b: G) -> M effects() { return a - b; }\n"
        };
        for (int i = 0; i < mixedTypeCases.length; i++) {
            Path f = writeFile("ac1_mix_" + i + ".yame", mixedTypeCases[i]);
            CliRun res = runCli("check", "--format=json", "--diagnostic-detail=agent", f.toString());
            assertEquals(ExitCode.INVALID, res.exitCode,
                "Mixed numeric arithmetic/comparison #" + i + " must be rejected: " + res.stdout);
            Map<String, Object> json = parseJsonObject(res.stdout);
            assertTrue(
                hasDiagnostic(json, "YAME-TYPE-005")
                    || hasDiagnostic(json, "YAME-TYPE-006")
                    || hasDiagnostic(json, "YAME-TYPE-008"),
                "Expected YAME-TYPE-005/006/008 for case #" + i + ", got: " + res.stdout
            );
        }

        // 2. @java_adapter Float / Double marshaling + evaluation order + signature mismatch
        Path cpDir = tempDir.resolve("ac1-adapter-cp");
        compileJavaSources(cpDir, Map.of(
            "oracle.step2.ac1.FloatBridge", """
                package oracle.step2.ac1;
                import java.io.IOException;
                import java.util.ArrayList;
                import java.util.Collections;
                import java.util.List;
                public final class FloatBridge {
                    public static final List<String> TRACE = Collections.synchronizedList(new ArrayList<>());
                    private FloatBridge() {}
                    public static void resetTrace() { TRACE.clear(); }
                    public static float scaleFloat(float x, float factor) { return x * factor; }
                    public static double scaleDouble(double x, double factor) { return x * factor; }
                    public static Float optFloat(boolean present) { return present ? Float.valueOf(2.5f) : null; }
                    public static Double optDouble(boolean present) { return present ? Double.valueOf(6.25) : null; }
                    public static String inspectOptFloat(Float v) { return v == null ? "NULL_F" : "F:" + v; }
                    public static String inspectOptDouble(Double v) { return v == null ? "NULL_D" : "D:" + v; }
                    public static double riskyDouble(boolean fail) throws IOException {
                        if (fail) throw new IOException("float-io-fail");
                        return 9.5;
                    }
                    public static Float nullFloatFault() { return null; }
                    public static double traceDouble(String label, double v) {
                        TRACE.add(label);
                        return v;
                    }
                    public static double combineDoubles(double a, double b) {
                        TRACE.add("combine");
                        return a + b;
                    }
                }
                """
        ));
        String cpFlag = "--classpath=" + cpDir;

        String adapterYame = """
            package oracle.step2.ac1.interop;

            @java_adapter("oracle.step2.ac1.FloatBridge.scaleFloat")
            public extern fn scaleFloat(x: Float, factor: Float) -> Float effects(Clock);

            @java_adapter("oracle.step2.ac1.FloatBridge.scaleDouble")
            public extern fn scaleDouble(x: Double, factor: Double) -> Double effects(Clock);

            @java_adapter("oracle.step2.ac1.FloatBridge.optFloat")
            public extern fn optFloat(present: Bool) -> Option<Float> effects(Clock);

            @java_adapter("oracle.step2.ac1.FloatBridge.optDouble")
            public extern fn optDouble(present: Bool) -> Option<Double> effects(Clock);

            @java_adapter("oracle.step2.ac1.FloatBridge.inspectOptFloat")
            public extern fn inspectOptFloat(v: Option<Float>) -> String effects(Clock);

            @java_adapter("oracle.step2.ac1.FloatBridge.inspectOptDouble")
            public extern fn inspectOptDouble(v: Option<Double>) -> String effects(Clock);

            @java_adapter("oracle.step2.ac1.FloatBridge.riskyDouble")
            public extern fn riskyDouble(fail: Bool) -> Result<Double, AdapterError> effects(Net);

            @java_adapter("oracle.step2.ac1.FloatBridge.nullFloatFault")
            public extern fn nullFloatFault() -> Float effects(Clock);

            @java_adapter("oracle.step2.ac1.FloatBridge.traceDouble")
            public extern fn traceDouble(label: String, v: Double) -> Double effects(Clock);

            @java_adapter("oracle.step2.ac1.FloatBridge.combineDoubles")
            public extern fn combineDoubles(a: Double, b: Double) -> Double effects(Clock);

            public fn runFloats(x: Float) -> Float effects(Clock) {
                return scaleFloat(x, 2.0f);
            }

            public fn runDoubles(x: Double) -> Double effects(Clock) {
                return scaleDouble(x, 3.0);
            }

            public fn readOptFloat(present: Bool) -> Float effects(Clock) {
                return match (optFloat(present)) {
                    case Some(v) => { v },
                    case None() => { -1.0f }
                };
            }

            public fn readOptDouble(present: Bool) -> Double effects(Clock) {
                return match (optDouble(present)) {
                    case Some(v) => { v },
                    case None() => { -1.0 }
                };
            }

            public fn sendOptFloat(present: Bool) -> String effects(Clock) {
                val opt: Option<Float> = if (present) { Some(1.5f) } else { None() };
                return inspectOptFloat(opt);
            }

            public fn sendOptDouble(present: Bool) -> String effects(Clock) {
                val opt: Option<Double> = if (present) { Some(3.5) } else { None() };
                return inspectOptDouble(opt);
            }

            public fn runRiskyDouble(fail: Bool) -> Result<Double, AdapterError> effects(Net) {
                return riskyDouble(fail);
            }

            public fn triggerNullFault() -> Float effects(Clock) {
                return nullFloatFault();
            }

            public fn evalLeftToRight() -> Double effects(Clock) {
                return combineDoubles(traceDouble("left", 1.5), traceDouble("right", 2.5));
            }
            """;

        Path adapterFile = writeFile("Ac1Interop.yame", adapterYame);
        Path outDir = tempDir.resolve("ac1-interop-out");
        CliRun buildInterop = runCli(
            "build", "--format=json", "--target=java25", cpFlag, "--out=" + outDir, adapterFile.toString()
        );
        assertEquals(ExitCode.SUCCESS, buildInterop.exitCode,
            "@java_adapter Float/Double build must succeed: " + buildInterop.stdout + "\n" + buildInterop.stderr);

        try (URLClassLoader loader = new URLClassLoader(
            new URL[]{outDir.toUri().toURL(), cpDir.toUri().toURL()},
            getClass().getClassLoader()
        )) {
            assertEquals(7.0f, (Float) invokeFn(loader, "oracle.step2.ac1.interop.runFloats$Fn",
                new Class<?>[]{float.class}, 3.5f), 1e-5f);
            assertEquals(13.5, (Double) invokeFn(loader, "oracle.step2.ac1.interop.runDoubles$Fn",
                new Class<?>[]{double.class}, 4.5), 1e-9);

            assertEquals(2.5f, (Float) invokeFn(loader, "oracle.step2.ac1.interop.readOptFloat$Fn",
                new Class<?>[]{boolean.class}, true), 1e-5f);
            assertEquals(-1.0f, (Float) invokeFn(loader, "oracle.step2.ac1.interop.readOptFloat$Fn",
                new Class<?>[]{boolean.class}, false), 1e-5f);

            assertEquals(6.25, (Double) invokeFn(loader, "oracle.step2.ac1.interop.readOptDouble$Fn",
                new Class<?>[]{boolean.class}, true), 1e-9);
            assertEquals(-1.0, (Double) invokeFn(loader, "oracle.step2.ac1.interop.readOptDouble$Fn",
                new Class<?>[]{boolean.class}, false), 1e-9);

            assertEquals("F:1.5", invokeFn(loader, "oracle.step2.ac1.interop.sendOptFloat$Fn",
                new Class<?>[]{boolean.class}, true));
            assertEquals("NULL_F", invokeFn(loader, "oracle.step2.ac1.interop.sendOptFloat$Fn",
                new Class<?>[]{boolean.class}, false));

            assertEquals("D:3.5", invokeFn(loader, "oracle.step2.ac1.interop.sendOptDouble$Fn",
                new Class<?>[]{boolean.class}, true));
            assertEquals("NULL_D", invokeFn(loader, "oracle.step2.ac1.interop.sendOptDouble$Fn",
                new Class<?>[]{boolean.class}, false));

            Object okDouble = invokeFn(loader, "oracle.step2.ac1.interop.runRiskyDouble$Fn",
                new Class<?>[]{boolean.class}, false);
            assertEquals(9.5, (Double) unwrapOkOrFail(okDouble), 1e-9);
            Object errDouble = invokeFn(loader, "oracle.step2.ac1.interop.runRiskyDouble$Fn",
                new Class<?>[]{boolean.class}, true);
            Object adapterErr = unwrapErrOrFail(errDouble);
            assertEquals("java.io.IOException", adapterErr.getClass().getMethod("errorType").invoke(adapterErr));

            InvocationTargetException nullFault = assertThrows(InvocationTargetException.class, () ->
                invokeFn(loader, "oracle.step2.ac1.interop.triggerNullFault$Fn", new Class<?>[]{}));
            assertInstanceOf(IllegalStateException.class, nullFault.getCause(),
                "Non-null Float adapter returning null must throw IllegalStateException");

            Class<?> bridgeClass = loader.loadClass("oracle.step2.ac1.FloatBridge");
            bridgeClass.getMethod("resetTrace").invoke(null);
            assertEquals(4.0, (Double) invokeFn(loader, "oracle.step2.ac1.interop.evalLeftToRight$Fn",
                new Class<?>[]{}), 1e-9);
            assertEquals(List.of("left", "right", "combine"), bridgeClass.getField("TRACE").get(null));
        }

        // Negative @java_adapter signature mismatch (Float declared against double Java method)
        String badAdapterSig = """
            package oracle.step2.ac1.badinterop;
            @java_adapter("oracle.step2.ac1.FloatBridge.scaleDouble")
            public extern fn wrongTypes(x: Float, factor: Float) -> Float effects(Clock);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_bad_interop.yame", badAdapterSig), "YAME-INTEROP-003", cpFlag);

        // 3. Opaque Float/Double in Tier 1 SMT (--verify=smt) & RefinementChecker
        String smtFloatContract = """
            package oracle.step2.ac1.smt;
            public fn floatPost(x: Double) -> Double effects()
                requires (x > 0.0)
                ensures (result > 0.0)
            {
                return x + 1.0;
            }
            """;
        CliRun smtRes = runCli(
            "check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm",
            writeFile("ac1_smt_float.yame", smtFloatContract).toString()
        );
        assertNotEquals(ExitCode.SUCCESS, smtRes.exitCode,
            "Float/Double contract under --verify=smt must remain opaque (unsupported), never valid/proved: " + smtRes.stdout);
        assertTrue(smtRes.stdout.contains("unsupported") || smtRes.stdout.contains("YAME-VERIFY-001"),
            "SMT verification must report unsupported / YAME-VERIFY-001 for opaque Float/Double: " + smtRes.stdout);

        String refinedDoubleFail = """
            package oracle.step2.ac1.ref;
            public fn badDoubleRef(x: Double) -> {v: Double where v > 0.0} effects() {
                return x + 1.0;
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac1_ref_double.yame", refinedDoubleFail), "YAME-REF-001");
    }

    // =========================================================================
    // [AC-2] STDLIB-STRING-01: String methods, static helpers, +, .toString(),
    //        Budget.split disambiguation, typed for iteration
    // =========================================================================

    @Test
    @DisplayName("[AC-2] Typecheck and execute String methods, static helpers, literal split, + concat, .toString(), Locale.ROOT, and runtime null rejection")
    void ac2_stringMethodsStaticHelpersConcatToStringAndLocaleIndependence() throws Exception {
        String source = """
            package oracle.step2.ac2.str;

            public fn inspectString(s: String) -> List<String> effects() {
                return listOf(
                    s.length().toString(),
                    s.isEmpty().toString(),
                    s.contains("yame").toString(),
                    s.startsWith("  yame").toString(),
                    s.endsWith("2  ").toString(),
                    s.trim(),
                    s.toUpperCase(),
                    s.toLowerCase(),
                    s.replace("yame", "YAME")
                );
            }

            public fn splitLiteral(input: String, delim: String) -> List<String> effects() {
                return input.split(delim);
            }

            public fn sliceAndIndex(s: String, start: Int, end: Int, needle: String) -> List<String> effects() {
                val subStr = match (s.substring(start, end)) {
                    case Some(v) => { "Some:" + v },
                    case None() => { "None" }
                };
                val idxStr = match (s.indexOf(needle)) {
                    case Some(i) => { "Idx:" + i.toString() },
                    case None() => { "NoIdx" }
                };
                return listOf(subStr, idxStr);
            }

            public fn joinAndParse(parts: List<String>, rawInt: String, rawLong: String, rawDouble: String) -> List<String> effects() {
                val joined = String.join("|", parts);
                val pInt = match (String.parseInt(rawInt)) {
                    case Some(v) => { v.toString() },
                    case None() => { "BAD_INT" }
                };
                val pLong = match (String.parseLong(rawLong)) {
                    case Some(v) => { v.toString() },
                    case None() => { "BAD_LONG" }
                };
                val pDouble = match (String.parseDouble(rawDouble)) {
                    case Some(v) => { v.toString() },
                    case None() => { "BAD_DOUBLE" }
                };
                return listOf(joined, pInt, pLong, pDouble);
            }

            public fn concatAndToStrings(i: Int, l: Long, b: Bool, f: Float, d: Double, s: String) -> String effects() {
                return i.toString() + ":" + l.toString() + ":" + b.toString() + ":" + f.toString() + ":" + d.toString() + ":" + s.toString();
            }

            public fn localeTest(s: String) -> String effects() {
                return s.toUpperCase() + ":" + s.toLowerCase();
            }
            """;

        Path yameFile = writeFile("Ac2Strings.yame", source);
        Path outDir = tempDir.resolve("ac2-str-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-2 String build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            List<?> inspected = (List<?>) invokeFn(loader, "oracle.step2.ac2.str.inspectString$Fn",
                new Class<?>[]{String.class}, "  yame-Step2  ");
            assertEquals(
                List.of("13", "false", "true", "true", "true", "yame-Step2", "  YAME-STEP2  ", "  yame-step2  ", "  YAME-Step2  "),
                inspected
            );

            List<?> emptyInspected = (List<?>) invokeFn(loader, "oracle.step2.ac2.str.inspectString$Fn",
                new Class<?>[]{String.class}, "");
            assertEquals("0", emptyInspected.get(0));
            assertEquals("true", emptyInspected.get(1));

            // Literal delimiter split preserving trailing empty segments and regex metacharacters
            assertEquals(List.of("a", "b", ""),
                invokeFn(loader, "oracle.step2.ac2.str.splitLiteral$Fn", new Class<?>[]{String.class, String.class}, "a,b,", ","));
            assertEquals(List.of("a", "b", "c"),
                invokeFn(loader, "oracle.step2.ac2.str.splitLiteral$Fn", new Class<?>[]{String.class, String.class}, "a.b.c", "."));
            assertEquals(List.of("a", "", "b"),
                invokeFn(loader, "oracle.step2.ac2.str.splitLiteral$Fn", new Class<?>[]{String.class, String.class}, "a,,b", ","));
            assertEquals(List.of("x", "y", ""),
                invokeFn(loader, "oracle.step2.ac2.str.splitLiteral$Fn", new Class<?>[]{String.class, String.class}, "x.*y.*", ".*"));

            // Safe Option-returning substring and indexOf
            assertEquals(List.of("Some:ell", "Idx:2"),
                invokeFn(loader, "oracle.step2.ac2.str.sliceAndIndex$Fn",
                    new Class<?>[]{String.class, int.class, int.class, String.class}, "hello", 1, 4, "ll"));
            assertEquals(List.of("None", "NoIdx"),
                invokeFn(loader, "oracle.step2.ac2.str.sliceAndIndex$Fn",
                    new Class<?>[]{String.class, int.class, int.class, String.class}, "hello", -1, 4, "zz"));
            assertEquals(List.of("None", "NoIdx"),
                invokeFn(loader, "oracle.step2.ac2.str.sliceAndIndex$Fn",
                    new Class<?>[]{String.class, int.class, int.class, String.class}, "hello", 4, 1, "zz"));
            assertEquals(List.of("None", "NoIdx"),
                invokeFn(loader, "oracle.step2.ac2.str.sliceAndIndex$Fn",
                    new Class<?>[]{String.class, int.class, int.class, String.class}, "hello", 0, 99, "zz"));

            // String.join & parseInt / parseLong / parseDouble
            assertEquals(List.of("p1|p2|p3", "-42", "5000000000", "3.5"),
                invokeFn(loader, "oracle.step2.ac2.str.joinAndParse$Fn",
                    new Class<?>[]{List.class, String.class, String.class, String.class},
                    List.of("p1", "p2", "p3"), "-42", "5000000000", "3.5"));
            assertEquals(List.of("", "BAD_INT", "BAD_LONG", "BAD_DOUBLE"),
                invokeFn(loader, "oracle.step2.ac2.str.joinAndParse$Fn",
                    new Class<?>[]{List.class, String.class, String.class, String.class},
                    List.of(), "99999999999", "not-long", "not-double"));

            // + concatenation and .toString()
            assertEquals("7:8:true:1.5:2.25:ok",
                invokeFn(loader, "oracle.step2.ac2.str.concatAndToStrings$Fn",
                    new Class<?>[]{int.class, long.class, boolean.class, float.class, double.class, String.class},
                    7, 8L, true, 1.5f, 2.25, "ok"));

            // Locale.ROOT independence under Turkish default locale
            Locale prevLocale = Locale.getDefault();
            try {
                Locale.setDefault(Locale.forLanguageTag("tr-TR"));
                assertEquals("II:ii", invokeFn(loader, "oracle.step2.ac2.str.localeTest$Fn",
                    new Class<?>[]{String.class}, "iI"));
            } finally {
                Locale.setDefault(prevLocale);
            }

            // StringRuntime null rejection (via reflection without compile-time import)
            Class<?> strRuntime = Class.forName("yame.runtime.StringRuntime", true, loader);
            InvocationTargetException nullEx = assertThrows(InvocationTargetException.class, () ->
                strRuntime.getMethod("length", String.class).invoke(null, new Object[]{null}));
            assertTrue(
                nullEx.getCause() instanceof NullPointerException || nullEx.getCause() instanceof IllegalArgumentException,
                "StringRuntime must reject null arguments, got: " + nullEx.getCause()
            );
        }
    }

    @Test
    @DisplayName("[AC-2] Disambiguate String/List/Budget.split receivers, typed for-loop iteration over s.split(\",\"), and reject Secret.toString() / unknown receiver methods (YAME-TYPE-025)")
    void ac2_stringReceiverDisambiguationForIterationAndNegativeChecks() throws Exception {
        String source = """
            package oracle.step2.ac2.disambig;

            public type TextAlias = String;

            public fn budgetAndStringTogether(consume b: Budget<ApiQuota>, raw: TextAlias) -> Int effects() {
                val pair = Budget.split(consume b, 0L);
                val parts = raw.split(",");
                val upperParts = for (part <- raw.split(",")) yield {
                    part.trim().toUpperCase()
                };
                for (item <- parts) {
                    val trimmed: String = item.trim();
                    val nonEmpty: Bool = !trimmed.isEmpty();
                };
                val nums: List<Int> = listOf(1, 2, 3);
                val doubled = for (n <- nums) yield { n * 2 };
                return parts.length() + upperParts.length() + doubled.length();
            }

            public fn forOverSplitTrimmed(csv: String) -> List<String> effects() {
                return for (part <- csv.split(",")) yield {
                    part.trim().toUpperCase()
                };
            }

            public fn disambigListAndString(s: String, xs: List<String>) -> List<Bool> effects() {
                val hasFoo = xs.contains("foo");
                val firstStr = match (xs.get(0)) {
                    case Some(v) => { v },
                    case None() => { "" }
                };
                return listOf(
                    s.isEmpty(),
                    xs.isEmpty(),
                    s.contains("foo"),
                    hasFoo,
                    s.length() == xs.length(),
                    firstStr == "foo"
                );
            }
            """;

        Path yameFile = writeFile("Ac2Disambig.yame", source);
        CliRun checkRes = runCli("check", "--format=json", yameFile.toString());
        assertEquals(ExitCode.SUCCESS, checkRes.exitCode,
            "Budget.split + String.split + List methods + typed for-loop must check cleanly: " + checkRes.stdout);

        Path outDir = tempDir.resolve("ac2-disambig-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "Build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals(List.of("ALPHA", "BETA", "GAMMA"),
                invokeFn(loader, "oracle.step2.ac2.disambig.forOverSplitTrimmed$Fn",
                    new Class<?>[]{String.class}, " alpha , beta , gamma "));

            assertEquals(List.of(false, false, true, true, false, true),
                invokeFn(loader, "oracle.step2.ac2.disambig.disambigListAndString$Fn",
                    new Class<?>[]{String.class, List.class}, "foobar", List.of("foo", "bar")));
        }

        // Negative: Secret.toString() must NEVER be allowed
        String secretToString = """
            package oracle.step2.ac2.secstr;
            public fn leakViaToString(sec: Secret<String>) -> String effects() {
                return sec.toString();
            }
            """;
        CliRun secRes = runCli("check", "--format=json", "--diagnostic-detail=agent",
            writeFile("ac2_sec_tostring.yame", secretToString).toString());
        assertEquals(ExitCode.INVALID, secRes.exitCode,
            "Secret<T>.toString() must be rejected: " + secRes.stdout);
        assertFalse(hasDiagnosticPrefix(parseJsonObject(secRes.stdout), "YAME-PARSE-"),
            "Secret.toString() must fail type/IFC check, not parse: " + secRes.stdout);

        // Negative: String + Int implicit coercion must be rejected
        String implicitConcat = """
            package oracle.step2.ac2.badconcat;
            public fn bad(s: String, n: Int) -> String effects() {
                return s + n;
            }
            """;
        CliRun concatRes = runCli("check", "--format=json", writeFile("ac2_bad_concat.yame", implicitConcat).toString());
        assertEquals(ExitCode.INVALID, concatRes.exitCode,
            "String + Int without explicit .toString() must be rejected: " + concatRes.stdout);

        // Negative: unknown method on String / primitive -> YAME-TYPE-025
        String unknownOnString = """
            package oracle.step2.ac2.unkstr;
            public fn bad(s: String) -> Int effects() {
                return s.nonExistentMethod();
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac2_unk_str.yame", unknownOnString), "YAME-TYPE-025");

        String unknownOnInt = """
            package oracle.step2.ac2.unkint;
            public fn bad(x: Int) -> String effects() {
                return x.nonExistentMethod();
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac2_unk_int.yame", unknownOnInt), "YAME-TYPE-025");
    }

    // =========================================================================
    // [AC-3] STDLIB-MAP-01: Immutable Map<K, V>, structural ==, null rejection,
    //        YAME-TYPE-014 / YAME-TYPE-025, typed for iteration
    // =========================================================================

    @Test
    @DisplayName("[AC-3] Typecheck and execute immutable Map<K, V> (empty, of, get, put, remove, containsKey, keys, values, size, isEmpty), structural ==, and for (k <- m.keys())")
    void ac3_immutableMapOperationsStructuralEqualityAndForIteration() throws Exception {
        String source = """
            package oracle.step2.ac3.map;

            public type Dict = Map<String, Int>;

            public record KeyPair(id: Int, tag: String);
            public record ConfigBundle(entries: Dict, labels: List<String>);

            public fn emptyMapCheck() -> List<Bool> effects() {
                val m: Map<String, Int> = Map.empty();
                val missing = match (m.get("x")) {
                    case Some(_) => { false },
                    case None() => { true }
                };
                return listOf(
                    m.isEmpty(),
                    m.size() == 0,
                    m.containsKey("x") == false,
                    missing,
                    m.keys().isEmpty(),
                    m.values().isEmpty()
                );
            }

            public fn immutabilityAndEquality() -> List<Bool> effects() {
                val m1 = Map.of("a", 10, "b", 20);
                val m2 = m1.put("c", 30);
                val m3 = m2.put("b", 99);
                val m4 = m2.remove("c");
                val m5 = m1.remove("nonexistent");
                val reordered = Map.of("b", 20, "a", 10);

                val m1Still2 = m1.size() == 2 && !m1.containsKey("c");
                val m2Has30 = match (m2.get("c")) {
                    case Some(v) => { v == 30 },
                    case None() => { false }
                };
                val m2Still20 = match (m2.get("b")) {
                    case Some(v) => { v == 20 },
                    case None() => { false }
                };
                val m3Has99 = match (m3.get("b")) {
                    case Some(v) => { v == 99 },
                    case None() => { false }
                };
                return listOf(
                    m1Still2,
                    m2Has30,
                    m2Still20,
                    m3Has99,
                    m1 == m4,
                    m1 == m5,
                    m1 == reordered,
                    m1 == m2
                );
            }

            public fn deterministicKeysAndValues() -> List<String> effects() {
                val m: Dict = Map.of("first", 1, "second", 2, "third", 3);
                val upperKeys = for (k <- m.keys()) yield {
                    k.toUpperCase()
                };
                val doubledVals = for (v <- m.values()) yield {
                    (v * 10).toString()
                };
                val joined = String.join(";", m.keys()) + ";";
                return listOf(
                    String.join(",", upperKeys),
                    String.join(",", doubledVals),
                    joined
                );
            }

            public fn recordKeysAndBundle() -> Bool effects() {
                val k1 = KeyPair(1, "alpha");
                val k2 = KeyPair(1, "alpha");
                val m = Map.of(k1, 2.5);
                val hit = match (m.get(k2)) {
                    case Some(v) => { v == 2.5 },
                    case None() => { false }
                };
                val b1 = ConfigBundle(Map.of("p", 80), listOf("http"));
                val b2 = ConfigBundle(Map.of("p", 80), listOf("http"));
                return hit && (b1 == b2);
            }
            """;

        Path yameFile = writeFile("Ac3Map.yame", source);

        // Verify Valhalla value flags for ConfigBundle containing Map<String, Int>
        Path valhallaOut = tempDir.resolve("ac3-valhalla-out");
        CliRun valhallaBuild = runYamecSubprocess(
            Map.of("YAME_SKIP_JDK_CHECK", "true"),
            Set.of("YAME_RUNTIME_CLASS_VERSION"),
            "build", "--format=json", "--target=valhalla", "--out=" + valhallaOut, yameFile.toString()
        );
        assertEquals(ExitCode.SUCCESS, valhallaBuild.exitCode,
            "Valhalla build with Map<String, Int> record must succeed: " + valhallaBuild.stdout + "\n" + valhallaBuild.stderr);

        Path outDir = tempDir.resolve("ac3-map-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-3 Map build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals(List.of(true, true, true, true, true, true),
                invokeFn(loader, "oracle.step2.ac3.map.emptyMapCheck$Fn", new Class<?>[]{}));

            assertEquals(List.of(true, true, true, true, true, true, true, false),
                invokeFn(loader, "oracle.step2.ac3.map.immutabilityAndEquality$Fn", new Class<?>[]{}));

            assertEquals(List.of("FIRST,SECOND,THIRD", "10,20,30", "first;second;third;"),
                invokeFn(loader, "oracle.step2.ac3.map.deterministicKeysAndValues$Fn", new Class<?>[]{}));

            assertEquals(Boolean.TRUE,
                invokeFn(loader, "oracle.step2.ac3.map.recordKeysAndBundle$Fn", new Class<?>[]{}));
        }
    }

    @Test
    @DisplayName("[AC-3] Enforce MapRuntime null key/value rejection & unmodifiability and reject invalid Map operations (YAME-TYPE-014/YAME-TYPE-025)")
    void ac3_mapNullRejectionUnmodifiabilityAndTypeErrors() throws Exception {
        String validMapFn = """
            package oracle.step2.ac3.rt;

            public fn makeSample() -> Map<String, Int> effects() {
                return Map.of("k", 1);
            }

            public fn lookupKey(m: Map<String, Int>, k: String) -> Option<Int> effects() {
                return m.get(k);
            }
            """;
        Path rtFile = writeFile("Ac3Rt.yame", validMapFn);
        Path outDir = tempDir.resolve("ac3-rt-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, rtFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-3 runtime test build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            Object rawMap = invokeFn(loader, "oracle.step2.ac3.rt.makeSample$Fn", new Class<?>[]{});
            assertInstanceOf(Map.class, rawMap);
            Map<?, ?> javaMap = (Map<?, ?>) rawMap;
            assertThrows(UnsupportedOperationException.class, javaMap::clear,
                "YAME Map runtime representation must be unmodifiable");

            // Null key lookup from Java boundary must reject null (not return null or None)
            InvocationTargetException lookupNullEx = assertThrows(InvocationTargetException.class, () ->
                invokeFn(loader, "oracle.step2.ac3.rt.lookupKey$Fn", new Class<?>[]{Map.class, String.class}, rawMap, null));
            assertTrue(
                lookupNullEx.getCause() instanceof NullPointerException
                    || lookupNullEx.getCause() instanceof IllegalArgumentException,
                "Map lookup with null key must fail fast, got: " + lookupNullEx.getCause()
            );

            // Inspect MapRuntime null rejection via reflection (no compile-time import)
            Class<?> mapRuntime = Class.forName("yame.runtime.MapRuntime", true, loader);
            Method putMethod = mapRuntime.getMethod("put", Map.class, Object.class, Object.class);
            InvocationTargetException nullKeyEx = assertThrows(InvocationTargetException.class, () ->
                putMethod.invoke(null, rawMap, null, 2));
            assertTrue(nullKeyEx.getCause() instanceof NullPointerException || nullKeyEx.getCause() instanceof IllegalArgumentException);

            InvocationTargetException nullValEx = assertThrows(InvocationTargetException.class, () ->
                putMethod.invoke(null, rawMap, "k2", null));
            assertTrue(nullValEx.getCause() instanceof NullPointerException || nullValEx.getCause() instanceof IllegalArgumentException);
        }

        // Negative: unknown method on Map -> YAME-TYPE-025
        String unknownMapMethod = """
            package oracle.step2.ac3.unk;
            public fn bad(m: Map<String, Int>) -> Int effects() {
                return m.clear();
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac3_unk_map.yame", unknownMapMethod), "YAME-TYPE-025");

        // Negative: wrong argument types / arity on Map methods -> YAME-TYPE-014
        String[] badMapArgCases = {
            "package oracle.step2.ac3.bad1;\npublic fn bad(m: Map<String, Int>) -> Option<Int> effects() { return m.get(123); }\n",
            "package oracle.step2.ac3.bad2;\npublic fn bad(m: Map<String, Int>) -> Map<String, Int> effects() { return m.put(\"k\", \"bad\"); }\n",
            "package oracle.step2.ac3.bad3;\npublic fn bad(m: Map<String, Int>) -> Map<String, Int> effects() { return m.remove(123); }\n",
            "package oracle.step2.ac3.bad4;\npublic fn bad(m: Map<String, Int>) -> Bool effects() { return m.containsKey(123); }\n",
            "package oracle.step2.ac3.bad5;\npublic fn bad() -> Map<String, Int> effects() { return Map.of(\"onlyKey\"); }\n",
            "package oracle.step2.ac3.bad6;\npublic fn bad() -> Map<String, Int> effects() { return Map.of(\"a\", 1, 2, 3); }\n"
        };
        for (int i = 0; i < badMapArgCases.length; i++) {
            assertCheckInvalidWithDiagnostic(
                writeFile("ac3_bad_arg_" + i + ".yame", badMapArgCases[i]),
                "YAME-TYPE-014"
            );
        }
    }

    // =========================================================================
    // [AC-4] DERIVE-JSON-01: @derive(JsonCodec), @boundary_schema extensions,
    //        Java record-style field() accessors, YAME-DERIVE-001 / YAME-SCHEMA-001
    // =========================================================================

    @Test
    @DisplayName("[AC-4] Execute @derive(JsonCodec) toJson/fromJson/decodeJsonMap on record & enum ({$tag}) with List, Map<String,V>, Option, Float/Double, Secret(****), and record field() accessors")
    void ac4_deriveJsonCodecRecordAndEnumRoundTripAndAccessors() throws Exception {
        String source = """
            package oracle.step2.ac4.json;

            public type AliasLabel = String;
            public type AliasScores = List<Double>;
            public type AliasMeta = Map<String, Int>;

            public record PlainPoint(x: Int, y: Double);
            public enum PlainTag {
                Named(label: String),
                Blank()
            }

            @derive(JsonCodec)
            public record Profile(
                name: AliasLabel,
                age: Int,
                score: Float,
                ratio: Double,
                active: Bool,
                tags: List<String>,
                attrs: AliasMeta,
                note: Option<String>,
                apiKey: Secret<String>
            );

            @derive(JsonCodec)
            public enum WorkflowEvent {
                Created(id: Long, scores: AliasScores, meta: Map<String, String>),
                Deleted(reason: Option<String>),
                Idle()
            }

            @derive(JsonCodec)
            public record Envelope(profile: Profile, events: List<WorkflowEvent>);

            public fn encodeProfile(p: Profile) -> String effects() {
                return p.toJson();
            }

            public fn decodeProfile(raw: String) -> Result<Profile, String> effects() {
                return Profile.fromJson(raw);
            }

            public fn parseAndReadName(raw: String) -> Result<String, String> effects() {
                val p = Profile.fromJson(raw)?;
                return Ok(p.name);
            }

            public fn encodeEvent(e: WorkflowEvent) -> String effects() {
                return e.toJson();
            }

            public fn decodeEvent(raw: String) -> Result<WorkflowEvent, String> effects() {
                return WorkflowEvent.fromJson(raw);
            }

            public fn encodeEnvelope(env: Envelope) -> String effects() {
                return env.toJson();
            }

            public fn decodeEnvelope(raw: String) -> Result<Envelope, String> effects() {
                return Envelope.fromJson(raw);
            }

            public fn makePlainPoint(x: Int, y: Double) -> PlainPoint effects() {
                return PlainPoint(x, y);
            }

            public fn makePlainNamed(label: String) -> PlainTag effects() {
                return PlainTag.Named(label);
            }
            """;

        Path yameFile = writeFile("Ac4JsonCodec.yame", source);

        // Verify Valhalla value flags for @derive(JsonCodec) record & enum
        Path valhallaOut = tempDir.resolve("ac4-valhalla-out");
        CliRun valhallaBuild = runYamecSubprocess(
            Map.of("YAME_SKIP_JDK_CHECK", "true"),
            Set.of("YAME_RUNTIME_CLASS_VERSION"),
            "build", "--format=json", "--target=valhalla", "--out=" + valhallaOut, yameFile.toString()
        );
        assertEquals(ExitCode.SUCCESS, valhallaBuild.exitCode,
            "Valhalla build for @derive(JsonCodec) types must succeed: " + valhallaBuild.stdout + "\n" + valhallaBuild.stderr);

        Path outDir = tempDir.resolve("ac4-json-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-4 @derive(JsonCodec) build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            // 1. Java record-compatible field() accessors on plain & @derive record/enum variants
            Object pt = invokeFn(loader, "oracle.step2.ac4.json.makePlainPoint$Fn",
                new Class<?>[]{int.class, double.class}, 7, 3.5);
            Method ptX = pt.getClass().getMethod("x");
            Method ptY = pt.getClass().getMethod("y");
            assertTrue(Modifier.isPublic(ptX.getModifiers()) && Modifier.isPublic(ptY.getModifiers()));
            assertEquals(7, ptX.invoke(pt));
            assertEquals(3.5, (Double) ptY.invoke(pt), 1e-9);

            Object tag = invokeFn(loader, "oracle.step2.ac4.json.makePlainNamed$Fn",
                new Class<?>[]{String.class}, "v1");
            Method tagLabel = tag.getClass().getMethod("label");
            assertTrue(Modifier.isPublic(tagLabel.getModifiers()));
            assertEquals("v1", tagLabel.invoke(tag));

            // 2. Profile.fromJson -> Result<Profile, String> (Map.Entry "Ok" / "Err"), ? propagation, Secret masking
            String secretValue = "ultra-secret-token-xyz-999";
            String profileJson = String.format(
                Locale.ROOT,
                "{\"name\":\"Alice \\\"A\\\"\\nLine2\",\"age\":31,\"score\":1.5,\"ratio\":2.25,"
                    + "\"active\":true,\"tags\":[\"admin\",\"dev\"],\"attrs\":{\"k1\":10,\"k2\":20},"
                    + "\"note\":\"vip\",\"apiKey\":\"%s\"}",
                secretValue
            );

            Object decodedEntry = invokeFn(loader, "oracle.step2.ac4.json.decodeProfile$Fn",
                new Class<?>[]{String.class}, profileJson);
            assertInstanceOf(Map.Entry.class, decodedEntry,
                "fromJson must return AbstractMap$SimpleImmutableEntry(\"Ok\"/\"Err\", ...)");
            Object profileObj = unwrapOkOrFail(decodedEntry);
            assertEquals("Alice \"A\"\nLine2", profileObj.getClass().getMethod("name").invoke(profileObj));
            assertEquals(31, profileObj.getClass().getMethod("age").invoke(profileObj));
            assertEquals(1.5f, (Float) profileObj.getClass().getMethod("score").invoke(profileObj), 1e-5f);
            assertEquals(2.25, (Double) profileObj.getClass().getMethod("ratio").invoke(profileObj), 1e-9);
            assertEquals(Boolean.TRUE, profileObj.getClass().getMethod("active").invoke(profileObj));
            assertEquals(List.of("admin", "dev"), profileObj.getClass().getMethod("tags").invoke(profileObj));
            assertEquals(Map.of("k1", 10, "k2", 20), profileObj.getClass().getMethod("attrs").invoke(profileObj));
            assertEquals("vip", unwrapSomeOrFail(profileObj.getClass().getMethod("note").invoke(profileObj)));

            // Verify postfix ? propagation on Profile.fromJson in YAME
            Object propOk = invokeFn(loader, "oracle.step2.ac4.json.parseAndReadName$Fn",
                new Class<?>[]{String.class}, profileJson);
            assertEquals("Alice \"A\"\nLine2", unwrapOkOrFail(propOk));

            // Verify toJson() masks Secret<String> as "Secret(****)" and preserves public fields
            String reserializedProfile = (String) invokeFn(loader, "oracle.step2.ac4.json.encodeProfile$Fn",
                new Class<?>[]{loader.loadClass("oracle.step2.ac4.json.Profile")}, profileObj);
            assertFalse(reserializedProfile.contains(secretValue),
                "toJson() must NEVER expose Secret<T> raw value: " + reserializedProfile);
            Map<String, Object> parsedProfileMap = parseJsonObject(reserializedProfile);
            assertEquals("Secret(****)", parsedProfileMap.get("apiKey"),
                "Secret<T> must serialize as Secret(****): " + reserializedProfile);
            assertEquals("Alice \"A\"\nLine2", parsedProfileMap.get("name"));
            assertEquals(31L, ((Number) parsedProfileMap.get("age")).longValue());
            assertEquals(Boolean.TRUE, parsedProfileMap.get("active"));
            assertEquals(List.of("admin", "dev"), parsedProfileMap.get("tags"));

            // Verify Option<T>: explicit null AND omitted field both decode to None()
            String nullOptJson = String.format(
                Locale.ROOT,
                "{\"name\":\"Bob\",\"age\":20,\"score\":1.0,\"ratio\":2.0,"
                    + "\"active\":false,\"tags\":[],\"attrs\":{},\"note\":null,\"apiKey\":\"%s\"}",
                secretValue
            );
            Object nullOptProfile = unwrapOkOrFail(invokeFn(loader, "oracle.step2.ac4.json.decodeProfile$Fn",
                new Class<?>[]{String.class}, nullOptJson));
            assertTrue(isOptionNone(nullOptProfile.getClass().getMethod("note").invoke(nullOptProfile)),
                "JSON null for Option<T> must decode to None()");

            String omittedOptJson = String.format(
                Locale.ROOT,
                "{\"name\":\"Carol\",\"age\":25,\"score\":1.0,\"ratio\":2.0,"
                    + "\"active\":true,\"tags\":[],\"attrs\":{},\"apiKey\":\"%s\"}",
                secretValue
            );
            Object omittedOptProfile = unwrapOkOrFail(invokeFn(loader, "oracle.step2.ac4.json.decodeProfile$Fn",
                new Class<?>[]{String.class}, omittedOptJson));
            assertTrue(isOptionNone(omittedOptProfile.getClass().getMethod("note").invoke(omittedOptProfile)),
                "Omitted Option<T> JSON field must decode to None()");

            // Verify decodeJsonMap(Map<String, Object>) exists and works on record & enum
            Class<?> profileCls = loader.loadClass("oracle.step2.ac4.json.Profile");
            Method decodeMapRec = profileCls.getMethod("decodeJsonMap", Map.class);
            assertNotNull(decodeMapRec);
            Map<String, Object> rawProfileMap = new LinkedHashMap<>();
            rawProfileMap.put("name", "MapDecode");
            rawProfileMap.put("age", 40);
            rawProfileMap.put("score", 2.5);
            rawProfileMap.put("ratio", 4.5);
            rawProfileMap.put("active", Boolean.TRUE);
            rawProfileMap.put("tags", List.of("t1"));
            rawProfileMap.put("attrs", Map.of("a", 1));
            rawProfileMap.put("apiKey", secretValue);
            Object mapDecodedProfile = unwrapMapDecodeResult(decodeMapRec.invoke(null, rawProfileMap));
            assertEquals("MapDecode", mapDecodedProfile.getClass().getMethod("name").invoke(mapDecodedProfile));

            // 3. Enum @derive(JsonCodec): {"$tag":"VariantName", ...}
            String createdJson = "{\"$tag\":\"Created\",\"id\":9000000000,\"scores\":[1.25,2.5],\"meta\":{\"env\":\"prod\"}}";
            Object createdEvt = unwrapOkOrFail(invokeFn(loader, "oracle.step2.ac4.json.decodeEvent$Fn",
                new Class<?>[]{String.class}, createdJson));
            assertEquals(9000000000L, createdEvt.getClass().getMethod("id").invoke(createdEvt));
            assertEquals(List.of(1.25, 2.5), createdEvt.getClass().getMethod("scores").invoke(createdEvt));
            assertEquals(Map.of("env", "prod"), createdEvt.getClass().getMethod("meta").invoke(createdEvt));

            Class<?> eventCls = loader.loadClass("oracle.step2.ac4.json.WorkflowEvent");
            Method decodeMapEnum = eventCls.getMethod("decodeJsonMap", Map.class);
            assertNotNull(decodeMapEnum);
            Object mapDecodedIdle = unwrapMapDecodeResult(decodeMapEnum.invoke(null, Map.of("$tag", "Idle")));
            assertTrue(mapDecodedIdle.getClass().getSimpleName().endsWith("Idle"),
                "decodeJsonMap on enum should decode Idle variant, got: " + mapDecodedIdle);
            String createdReserialized = (String) invokeFn(loader, "oracle.step2.ac4.json.encodeEvent$Fn",
                new Class<?>[]{eventCls}, createdEvt);
            Map<String, Object> createdMap = parseJsonObject(createdReserialized);
            assertEquals("Created", createdMap.get("$tag"));
            assertEquals(9000000000L, ((Number) createdMap.get("id")).longValue());

            String idleJson = "{\"$tag\":\"Idle\"}";
            Object idleEvt = unwrapOkOrFail(invokeFn(loader, "oracle.step2.ac4.json.decodeEvent$Fn",
                new Class<?>[]{String.class}, idleJson));
            String idleReserialized = (String) invokeFn(loader, "oracle.step2.ac4.json.encodeEvent$Fn",
                new Class<?>[]{eventCls}, idleEvt);
            assertEquals("Idle", parseJsonObject(idleReserialized).get("$tag"));

            // Nested record + List<Enum> round-trip
            String envJson = "{\"profile\":" + profileJson + ",\"events\":[" + createdJson + "," + idleJson + "]}";
            Object envObj = unwrapOkOrFail(invokeFn(loader, "oracle.step2.ac4.json.decodeEnvelope$Fn",
                new Class<?>[]{String.class}, envJson));
            String envReserialized = (String) invokeFn(loader, "oracle.step2.ac4.json.encodeEnvelope$Fn",
                new Class<?>[]{loader.loadClass("oracle.step2.ac4.json.Envelope")}, envObj);
            assertFalse(envReserialized.contains(secretValue));
            assertTrue(envReserialized.contains("Secret(****)"));

            // 4. Malformed JSON / wrong field type / missing required field / unknown $tag -> Result.Err(String)
            String[] badJsonInputs = {
                "{not-valid-json",
                "{\"name\":\"A\"}",
                "{\"name\":\"A\",\"age\":\"notInt\",\"score\":1.0,\"ratio\":2.0,\"active\":true,\"tags\":[],\"attrs\":{},\"apiKey\":\"s\"}"
            };
            for (String bad : badJsonInputs) {
                Object errEntry = invokeFn(loader, "oracle.step2.ac4.json.decodeProfile$Fn",
                    new Class<?>[]{String.class}, bad);
                assertInstanceOf(Map.Entry.class, errEntry);
                Object errMsg = unwrapErrOrFail(errEntry);
                assertInstanceOf(String.class, errMsg);
                assertFalse(((String) errMsg).isBlank());
            }

            for (String badEvt : List.of("{\"$tag\":\"UnknownTag\"}", "{}")) {
                Object errEntry = invokeFn(loader, "oracle.step2.ac4.json.decodeEvent$Fn",
                    new Class<?>[]{String.class}, badEvt);
                assertInstanceOf(Map.Entry.class, errEntry);
                Object errMsg = unwrapErrOrFail(errEntry);
                assertInstanceOf(String.class, errMsg);
            }
        }
    }

    @Test
    @DisplayName("[AC-4] Extend @boundary_schema for Enum/List/Map/Option/Float/Double/Secret preserving $Ok/$Err compatibility, and reject invalid @derive / cycles / capabilities (YAME-DERIVE-001, YAME-SCHEMA-001)")
    void ac4_boundarySchemaExtensionsBackwardCompatAndDeriveDiagnostics() throws Exception {
        // 1. @boundary_schema on Enum + Record with Float, Double, List, Map<String, V>, Option<T>, Secret<T>
        String schemaSrc = """
            package oracle.step2.ac4.schema;

            @boundary_schema
            public enum AlertPayload {
                Metric(name: String, value: Double, weight: Float, tags: List<String>, attrs: Map<String, Int>, note: Option<String>, token: Secret<String>),
                Heartbeat()
            }
            """;
        Path schemaFile = writeFile("Ac4SchemaEnum.yame", schemaSrc);
        Path schemaOut = tempDir.resolve("ac4-schema-out");
        CliRun schemaBuild = runCli("build", "--format=json", "--target=java25", "--out=" + schemaOut, schemaFile.toString());
        assertEquals(ExitCode.SUCCESS, schemaBuild.exitCode,
            "@boundary_schema enum build must succeed: " + schemaBuild.stdout + "\n" + schemaBuild.stderr);

        List<Path> schemaPaths = extractOutputPaths(parseJsonObject(schemaBuild.stdout));
        try (URLClassLoader loader = new URLClassLoader(new URL[]{schemaOut.toUri().toURL()}, getClass().getClassLoader())) {
            Class<?> alertCls = loader.loadClass("oracle.step2.ac4.schema.AlertPayload");
            List<Class<?>> pkgClasses = new ArrayList<>();
            for (Path p : schemaPaths) {
                ClassModel cm = ClassFile.of().parse(Files.readAllBytes(p));
                String cn = cm.thisClass().asInternalName().replace('/', '.');
                if (cn.startsWith("oracle.step2.ac4.schema.")) {
                    pkgClasses.add(loader.loadClass(cn));
                }
            }
            Method jsonDecode = findStaticMethod(pkgClasses, String.class, "json", "decode", "fromjson");
            Method jsonEncode = findSerializeMethod(pkgClasses, alertCls, String.class, "json", "encode", "tojson");
            assertNotNull(jsonDecode, "@boundary_schema enum must emit JSON decode method");
            assertNotNull(jsonEncode, "@boundary_schema enum must emit JSON encode method");

            String secretVal = "boundary-enum-secret-777";
            String metricJson = String.format(
                Locale.ROOT,
                "{\"$tag\":\"Metric\",\"name\":\"cpu\",\"value\":95.5,\"weight\":0.75,"
                    + "\"tags\":[\"prod\"],\"attrs\":{\"core\":4},\"note\":null,\"token\":\"%s\"}",
                secretVal
            );
            Object decodedOk = jsonDecode.invoke(null, metricJson);
            Object metricObj = unwrapOkOrFail(decodedOk);
            String encoded = (String) (jsonEncode.getParameterCount() == 0
                ? jsonEncode.invoke(metricObj)
                : jsonEncode.invoke(null, metricObj));
            assertTrue(encoded.contains("Secret(****)"),
                "@boundary_schema enum must mask Secret(****): " + encoded);
            assertFalse(encoded.contains(secretVal),
                "@boundary_schema enum must not leak secret: " + encoded);
            assertEquals("Metric", parseJsonObject(encoded).get("$tag"));
        }

        // 2. YAME-DERIVE-001: invalid target, invalid arg, non-String Map key (direct & alias)
        String deriveOnFn = """
            package oracle.step2.ac4.der1;
            @derive(JsonCodec)
            public fn bad() -> Int effects() { return 1; }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac4_der_fn.yame", deriveOnFn), "YAME-DERIVE-001");

        String deriveBadTrait = """
            package oracle.step2.ac4.der2;
            @derive(NotACodec)
            public record Bad(x: Int);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac4_der_trait.yame", deriveBadTrait), "YAME-DERIVE-001");

        String deriveNonStrMapRec = """
            package oracle.step2.ac4.der3;
            @derive(JsonCodec)
            public record BadMapRec(m: Map<Int, String>);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac4_der_maprec.yame", deriveNonStrMapRec), "YAME-DERIVE-001");

        String deriveNonStrMapEnum = """
            package oracle.step2.ac4.der4;
            @derive(JsonCodec)
            public enum BadMapEnum {
                Item(m: Map<Long, String>),
                Empty()
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac4_der_mapenum.yame", deriveNonStrMapEnum), "YAME-DERIVE-001");

        String deriveNonStrMapAlias = """
            package oracle.step2.ac4.der5;
            public type IntKeyMap = Map<Int, String>;
            @derive(JsonCodec)
            public record BadAliasMap(m: IntKeyMap);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac4_der_aliasmap.yame", deriveNonStrMapAlias), "YAME-DERIVE-001");

        // 3. YAME-SCHEMA-001: non-serializable fields (capability, fn) and cycles
        String schemaCapField = """
            package oracle.step2.ac4.sch1;
            @derive(JsonCodec)
            public record BadCap(db: read DbRead, name: String);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac4_sch_cap.yame", schemaCapField), "YAME-SCHEMA-001");

        String schemaFnField = """
            package oracle.step2.ac4.sch2;
            @derive(JsonCodec)
            public record BadFn(cb: (Int) -> Int);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac4_sch_fn.yame", schemaFnField), "YAME-SCHEMA-001");

        String schemaSelfCycleRec = """
            package oracle.step2.ac4.sch3;
            @derive(JsonCodec)
            public record Node(v: Int, next: Option<Node>);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac4_sch_selfrec.yame", schemaSelfCycleRec), "YAME-SCHEMA-001");

        String schemaMutualCycle = """
            package oracle.step2.ac4.sch4;
            @derive(JsonCodec)
            public record NodeA(b: NodeB);
            @derive(JsonCodec)
            public record NodeB(a: NodeA);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac4_sch_mutual.yame", schemaMutualCycle), "YAME-SCHEMA-001");

        String schemaCycleEnum = """
            package oracle.step2.ac4.sch5;
            @derive(JsonCodec)
            public enum Tree {
                Leaf(v: Int),
                Branch(left: Tree, right: Tree)
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac4_sch_enumcycle.yame", schemaCycleEnum), "YAME-SCHEMA-001");

        String boundaryCycleRec = """
            package oracle.step2.ac4.sch6;
            @boundary_schema
            public record Loop(self: Option<Loop>);
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac4_sch_bcycle.yame", boundaryCycleRec), "YAME-SCHEMA-001");
    }

    // =========================================================================
    // [AC-5] GRADLE-01: gradle-plugin/ project structure, maven-publish
    //        (yame-compiler, yame-runtime, yame-gradle-plugin), & dev.yame integration
    // =========================================================================

    @Test
    @DisplayName("[AC-5] Verify gradle-plugin/ project structure, mavenLocal publications (yame-compiler, yame-runtime, yame-gradle-plugin), and mixed Java+YAME build via dev.yame plugin")
    void ac5_gradlePluginStructureMavenLocalPublicationAndMixedJavaYameBuild() throws Exception {
        Path repoRoot = findRepoRoot();
        Path gradlePluginDir = repoRoot.resolve("gradle-plugin");
        assertTrue(Files.isDirectory(gradlePluginDir),
            "gradle-plugin/ directory must exist at repository root: " + gradlePluginDir);
        assertTrue(Files.exists(gradlePluginDir.resolve("build.gradle.kts"))
                || Files.exists(gradlePluginDir.resolve("build.gradle")),
            "gradle-plugin/ must have a Gradle build script");

        String settingsText = Files.readString(repoRoot.resolve("settings.gradle.kts"), StandardCharsets.UTF_8);
        assertTrue(settingsText.contains("gradle-plugin") && settingsText.contains("isDirectory"),
            "settings.gradle.kts must conditionally include gradle-plugin so Dockerfile remains untouched");

        String compilerGradleText = Files.readString(repoRoot.resolve("compiler/build.gradle.kts"), StandardCharsets.UTF_8);
        assertTrue(compilerGradleText.contains("maven-publish"),
            "compiler/build.gradle.kts must apply maven-publish");
        assertTrue(compilerGradleText.contains("runtimeJar") && compilerGradleText.contains("yame-runtime"),
            "compiler/build.gradle.kts must define runtimeJar / yame-runtime publication");

        // Publish to an isolated temporary maven repository to keep test clean and deterministic
        Path tempM2 = tempDir.resolve("m2-repo");
        Files.createDirectories(tempM2);

        String gradlew = repoRoot.resolve("gradlew").toString();
        String m2Prop = "-Dmaven.repo.local=" + tempM2.toAbsolutePath();

        CliRun publishRun = runGradleCommand(
            repoRoot,
            Map.of(),
            gradlew, "--no-daemon", m2Prop,
            ":compiler:publishToMavenLocal", ":gradle-plugin:publishToMavenLocal"
        );
        assertEquals(0, publishRun.exitCode,
            "publishToMavenLocal must succeed for :compiler and :gradle-plugin:\n"
                + publishRun.stdout + "\n" + publishRun.stderr);

        // Verify published Maven coordinates & artifacts
        Path yameGroup = tempM2.resolve("dev/yame");
        String compilerVer = findSingleVersionDir(yameGroup.resolve("yame-compiler"));
        String runtimeVer = findSingleVersionDir(yameGroup.resolve("yame-runtime"));
        String pluginVer = findSingleVersionDir(yameGroup.resolve("yame-gradle-plugin"));
        String markerVer = findSingleVersionDir(yameGroup.resolve("dev.yame.gradle.plugin"));

        Path compilerJar = yameGroup.resolve("yame-compiler").resolve(compilerVer).resolve("yame-compiler-" + compilerVer + ".jar");
        Path runtimeJar = yameGroup.resolve("yame-runtime").resolve(runtimeVer).resolve("yame-runtime-" + runtimeVer + ".jar");
        Path pluginJar = yameGroup.resolve("yame-gradle-plugin").resolve(pluginVer).resolve("yame-gradle-plugin-" + pluginVer + ".jar");
        Path markerPom = yameGroup.resolve("dev.yame.gradle.plugin").resolve(markerVer).resolve("dev.yame.gradle.plugin-" + markerVer + ".pom");

        assertTrue(Files.exists(compilerJar), "Missing yame-compiler JAR: " + compilerJar);
        assertTrue(Files.exists(runtimeJar), "Missing yame-runtime JAR: " + runtimeJar);
        assertTrue(Files.exists(pluginJar), "Missing yame-gradle-plugin JAR: " + pluginJar);
        assertTrue(Files.exists(markerPom), "Missing Gradle plugin marker POM for dev.yame: " + markerPom);

        // Inspect yame-runtime JAR contents (runtime classes only, no compiler Main)
        Set<String> runtimeEntries = listJarEntries(runtimeJar);
        assertTrue(runtimeEntries.contains("yame/runtime/StringRuntime.class"),
            "yame-runtime JAR must contain yame/runtime/StringRuntime.class: " + runtimeEntries);
        assertTrue(runtimeEntries.contains("yame/runtime/MapRuntime.class"),
            "yame-runtime JAR must contain yame/runtime/MapRuntime.class: " + runtimeEntries);
        assertTrue(runtimeEntries.contains("yame/runtime/BoundaryCodec.class"),
            "yame-runtime JAR must contain yame/runtime/BoundaryCodec.class: " + runtimeEntries);
        assertFalse(runtimeEntries.contains("yame/cli/Main.class"),
            "yame-runtime JAR must NOT bundle compiler CLI classes");

        // Inspect yame-gradle-plugin JAR bytecode compatibility (Java 21 Gradle daemon compatible: major <= 65)
        try (JarFile jf = new JarFile(pluginJar.toFile())) {
            int pluginClassCount = 0;
            Enumeration<JarEntry> en = jf.entries();
            while (en.hasMoreElements()) {
                JarEntry je = en.nextElement();
                if (je.getName().endsWith(".class")) {
                    pluginClassCount++;
                    byte[] bytes = jf.getInputStream(je).readAllBytes();
                    ClassModel cm = ClassFile.of().parse(bytes);
                    assertTrue(cm.majorVersion() <= JAVA_21_MAJOR,
                        "yame-gradle-plugin class " + je.getName() + " must be Java 21 compatible (major <= 65), got " + cm.majorVersion());
                }
            }
            assertTrue(pluginClassCount > 0, "yame-gradle-plugin JAR must contain compiled plugin classes");
        }

        // Mixed Java + YAME multi-project Gradle build using dev.yame plugin (target=java25)
        Path mixedRoot = tempDir.resolve("mixed-gradle-app");
        writeRelFile(mixedRoot, "settings.gradle", String.format(
            Locale.ROOT,
            """
            pluginManagement {
                repositories {
                    mavenLocal()
                }
            }
            rootProject.name = 'mixed-gradle-app'
            include('javalib', 'app')
            """
        ));
        writeRelFile(mixedRoot, "javalib/build.gradle", """
            plugins {
                id 'java'
            }
            """);
        writeRelFile(mixedRoot, "javalib/src/main/java/javalib/HostMath.java", """
            package javalib;
            public final class HostMath {
                private HostMath() {}
                public static double addDoubles(double a, double b) {
                    return a + b;
                }
            }
            """);

        writeRelFile(mixedRoot, "app/build.gradle", String.format(
            Locale.ROOT,
            """
            plugins {
                id 'java'
                id 'dev.yame' version '%s'
            }
            repositories {
                mavenLocal()
            }
            dependencies {
                implementation project(':javalib')
            }
            yame {
                target = 'java25'
            }
            tasks.register('verifyMixedApp', JavaExec) {
                dependsOn classes
                classpath = sourceSets.main.runtimeClasspath
                mainClass = 'demo.AppMain'
            }
            """,
            pluginVer
        ));
        writeRelFile(mixedRoot, "app/src/main/yame/demo/Greeter.yame", """
            package demo;

            @java_adapter("javalib.HostMath.addDoubles")
            public extern fn hostAdd(a: Double, b: Double) -> Double effects(Clock);

            @derive(JsonCodec)
            public record CalcDto(label: String, total: Double, counts: Map<String, Int>);

            public fn computeDto(rawLabel: String, a: Double, b: Double) -> CalcDto effects(Clock) {
                val sum = hostAdd(a, b);
                val counts = Map.of("parts", rawLabel.split(",").length());
                return CalcDto(rawLabel.trim().toUpperCase(), sum, counts);
            }
            """);
        writeRelFile(mixedRoot, "app/src/main/java/demo/AppMain.java", """
            package demo;
            import java.util.Map;
            public final class AppMain {
                public static void main(String[] args) throws Exception {
                    CalcDto dto = computeDto$Fn.invoke(" x,y ", 1.5, 2.5);
                    if (!"X,Y".equals(dto.label()) || Math.abs(dto.total() - 4.0) > 1e-9 || !Integer.valueOf(2).equals(dto.counts().get("parts"))) {
                        throw new AssertionError("Unexpected CalcDto field values: " + dto);
                    }
                    String json = dto.toJson();
                    Map.Entry<String, ?> decoded = CalcDto.fromJson(json);
                    if (!"Ok".equals(decoded.getKey())) {
                        throw new AssertionError("Expected Ok from CalcDto.fromJson, got: " + decoded);
                    }
                    System.out.println("MIXED_GRADLE_OK:" + json);
                }
            }
            """);

        CliRun mixedRun = runGradleCommand(
            mixedRoot,
            Map.of(),
            gradlew, "-p", mixedRoot.toAbsolutePath().toString(),
            "--no-daemon", "--offline", m2Prop,
            ":app:yameCheck", ":app:compileYame", ":app:verifyMixedApp"
        );
        assertEquals(0, mixedRun.exitCode,
            "Mixed Java+YAME Gradle build with dev.yame plugin must succeed:\n"
                + mixedRun.stdout + "\n" + mixedRun.stderr);
        assertTrue(mixedRun.stdout.contains("MIXED_GRADLE_OK:"),
            "Expected MIXED_GRADLE_OK output from mixed Java+YAME execution:\n" + mixedRun.stdout);

        List<Path> calcClasses;
        try (var walk = Files.walk(mixedRoot.resolve("app/build"))) {
            calcClasses = walk.filter(p -> p.getFileName().toString().equals("CalcDto.class")).toList();
        }
        assertFalse(calcClasses.isEmpty(), "compileYame must emit CalcDto.class under app/build/");
        ClassHeader calcHeader = parseClassHeader(Files.readAllBytes(calcClasses.get(0)));
        assertEquals(JAVA_25_MAJOR, calcHeader.majorVersion(), "yame.target='java25' must emit major 69");
        assertEquals(0, calcHeader.minorVersion(), "yame.target='java25' must emit minor 0");
        assertNotEquals(0, calcHeader.accessFlags() & ACC_IDENTITY, "yame.target='java25' must emit ACC_IDENTITY");

        // Verify default target = "valhalla" when yame.target is not overridden
        Path valhallaApp = tempDir.resolve("valhalla-default-app");
        writeRelFile(valhallaApp, "settings.gradle", """
            pluginManagement {
                repositories {
                    mavenLocal()
                }
            }
            rootProject.name = 'valhalla-default-app'
            """);
        writeRelFile(valhallaApp, "build.gradle", String.format(
            Locale.ROOT,
            """
            plugins {
                id 'java'
                id 'dev.yame' version '%s'
            }
            repositories {
                mavenLocal()
            }
            """,
            pluginVer
        ));
        writeRelFile(valhallaApp, "src/main/yame/vdefault/Item.yame", """
            package vdefault;
            public record Item(id: Int, weight: Double);
            """);

        CliRun valhallaPluginRun = runGradleCommand(
            valhallaApp,
            Map.of("YAME_SKIP_JDK_CHECK", "true"),
            gradlew, "-p", valhallaApp.toAbsolutePath().toString(),
            "--no-daemon", "--offline", m2Prop,
            "compileYame"
        );
        assertEquals(0, valhallaPluginRun.exitCode,
            "Default target=valhalla compileYame task must succeed:\n"
                + valhallaPluginRun.stdout + "\n" + valhallaPluginRun.stderr);

        List<Path> itemClasses;
        try (var walk = Files.walk(valhallaApp.resolve("build"))) {
            itemClasses = walk.filter(p -> p.getFileName().toString().equals("Item.class")).toList();
        }
        assertFalse(itemClasses.isEmpty(), "compileYame must emit Item.class under build/");
        ClassHeader itemHeader = parseClassHeader(Files.readAllBytes(itemClasses.get(0)));
        assertEquals(PREVIEW_MINOR, itemHeader.minorVersion(),
            "Default yame.target='valhalla' must emit preview minor 65535 on Item.class");
        assertEquals(0, itemHeader.accessFlags() & ACC_IDENTITY,
            "Default yame.target='valhalla' must omit ACC_IDENTITY on Item.class");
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

    private static CliRun runGradleCommand(Path workDir, Map<String, String> envOverrides, String... cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(workDir.toFile());
        pb.environment().putAll(envOverrides);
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
        boolean finished = proc.waitFor(120, java.util.concurrent.TimeUnit.SECONDS);
        if (!finished) {
            proc.destroyForcibly();
            fail("Subprocess timed out after 120s: " + pb.command());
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

    private static Path findRepoRoot() {
        Path cur = Path.of("").toAbsolutePath().normalize();
        while (cur != null) {
            if (Files.exists(cur.resolve("settings.gradle.kts")) && Files.isDirectory(cur.resolve("compiler"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        fail("Unable to locate YAME repository root from " + Path.of("").toAbsolutePath());
        return null;
    }

    private static String findSingleVersionDir(Path artifactDir) throws IOException {
        assertTrue(Files.isDirectory(artifactDir), "Published artifact directory missing: " + artifactDir);
        try (var stream = Files.list(artifactDir)) {
            List<Path> dirs = stream.filter(Files::isDirectory)
                .filter(p -> !p.getFileName().toString().startsWith("."))
                .sorted()
                .toList();
            assertFalse(dirs.isEmpty(), "No version directory published under " + artifactDir);
            return dirs.get(0).getFileName().toString();
        }
    }

    private static Set<String> listJarEntries(Path jarPath) throws IOException {
        Set<String> entries = new HashSet<>();
        try (JarFile jf = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> en = jf.entries();
            while (en.hasMoreElements()) {
                entries.add(en.nextElement().getName());
            }
        }
        return entries;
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

    private static Object unwrapSomeOrFail(Object optObj) throws Exception {
        assertNotNull(optObj, "Option must not be null");
        if (optObj instanceof java.util.Optional<?> opt) {
            assertTrue(opt.isPresent(), "Expected Option.Some(...), got Optional.empty()");
            return opt.get();
        }
        String simpleName = optObj.getClass().getSimpleName();
        if (simpleName.equals("Some") || simpleName.endsWith("$Some")) {
            for (Field f : optObj.getClass().getFields()) {
                return f.get(optObj);
            }
            for (Method m : optObj.getClass().getMethods()) {
                if (m.getParameterCount() == 0 && (m.getName().equals("value") || m.getName().equals("getValue"))) {
                    return m.invoke(optObj);
                }
            }
        }
        fail("Expected Option.Some(...), got: " + optObj);
        return null;
    }

    private static boolean isOptionNone(Object optObj) {
        if (optObj == null) {
            return false;
        }
        if (optObj instanceof java.util.Optional<?> opt) {
            return opt.isEmpty();
        }
        String simpleName = optObj.getClass().getSimpleName();
        return simpleName.equals("None") || simpleName.endsWith("$None");
    }

    private static Method findStaticMethod(List<Class<?>> classes, Class<?> paramType, String... nameHints) {
        for (Class<?> c : classes) {
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers())
                    && m.getParameterCount() == 1
                    && m.getParameterTypes()[0] == paramType) {
                    String lower = m.getName().toLowerCase();
                    for (String hint : nameHints) {
                        if (lower.contains(hint)) {
                            m.setAccessible(true);
                            return m;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static Method findSerializeMethod(
        List<Class<?>> classes,
        Class<?> payloadClass,
        Class<?> returnType,
        String... nameHints
    ) {
        for (Class<?> c : classes) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getReturnType() != returnType) {
                    continue;
                }
                boolean instanceNoArg = !Modifier.isStatic(m.getModifiers())
                    && c == payloadClass && m.getParameterCount() == 0;
                boolean staticOneArg = Modifier.isStatic(m.getModifiers())
                    && m.getParameterCount() == 1 && m.getParameterTypes()[0].isAssignableFrom(payloadClass);
                if (!instanceNoArg && !staticOneArg) {
                    continue;
                }
                String lower = m.getName().toLowerCase();
                for (String hint : nameHints) {
                    if (lower.contains(hint)) {
                        m.setAccessible(true);
                        return m;
                    }
                }
            }
        }
        return null;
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

    private static Object unwrapMapDecodeResult(Object val) throws Exception {
        assertNotNull(val, "decodeJsonMap must not return null");
        if (val instanceof Map.Entry<?, ?> entry) {
            assertEquals("Ok", entry.getKey(), "Expected Ok from decodeJsonMap, got: " + entry);
            return entry.getValue();
        }
        String simpleName = val.getClass().getSimpleName();
        if (simpleName.equals("Ok") || simpleName.endsWith("$Ok")) {
            return unwrapOkOrFail(val);
        }
        if (simpleName.equals("Err") || simpleName.endsWith("$Err")) {
            fail("Expected Ok from decodeJsonMap, got Err: " + unwrapErrOrFail(val));
        }
        return val;
    }

    private record ClassHeader(int minorVersion, int majorVersion, int accessFlags) {}

    private static ClassHeader parseClassHeader(byte[] bytes) throws IOException {
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int magic = dis.readInt();
            assertEquals(0xCAFEBABE, magic, "Invalid classfile magic");
            int minor = dis.readUnsignedShort();
            int major = dis.readUnsignedShort();
            int cpCount = dis.readUnsignedShort();
            for (int i = 1; i < cpCount; i++) {
                int tag = dis.readUnsignedByte();
                switch (tag) {
                    case 1 -> {
                        int len = dis.readUnsignedShort();
                        dis.skipNBytes(len);
                    }
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> dis.skipNBytes(4);
                    case 5, 6 -> {
                        dis.skipNBytes(8);
                        i++;
                    }
                    case 7, 8, 16, 19, 20 -> dis.skipNBytes(2);
                    case 15 -> dis.skipNBytes(3);
                    default -> fail("Unsupported constant pool tag " + tag + " at index " + i);
                }
            }
            int accessFlags = dis.readUnsignedShort();
            return new ClassHeader(minor, major, accessFlags);
        }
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
     * Minimal strict RFC 8259 JSON parser for black-box CLI stdout and JsonCodec verification.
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
