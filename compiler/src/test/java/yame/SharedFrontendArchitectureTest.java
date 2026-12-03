package yame;

import yame.ast.*;
import yame.cli.Main;
import yame.codegen.Java25CodeGenerator;
import yame.diagnostic.SecretRedactor;
import yame.diagnostic.SourceSpan;
import yame.parser.Lexer;
import yame.parser.Parser;
import yame.typechecker.NameResolver;
import yame.typechecker.TypeChecker;
import yame.typechecker.TypeNormalizer;
import yame.typechecker.TypedProgram;
import yame.typechecker.ValueTree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class SharedFrontendArchitectureTest {

    @TempDir
    Path tempDir;

    @Test
    void typeNormalizerExpandsNestedGenericDagAliasesAndResolvesFields() throws Exception {
        String source = """
            package test.arch;

            public type Positive = Int[1..100];
            public type PairOf<A, B> = (A, B);
            public type NestedPair = PairOf<Positive, Positive>;
            public type CycleA = CycleB;
            public type CycleB = CycleA;

            public record Account(balance: Positive, tag: String);
            """;
        var parser = new Parser(new Lexer(source, "arch.yame"), "arch.yame");
        CompilationUnit unit = parser.parse();
        TypeNormalizer normalizer = TypeNormalizer.fromUnits(List.of(unit));

        TypeExpr nested = normalizer.resolve(new SimpleTypeExpr("NestedPair", new SourceSpan("arch.yame", 0, 0)));
        assertInstanceOf(TupleTypeExpr.class, nested, "NestedPair must expand to TupleTypeExpr");
        TupleTypeExpr tup = (TupleTypeExpr) nested;
        assertEquals(2, tup.elements().size());
        assertInstanceOf(RangeTypeExpr.class, tup.elements().get(0), "First element must expand DAG alias Positive");
        assertInstanceOf(RangeTypeExpr.class, tup.elements().get(1), "Second element must also expand DAG alias Positive");

        TypeExpr balanceField = normalizer.resolveFieldType(new SimpleTypeExpr("Account", new SourceSpan("arch.yame", 0, 0)), "balance");
        assertInstanceOf(RangeTypeExpr.class, balanceField, "Account.balance must expand Positive alias");

        TypeExpr tupleIdx0 = normalizer.resolveFieldType(new SimpleTypeExpr("NestedPair", new SourceSpan("arch.yame", 0, 0)), "0");
        assertInstanceOf(RangeTypeExpr.class, tupleIdx0, "Tuple numeric field 0 must resolve through alias");

        // Cyclic alias terminates cleanly without StackOverflowError
        TypeExpr cyclic = normalizer.resolve(new SimpleTypeExpr("CycleA", new SourceSpan("arch.yame", 0, 0)));
        assertNotNull(cyclic);
    }

    @Test
    void typeCheckerPopulatesSharedTypedProgramOnTypedIR() throws Exception {
        String source = """
            package test.arch;

            public type Amount = Int;
            public record Box(value: Amount);

            public fn doubleValue(b: Box) -> Amount effects() {
                val x = b.value;
                return x + x;
            }
            """;
        var parser = new Parser(new Lexer(source, "typed_program.yame"), "typed_program.yame");
        CompilationUnit unit = parser.parse();
        var resolver = new NameResolver();
        resolver.resolveAll(List.of(unit));
        var tc = new TypeChecker();
        tc.checkAll(List.of(unit));

        assertTrue(tc.getDiagnostics().isEmpty(), "Expected zero diagnostics: " + tc.getDiagnostics());
        TypedProgram program = tc.getTypedIR().typedProgram();
        assertNotNull(program);
        assertTrue(program.recordedExprCount() > 0, "TypedProgram must record Expr -> TypeExpr entries");
        assertTrue(program.fnDecls().containsKey("doubleValue"));
        assertTrue(program.recordDecls().containsKey("Box"));
        assertTrue(program.typeAliases().containsKey("Amount"));

        FnDecl fn = program.fnDecls().get("doubleValue");
        ValStmt valStmt = (ValStmt) fn.body().statements().get(0);
        TypeExpr inferredInit = program.typeOf(valStmt.initializer());
        assertNotNull(inferredInit, "Initializer b.value must have a recorded resolved type");
        assertInstanceOf(SimpleTypeExpr.class, inferredInit);
        assertEquals("Int", ((SimpleTypeExpr) inferredInit).name());
    }

    @Test
    void valueTreeSupportsNestedTuplesFieldsMappingAndEmptyPruning() {
        assertNull(ValueTree.ofLeaf(null));
        assertNull(ValueTree.ofTuple(Arrays.asList(null, null)));
        assertNull(ValueTree.ofFields(Map.of()));

        ValueTree<String> leafA = ValueTree.ofLeaf("tokA");
        ValueTree<String> leafB = ValueTree.ofLeaf("tokB");
        ValueTree<String> tuple = ValueTree.ofTuple(Arrays.asList(leafA, null));
        Map<String, ValueTree<String>> fieldMap = new LinkedHashMap<>();
        fieldMap.put("pair", tuple);
        fieldMap.put("direct", leafB);
        ValueTree<String> composite = ValueTree.ofFields(fieldMap);

        assertNotNull(composite);
        assertTrue(composite.isFields());
        assertEquals(List.of("tokA", "tokB"), composite.collectLeaves());
        assertTrue(composite.anyLeaf("tokB"::equals));
        assertFalse(composite.anyLeaf("missing"::equals));

        ValueTree<Integer> mapped = composite.mapLeaves(String::length);
        assertEquals(List.of(4, 4), mapped.collectLeaves());
        assertEquals(4, mapped.field("pair").asTupleElements().get(0).asLeaf());
    }

    @Test
    void methodCallArgumentHoleIsNotReportedTwice() throws Exception {
        String source = """
            package test.arch;

            public fn bad() -> Unit effects() {
                val xs = List.filter(listOf(1, 2), ?pred);
                return ();
            }
            """;
        var parser = new Parser(new Lexer(source, "method_hole.yame"), "method_hole.yame");
        CompilationUnit unit = parser.parse();
        var resolver = new NameResolver();
        resolver.resolveAll(List.of(unit));
        var tc = new TypeChecker();
        tc.checkAll(List.of(unit));

        long holeCount = tc.getDiagnostics().stream()
            .filter(d -> d.id().equals("YAME-HOLE-001"))
            .count();
        assertEquals(1, holeCount, "Method argument ?pred must be reported once, not double-evaluated: " + tc.getDiagnostics());
    }

    @Test
    void proofBranchLocalBindingDoesNotLeakSortToSiblingBranch() throws Exception {
        Path file = tempDir.resolve("proof_branch_sort_isolation.yame");
        Files.writeString(file, """
            package test.arch;

            public fn positive(x: Int) -> Int effects()
                requires (x > 0)
            {
                return x;
            }

            public fn ok(flag: Bool) -> Int effects() {
                if (flag) {
                    val tmp: Bool = true;
                    val a: Int = positive(1);
                } else {
                    val tmp: Int = 5;
                    val b: Int = positive(tmp);
                }
                return 0;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--verify=smt", "--smt-backend=jvm", "--format=json", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, code, "Branch-local Bool 'tmp' must not pollute sibling Int 'tmp' sort: " + out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void refinementFieldAccessAndWhileInclusiveGuardPreserved() throws Exception {
        Path okFile = tempDir.resolve("ref_field_access_ok.yame");
        Files.writeString(okFile, """
            package test.arch;

            public type Positive = Int[1..100];
            public record Account(balance: Positive);

            public fn readPositive(a: Account) -> Int[1..100] effects() {
                val b: Positive = a.balance;
                return b;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        ByteArrayOutputStream err1 = new ByteArrayOutputStream();
        int code1 = Main.run(
            new String[]{"check", "--format=json", okFile.toString()},
            new PrintStream(out1, true, StandardCharsets.UTF_8),
            new PrintStream(err1, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, code1, "Refined record field a.balance must preserve Int[1..100]: " + out1.toString(StandardCharsets.UTF_8));

        Path badLoopFile = tempDir.resolve("ref_while_inclusive_overshoot_bad.yame");
        Files.writeString(badLoopFile, """
            package test.arch;

            public fn bad() -> Int[0..10] effects() {
                var i: Int = 0;
                while (i <= 10) {
                    i = i + 1;
                };
                return i;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        ByteArrayOutputStream err2 = new ByteArrayOutputStream();
        int code2 = Main.run(
            new String[]{"check", "--format=json", badLoopFile.toString()},
            new PrintStream(out2, true, StandardCharsets.UTF_8),
            new PrintStream(err2, true, StandardCharsets.UTF_8)
        );
        String stdout2 = out2.toString(StandardCharsets.UTF_8);
        assertEquals(1, code2, "while (i <= 10) { i = i + 1; } exits at 11 and must fail Int[0..10]: " + stdout2);
        assertTrue(stdout2.contains("YAME-REF-001"), "Expected YAME-REF-001: " + stdout2);
    }

    @Test
    void ifcTupleDestructurePreservesPerElementTaint() throws Exception {
        Path file = tempDir.resolve("ifc_tuple_per_element.yame");
        Files.writeString(file, """
            package test.arch;

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn ok(raw: Untrusted<Bool>, safeFlag: Bool) -> Unit effects(PaymentWrite) {
                val pair = (raw, safeFlag);
                val (u, s) = pair;
                if (s) {
                    pay();
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, code, "Safe tuple element s in (Untrusted<Bool>, Bool) must not be falsely tainted: " + out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void protocolEnumVariantWrappingAndMatchingTracked() throws Exception {
        Path badFile = tempDir.resolve("proto_enum_abandon.yame");
        Files.writeString(badFile, """
            package test.arch;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public enum FlowBox {
                Held(tok: PaymentFlow<Start>),
                Empty()
            }

            public fn bad() -> Unit effects(PaymentWrite) {
                val b = Held(PaymentFlow.start());
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        ByteArrayOutputStream err1 = new ByteArrayOutputStream();
        int code1 = Main.run(
            new String[]{"check", "--format=json", badFile.toString()},
            new PrintStream(out1, true, StandardCharsets.UTF_8),
            new PrintStream(err1, true, StandardCharsets.UTF_8)
        );
        String stdout1 = out1.toString(StandardCharsets.UTF_8);
        assertEquals(1, code1, "Abandoning @must_resolve token wrapped in user EnumDecl variant must fail with YAME-PROTO-002: " + stdout1);
        assertTrue(stdout1.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + stdout1);

        Path okFile = tempDir.resolve("proto_enum_match_ok.yame");
        Files.writeString(okFile, """
            package test.arch;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public enum FlowBox {
                Held(tok: PaymentFlow<Start>),
                Empty()
            }

            public fn ok(b: FlowBox) -> Unit effects(PaymentWrite) {
                match (b) {
                    case Held(tok) => {
                        val d = tok.charge();
                    },
                    case Empty() => {}
                };
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        ByteArrayOutputStream err2 = new ByteArrayOutputStream();
        int code2 = Main.run(
            new String[]{"check", "--format=json", okFile.toString()},
            new PrintStream(out2, true, StandardCharsets.UTF_8),
            new PrintStream(err2, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, code2, "Matching and resolving @must_resolve token inside user EnumDecl variant must pass: " + out2.toString(StandardCharsets.UTF_8));
    }

    @Test
    void dependentRefineRangeAndDataDeclValueEqualityExecuteCleanlyAtRuntime() throws Exception {
        String source = """
            package test.arch.rt;

            public record Point(x: Int, y: Int);

            public fn checkInBound(x: Int, n: Int) -> Bool effects() {
                val res = refine::<Int[0..n]>(x);
                return isOk(res);
            }

            public fn pointsEqual(a: Int, b: Int) -> Bool effects() {
                val p1 = Point(a, b);
                val p2 = Point(a, b);
                return p1 == p2;
            }
            """;

        var parser = new Parser(new Lexer(source, "arch_rt.yame"), "arch_rt.yame");
        CompilationUnit unit = parser.parse();
        var resolver = new NameResolver();
        resolver.resolveAll(List.of(unit));
        var tc = new TypeChecker();
        tc.checkAll(List.of(unit));
        assertTrue(tc.getDiagnostics().isEmpty(), "Expected clean check: " + tc.getDiagnostics());

        var gen = new Java25CodeGenerator();
        Path outDir = tempDir.resolve("arch_rt_classes");
        Files.createDirectories(outDir);
        gen.setOutputDir(outDir);
        var outputs = gen.generate(unit);

        // Also test DataDecl codegen directly (PREVIEW_MINOR_VERSION=65535, no ACC_IDENTITY, structural equals)
        SourceSpan sp = new SourceSpan("data_rt.yame", 0, 0);
        DataDecl dataDecl = new DataDecl(
            "Vec2",
            true,
            List.of(
                new FieldDecl("x", new SimpleTypeExpr("Int", sp), sp),
                new FieldDecl("y", new SimpleTypeExpr("Int", sp), sp)
            ),
            sp
        );
        CompilationUnit dataUnit = new CompilationUnit(new ModuleDecl("test.arch.rt", sp), List.of(), List.of(dataDecl), sp);
        var dataOutputs = gen.generate(dataUnit);

        Map<String, byte[]> classMap = new LinkedHashMap<>();
        boolean sawVec2PreviewAndValue = false;
        List<Path> allOutputs = new ArrayList<>(outputs);
        allOutputs.addAll(dataOutputs);
        for (Path p : allOutputs) {
            byte[] raw = Files.readAllBytes(p);
            var cm = java.lang.classfile.ClassFile.of().parse(raw);
            String fqn = cm.thisClass().asInternalName().replace('/', '.');
            if (fqn.equals("test.arch.rt.Vec2")) {
                assertEquals(65535, cm.minorVersion(), "Value data class must emit PREVIEW_MINOR_VERSION (65535)");
                assertEquals(0, cm.flags().flagsMask() & 0x0020, "Value data class must omit ACC_IDENTITY (0x0020)");
                sawVec2PreviewAndValue = true;
            }
            byte[] patched = raw.clone();
            patched[4] = 0;
            patched[5] = 0;
            patched[6] = 0;
            patched[7] = 69;
            classMap.put(fqn, patched);
        }
        assertTrue(sawVec2PreviewAndValue, "Expected generated test.arch.rt.Vec2 data class");

        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] b = classMap.get(name);
                if (b != null) return defineClass(name, b, 0, b.length);
                return super.findClass(name);
            }
        };

        Class<?> refineFn = loader.loadClass("test.arch.rt.checkInBound$Fn");
        assertEquals(Boolean.TRUE, refineFn.getMethod("invoke", int.class, int.class).invoke(null, 5, 10));
        assertEquals(Boolean.FALSE, refineFn.getMethod("invoke", int.class, int.class).invoke(null, 11, 10));

        Class<?> eqFn = loader.loadClass("test.arch.rt.pointsEqual$Fn");
        assertEquals(Boolean.TRUE, eqFn.getMethod("invoke", int.class, int.class).invoke(null, 3, 4));

        Class<?> vec2Cls = loader.loadClass("test.arch.rt.Vec2");
        var ctor = vec2Cls.getConstructor(int.class, int.class);
        Object v1 = ctor.newInstance(7, 9);
        Object v2 = ctor.newInstance(7, 9);
        Object v3 = ctor.newInstance(7, 10);
        assertEquals(v1, v2, "DataDecl value instances with equal fields must be structurally equal");
        assertEquals(v1.hashCode(), v2.hashCode(), "Equal DataDecl instances must share hashCode");
        assertNotEquals(v1, v3, "DataDecl instances with different fields must not be equal");
    }

    @Test
    void secretRedactorMasksCounterexampleValuesAndNestedWrappers() {
        String nested = SecretRedactor.redactText("failed on Secret(computeToken(x)) and Secret(\"a\\\"b)c\")");
        assertFalse(nested.contains("computeToken"), "Nested Secret(...) call must be redacted: " + nested);
        assertFalse(nested.contains("a\\\"b)c"), "Escaped-quote Secret(...) must be redacted: " + nested);
        assertTrue(nested.contains(SecretRedactor.MASK));

        Map<String, String> state = Map.of("msg", "leaked \"super-secret-xyz\" in state", "plain", "42");
        Map<String, String> redacted = SecretRedactor.redactState(
            state,
            Set.of(),
            Set.of(),
            Set.of("super-secret-xyz")
        );
        assertFalse(redacted.get("msg").contains("super-secret-xyz"), "Counterexample state must mask secret literals: " + redacted);
        assertTrue(redacted.get("msg").contains(SecretRedactor.MASK));
        assertEquals("42", redacted.get("plain"));
    }
}
