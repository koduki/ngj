package yame;

import yame.cli.ExitCode;
import yame.cli.Main;
import yame.runtime.ListRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit and E2E execution tests for List stdlib extensions:
 * append, concat, reverse (receiver + static) and List.filter / xs.filter codegen.
 */
public class ListStdlibTest {

    private Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        tempDir = Files.createTempDirectory("yame-list-stdlib-test-");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (tempDir != null && Files.exists(tempDir)) {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
    }

    // ========== Direct ListRuntime Unit Tests ==========

    @Test
    void listRuntime_immutabilityOrderAndNullSafety() {
        List<Integer> orig = new ArrayList<>(List.of(1, 2, 3));

        List<Integer> appended = ListRuntime.append(orig, 4);
        assertEquals(List.of(1, 2, 3, 4), appended);
        assertEquals(List.of(1, 2, 3), orig, "append must not mutate input");
        assertThrows(UnsupportedOperationException.class, () -> appended.add(5));

        List<Integer> other = new ArrayList<>(List.of(4, 5));
        List<Integer> concatenated = ListRuntime.concat(orig, other);
        assertEquals(List.of(1, 2, 3, 4, 5), concatenated);
        assertEquals(List.of(1, 2, 3), orig, "concat must not mutate first input");
        assertEquals(List.of(4, 5), other, "concat must not mutate second input");
        assertThrows(UnsupportedOperationException.class, () -> concatenated.clear());

        List<Integer> reversed = ListRuntime.reverse(orig);
        assertEquals(List.of(3, 2, 1), reversed);
        assertEquals(List.of(1, 2, 3), orig, "reverse must not mutate input");
        assertThrows(UnsupportedOperationException.class, () -> reversed.add(0));

        assertEquals(List.of(), ListRuntime.reverse(List.of()));
        assertEquals(List.of(42), ListRuntime.reverse(List.of(42)));
        assertEquals(List.of(42), ListRuntime.append(List.of(), 42));
        assertEquals(List.of(1, 2), ListRuntime.concat(List.of(), List.of(1, 2)));
        assertEquals(List.of(1, 2), ListRuntime.concat(List.of(1, 2), List.of()));

        List<Integer> evens = ListRuntime.filter(List.of(1, 2, 3, 4, 5, 6), x -> ((Integer) x) % 2 == 0);
        assertEquals(List.of(2, 4, 6), evens);
        assertThrows(UnsupportedOperationException.class, () -> evens.add(8));
        assertEquals(List.of(), ListRuntime.filter(List.of(), x -> Boolean.TRUE));

        // Null rejection
        assertThrows(NullPointerException.class, () -> ListRuntime.append(null, 1));
        assertThrows(NullPointerException.class, () -> ListRuntime.append(orig, null));
        assertThrows(NullPointerException.class, () -> ListRuntime.concat(null, orig));
        assertThrows(NullPointerException.class, () -> ListRuntime.concat(orig, null));
        assertThrows(NullPointerException.class, () -> ListRuntime.reverse(null));
        assertThrows(NullPointerException.class, () -> ListRuntime.filter(null, x -> Boolean.TRUE));
        assertThrows(NullPointerException.class, () -> ListRuntime.filter(orig, null));

        List<Object> withNull = new ArrayList<>();
        withNull.add(1);
        withNull.add(null);
        assertThrows(NullPointerException.class, () -> ListRuntime.append(withNull, 2));
        assertThrows(NullPointerException.class, () -> ListRuntime.concat(withNull, List.of(2)));
        assertThrows(NullPointerException.class, () -> ListRuntime.concat(List.of(2), withNull));
        assertThrows(NullPointerException.class, () -> ListRuntime.reverse(withNull));
        assertThrows(NullPointerException.class, () -> ListRuntime.filter(withNull, x -> Boolean.TRUE));

        // Non-Boolean predicate return fails fast
        assertThrows(IllegalStateException.class, () -> ListRuntime.filter(List.of(1, 2), x -> "not-a-bool"));
    }

    // ========== E2E Execution: append / concat / reverse ==========

    @Test
    void e2e_appendConcatReverse_primitivesStringsRecordsAndImmutability() throws Exception {
        String source = """
            package test.listops;

            public record Item(id: Int, label: String);

            public type IntList = List<Int>;

            public fn testInts() -> List<Int> effects() {
                val base: List<Int> = listOf(1, 2, 3);
                val a = base.append(4);
                val b = a.concat(listOf(5, 6));
                val c = b.reverse();
                // Verify base was not mutated
                if (base == listOf(1, 2, 3)) {
                    return c;
                }
                return Nil();
            }

            public fn testStaticOps(xs: IntList, ys: List<Int>) -> List<Int> effects() {
                val appended = List.append(xs, 9);
                val combined = List.concat(appended, ys);
                return List.reverse(combined);
            }

            public fn testDoublesAndLongs() -> List<Double> effects() {
                val ds: List<Double> = Nil().append(1.5).append(2.5);
                val more: List<Double> = Nil().concat(listOf(3.5));
                return ds.concat(more).reverse();
            }

            public fn testLongs() -> List<Long> effects() {
                val ls = listOf(10L, 20L).append(30L);
                return ls.reverse();
            }

            public fn testStrings() -> List<String> effects() {
                val s1 = listOf("a", "b");
                val s2 = listOf("c");
                return s1.concat(s2).append("d").reverse();
            }

            public fn testRecordsAndForLoop() -> List<Int> effects() {
                val r1 = Item(1, "one");
                val r2 = Item(2, "two");
                val r3 = Item(3, "three");
                val items = listOf(r1).append(r2).concat(listOf(r3)).reverse();
                return for (it <- items) yield { it.id * 10 };
            }
            """;

        Path yameFile = writeFile("ListOps.yame", source);
        CliRun checkRes = runCli("check", "--format=json", yameFile.toString());
        assertEquals(ExitCode.SUCCESS, checkRes.exitCode, "check failed: " + checkRes.stdout + "\n" + checkRes.stderr);

        Path outDir = tempDir.resolve("listops-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode, "build failed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            Object ints = invokeFn(loader, "test.listops.testInts$Fn", new Class<?>[]{});
            assertEquals(List.of(6, 5, 4, 3, 2, 1), ints);

            Object staticRes = invokeFn(loader, "test.listops.testStaticOps$Fn",
                new Class<?>[]{List.class, List.class}, List.of(1, 2), List.of(10, 20));
            assertEquals(List.of(20, 10, 9, 2, 1), staticRes);

            Object doubles = invokeFn(loader, "test.listops.testDoublesAndLongs$Fn", new Class<?>[]{});
            assertEquals(List.of(3.5, 2.5, 1.5), doubles);

            Object longs = invokeFn(loader, "test.listops.testLongs$Fn", new Class<?>[]{});
            assertEquals(List.of(30L, 20L, 10L), longs);

            Object strings = invokeFn(loader, "test.listops.testStrings$Fn", new Class<?>[]{});
            assertEquals(List.of("d", "c", "b", "a"), strings);

            Object recIds = invokeFn(loader, "test.listops.testRecordsAndForLoop$Fn", new Class<?>[]{});
            assertEquals(List.of(30, 20, 10), recIds);
        }
    }

    // ========== E2E Execution: List.filter & xs.filter ==========

    @Test
    void e2e_listFilterStaticAndReceiver_allTypesClosuresAndFunctionParams() throws Exception {
        String source = """
            package test.listfilter;

            public record Entry(name: String, score: Double, active: Bool);

            public type Score = Double;
            public type IntPred = (Int) -> Bool;

            public fn filterStaticEvens(xs: List<Int>) -> List<Int> effects() {
                val filtered = List.filter(xs, (n: Int) => { n % 2 == 0 });
                return filtered;
            }

            public fn filterReceiverWithCapture(xs: List<Int>, threshold: Int) -> List<Int> effects() {
                return xs.filter((n: Int) => { n > threshold });
            }

            public fn filterDoublesAndAlias(scores: List<Score>, minScore: Score) -> List<Score> effects() {
                return List.filter(scores, (s: Score) => { s >= minScore });
            }

            public fn filterLongs(xs: List<Long>) -> List<Long> effects() {
                return xs.filter((v: Long) => { v >= 100L });
            }

            public fn filterStringsAndChain(words: List<String>) -> List<String> effects() {
                return List.filter(words, (w: String) => { w.length() >= 3 }).reverse().append("END");
            }

            public fn filterRecords() -> List<String> effects() {
                val es = listOf(
                    Entry("a", 0.9, true),
                    Entry("b", 0.8, false),
                    Entry("c", 0.4, true),
                    Entry("d", 0.95, true)
                );
                val selected = es.filter((e: Entry) => { e.active && e.score >= 0.5 });
                return for (e <- selected) yield { e.name };
            }

            public fn filterWithFunctionParam(xs: List<Int>, pred: IntPred) -> List<Int> effects() {
                val a = List.filter(xs, pred);
                return a.filter(pred);
            }

            public fn filterEmptyAndOriginalUnchanged() -> Bool effects() {
                val empty: List<Int> = Nil();
                val emptyOut = List.filter(empty, (x: Int) => { x > 0 });
                val orig = listOf(1, 2, 3, 4);
                val kept = orig.filter((x: Int) => { x > 2 });
                return emptyOut.isEmpty() && kept == listOf(3, 4) && orig == listOf(1, 2, 3, 4);
            }
            """;

        Path yameFile = writeFile("ListFilter.yame", source);
        CliRun checkRes = runCli("check", "--format=json", yameFile.toString());
        assertEquals(ExitCode.SUCCESS, checkRes.exitCode, "check failed: " + checkRes.stdout + "\n" + checkRes.stderr);

        Path outDir = tempDir.resolve("listfilter-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode, "build failed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            Object evens = invokeFn(loader, "test.listfilter.filterStaticEvens$Fn",
                new Class<?>[]{List.class}, List.of(1, 2, 3, 4, 5, 6));
            assertEquals(List.of(2, 4, 6), evens);

            Object captured = invokeFn(loader, "test.listfilter.filterReceiverWithCapture$Fn",
                new Class<?>[]{List.class, int.class}, List.of(1, 5, 8, 3, 10), 4);
            assertEquals(List.of(5, 8, 10), captured);

            Object scores = invokeFn(loader, "test.listfilter.filterDoublesAndAlias$Fn",
                new Class<?>[]{List.class, double.class}, List.of(0.2, 0.5, 0.9, 0.4), 0.5);
            assertEquals(List.of(0.5, 0.9), scores);

            Object longs = invokeFn(loader, "test.listfilter.filterLongs$Fn",
                new Class<?>[]{List.class}, List.of(50L, 100L, 250L, 99L));
            assertEquals(List.of(100L, 250L), longs);

            Object words = invokeFn(loader, "test.listfilter.filterStringsAndChain$Fn",
                new Class<?>[]{List.class}, List.of("go", "yame", "hi", "chaldeas"));
            assertEquals(List.of("chaldeas", "yame", "END"), words);

            Object recNames = invokeFn(loader, "test.listfilter.filterRecords$Fn", new Class<?>[]{});
            assertEquals(List.of("a", "d"), recNames);

            Function<Object, Object> isPositive = x -> ((Integer) x) > 0;
            Object byParam = invokeFn(loader, "test.listfilter.filterWithFunctionParam$Fn",
                new Class<?>[]{List.class, Function.class}, List.of(-2, 0, 3, -1, 7), isPositive);
            assertEquals(List.of(3, 7), byParam);

            Object unchanged = invokeFn(loader, "test.listfilter.filterEmptyAndOriginalUnchanged$Fn", new Class<?>[]{});
            assertEquals(Boolean.TRUE, unchanged);
        }
    }

    // ========== Negative Type Checking Tests ==========

    @Test
    void typeErrors_invalidListArgsPredicatesAndUnknownMethods() throws Exception {
        String[][] cases = {
            { "bad_append_elem.yame", "YAME-TYPE-014", """
                package test.err1;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return xs.append("nope");
                }
                """ },
            { "bad_concat_elem.yame", "YAME-TYPE-014", """
                package test.err2;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return xs.concat(listOf("nope"));
                }
                """ },
            { "bad_concat_nonlist.yame", "YAME-TYPE-014", """
                package test.err3;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return xs.concat(42);
                }
                """ },
            { "bad_reverse_arity.yame", "YAME-TYPE-014", """
                package test.err4;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return xs.reverse(1);
                }
                """ },
            { "bad_filter_ret.yame", "YAME-TYPE-014", """
                package test.err5;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return List.filter(xs, (x: Int) => { x + 1 });
                }
                """ },
            { "bad_filter_param.yame", "YAME-TYPE-014", """
                package test.err6;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return List.filter(xs, (x: String) => { x.length() > 0 });
                }
                """ },
            { "bad_filter_arity.yame", "YAME-TYPE-014", """
                package test.err7;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return List.filter(xs, (x: Int, y: Int) => { x > y });
                }
                """ },
            { "bad_filter_nonfn.yame", "YAME-TYPE-014", """
                package test.err8;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return List.filter(xs, 123);
                }
                """ },
            { "bad_recv_filter_ret.yame", "YAME-TYPE-014", """
                package test.err9;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return xs.filter((x: Int) => { x + 1 });
                }
                """ },
            { "bad_static_filter_nonlist.yame", "YAME-TYPE-014", """
                package test.err10;
                public fn f() -> List<Int> effects() {
                    return List.filter(42, (x: Int) => { x > 0 });
                }
                """ },
            { "bad_unknown_static.yame", "YAME-TYPE-025", """
                package test.err11;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return List.bogus(xs);
                }
                """ },
            { "bad_unknown_recv.yame", "YAME-TYPE-025", """
                package test.err12;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return xs.bogus();
                }
                """ },
            { "bad_map_nonfn.yame", "YAME-TYPE-014", """
                package test.err13;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return List.map(xs, 123);
                }
                """ },
            { "bad_map_param_mismatch.yame", "YAME-TYPE-014", """
                package test.err14;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return List.map(xs, (s: String) => { s.length() });
                }
                """ },
            { "bad_map_arity.yame", "YAME-TYPE-014", """
                package test.err15;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return List.map(xs, (a: Int, b: Int) => { a + b });
                }
                """ },
            { "bad_filter_bare_fn_ident.yame", "YAME-TYPE-014", """
                package test.err16;
                public fn isPos(x: Int) -> Bool effects() { return x > 0; }
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return List.filter(xs, isPos);
                }
                """ },
            { "bad_filter_bare_type_ident.yame", "YAME-TYPE-014", """
                package test.err17;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return List.filter(xs, Int);
                }
                """ },
            { "bad_map_bare_fn_ident.yame", "YAME-TYPE-014", """
                package test.err18;
                public fn dbl(x: Int) -> Int effects() { return x * 2; }
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return List.map(xs, dbl);
                }
                """ },
            { "bad_filter_return_only_nonbool.yame", "YAME-TYPE-014", """
                package test.err19;
                public fn f(xs: List<Int>) -> Int effects() {
                    val ys = List.filter(xs, (x: Int) => { return x; });
                    return ys.length();
                }
                """ },
            { "bad_filter_early_return_mismatch.yame", "YAME-TYPE-001", """
                package test.err20;
                public fn f(xs: List<Int>) -> List<Int> effects() {
                    return List.filter(xs, (x: Int) => {
                        if (x > 0) {
                            return "bad";
                        }
                        true
                    });
                }
                """ }
        };

        for (String[] tc : cases) {
            Path file = writeFile(tc[0], tc[2]);
            CliRun res = runCli("check", "--format=json", file.toString());
            assertNotEquals(ExitCode.SUCCESS, res.exitCode,
                tc[0] + " must fail typecheck, got stdout: " + res.stdout);
            assertTrue(res.stdout.contains(tc[1]),
                tc[0] + " expected diagnostic " + tc[1] + ", got: " + res.stdout);
        }

        // Valid return-only Bool lambda must typecheck, compile, and execute
        String returnOnlyBoolSource = """
            package test.retbool;
            public fn filterPositive(xs: List<Int>) -> List<Int> effects() {
                return List.filter(xs, (x: Int) => {
                    if (x > 0) {
                        return true;
                    }
                    return false;
                });
            }
            """;
        Path retBoolFile = writeFile("ok_return_bool_lambda.yame", returnOnlyBoolSource);
        CliRun retBoolCheck = runCli("check", "--format=json", retBoolFile.toString());
        assertEquals(ExitCode.SUCCESS, retBoolCheck.exitCode, "Return-only Bool lambda should pass: " + retBoolCheck.stdout);
        Path retBoolOut = tempDir.resolve("retbool-out");
        CliRun retBoolBuild = runCli("build", "--format=json", "--target=java25", "--out=" + retBoolOut, retBoolFile.toString());
        assertEquals(ExitCode.SUCCESS, retBoolBuild.exitCode, "Return-only Bool lambda build failed: " + retBoolBuild.stdout);
        try (URLClassLoader loader = new URLClassLoader(new URL[]{retBoolOut.toUri().toURL()}, getClass().getClassLoader())) {
            Object pos = invokeFn(loader, "test.retbool.filterPositive$Fn",
                new Class<?>[]{List.class}, List.of(-3, 0, 2, -1, 5));
            assertEquals(List.of(2, 5), pos);
        }
    }

    // ========== Capability & Purity Enforcement ==========

    @Test
    void capabilityPurity_filterRejectsImpureLambdasParenthesizedAndEffectfulFnVars() throws Exception {
        String impureStatic = """
            package test.cap1;

            public fn logVal(x: Int) -> Bool effects(Io) {
                return x > 0;
            }

            public fn bad(xs: List<Int>) -> List<Int> effects(Io) {
                return List.filter(xs, (x: Int) => { logVal(x) });
            }
            """;

        String impureParen = """
            package test.cap2;

            public fn logVal(x: Int) -> Bool effects(Io) {
                return x > 0;
            }

            public fn bad(xs: List<Int>) -> List<Int> effects(Io) {
                return xs.filter(((x: Int) => { logVal(x) }));
            }
            """;

        String impureFnVar = """
            package test.cap3;

            public fn bad(xs: List<Int>, pred: (Int) -> Bool effects(Io)) -> List<Int> effects(Io) {
                return List.filter(xs, pred);
            }
            """;

        String impureRecvFnVar = """
            package test.cap4;

            public fn bad(xs: List<Int>, pred: (Int) -> Bool effects(Io)) -> List<Int> effects(Io) {
                return xs.filter(pred);
            }
            """;

        String outerMutation = """
            package test.cap5;

            public fn bad(xs: List<Int>) -> List<Int> effects() {
                var count: Int = 0;
                return List.filter(xs, (x: Int) => {
                    count = count + 1;
                    x > 0
                });
            }
            """;

        String blockWrappedImpure = """
            package test.cap6;

            public fn logVal(x: Int) -> Bool effects(Io) {
                return x > 0;
            }

            public fn bad(xs: List<Int>) -> List<Int> effects(Io) {
                return List.filter(xs, { (x: Int) => { logVal(x) } });
            }
            """;

        String assignRhsImpure = """
            package test.cap7;

            public fn logVal(x: Int) -> Bool effects(Io) {
                return x > 0;
            }

            public fn bad(xs: List<Int>) -> List<Int> effects(Io) {
                return List.filter(xs, (x: Int) => {
                    var ok: Bool = false;
                    ok = logVal(x);
                    ok
                });
            }
            """;

        String capturedEffectfulFnCall = """
            package test.cap8;

            public fn bad(xs: List<Int>, eff: (Int) -> Bool effects(Io)) -> List<Int> effects(Io) {
                return List.filter(xs, (x: Int) => { eff(x) });
            }
            """;

        String declassifyInFilter = """
            package test.cap9;

            public fn bad(xs: List<Int>, sec: Secret<Bool>) -> List<Int> effects(Declassify) {
                return List.filter(xs, (x: Int) => { Declassify.declassify(sec) });
            }
            """;

        String unqualifiedDeclassifyInFilter = """
            package test.cap10;

            public fn bad(xs: List<Int>, sec: Secret<Bool>) -> List<Int> effects(Declassify) {
                return xs.filter((x: Int) => { declassify(sec) });
            }
            """;

        String capturingFnCallInFilter = """
            package test.cap11;

            public fn bad(xs: List<Int>, capFn: (Int) -> Bool caps(a)) -> List<Int> effects() {
                return List.filter(xs, (x: Int) => { capFn(x) });
            }
            """;

        String[][] cases = {
            { "impure_static.yame", impureStatic },
            { "impure_paren.yame", impureParen },
            { "impure_fnvar.yame", impureFnVar },
            { "impure_recv_fnvar.yame", impureRecvFnVar },
            { "outer_mutation.yame", outerMutation },
            { "block_wrapped_impure.yame", blockWrappedImpure },
            { "assign_rhs_impure.yame", assignRhsImpure },
            { "captured_effectful_fn_call.yame", capturedEffectfulFnCall },
            { "declassify_in_filter.yame", declassifyInFilter },
            { "unqualified_declassify_in_filter.yame", unqualifiedDeclassifyInFilter },
            { "capturing_fn_call_in_filter.yame", capturingFnCallInFilter }
        };

        for (String[] tc : cases) {
            Path file = writeFile(tc[0], tc[1]);
            CliRun res = runCli("check", "--format=json", file.toString());
            assertNotEquals(ExitCode.SUCCESS, res.exitCode,
                tc[0] + " must be rejected for purity violation: " + res.stdout);
            assertTrue(res.stdout.contains("YAME-CAP-003"),
                tc[0] + " expected YAME-CAP-003, got: " + res.stdout);
        }

        // Linear budget consumed inside List.filter arg 0 block must NOT allow double-spend afterwards
        String budgetDoubleSpendInArg0 = """
            package test.cap12;

            public record Api();

            public fn bad(xs: List<Int>, consume b: Budget<Api>) -> Budget<Api> effects() {
                val ys = List.filter({ val b2 = b.spend(5L); xs }, (x: Int) => { x > 0 });
                return b.spend(5L);
            }
            """;
        Path doubleSpendFile = writeFile("budget_double_spend_arg0.yame", budgetDoubleSpendInArg0);
        CliRun doubleSpendRes = runCli("check", "--format=json", doubleSpendFile.toString());
        assertNotEquals(ExitCode.SUCCESS, doubleSpendRes.exitCode,
            "Consuming Budget in List.filter arg 0 must prevent double spend: " + doubleSpendRes.stdout);
        assertTrue(doubleSpendRes.stdout.contains("YAME-CAP-002"),
            "Expected YAME-CAP-002, got: " + doubleSpendRes.stdout);
    }

    // ========== IFC Taint Propagation ==========

    @Test
    void ifcTaint_listOperationsPreserveUntrustedTaint() throws Exception {
        String source = """
            package test.ifc1;

            public fn sqlSink(xs: List<String>) -> Unit effects(DbWrite) {
                return ();
            }

            public fn badAppend(raw: Untrusted<String>) -> Unit effects(DbWrite) {
                val base: List<Untrusted<String>> = Nil();
                val tainted = base.append(raw);
                val reversed = tainted.reverse();
                val filtered = List.filter(reversed, (s: Untrusted<String>) => { true });
                return ();
            }
            """;

        Path okFile = writeFile("ifc_valid_untrusted.yame", source);
        CliRun okRes = runCli("check", "--format=json", okFile.toString());
        assertEquals(ExitCode.SUCCESS, okRes.exitCode,
            "Keeping List<Untrusted<String>> away from sinks should pass: " + okRes.stdout);

        String[][] leakCases = {
            { "ifc_append.yame", """
                package test.ifc2;
                public fn writeDb() -> Unit effects(DbWrite) { return (); }
                public fn bad(raw: Untrusted<String>) -> Unit effects(DbWrite) {
                    val base: List<Untrusted<String>> = Nil();
                    val tainted = base.append(raw);
                    if (!tainted.isEmpty()) { writeDb(); }
                    return ();
                }
                """ },
            { "ifc_concat.yame", """
                package test.ifc3;
                public fn writeDb() -> Unit effects(DbWrite) { return (); }
                public fn bad(raw: Untrusted<String>) -> Unit effects(DbWrite) {
                    val base: List<Untrusted<String>> = Nil();
                    val tainted = base.concat(listOf(raw));
                    if (!tainted.isEmpty()) { writeDb(); }
                    return ();
                }
                """ },
            { "ifc_reverse.yame", """
                package test.ifc4;
                public fn writeDb() -> Unit effects(DbWrite) { return (); }
                public fn bad(raw: Untrusted<String>) -> Unit effects(DbWrite) {
                    val tainted = listOf(raw).reverse();
                    if (!tainted.isEmpty()) { writeDb(); }
                    return ();
                }
                """ },
            { "ifc_filter.yame", """
                package test.ifc5;
                public fn writeDb() -> Unit effects(DbWrite) { return (); }
                public fn bad(raw: Untrusted<String>) -> Unit effects(DbWrite) {
                    val tainted = List.filter(listOf(raw), (s: Untrusted<String>) => { true });
                    if (!tainted.isEmpty()) { writeDb(); }
                    return ();
                }
                """ },
            { "ifc_param_list_untrusted_reverse.yame", """
                package test.ifc6;
                public fn writeDb() -> Unit effects(DbWrite) { return (); }
                public fn bad(xs: List<Untrusted<String>>) -> Unit effects(DbWrite) {
                    val tainted = xs.reverse();
                    if (!tainted.isEmpty()) { writeDb(); }
                    return ();
                }
                """ },
            { "ifc_param_list_untrusted_filter.yame", """
                package test.ifc7;
                public fn writeDb() -> Unit effects(DbWrite) { return (); }
                public fn bad(xs: List<Untrusted<String>>) -> Unit effects(DbWrite) {
                    val tainted = xs.filter((s: Untrusted<String>) => { true });
                    if (!tainted.isEmpty()) { writeDb(); }
                    return ();
                }
                """ },
            { "ifc_closure_capture_untrusted.yame", """
                package test.ifc8;
                public fn writeDb() -> Unit effects(DbWrite) { return (); }
                public fn bad(xs: List<String>, raw: Untrusted<String>) -> Unit effects(DbWrite) {
                    val tainted = xs.filter((s: String) => {
                        val tmp = raw;
                        s.length() > 0 && !listOf(tmp).isEmpty()
                    });
                    if (!tainted.isEmpty()) { writeDb(); }
                    return ();
                }
                """ }
        };

        for (String[] tc : leakCases) {
            Path leakFile = writeFile(tc[0], tc[1]);
            CliRun leakRes = runCli("check", "--format=json", leakFile.toString());
            assertNotEquals(ExitCode.SUCCESS, leakRes.exitCode,
                tc[0] + " branching on tainted List result before DbWrite must fail: " + leakRes.stdout);
            assertTrue(leakRes.stdout.contains("YAME-IFC-PC-001"),
                tc[0] + " expected YAME-IFC-PC-001, got: " + leakRes.stdout);
        }
    }

    // ========== Helpers ==========

    private Path writeFile(String name, String content) throws IOException {
        Path p = tempDir.resolve(name);
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p;
    }

    private record CliRun(int exitCode, String stdout, String stderr) {}

    private CliRun runCli(String... args) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int code = Main.run(
            args,
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        return new CliRun(code, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
    }

    private Object invokeFn(URLClassLoader loader, String className, Class<?>[] paramTypes, Object... args) throws Exception {
        Class<?> cls = loader.loadClass(className);
        Method m = cls.getDeclaredMethod("invoke", paramTypes);
        return m.invoke(null, args);
    }
}
