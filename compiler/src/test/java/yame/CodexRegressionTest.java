package yame;

import yame.cli.Main;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class CodexRegressionTest {

    @TempDir
    Path tempDir;

    @Test
    void conditionalEarlyReturnViolatingPostconditionFailsSmtVerification() throws Exception {
        Path file = tempDir.resolve("early_return_vc.yame");
        Files.writeString(file, """
            package test.codex;

            public fn f(x: Int) -> Int effects()
                requires (true)
                ensures (result == 0)
            {
                if (x > 0) {
                    return 1;
                }
                return 0;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Early return violating ensures(result == 0) must fail SMT verification: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void secretInitializerLiteralIsRedactedInAgentDiagnosticSnippets() throws Exception {
        Path file = tempDir.resolve("secret_snippet.yame");
        Files.writeString(file, """
            package test.codex;

            public fn leakTest() -> Int effects() {
                val credential: Secret<String> = "confidential-token-98765";
                return 0;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertNotEquals(0, code);
        assertFalse(stdout.contains("confidential-token-98765"), "Diagnostic must redact secret literal: " + stdout);
        assertTrue(stdout.contains("Secret(****)"), "Diagnostic must mask secret literal with Secret(****): " + stdout);
    }

    @Test
    void mutableLocalReassignmentViolatingPostconditionFailsSmtVerification() throws Exception {
        Path file = tempDir.resolve("mutable_ssa_vc.yame");
        Files.writeString(file, """
            package test.codex;

            public fn f(x: Int) -> Int effects()
                requires (x == 0)
                ensures (result == 0)
            {
                var y: Int = x;
                val z: Int = y;
                y = 1;
                return y - z;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Mutable local violating ensures(result == 0) must fail SMT verification: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void nonIntervalRefinementPredicateRejectsViolatingConstant() throws Exception {
        Path file = tempDir.resolve("even_refinement.yame");
        Files.writeString(file, """
            package test.codex;

            public type Even = {v: Int where v % 2 == 0};

            public fn bad() -> Even effects() {
                return 3;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Returning 3 for Even must fail with YAME-REF-001: " + stdout);
        assertTrue(stdout.contains("YAME-REF-001"), "Expected YAME-REF-001: " + stdout);
    }

    @Test
    void dependentRangeBoundRejectsOverapproximatedWidestInterval() throws Exception {
        Path file = tempDir.resolve("dependent_bound.yame");
        Files.writeString(file, """
            package test.codex;

            public fn requireBound(limit: Int[1..100], idx: Int[0..<limit]) -> Int effects() {
                return idx;
            }

            public fn badCaller(limit: Int[1..100]) -> Int effects() {
                return requireBound(limit, 99);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Passing 99 when limit could be 1 must fail with YAME-REF-001: " + stdout);
        assertTrue(stdout.contains("YAME-REF-001"), "Expected YAME-REF-001: " + stdout);
    }

    @Test
    void readCapabilityPassedToUpdateParameterIsRejected() throws Exception {
        Path file = tempDir.resolve("read_to_update.yame");
        Files.writeString(file, """
            package test.codex;

            public fn mutate(a: update Arena) -> Unit effects() {
                return ();
            }

            public fn bad(a: read Arena) -> Unit effects() {
                mutate(a);
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Passing read Arena to update Arena must fail with YAME-SEP-001: " + stdout);
        assertTrue(stdout.contains("YAME-SEP-001"), "Expected YAME-SEP-001: " + stdout);
    }

    @Test
    void transitiveAliasConsumeIsRejected() throws Exception {
        Path file = tempDir.resolve("transitive_alias.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(consume a: Arena) -> Unit effects() {
                val b = a;
                val c = b;
                Arena.close(consume a);
                Arena.close(consume c);
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Double consume via transitive alias must fail with YAME-CAP-002: " + stdout);
        assertTrue(stdout.contains("YAME-CAP-002"), "Expected YAME-CAP-002: " + stdout);
    }

    @Test
    void calleePreconditionViolationAtCallSiteIsRejected() throws Exception {
        Path file = tempDir.resolve("callee_precondition.yame");
        Files.writeString(file, """
            package test.codex;

            public fn positive(x: Int) -> Int effects()
                requires (x > 0)
                ensures (result > 0)
            {
                return x;
            }

            public fn badCaller() -> Int effects() {
                return positive(0);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Calling positive(0) must fail callee requires(x > 0): " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void executableIntNegationModelsMinValueOverflow() throws Exception {
        Path file = tempDir.resolve("neg_overflow.yame");
        Files.writeString(file, """
            package test.codex;

            public fn negPos(x: Int) -> Int effects()
                requires (x < 0)
                ensures (result > 0)
            {
                return -x;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "-Int.MIN_VALUE overflows to negative, so ensures(result > 0) must fail: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void branchAssignmentTaintMergesIntoEnclosingScope() throws Exception {
        Path file = tempDir.resolve("branch_taint_merge.yame");
        Files.writeString(file, """
            package test.codex;

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn bad(flag: Untrusted<Option<Int>>) -> Unit effects(PaymentWrite) {
                var selected: Bool = false;
                if (true) {
                    selected = isSome(flag);
                }
                if (selected) {
                    pay();
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Tainted assignment inside if branch must persist after branch and reject pay(): " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void protocolTransitionEffectsAreEnforcedInCaller() throws Exception {
        Path file = tempDir.resolve("proto_effect.yame");
        Files.writeString(file, """
            package test.codex;

            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn pureCaller(consume tok: PaymentFlow<Start>) -> PaymentFlow<Done> effects() {
                return PaymentFlow.charge(consume tok);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Calling PaymentWrite transition from effects() must fail with YAME-EFFECT-001: " + stdout);
        assertTrue(stdout.contains("YAME-EFFECT-001"), "Expected YAME-EFFECT-001: " + stdout);
    }

    @Test
    void crossProtocolTokenTransitionIsRejected() throws Exception {
        Path file = tempDir.resolve("cross_proto.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol A {
                initial Start;
                states Start, Done;
                final Done;
                transition finish(Start) -> Done effects();
            }

            @must_resolve
            protocol B {
                initial Start;
                states Start, Done;
                final Done;
                transition finish(Start) -> Done effects();
            }

            public fn bad(consume a: A<Start>) -> B<Done> effects() {
                return B.finish(consume a);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Passing A<Start> to B.finish must fail: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-004") || stdout.contains("YAME-PROTO-002"), "Expected protocol error: " + stdout);
    }

    @Test
    void protocolTransitionWithoutExplicitConsumeInvalidatesSourceToken() throws Exception {
        Path file = tempDir.resolve("proto_implicit_consume.yame");
        Files.writeString(file, """
            package test.codex;

            protocol A {
                initial Start;
                states Start, Done;
                final Done;
                transition finish(Start) -> Done effects();
            }

            public fn bad(consume a: A<Start>) -> A<Done> effects() {
                val d1 = A.finish(a);
                val d2 = A.finish(a);
                return d2;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Second transition on same token must fail: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-004") || stdout.contains("YAME-CAP-002") || stdout.contains("YAME-PROTO-002"),
            "Expected protocol/capability reuse error: " + stdout);
    }

    @Test
    void budgetSpendRevokesReceiverOwnership() throws Exception {
        Path file = tempDir.resolve("budget_double_spend.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(consume b: Budget<ApiQuota>) -> Unit effects() {
                val b1: Budget<ApiQuota> = b.spend(1L);
                val b2: Budget<ApiQuota> = b.spend(1L);
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Successive b.spend(1L) must fail with YAME-CAP-002: " + stdout);
        assertTrue(stdout.contains("YAME-CAP-002"), "Expected YAME-CAP-002: " + stdout);
    }

    @Test
    void conditionalExpressionPreservesUntrustedTaint() throws Exception {
        Path file = tempDir.resolve("cond_taint.yame");
        Files.writeString(file, """
            package test.codex;

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn bad(flag: Untrusted<Option<Int>>) -> Unit effects(PaymentWrite) {
                val selected = if (true) { flag } else { flag };
                if (isSome(selected)) {
                    pay();
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Untrusted flag flowing through if-expr must trigger YAME-IFC-PC-001: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void tupleDestructurePropagatesUntrustedTaint() throws Exception {
        Path file = tempDir.resolve("tuple_taint.yame");
        Files.writeString(file, """
            package test.codex;

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn bad(flag: Untrusted<Option<Int>>) -> Unit effects(PaymentWrite) {
                val (selected, other) = (isSome(flag), 0);
                if (selected) {
                    pay();
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Tuple destructured taint must trigger YAME-IFC-PC-001: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void whileLoopRechecksGuardAfterBodyTaint() throws Exception {
        Path file = tempDir.resolve("while_taint.yame");
        Files.writeString(file, """
            package test.codex;

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn bad(flag: Untrusted<Option<Int>>) -> Unit effects(PaymentWrite) {
                var selected: Bool = true;
                while (selected) {
                    pay();
                    selected = isSome(flag);
                };
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Loop body tainting guard must trigger YAME-IFC-PC-001: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void falseInvariantIsRejectedBeforeAssuming() throws Exception {
        Path file = tempDir.resolve("false_invariant.yame");
        Files.writeString(file, """
            package test.codex;

            public fn positive(x: Int) -> Int effects()
                requires (x > 0)
                ensures (result > 0)
            {
                return x;
            }

            public fn bad() -> Int effects() {
                invariant (false);
                return positive(0);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "False invariant must fail verification: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void conditionalExpressionWithLocalBindingIsModeledInVc() throws Exception {
        Path file = tempDir.resolve("cond_local_vc.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(x: Int) -> Int effects()
                requires (true)
                ensures (result == 0)
            {
                val y: Int = 0;
                return if (x > 0) {
                    val y: Int = 1;
                    y
                } else {
                    0
                };
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "If-expr with local val y = 1 must fail ensures(result == 0): " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void protocolTransitionWithPrivilegedEffectUnderUntrustedPcIsRejected() throws Exception {
        Path file = tempDir.resolve("proto_untrusted_pc.yame");
        Files.writeString(file, """
            package test.codex;

            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn bad(flag: Untrusted<Option<Int>>, consume a: PaymentFlow<Start>) -> PaymentFlow<Done> effects(PaymentWrite) {
                if (isSome(flag)) {
                    return PaymentFlow.charge(consume a);
                }
                return PaymentFlow.charge(consume a);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Protocol transition with PaymentWrite under Untrusted PC must fail with YAME-IFC-PC-001: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void boundaryCodecRejectsOverflowingIntBeforeNarrowing() {
        assertThrows(IllegalArgumentException.class, () -> yame.runtime.BoundaryCodec.requireInt(4294967297L));
        assertEquals(8443, yame.runtime.BoundaryCodec.requireInt(8443L));
    }

    @Test
    void forLoopBodyUnderUntrustedPcIsRejected() throws Exception {
        Path file = tempDir.resolve("for_untrusted_pc.yame");
        Files.writeString(file, """
            package test.codex;

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn bad(flag: Untrusted<Option<Int>>, xs: List<Int>) -> Unit effects(PaymentWrite) {
                if (isSome(flag)) {
                    for (x <- xs) {
                        pay();
                    };
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "for-loop calling pay() under Untrusted PC must fail with YAME-IFC-PC-001: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void nestedBlockMutationUpdatesPreconditionContext() throws Exception {
        Path file = tempDir.resolve("block_mutation_pre.yame");
        Files.writeString(file, """
            package test.codex;

            public fn positive(x: Int) -> Int effects()
                requires (x > 0)
                ensures (result > 0)
            {
                return x;
            }

            public fn bad() -> Int effects() {
                var y: Int = 1;
                {
                    y = 0;
                };
                return positive(y);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Nested block assigning y = 0 must invalidate y > 0 at positive(y): " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void nestedBlockMutationFailsPostconditionVc() throws Exception {
        Path file = tempDir.resolve("block_mutation_post.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad() -> Int effects()
                requires (true)
                ensures (result == 1)
            {
                var y: Int = 1;
                {
                    y = 0;
                };
                return y;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Nested block assigning y = 0 must fail ensures(result == 1): " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void specPredicateConditionalBodySubstitutesParams() throws Exception {
        Path file = tempDir.resolve("spec_cond_subst.yame");
        Files.writeString(file, """
            package test.codex;

            public spec predicate isZero(x: MathInt) {
                if (true) { x == 0 } else { false }
            }

            public fn bad(x: Int) -> Int effects()
                requires (x == 0)
                ensures (isZero(result))
            {
                return 1;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "isZero(result) must substitute x->result inside if-branch and fail for return 1: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void conditionalBudgetAliasRevokesOwnership() throws Exception {
        Path file = tempDir.resolve("cond_budget_alias.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(consume b: Budget<Fuel>) -> Unit effects() {
                val c: Budget<Fuel> = if (true) { b } else { b };
                val b1: Budget<Fuel> = b.spend(1L);
                val c1: Budget<Fuel> = c.spend(1L);
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Spending both b and conditional alias c must fail with YAME-CAP-002: " + stdout);
        assertTrue(stdout.contains("YAME-CAP-002"), "Expected YAME-CAP-002: " + stdout);
    }

    @Test
    void specPredicateInliningAvoidsVariableCapture() throws Exception {
        Path file = tempDir.resolve("spec_capture_avoid.yame");
        Files.writeString(file, """
            package test.codex;

            public spec predicate zero(a: MathInt) {
                val x: MathInt = 0;
                a == x
            }

            public fn bad(x: Int) -> Int effects()
                requires (x == 1)
                ensures (zero(x))
            {
                return 1;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Inlining zero(x) must not capture caller x with local val x = 0: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void branchAssignedBudgetAliasRevokesOwnership() throws Exception {
        Path file = tempDir.resolve("branch_alias_budget.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(consume other: Budget<Fuel>, consume b: Budget<Fuel>) -> Unit effects() {
                var c: Budget<Fuel> = other;
                if (true) {
                    c = b;
                }
                val b1: Budget<Fuel> = b.spend(1L);
                val c1: Budget<Fuel> = c.spend(1L);
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Branch-assigned alias c = b must be invalidated when b is spent: " + stdout);
        assertTrue(stdout.contains("YAME-CAP-002"), "Expected YAME-CAP-002: " + stdout);
    }

    @Test
    void nestedBlockEarlyReturnFailsPostconditionVc() throws Exception {
        Path file = tempDir.resolve("nested_block_return.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad() -> Int effects()
                requires (true)
                ensures (result == 0)
            {
                {
                    return 1;
                };
                return 0;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Nested block early return 1 must fail ensures(result == 0): " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void shortCircuitAndOrPropagatesUntrustedPc() throws Exception {
        Path file = tempDir.resolve("short_circuit_pc.yame");
        Files.writeString(file, """
            package test.codex;

            public fn pay() -> Bool effects(PaymentWrite) {
                return true;
            }

            public fn bad(flag: Untrusted<Option<Int>>) -> Bool effects(PaymentWrite) {
                val selected: Bool = isSome(flag) && pay();
                return selected;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Short-circuit && with Untrusted left operand must reject pay(): " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void tupleDestructureShadowingUpdatesProofContext() throws Exception {
        Path file = tempDir.resolve("tuple_destructure_pre.yame");
        Files.writeString(file, """
            package test.codex;

            public fn positive(x: Int) -> Int effects()
                requires (x > 0)
                ensures (result > 0)
            {
                return x;
            }

            public fn bad(x: Int) -> Int effects()
                requires (x == 1)
            {
                val (x: Int, other: Int) = (0, 0);
                return positive(x);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Tuple destructuring shadowing x = 0 must fail positive(x): " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void tupleDestructureShadowingUpdatesPostconditionVc() throws Exception {
        Path file = tempDir.resolve("tuple_destructure_post.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(x: Int) -> Int effects()
                requires (x == 1)
                ensures (result == 1)
            {
                val (x: Int, other: Int) = (0, 0);
                return x;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Tuple destructuring shadowing x = 0 must fail ensures(result == 1): " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void tupleConstructionAndListOfExecuteWithoutIncompatibleClassChangeError() throws Exception {
        String source = """
            package test.codex.tupleexec;

            public fn firstOfTuple() -> Int effects() {
                val (x: Int, other: Int) = (42, 7);
                val xs: List<Int> = listOf(1, 2);
                val empty: List<Int> = Nil();
                return x;
            }
            """;
        var lexer = new yame.parser.Lexer(source, "tupleexec.yame");
        var parser = new yame.parser.Parser(lexer, "tupleexec.yame");
        var unit = parser.parse();
        var resolver = new yame.typechecker.NameResolver();
        resolver.resolve(unit);
        var tc = new yame.typechecker.TypeChecker();
        tc.check(unit);

        var gen = new yame.codegen.Java25CodeGenerator();
        Path outDir = tempDir.resolve("tupleexec_out");
        Files.createDirectories(outDir);
        gen.setOutputDir(outDir);
        var outputs = gen.generate(unit);
        Path fnClassPath = outputs.stream()
            .filter(p -> p.toString().endsWith("firstOfTuple$Fn.class"))
            .findFirst()
            .orElseThrow();
        byte[] fnBytes = Files.readAllBytes(fnClassPath);

        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (name.equals("test.codex.tupleexec.firstOfTuple$Fn")) {
                    return defineClass(name, fnBytes, 0, fnBytes.length);
                }
                return super.findClass(name);
            }
        };
        Class<?> clazz = loader.loadClass("test.codex.tupleexec.firstOfTuple$Fn");
        Object result = clazz.getMethod("invoke").invoke(null);
        assertEquals(42, result);
    }

    @Test
    void whileConditionPreconditionIsRecheckedAgainstLoopHeaderState() throws Exception {
        Path file = tempDir.resolve("while_cond_pre.yame");
        Files.writeString(file, """
            package test.codex;

            public fn positive(x: Int) -> Bool effects()
                requires (x > 0)
            {
                return x == 1;
            }

            public fn bad() -> Unit effects() {
                var y: Int = 1;
                while (positive(y)) {
                    y = 0;
                };
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "while (positive(y)) { y = 0; } must fail loop-header precondition check: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void forLoopVariableShadowsOuterProofBinding() throws Exception {
        Path file = tempDir.resolve("for_shadow_pre.yame");
        Files.writeString(file, """
            package test.codex;

            public fn positive(x: Int) -> Int effects()
                requires (x > 0)
                ensures (result > 0)
            {
                return x;
            }

            public fn bad(x: Int, xs: List<Int>) -> Unit effects()
                requires (x == 1)
            {
                for (x <- xs) {
                    val ignored: Int = positive(x);
                };
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "for (x <- xs) must shadow outer x == 1 and fail positive(x): " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void matchPatternBindingShadowsOuterProofBinding() throws Exception {
        Path file = tempDir.resolve("match_shadow_pre.yame");
        Files.writeString(file, """
            package test.codex;

            public fn positive(x: Int) -> Int effects()
                requires (x > 0)
                ensures (result > 0)
            {
                return x;
            }

            public fn bad(x: Int, opt: Option<Int>) -> Int effects()
                requires (x == 1)
            {
                return match (opt) {
                    case Some(x) => { positive(x) }
                    case None() => { 1 }
                };
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "match Some(x) must shadow outer x == 1 and fail positive(x): " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void nestedBoundarySchemaRecordsVerifyAndRoundTripWithoutVerifyError() throws Exception {
        String source = """
            package test.codex.nestedschema;

            @boundary_schema
            public record Inner(value: Int[1..100]);

            @boundary_schema
            public record Outer(inner: Inner);
            """;
        var lexer = new yame.parser.Lexer(source, "nestedschema.yame");
        var parser = new yame.parser.Parser(lexer, "nestedschema.yame");
        var unit = parser.parse();
        var resolver = new yame.typechecker.NameResolver();
        resolver.resolve(unit);
        var tc = new yame.typechecker.TypeChecker();
        tc.check(unit);

        var gen = new yame.codegen.Java25CodeGenerator();
        Path outDir = tempDir.resolve("nestedschema_out");
        Files.createDirectories(outDir);
        gen.setOutputDir(outDir);
        var outputs = gen.generate(unit);

        java.util.Map<String, byte[]> classMap = new java.util.LinkedHashMap<>();
        for (Path p : outputs) {
            byte[] raw = Files.readAllBytes(p);
            byte[] patched = raw.clone();
            // Clear preview minor version (65535 -> 0) and clamp major to host JDK 25 (69) for host verification
            patched[4] = 0;
            patched[5] = 0;
            patched[6] = 0;
            patched[7] = 69;
            var cm = java.lang.classfile.ClassFile.of().parse(raw);
            String fqcn = cm.thisClass().asInternalName().replace('/', '.');
            classMap.put(fqcn, patched);
        }

        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] b = classMap.get(name);
                if (b != null) {
                    return defineClass(name, b, 0, b.length);
                }
                return super.findClass(name);
            }
        };
        Class<?> outerClass = loader.loadClass("test.codex.nestedschema.Outer");
        Object okRes = outerClass.getMethod("decodeJson", String.class).invoke(null, "{\"inner\":{\"value\":42}}");
        assertTrue(okRes.getClass().getSimpleName().endsWith("$Ok"), "Expected Outer$Ok, got: " + okRes.getClass());
        Object outerObj = okRes.getClass().getField("value").get(okRes);

        String json = (String) outerClass.getMethod("toJson").invoke(outerObj);
        assertEquals("{\"inner\":{\"value\":42}}", json);

        byte[] bin = (byte[]) outerClass.getMethod("encodeBinary").invoke(outerObj);
        Object binOkRes = outerClass.getMethod("decodeBinary", byte[].class).invoke(null, (Object) bin);
        assertTrue(binOkRes.getClass().getSimpleName().endsWith("$Ok"), "Expected Outer$Ok from binary decode");
        Object binOuterObj = binOkRes.getClass().getField("value").get(binOkRes);
        assertEquals(outerObj, binOuterObj);

        Object badRes = outerClass.getMethod("decodeJson", String.class).invoke(null, "{\"inner\":{\"value\":0}}");
        assertTrue(badRes.getClass().getSimpleName().endsWith("$Err"), "Out-of-range nested Inner value=0 must return Err");
    }

    @Test
    void nonlocalReturnInsideValInitializerFailsPostconditionVc() throws Exception {
        Path file = tempDir.resolve("nonlocal_return_val_init.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(x: Int) -> Int effects()
                ensures (result == 0)
            {
                val ignored: Int = if (x > 0) {
                    return 1;
                } else {
                    0
                };
                return 0;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Nonlocal return inside val initializer must not satisfy ensures(result == 0): " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void assumeAfterEarlyReturnIfDoesNotLeakIntoThenBranch() throws Exception {
        Path file = tempDir.resolve("assume_after_early_return.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(x: Int) -> Int effects()
                ensures (result == 0)
            {
                if (x > 0) {
                    return 1;
                }
                assume (x == 0);
                return 0;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "assume(x == 0) after early return must not leak into x > 0 branch: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void typeAliasForUntrustedEnforcesSelectivePcGuard() throws Exception {
        Path file = tempDir.resolve("alias_untrusted_pc.yame");
        Files.writeString(file, """
            package test.codex;

            public type Input = Untrusted<Option<Int>>;

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn bad(flag: Input) -> Unit effects(PaymentWrite) {
                if (isSome(flag)) {
                    pay();
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Type alias for Untrusted must trigger YAME-IFC-PC-001: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void genericTypeAliasForUntrustedEnforcesSelectivePcGuard() throws Exception {
        Path file = tempDir.resolve("generic_alias_untrusted_pc.yame");
        Files.writeString(file, """
            package test.codex;

            public type Id<T> = T;

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn bad(flag: Id<Untrusted<Option<Int>>>) -> Unit effects(PaymentWrite) {
                if (isSome(flag)) {
                    pay();
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Generic type alias for Untrusted must trigger YAME-IFC-PC-001: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void typeAliasForReadArenaRejectedAsUpdate() throws Exception {
        Path file = tempDir.resolve("alias_read_to_update.yame");
        Files.writeString(file, """
            package test.codex;

            public type ReadArena = read Arena;
            public type MutArena = update Arena;

            public fn mutate(a: MutArena) -> Unit effects() {
                return ();
            }

            public fn bad(a: ReadArena) -> Unit effects() {
                mutate(a);
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Passing ReadArena alias to MutArena alias must fail with YAME-SEP-001: " + stdout);
        assertTrue(stdout.contains("YAME-SEP-001"), "Expected YAME-SEP-001: " + stdout);
    }

    @Test
    void typeAliasForMathIntRejectedInExecutableCode() throws Exception {
        Path file = tempDir.resolve("alias_math_int.yame");
        Files.writeString(file, """
            package test.codex;

            public type GhostInt = MathInt;

            public fn bad(x: GhostInt) -> Int effects() {
                return 0;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Type alias for MathInt in executable code must fail with YAME-PROOF-002: " + stdout);
        assertTrue(stdout.contains("YAME-PROOF-002"), "Expected YAME-PROOF-002: " + stdout);
    }

    @Test
    void recordWithUntrustedFieldEnforcesSelectivePcGuard() throws Exception {
        Path file = tempDir.resolve("record_untrusted_field_pc.yame");
        Files.writeString(file, """
            package test.codex;

            public record Input(flag: Untrusted<Option<Int>>);

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn bad(input: Input) -> Unit effects(PaymentWrite) {
                if (isSome(input.flag)) {
                    pay();
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Record field of Untrusted type must trigger YAME-IFC-PC-001: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void nestedRecordAndAliasWithUntrustedFieldEnforcesSelectivePcGuard() throws Exception {
        Path file = tempDir.resolve("nested_record_alias_untrusted_pc.yame");
        Files.writeString(file, """
            package test.codex;

            public type FlagAlias = Untrusted<Option<Int>>;
            public record Inner(flag: FlagAlias);
            public record Outer(inner: Inner);

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn bad(outer: Outer) -> Unit effects(PaymentWrite) {
                if (isSome(outer.inner.flag)) {
                    pay();
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Nested record field of aliased Untrusted type must trigger YAME-IFC-PC-001: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void recordWithSafeFieldAllowsPrivilegedCall() throws Exception {
        Path file = tempDir.resolve("record_safe_sibling_field.yame");
        Files.writeString(file, """
            package test.codex;

            public record MixedInput(flag: Untrusted<Option<Int>>, safe: Bool);

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn ok(input: MixedInput) -> Unit effects(PaymentWrite) {
                if (input.safe) {
                    pay();
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Safe sibling field on record with an Untrusted field must still pass: " + stdout);
    }

    @Test
    void secretInitializerThroughTypeAliasIsRedactedInDiagnostics() throws Exception {
        Path file = tempDir.resolve("secret_alias_redaction.yame");
        Files.writeString(file, """
            package test.codex;

            public type Hidden = Secret<String>;

            public fn bad() -> Unit effects() {
                val value: Hidden = "confidential-value-98765";
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Type mismatch on Hidden = String must fail: " + stdout);
        assertFalse(stdout.contains("confidential-value-98765"),
            "Diagnostic must not leak confidential literal declared through Secret alias: " + stdout);
        assertTrue(stdout.contains("Secret(****)"),
            "Diagnostic must mask aliased Secret literal with Secret(****): " + stdout);
    }

    @Test
    void secretIntInitializerThroughGenericTypeAliasIsRedactedInDiagnostics() throws Exception {
        Path file = tempDir.resolve("secret_generic_alias_int_redaction.yame");
        Files.writeString(file, """
            package test.codex;

            public type BoxedSecret<T> = Secret<T>;

            public fn bad() -> Unit effects() {
                val pin: BoxedSecret<Int> = 9876543;
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Type mismatch on BoxedSecret<Int> = Int must fail: " + stdout);
        assertFalse(stdout.contains("9876543"),
            "Diagnostic must not leak secret integer literal declared through generic Secret alias: " + stdout);
        assertTrue(stdout.contains("Secret(****)"),
            "Diagnostic must mask aliased Secret int literal with Secret(****): " + stdout);
    }

    @Test
    void recordWithSecretFieldRejectedInDirectBinaryOp() throws Exception {
        Path file = tempDir.resolve("record_secret_field_op.yame");
        Files.writeString(file, """
            package test.codex;

            public record Holder(tok: Secret<Int>);

            public fn bad(h: Holder) -> Int effects() {
                return h.tok + 1;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Direct binary op on record Secret field must fail with YAME-CAP-003: " + stdout);
        assertTrue(stdout.contains("YAME-CAP-003"), "Expected YAME-CAP-003: " + stdout);
    }

    @Test
    void certifySpecRejectsAssumeInsideIfExpressionStatement() throws Exception {
        Path file = tempDir.resolve("certify_nested_if_assume.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad() -> Int effects()
                ensures (result == 0)
            {
                if (true) {
                    assume (false);
                }
                return 1;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"certify-spec", "--format=json", "--symbol=bad", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "assume(false) inside if statement must fail certify-spec: " + stdout);
        assertTrue(stdout.contains("\"certified\": false"), "Expected certified=false: " + stdout);
        assertTrue(stdout.contains("YAME-CERT-ASSUME-PRESENT"), "Expected YAME-CERT-ASSUME-PRESENT: " + stdout);
    }

    @Test
    void certifySpecRejectsAssumeInsideValInitializerBlock() throws Exception {
        Path file = tempDir.resolve("certify_val_block_assume.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad() -> Int effects()
                ensures (result == 0)
            {
                val ignored: Int = {
                    assume (false);
                    0
                };
                return 1;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"certify-spec", "--format=json", "--symbol=bad", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "assume(false) inside val block initializer must fail certify-spec: " + stdout);
        assertTrue(stdout.contains("\"certified\": false"), "Expected certified=false: " + stdout);
        assertTrue(stdout.contains("YAME-CERT-ASSUME-PRESENT"), "Expected YAME-CERT-ASSUME-PRESENT: " + stdout);
    }

    @Test
    void certifySpecRejectsInvalidSourceWithEffectError() throws Exception {
        Path file = tempDir.resolve("certify_effect_error.yame");
        Files.writeString(file, """
            package test.codex;

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn bad() -> Int effects()
                ensures (result == 0)
            {
                pay();
                return 0;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"certify-spec", "--format=json", "--symbol=bad", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "certify-spec must fail when initial compiler check has YAME-EFFECT-001: " + stdout);
        assertTrue(stdout.contains("\"certified\": false"), "Expected certified=false: " + stdout);
        assertTrue(stdout.contains("YAME-EFFECT-001"), "Expected YAME-EFFECT-001 in certify-spec diagnostics: " + stdout);
    }

    @Test
    void certifySpecRejectsInvalidSourceWithTypeError() throws Exception {
        Path file = tempDir.resolve("certify_type_error.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(x: Int) -> Int effects()
                ensures (result == 0)
            {
                val wrong: Int = "not-an-int";
                return 0;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"certify-spec", "--format=json", "--symbol=bad", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "certify-spec must fail when initial compiler check has type errors: " + stdout);
        assertTrue(stdout.contains("\"certified\": false"), "Expected certified=false: " + stdout);
        assertTrue(stdout.contains("YAME-TYPE-"), "Expected YAME-TYPE-* diagnostic in certify-spec output: " + stdout);
    }

    @Test
    void inferredLongLocalPreservesLongMinValueNegationOverflow() throws Exception {
        Path file = tempDir.resolve("inferred_long_neg.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(x: Long) -> Long effects()
                requires (x == -9223372036854775807L - 1L)
                ensures (result > 0L)
            {
                val y = x;
                return -y;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Inferred Long val y = x; return -y; must model Long.MIN_VALUE overflow: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void inferredLongLocalInCallSitePreconditionPreservesLongOverflow() throws Exception {
        Path file = tempDir.resolve("inferred_long_callsite_neg.yame");
        Files.writeString(file, """
            package test.codex;

            public fn positiveLong(n: Long) -> Long effects()
                requires (n > 0L)
                ensures (result > 0L)
            {
                return n;
            }

            public fn bad(x: Long) -> Long effects()
                requires (x == -9223372036854775807L - 1L)
            {
                val y = x;
                return positiveLong(-y);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Inferred Long val y = x; positiveLong(-y) must fail precondition: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void forLoopMustResolveProtocolAbandonRejected() throws Exception {
        Path file = tempDir.resolve("for_proto_abandon.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol A {
                initial Start;
                states Start, Done;
                final Done;
                transition finish(Start) -> Done effects();
            }

            public fn bad(xs: List<Int>) -> Unit effects() {
                for (x <- xs) {
                    val a = A.start();
                };
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Unresolved @must_resolve token inside for loop must fail with YAME-PROTO-002: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + stdout);
    }

    @Test
    void whileLoopMustResolveProtocolAbandonRejected() throws Exception {
        Path file = tempDir.resolve("while_proto_abandon.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol A {
                initial Start;
                states Start, Done;
                final Done;
                transition finish(Start) -> Done effects();
            }

            public fn bad(flag: Bool) -> Unit effects() {
                while (flag) {
                    val a = A.start();
                };
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Unresolved @must_resolve token inside while loop must fail with YAME-PROTO-002: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + stdout);
    }

    @Test
    void ifBranchMustResolveProtocolAbandonRejected() throws Exception {
        Path file = tempDir.resolve("if_branch_proto_abandon.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol A {
                initial Start;
                states Start, Done;
                final Done;
                transition finish(Start) -> Done effects();
            }

            public fn bad(flag: Bool) -> Unit effects() {
                if (flag) {
                    val a = A.start();
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Unresolved @must_resolve token inside if branch must fail with YAME-PROTO-002: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + stdout);
    }

    @Test
    void discardedMustResolveProtocolExprStmtRejected() throws Exception {
        Path file = tempDir.resolve("discarded_proto_exprstmt.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol A {
                initial Start;
                states Start, Done;
                final Done;
                transition finish(Start) -> Done effects();
            }

            public fn bad() -> Unit effects() {
                A.start();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Discarded @must_resolve token from A.start() must fail with YAME-PROTO-002: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + stdout);
    }

    @Test
    void tupleVariableDestructurePreservesBudgetAliasRevocation() throws Exception {
        Path file = tempDir.resolve("tuple_var_budget_alias.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(b: Budget<Fuel>) -> Budget<Fuel> effects() {
                val pair = (0, b);
                val (n: Int, c: Budget<Fuel>) = pair;
                val b2: Budget<Fuel> = b.spend(1L);
                val c2: Budget<Fuel> = c.spend(1L);
                return c2;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Destructuring tuple variable holding budget must preserve alias revocation: " + stdout);
        assertTrue(stdout.contains("YAME-CAP-002"), "Expected YAME-CAP-002: " + stdout);
    }

    @Test
    void conditionalAndNestedTupleDestructurePreservesBudgetAliasRevocation() throws Exception {
        Path file = tempDir.resolve("nested_cond_tuple_budget_alias.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(flag: Bool, b1: Budget<Fuel>, b2: Budget<Fuel>) -> Budget<Fuel> effects() {
                val nested = if (flag) { ((0, b1), 1) } else { ((0, b2), 1) };
                val (inner, tag) = nested;
                val (n: Int, c: Budget<Fuel>) = inner;
                val x: Budget<Fuel> = b1.spend(1L);
                val y: Budget<Fuel> = c.spend(1L);
                return y;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Conditional nested tuple destructure must preserve alias revocation: " + stdout);
        assertTrue(stdout.contains("YAME-CAP-002"), "Expected YAME-CAP-002: " + stdout);
    }

    @Test
    void tupleVariableDestructurePreservesReadCapabilityMode() throws Exception {
        Path file = tempDir.resolve("tuple_var_read_cap.yame");
        Files.writeString(file, """
            package test.codex;

            public fn mutate(a: update Arena) -> Unit effects() {
                return ();
            }

            public fn bad(r: read Arena) -> Unit effects() {
                val pair = (0, r);
                val (n: Int, a: Arena) = pair;
                mutate(a);
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Destructuring read Arena through tuple variable must reject update call: " + stdout);
        assertTrue(stdout.contains("YAME-SEP-001"), "Expected YAME-SEP-001: " + stdout);
    }

    @Test
    void destructuredBudgetSplitCompilesVerifiesAndExecutesWithoutVerifyError() throws Exception {
        String source = """
            package test.codex.budgetdestructure;

            public fn splitAndReturnLeft(b: Budget<Fuel>) -> Budget<Fuel> effects() {
                val (left: Budget<Fuel>, right: Budget<Fuel>) = b.split(1L);
                return left;
            }

            public fn splitAndSpendLeft(b: Budget<Fuel>) -> Budget<Fuel> effects() {
                val (left: Budget<Fuel>, right: Budget<Fuel>) = b.split(3L);
                return left.spend(1L);
            }
            """;
        var lexer = new yame.parser.Lexer(source, "budgetdestructure.yame");
        var parser = new yame.parser.Parser(lexer, "budgetdestructure.yame");
        var unit = parser.parse();
        var resolver = new yame.typechecker.NameResolver();
        resolver.resolve(unit);
        var tc = new yame.typechecker.TypeChecker();
        tc.check(unit);

        var gen = new yame.codegen.Java25CodeGenerator();
        Path outDir = tempDir.resolve("budgetdestructure_out");
        Files.createDirectories(outDir);
        gen.setOutputDir(outDir);
        var outputs = gen.generate(unit);

        java.util.Map<String, byte[]> classMap = new java.util.LinkedHashMap<>();
        for (Path p : outputs) {
            byte[] raw = Files.readAllBytes(p);
            byte[] patched = raw.clone();
            patched[4] = 0;
            patched[5] = 0;
            patched[6] = 0;
            patched[7] = 69;
            var cm = java.lang.classfile.ClassFile.of().parse(raw);
            classMap.put(cm.thisClass().asInternalName().replace('/', '.'), patched);
        }

        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] b = classMap.get(name);
                if (b != null) return defineClass(name, b, 0, b.length);
                return super.findClass(name);
            }
        };

        Class<?> fn1 = loader.loadClass("test.codex.budgetdestructure.splitAndReturnLeft$Fn");
        yame.runtime.Budget res1 = (yame.runtime.Budget) fn1.getMethod("invoke", yame.runtime.Budget.class)
            .invoke(null, new yame.runtime.Budget("Fuel", 10L));
        assertEquals(1L, res1.remaining());

        Class<?> fn2 = loader.loadClass("test.codex.budgetdestructure.splitAndSpendLeft$Fn");
        yame.runtime.Budget res2 = (yame.runtime.Budget) fn2.getMethod("invoke", yame.runtime.Budget.class)
            .invoke(null, new yame.runtime.Budget("Fuel", 10L));
        assertEquals(2L, res2.remaining());
    }

    @Test
    void destructuredTupleSecretAndStringVerifyAndExecuteWithoutVerifyError() throws Exception {
        String source = """
            package test.codex.secretdestructure;

            public fn extractSecret() -> Secret<String> effects() {
                val pair = ("label", Secret.of("hidden"));
                val (label: String, sec: Secret<String>) = pair;
                return sec;
            }
            """;
        var lexer = new yame.parser.Lexer(source, "secretdestructure.yame");
        var parser = new yame.parser.Parser(lexer, "secretdestructure.yame");
        var unit = parser.parse();
        var resolver = new yame.typechecker.NameResolver();
        resolver.resolve(unit);
        var tc = new yame.typechecker.TypeChecker();
        tc.check(unit);

        var gen = new yame.codegen.Java25CodeGenerator();
        Path outDir = tempDir.resolve("secretdestructure_out");
        Files.createDirectories(outDir);
        gen.setOutputDir(outDir);
        var outputs = gen.generate(unit);

        java.util.Map<String, byte[]> classMap = new java.util.LinkedHashMap<>();
        for (Path p : outputs) {
            byte[] raw = Files.readAllBytes(p);
            byte[] patched = raw.clone();
            patched[4] = 0;
            patched[5] = 0;
            patched[6] = 0;
            patched[7] = 69;
            var cm = java.lang.classfile.ClassFile.of().parse(raw);
            classMap.put(cm.thisClass().asInternalName().replace('/', '.'), patched);
        }

        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] b = classMap.get(name);
                if (b != null) return defineClass(name, b, 0, b.length);
                return super.findClass(name);
            }
        };

        Class<?> fn = loader.loadClass("test.codex.secretdestructure.extractSecret$Fn");
        yame.runtime.SecretValue sec = (yame.runtime.SecretValue) fn.getMethod("invoke").invoke(null);
        assertEquals("Secret(****)", sec.toString());
    }

    @Test
    void loopLocalAliasCannotConsumeOuterBudget() throws Exception {
        Path file = tempDir.resolve("loop_alias_outer_budget.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(b: Budget<Fuel>, xs: List<Int>) -> Unit effects() {
                for (x <- xs) {
                    val c: Budget<Fuel> = b;
                    val next: Budget<Fuel> = c.spend(1L);
                };
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Loop-local alias c = b must not bypass outer-loop consume check: " + stdout);
        assertTrue(stdout.contains("YAME-CAP-002"), "Expected YAME-CAP-002: " + stdout);
    }

    @Test
    void loopLocalNestedIfAliasCannotConsumeOuterBudget() throws Exception {
        Path file = tempDir.resolve("while_if_alias_outer_budget.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(flag: Bool, inner: Bool, b: Budget<Fuel>) -> Unit effects() {
                while (flag) {
                    if (inner) {
                        val c: Budget<Fuel> = b;
                        val next: Budget<Fuel> = c.spend(1L);
                    }
                };
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Nested if alias inside while loop must not consume outer budget: " + stdout);
        assertTrue(stdout.contains("YAME-CAP-002"), "Expected YAME-CAP-002: " + stdout);
    }

    @Test
    void callbackWithPrivilegedEffectRejectedUnderUntrustedPc() throws Exception {
        Path file = tempDir.resolve("callback_untrusted_pc.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(flag: Untrusted<Option<Int>>, action: () -> Unit effects(PaymentWrite)) -> Unit effects(PaymentWrite) {
                if (isSome(flag)) {
                    action();
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Callback with PaymentWrite under Untrusted PC must fail with YAME-IFC-PC-001: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void lambdaVariableWithPrivilegedEffectRejectedUnderUntrustedPc() throws Exception {
        Path file = tempDir.resolve("lambda_var_untrusted_pc.yame");
        Files.writeString(file, """
            package test.codex;

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn bad(flag: Untrusted<Option<Int>>) -> Unit effects(PaymentWrite) {
                val action = (n: Int) => { pay(); };
                if (isSome(flag)) {
                    action(1);
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Lambda variable invoking pay() under Untrusted PC must fail with YAME-IFC-PC-001: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void callbackWithUndeclaredEffectRejectedByCapabilityChecker() throws Exception {
        Path file = tempDir.resolve("callback_undeclared_effect.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(action: () -> Unit effects(PaymentWrite)) -> Unit effects() {
                action();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Invoking callback with PaymentWrite inside effects() must fail with YAME-EFFECT-001: " + stdout);
        assertTrue(stdout.contains("YAME-EFFECT-001"), "Expected YAME-EFFECT-001: " + stdout);
    }

    @Test
    void untrustedEarlyReturnTaintsSubsequentPrivilegedCall() throws Exception {
        Path file = tempDir.resolve("untrusted_early_return_pc.yame");
        Files.writeString(file, """
            package test.codex;

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn bad(flag: Untrusted<Option<Int>>) -> Unit effects(PaymentWrite) {
                if (isSome(flag)) {
                    return ();
                }
                pay();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Early return under Untrusted guard must taint subsequent pay() with YAME-IFC-PC-001: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void untrustedPropagateTaintsSubsequentPrivilegedCall() throws Exception {
        Path file = tempDir.resolve("untrusted_propagate_pc.yame");
        Files.writeString(file, """
            package test.codex;

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn bad(flag: Untrusted<Option<Int>>) -> Option<Int> effects(PaymentWrite) {
                val x: Int = flag?;
                pay();
                return Some(x);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Unvalidated ? propagation on Untrusted value must taint subsequent pay() with YAME-IFC-PC-001: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void untrustedBranchWithoutReturnAllowsSubsequentPrivilegedCall() throws Exception {
        Path file = tempDir.resolve("untrusted_branch_no_return_ok.yame");
        Files.writeString(file, """
            package test.codex;

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn ok(flag: Untrusted<Option<Int>>) -> Unit effects(PaymentWrite) {
                if (isSome(flag)) {
                    val x: Int = 1;
                }
                pay();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Untrusted branch without early exit must still allow subsequent unconditional pay(): " + stdout);
    }

    @Test
    void callArgSnapshotPreventsLaterArgMutationBypassingPrecondition() throws Exception {
        Path file = tempDir.resolve("call_arg_mutation_order_bad.yame");
        Files.writeString(file, """
            package test.codex;

            public fn positive(x: Int, ignored: Int) -> Int effects()
                requires (x > 0)
            {
                return x;
            }

            public fn bad() -> Int effects() {
                var y: Int = 0;
                return positive(y, { y = 1; 0 });
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Later argument mutation { y = 1; 0 } must not satisfy earlier argument y == 0 precondition: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void callArgEarlierMutationFeedsSameArgPrecondition() throws Exception {
        Path file = tempDir.resolve("call_arg_mutation_order_ok.yame");
        Files.writeString(file, """
            package test.codex;

            public fn positive(x: Int, ignored: Int) -> Int effects()
                requires (x > 0)
            {
                return x;
            }

            public fn ok() -> Int effects() {
                var y: Int = 0;
                return positive({ y = 1; y }, 0);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Block argument mutating y = 1 before yielding y should satisfy positive(x > 0): " + stdout);
    }

    @Test
    void tupleDestructureSnapshotsEarlierElementBeforeLaterMutation() throws Exception {
        Path file = tempDir.resolve("tuple_destructure_mutation_order_bad.yame");
        Files.writeString(file, """
            package test.codex;

            public fn positive(x: Int, ignored: Int) -> Int effects()
                requires (x > 0)
            {
                return x;
            }

            public fn bad() -> Int effects() {
                var y: Int = 0;
                val (a: Int, b: Int) = (y, { y = 1; 0 });
                return positive(a, b);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Tuple destructure (y, { y = 1; 0 }) must snapshot a == 0 before mutating y: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void shortCircuitAndMutationDoesNotUnsoundlyHoldAfterExpression() throws Exception {
        Path file = tempDir.resolve("short_circuit_and_mutation_bad.yame");
        Files.writeString(file, """
            package test.codex;

            public fn positive(x: Int, ignored: Int) -> Int effects()
                requires (x > 0)
            {
                return x;
            }

            public fn bad() -> Int effects() {
                var y: Int = 0;
                val skipped: Bool = false && { y = 1; true };
                return positive(y, 0);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Short-circuited false && { y = 1; true } must not assume y == 1: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void recordFieldBudgetReceiverDoubleSpendRejected() throws Exception {
        Path file = tempDir.resolve("record_field_budget_double_spend.yame");
        Files.writeString(file, """
            package test.codex;

            public record Wallet(b: Budget<Fuel>);

            public fn bad(consume b: Budget<Fuel>) -> Unit effects() {
                val w = Wallet(b);
                val b1: Budget<Fuel> = w.b.spend(1L);
                val b2: Budget<Fuel> = w.b.spend(1L);
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Spending w.b twice on Wallet(b) must fail with YAME-CAP-002: " + stdout);
        assertTrue(stdout.contains("YAME-CAP-002"), "Expected YAME-CAP-002: " + stdout);
    }

    @Test
    void parameterRecordFieldBudgetReceiverDoubleSpendRejected() throws Exception {
        Path file = tempDir.resolve("param_record_field_budget_double_spend.yame");
        Files.writeString(file, """
            package test.codex;

            public record Wallet(b: Budget<Fuel>);

            public fn bad(w: Wallet) -> Unit effects() {
                val b1: Budget<Fuel> = w.b.spend(1L);
                val b2: Budget<Fuel> = w.b.spend(1L);
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Spending w.b twice on parameter w: Wallet must fail with YAME-CAP-002: " + stdout);
        assertTrue(stdout.contains("YAME-CAP-002"), "Expected YAME-CAP-002: " + stdout);
    }

    @Test
    void parameterRecordDistinctBudgetFieldsSpendAllowed() throws Exception {
        Path file = tempDir.resolve("param_record_distinct_budgets_ok.yame");
        Files.writeString(file, """
            package test.codex;

            public record TwoWallets(a: Budget<Fuel>, b: Budget<Fuel>);

            public fn ok(tw: TwoWallets) -> Unit effects() {
                val a1: Budget<Fuel> = tw.a.spend(1L);
                val b1: Budget<Fuel> = tw.b.spend(1L);
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Spending distinct fields tw.a and tw.b once each must succeed: " + stdout);
    }

    @Test
    void longRecordFieldNegationModelsLongMinValueInPostcondition() throws Exception {
        Path file = tempDir.resolve("long_field_neg_post_bad.yame");
        Files.writeString(file, """
            package test.codex;

            public record Box(value: Long);

            public fn bad(b: Box) -> Long effects()
                requires (b.value == -9223372036854775807L - 1L)
                ensures (result > 0)
            {
                return -b.value;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Negating Long.MIN_VALUE record field must fail ensures(result > 0): " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void longRecordFieldNegationModelsLongMinValueInCallSitePrecondition() throws Exception {
        Path file = tempDir.resolve("long_field_neg_callsite_bad.yame");
        Files.writeString(file, """
            package test.codex;

            public record Box(value: Long);

            public fn positiveLong(x: Long) -> Long effects()
                requires (x > 0)
            {
                return x;
            }

            public fn bad(b: Box) -> Long effects()
                requires (b.value == -9223372036854775807L - 1L)
            {
                return positiveLong(-b.value);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Passing -b.value for Long.MIN_VALUE record field to positiveLong must fail: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void longRecordFieldNegationAtIntMinValueIsPositive() throws Exception {
        Path file = tempDir.resolve("long_field_neg_int_min_ok.yame");
        Files.writeString(file, """
            package test.codex;

            public record Box(value: Long);

            public fn ok(b: Box) -> Long effects()
                requires (b.value == -2147483648L)
                ensures (result > 0)
            {
                return -b.value;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Negating Long field at -2147483648L must not overflow and should prove result > 0: " + stdout);
    }

    @Test
    void functionReturnPreservesBudgetOwnershipAlias() throws Exception {
        Path file = tempDir.resolve("echo_budget_alias.yame");
        Files.writeString(file, """
            package test.codex;

            public fn echoBudget(b: Budget<Fuel>) -> Budget<Fuel> effects() {
                return b;
            }

            public fn bad(consume b: Budget<Fuel>) -> Unit effects() {
                val c: Budget<Fuel> = echoBudget(b);
                val b1: Budget<Fuel> = b.spend(1L);
                val c1: Budget<Fuel> = c.spend(1L);
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "echoBudget(b) must preserve ownership alias so spending both b and c fails: " + stdout);
        assertTrue(stdout.contains("YAME-CAP-002"), "Expected YAME-CAP-002: " + stdout);
    }

    @Test
    void functionWrappingBudgetInRecordPreservesOwnershipAlias() throws Exception {
        Path file = tempDir.resolve("wrap_budget_alias.yame");
        Files.writeString(file, """
            package test.codex;

            public record Wallet(b: Budget<Fuel>);

            public fn wrapBudget(b: Budget<Fuel>) -> Wallet effects() {
                return Wallet(b);
            }

            public fn bad(consume b: Budget<Fuel>) -> Unit effects() {
                val w: Wallet = wrapBudget(b);
                val b1: Budget<Fuel> = b.spend(1L);
                val b2: Budget<Fuel> = w.b.spend(1L);
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "wrapBudget(b) must preserve Wallet.b ownership alias so spending both b and w.b fails: " + stdout);
        assertTrue(stdout.contains("YAME-CAP-002"), "Expected YAME-CAP-002: " + stdout);
    }

    @Test
    void functionSpendingBudgetParamConsumesCallerArgument() throws Exception {
        Path file = tempDir.resolve("callee_spends_budget_twice.yame");
        Files.writeString(file, """
            package test.codex;

            public fn spendOne(b: Budget<Fuel>) -> Budget<Fuel> effects() {
                return b.spend(1L);
            }

            public fn bad(consume b: Budget<Fuel>) -> Unit effects() {
                val c1: Budget<Fuel> = spendOne(b);
                val c2: Budget<Fuel> = spendOne(b);
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Calling spendOne(b) twice must fail because callee consumes b: " + stdout);
        assertTrue(stdout.contains("YAME-CAP-002"), "Expected YAME-CAP-002: " + stdout);
    }

    @Test
    void functionSpendingBudgetParamAllowsSpendingReturnedRemainder() throws Exception {
        Path file = tempDir.resolve("callee_spends_budget_chain_ok.yame");
        Files.writeString(file, """
            package test.codex;

            public fn spendOne(b: Budget<Fuel>) -> Budget<Fuel> effects() {
                return b.spend(1L);
            }

            public fn ok(consume b: Budget<Fuel>) -> Budget<Fuel> effects() {
                val c1: Budget<Fuel> = spendOne(b);
                return c1.spend(1L);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Spending the fresh remainder returned by spendOne(b) must succeed: " + stdout);
    }

    @Test
    void secretLiteralWithEscapedQuoteIsCompletelyRedacted() throws Exception {
        Path file = tempDir.resolve("secret_escaped_quote_redaction.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad() -> Unit effects() {
                val value: Secret<String> = "prefix\\"confidential-suffix-98765";
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Type mismatch on Secret<String> = String must fail: " + stdout);
        assertFalse(stdout.contains("confidential-suffix-98765"),
            "Diagnostic must not leak suffix after escaped quote: " + stdout);
        assertFalse(stdout.contains("prefix"),
            "Diagnostic must not leak prefix before escaped quote: " + stdout);
        assertTrue(stdout.contains("Secret(****)"),
            "Diagnostic must mask escaped-quote secret literal with Secret(****): " + stdout);
    }

    @Test
    void secretAliasLiteralWithEscapedQuoteIsCompletelyRedacted() throws Exception {
        Path file = tempDir.resolve("secret_alias_escaped_quote_redaction.yame");
        Files.writeString(file, """
            package test.codex;

            public type Hidden = Secret<String>;

            public fn bad() -> Unit effects() {
                val value: Hidden = "alpha\\"beta-secret-54321";
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Type mismatch on Hidden = String must fail: " + stdout);
        assertFalse(stdout.contains("beta-secret-54321"),
            "Diagnostic must not leak suffix after escaped quote on alias: " + stdout);
        assertFalse(stdout.contains("alpha"),
            "Diagnostic must not leak prefix before escaped quote on alias: " + stdout);
        assertTrue(stdout.contains("Secret(****)"),
            "Diagnostic must mask aliased escaped-quote secret literal with Secret(****): " + stdout);
    }

    @Test
    void recordCallbackNamedParseReturningBoolDoesNotClearUntrustedTaint() throws Exception {
        Path file = tempDir.resolve("decoder_parse_bool_taint.yame");
        Files.writeString(file, """
            package test.codex;

            public record Decoder(parse: (Untrusted<Option<Int>>) -> Bool effects());

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn bad(d: Decoder, flag: Untrusted<Option<Int>>) -> Unit effects(PaymentWrite) {
                if (d.parse(flag)) {
                    pay();
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Callback field named 'parse' returning Bool must NOT clear untrusted taint: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void callbackAndFnNamedValidateReturningBoolDoesNotClearUntrustedTaint() throws Exception {
        Path file = tempDir.resolve("validate_bool_taint.yame");
        Files.writeString(file, """
            package test.codex;

            public record Checker(validate: (Untrusted<Option<Int>>) -> Bool effects());

            public fn pay() -> Unit effects(PaymentWrite) {
                return ();
            }

            public fn badField(c: Checker, flag: Untrusted<Option<Int>>) -> Unit effects(PaymentWrite) {
                if (c.validate(flag)) {
                    pay();
                }
                return ();
            }

            public fn badParam(validate: (Untrusted<Option<Int>>) -> Bool effects(), flag: Untrusted<Option<Int>>) -> Unit effects(PaymentWrite) {
                if (validate(flag)) {
                    pay();
                }
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Callback named 'validate' returning Bool must NOT clear untrusted taint: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void validationResultWithoutSuccessPathStillBlocksPrivilegedEffect() throws Exception {
        Path file = tempDir.resolve("validate_err_path_taint.yame");
        Files.writeString(file, """
            package test.codex;

            public enum ValidationError {
                InvalidInput()
            }

            public fn pay() -> Int effects(PaymentWrite) {
                return 1;
            }

            public fn validateFlag(raw: Untrusted<Bool>) -> Result<Validated<Bool>, ValidationError> effects() {
                return Ok(Validated(true));
            }

            public fn badIsOk(raw: Untrusted<Bool>) -> Int effects(PaymentWrite) {
                if (isOk(validateFlag(raw))) {
                    return pay();
                }
                return 0;
            }

            public fn badErrArm(raw: Untrusted<Bool>) -> Int effects(PaymentWrite) {
                return match (validateFlag(raw)) {
                    case Ok(_) => { 0 },
                    case Err(_) => { pay() }
                };
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Branching on isOk(validateFlag) or Err arm must still reject privileged effects: " + stdout);
        assertTrue(stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + stdout);
    }

    @Test
    void recordCallbackReturningValidatedResultAllowsPrivilegedEffectAfterSuccessPath() throws Exception {
        Path file = tempDir.resolve("validator_callback_success_ok.yame");
        Files.writeString(file, """
            package test.codex;

            public enum ValidationError {
                InvalidInput()
            }

            public record Validator(parse: (Untrusted<Bool>) -> Result<Validated<Bool>, ValidationError> effects());

            public fn pay() -> Int effects(PaymentWrite) {
                return 1;
            }

            public fn okViaPropagate(vld: Validator, raw: Untrusted<Bool>) -> Result<Int, ValidationError> effects(PaymentWrite) {
                val verified: Validated<Bool> = vld.parse(raw)?;
                if (verified) {
                    return Ok(pay());
                } else {
                    return Ok(0);
                }
            }

            public fn okViaMatch(vld: Validator, raw: Untrusted<Bool>) -> Result<Int, ValidationError> effects(PaymentWrite) {
                val res = vld.parse(raw);
                return match (res) {
                    case Ok(verified) => {
                        if (verified) {
                            Ok(pay())
                        } else {
                            Ok(0)
                        }
                    },
                    case Err(e) => { Err(e) }
                };
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Resolved validator callback returning Result<Validated<Bool>, ValidationError> must allow privileged effect on Ok/? path: " + stdout);
    }

    @Test
    void forkReturnDoesNotExitEnclosingFunctionAtRuntime() throws Exception {
        String source = """
            package test.codex.forkreturn;

            public fn parentReturnsZero() -> Int effects() {
                val s = scope {
                    val t = fork {
                        return 1;
                    };
                };
                return 0;
            }
            """;

        Path file = tempDir.resolve("fork_return_boundary.yame");
        Files.writeString(file, source, StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int checkCode = Main.run(
            new String[]{"check", "--format=json", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, checkCode, "scope/fork with child return must pass checking: " + out.toString(StandardCharsets.UTF_8));

        var lexer = new yame.parser.Lexer(source, "fork_return_boundary.yame");
        var parser = new yame.parser.Parser(lexer, "fork_return_boundary.yame");
        var unit = parser.parse();
        var resolver = new yame.typechecker.NameResolver();
        resolver.resolve(unit);
        var tc = new yame.typechecker.TypeChecker();
        tc.check(unit);

        var gen = new yame.codegen.Java25CodeGenerator();
        Path outDir = tempDir.resolve("fork_return_boundary_out");
        Files.createDirectories(outDir);
        gen.setOutputDir(outDir);
        var outputs = gen.generate(unit);

        java.util.Map<String, byte[]> classMap = new java.util.LinkedHashMap<>();
        for (Path p : outputs) {
            byte[] raw = Files.readAllBytes(p);
            byte[] patched = raw.clone();
            patched[4] = 0;
            patched[5] = 0;
            patched[6] = 0;
            patched[7] = 69;
            var cm = java.lang.classfile.ClassFile.of().parse(raw);
            classMap.put(cm.thisClass().asInternalName().replace('/', '.'), patched);
        }

        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] b = classMap.get(name);
                if (b != null) return defineClass(name, b, 0, b.length);
                return super.findClass(name);
            }
        };

        Class<?> fn = loader.loadClass("test.codex.forkreturn.parentReturnsZero$Fn");
        Object result = fn.getMethod("invoke").invoke(null);
        assertEquals(0, result, "return inside fork must only exit the child task, not parentReturnsZero()");
    }

    @Test
    void forkTasksWithCaptureAndJoinReturnResultsAtRuntime() throws Exception {
        String source = """
            package test.codex.forkjoin;

            public fn sumForked(x: Int) -> Result<Int, ScopeError> effects() {
                return scope {
                    val t1 = fork {
                        return x + 10;
                    };
                    val t2 = fork {
                        x * 2
                    };
                    val r1 = t1.join();
                    val r2 = t2.join();
                    match (r1) {
                        case Ok(a) => {
                            match (r2) {
                                case Ok(b) => { a + b },
                                case Err(_) => { 0 }
                            }
                        },
                        case Err(_) => { 0 }
                    }
                };
            }

            public fn earlyExitFromScope(early: Bool) -> Int effects() {
                val s = scope {
                    val t = fork {
                        return 1;
                    };
                    if (early) {
                        return 99;
                    }
                };
                return 0;
            }
            """;

        Path file = tempDir.resolve("fork_join_exec.yame");
        Files.writeString(file, source, StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int checkCode = Main.run(
            new String[]{"check", "--format=json", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, checkCode, "scope/fork/join with captures must pass checking: " + out.toString(StandardCharsets.UTF_8));

        var lexer = new yame.parser.Lexer(source, "fork_join_exec.yame");
        var parser = new yame.parser.Parser(lexer, "fork_join_exec.yame");
        var unit = parser.parse();
        var resolver = new yame.typechecker.NameResolver();
        resolver.resolve(unit);
        var tc = new yame.typechecker.TypeChecker();
        tc.check(unit);

        var gen = new yame.codegen.Java25CodeGenerator();
        Path outDir = tempDir.resolve("fork_join_exec_out");
        Files.createDirectories(outDir);
        gen.setOutputDir(outDir);
        var outputs = gen.generate(unit);

        java.util.Map<String, byte[]> classMap = new java.util.LinkedHashMap<>();
        for (Path p : outputs) {
            byte[] raw = Files.readAllBytes(p);
            byte[] patched = raw.clone();
            patched[4] = 0;
            patched[5] = 0;
            patched[6] = 0;
            patched[7] = 69;
            var cm = java.lang.classfile.ClassFile.of().parse(raw);
            classMap.put(cm.thisClass().asInternalName().replace('/', '.'), patched);
        }

        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] b = classMap.get(name);
                if (b != null) return defineClass(name, b, 0, b.length);
                return super.findClass(name);
            }
        };

        Class<?> sumFn = loader.loadClass("test.codex.forkjoin.sumForked$Fn");
        java.util.Map.Entry<?, ?> sumRes =
            (java.util.Map.Entry<?, ?>) sumFn.getMethod("invoke", int.class).invoke(null, 15);
        assertEquals("Ok", sumRes.getKey());
        assertEquals(55, sumRes.getValue());

        Class<?> earlyFn = loader.loadClass("test.codex.forkjoin.earlyExitFromScope$Fn");
        assertEquals(99, earlyFn.getMethod("invoke", boolean.class).invoke(null, true));
        assertEquals(0, earlyFn.getMethod("invoke", boolean.class).invoke(null, false));
    }

    @Test
    void shadowedCallbackInPostconditionIsNotEquatedWithOriginalCallback() throws Exception {
        Path file = tempDir.resolve("shadowed_callback_postcond.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(a: () -> Int effects(), b: () -> Int effects()) -> Int effects()
                ensures (result == 0)
            {
                val x: Int = a();
                val a = b;
                return x - a();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Shadowed callback 'val a = b' must NOT be equated with original 'a()': " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void reassignedCallbackInPostconditionIsNotEquatedWithPreviousCallback() throws Exception {
        Path file = tempDir.resolve("reassigned_callback_postcond.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(a: () -> Int effects(), b: () -> Int effects()) -> Int effects()
                ensures (result == 0)
            {
                var f: () -> Int effects() = a;
                val x: Int = f();
                f = b;
                return x - f();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Reassigned callback 'f = b' must NOT be equated with previous 'f()': " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void shadowedCallbackAtCallSitePreconditionIsNotEquatedWithOriginalCallback() throws Exception {
        Path file = tempDir.resolve("shadowed_callback_callsite.yame");
        Files.writeString(file, """
            package test.codex;

            public fn requireZero(v: Int) -> Int effects()
                requires (v == 0)
            {
                return v;
            }

            public fn bad(a: () -> Int effects(), b: () -> Int effects()) -> Int effects() {
                val x: Int = a();
                val a = b;
                return requireZero(x - a());
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Call-site precondition check must NOT equate shadowed callback 'a()' with original 'a()': " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void shadowedRecordCallbackFieldIsNotEquatedAcrossReceivers() throws Exception {
        Path file = tempDir.resolve("shadowed_record_callback.yame");
        Files.writeString(file, """
            package test.codex;

            public record Box(get: () -> Int effects());

            public fn bad(d: Box, d2: Box) -> Int effects()
                ensures (result == 0)
            {
                val x: Int = d.get();
                val d = d2;
                return x - d.get();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Shadowed record receiver 'val d = d2' must NOT equate d.get() across different receivers: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void aliasedPureCallbackProvesEqualityInPostconditionAndCallSite() throws Exception {
        Path file = tempDir.resolve("aliased_pure_callback_ok.yame");
        Files.writeString(file, """
            package test.codex;

            public fn requireZero(v: Int) -> Int effects()
                requires (v == 0)
                ensures (result == 0)
            {
                return v;
            }

            public fn good(a: () -> Int effects()) -> Int effects()
                ensures (result == 0)
            {
                val x: Int = a();
                val c = a;
                val diff: Int = x - c();
                val checked: Int = requireZero(diff);
                return diff;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Aliased pure callback 'val c = a' must prove a() - c() == 0: " + stdout);
    }

    @Test
    void impureCallbackCallsAreNotEquatedAsPureInPostcondition() throws Exception {
        Path file = tempDir.resolve("impure_callback_postcond.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(a: () -> Int effects(Io)) -> Int effects(Io)
                ensures (result == 0)
            {
                return a() - a();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", "--verify=smt", "--smt-backend=jvm", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Impure callback calls a() - a() must NOT be certified as equal: " + stdout);
        assertTrue(stdout.contains("YAME-VERIFY-001"), "Expected YAME-VERIFY-001: " + stdout);
    }

    @Test
    void nonReturningIfWithoutElseMergesMutatedRefinementState() throws Exception {
        Path file = tempDir.resolve("ref_if_no_else_mutation.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(flag: Bool) -> Int[1..10] effects() {
                var x: Int = 1;
                if (flag) {
                    x = 0;
                }
                return x;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Non-returning if without else mutating x=0 must fail Int[1..10] check: " + stdout);
        assertTrue(stdout.contains("YAME-REF-001"), "Expected YAME-REF-001: " + stdout);
    }

    @Test
    void nonReturningMatchArmAndBlockMergeMutatedRefinementState() throws Exception {
        Path file = tempDir.resolve("ref_match_block_mutation.yame");
        Files.writeString(file, """
            package test.codex;

            public fn badMatch(opt: Option<Int>) -> Int[1..10] effects() {
                var x: Int = 1;
                match (opt) {
                    case Some(_) => { x = 0; },
                    case None() => { () }
                };
                return x;
            }

            public fn badBlock() -> Int[1..10] effects() {
                var x: Int = 1;
                {
                    x = 0;
                };
                return x;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Match arm and nested block mutating x=0 must fail Int[1..10] check: " + stdout);
        assertTrue(stdout.contains("YAME-REF-001"), "Expected YAME-REF-001: " + stdout);
    }

    @Test
    void ifWithoutElseShadowingDoesNotCorruptOuterRefinement() throws Exception {
        Path file = tempDir.resolve("ref_if_shadow_ok.yame");
        Files.writeString(file, """
            package test.codex;

            public fn ok(flag: Bool) -> Int[1..10] effects() {
                val x: Int[1..10] = 5;
                if (flag) {
                    val x: Int = 0;
                }
                return x;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Local shadowing inside if-branch must not corrupt outer x: " + stdout);
    }

    @Test
    void monotonicWhileWithStepGreaterThanOneAccountsForOvershoot() throws Exception {
        Path file = tempDir.resolve("ref_while_overshoot_step2.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad() -> Int[0..1] effects() {
                var i: Int = 0;
                while (i < 1) {
                    i = i + 2;
                };
                return i;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "while (i < 1) { i = i + 2; } exits with i=2 and must fail Int[0..1]: " + stdout);
        assertTrue(stdout.contains("YAME-REF-001"), "Expected YAME-REF-001: " + stdout);
    }

    @Test
    void monotonicWhileWithMultipleIncrementsAccountsForOvershoot() throws Exception {
        Path file = tempDir.resolve("ref_while_overshoot_two_inc.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad() -> Int[0..1] effects() {
                var i: Int = 0;
                while (i < 1) {
                    i = i + 1;
                    i = i + 1;
                };
                return i;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "while (i < 1) { i = i + 1; i = i + 1; } exits with i=2 and must fail Int[0..1]: " + stdout);
        assertTrue(stdout.contains("YAME-REF-001"), "Expected YAME-REF-001: " + stdout);
    }

    @Test
    void monotonicWhileWithStepTwoAllowsOvershootBound() throws Exception {
        Path file = tempDir.resolve("ref_while_overshoot_step2_ok.yame");
        Files.writeString(file, """
            package test.codex;

            public fn ok() -> Int[0..2] effects() {
                var i: Int = 0;
                while (i < 1) {
                    i = i + 2;
                };
                return i;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "while (i < 1) { i = i + 2; } must satisfy Int[0..2]: " + stdout);
    }

    @Test
    void monotonicWhileWithPreLoopUpperAboveLimitDoesNotFalselyTighten() throws Exception {
        Path file = tempDir.resolve("ref_while_zero_iter_upper.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad(x: Int[0..100]) -> Int[0..10] effects() {
                var i: Int = x;
                while (i < 10) {
                    i = i + 1;
                };
                return i;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "When x=100, while (i < 10) executes 0 times and returns 100 outside Int[0..10]: " + stdout);
        assertTrue(stdout.contains("YAME-REF-001"), "Expected YAME-REF-001: " + stdout);
    }

    @Test
    void tupleDestructureLiteralViolatingRefinementIsRejected() throws Exception {
        Path file = tempDir.resolve("ref_tuple_destructure_lit.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad() -> Int[1..10] effects() {
                val (x: Int[1..10], y: Int) = (0, 0);
                return x;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Destructuring (0, 0) into Int[1..10] must fail with YAME-REF-001: " + stdout);
        assertTrue(stdout.contains("YAME-REF-001"), "Expected YAME-REF-001: " + stdout);

        ByteArrayOutputStream smtOut = new ByteArrayOutputStream();
        ByteArrayOutputStream smtErr = new ByteArrayOutputStream();
        int smtCode = Main.run(
            new String[]{"check", "--verify=smt", "--smt-backend=jvm", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(smtOut, true, StandardCharsets.UTF_8),
            new PrintStream(smtErr, true, StandardCharsets.UTF_8)
        );
        String smtStdout = smtOut.toString(StandardCharsets.UTF_8);
        assertEquals(1, smtCode, "SMT check must also reject destructuring (0, 0) into Int[1..10]: " + smtStdout);
        assertTrue(smtStdout.contains("YAME-REF-001"), "Expected YAME-REF-001 under SMT: " + smtStdout);
    }

    @Test
    void tupleDestructureVariableViolatingRefinementIsRejected() throws Exception {
        Path file = tempDir.resolve("ref_tuple_destructure_var.yame");
        Files.writeString(file, """
            package test.codex;

            public fn badParam(t: (Int, Int)) -> Int[1..10] effects() {
                val (x: Int[1..10], y: Int) = t;
                return x;
            }

            public fn badLocal() -> Int[1..10] effects() {
                val t = (0, 0);
                val (x: Int[1..10], y: Int) = t;
                return x;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Destructuring unrefined tuple variable into Int[1..10] must fail with YAME-REF-001: " + stdout);
        assertTrue(stdout.contains("YAME-REF-001"), "Expected YAME-REF-001: " + stdout);
    }

    @Test
    void tupleVariableAnnotatedWithViolatingRefinementIsRejected() throws Exception {
        Path file = tempDir.resolve("ref_tuple_var_annotation.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad() -> Int[1..10] effects() {
                val t: (Int[1..10], Int) = (0, 0);
                val (x: Int[1..10], y: Int) = t;
                return x;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Assigning (0, 0) to (Int[1..10], Int) must fail with YAME-REF-001: " + stdout);
        assertTrue(stdout.contains("YAME-REF-001"), "Expected YAME-REF-001: " + stdout);
    }

    @Test
    void tupleDestructureSatisfyingRefinementPasses() throws Exception {
        Path file = tempDir.resolve("ref_tuple_destructure_ok.yame");
        Files.writeString(file, """
            package test.codex;

            public fn okLit() -> Int[1..10] effects() {
                val (x: Int[1..10], y: Int) = (5, 0);
                return x;
            }

            public fn okParam(t: (Int[1..10], Int)) -> Int[1..10] effects() {
                val (x: Int[1..10], y: Int) = t;
                return x;
            }

            public fn okLocal() -> Int[1..10] effects() {
                val t = (5, 0);
                val (x: Int[1..10], y: Int) = t;
                return x;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Valid tuple destructuring satisfying Int[1..10] must pass: " + stdout);
    }

    @Test
    void aliasedProtocolInstanceTransitionRejectsRepeatCharge() throws Exception {
        Path file = tempDir.resolve("proto_alias_instance_repeat.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn bad() -> Unit effects(PaymentWrite) {
                val a = PaymentFlow.start();
                val b = a;
                val c = a.charge();
                val d = b.charge();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Repeat charge via aliased protocol token must fail with YAME-PROTO-004: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-004"), "Expected YAME-PROTO-004: " + stdout);
    }

    @Test
    void aliasedProtocolConsumeRejectsSecondConsumeViaAlias() throws Exception {
        Path file = tempDir.resolve("proto_alias_consume_repeat.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn bad() -> Unit effects(PaymentWrite) {
                val a = PaymentFlow.start();
                val b = a;
                val c = PaymentFlow.charge(consume a);
                val d = PaymentFlow.charge(consume b);
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Second consume transition via aliased protocol token must fail with YAME-PROTO-004: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-004"), "Expected YAME-PROTO-004: " + stdout);
    }

    @Test
    void tupleAliasedProtocolInstanceTransitionRejectsRepeatCharge() throws Exception {
        Path file = tempDir.resolve("proto_tuple_alias_repeat.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn bad() -> Unit effects(PaymentWrite) {
                val a = PaymentFlow.start();
                val pair = (0, a);
                val (n: Int, b) = pair;
                val c = a.charge();
                val d = b.charge();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Repeat charge via tuple-aliased protocol token must fail with YAME-PROTO-004: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-004"), "Expected YAME-PROTO-004: " + stdout);
    }

    @Test
    void aliasedProtocolSingleTransitionResolvesCleanly() throws Exception {
        Path file = tempDir.resolve("proto_alias_single_ok.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn ok() -> Unit effects(PaymentWrite) {
                val a = PaymentFlow.start();
                val b = a;
                val c = a.charge();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Single valid transition on aliased protocol token must resolve cleanly: " + stdout);
    }

    @Test
    void tupleComponentRefinementSnapshottedBeforeLaterElementMutation() throws Exception {
        Path file = tempDir.resolve("ref_tuple_mutation_snapshot.yame");
        Files.writeString(file, """
            package test.codex;

            public fn bad() -> Int[1..10] effects() {
                var x: Int = 0;
                val t = (x, { x = 1; 0 });
                val (a: Int[1..10], b: Int) = t;
                return a;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Tuple element 0 captured 0 before element 1 mutated x=1; must fail with YAME-REF-001: " + stdout);
        assertTrue(stdout.contains("YAME-REF-001"), "Expected YAME-REF-001: " + stdout);

        ByteArrayOutputStream smtOut = new ByteArrayOutputStream();
        ByteArrayOutputStream smtErr = new ByteArrayOutputStream();
        int smtCode = Main.run(
            new String[]{"check", "--verify=smt", "--smt-backend=jvm", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(smtOut, true, StandardCharsets.UTF_8),
            new PrintStream(smtErr, true, StandardCharsets.UTF_8)
        );
        String smtStdout = smtOut.toString(StandardCharsets.UTF_8);
        assertEquals(1, smtCode, "SMT check must also reject mutating tuple capturing 0: " + smtStdout);
        assertTrue(smtStdout.contains("YAME-REF-001"), "Expected YAME-REF-001 under SMT: " + smtStdout);
    }

    @Test
    void binaryExprAndCallArgRefinementSnapshottedBeforeLaterMutation() throws Exception {
        Path binFile = tempDir.resolve("ref_bin_mutation_snapshot.yame");
        Files.writeString(binFile, """
            package test.codex;

            public fn badBin() -> Int[1..10] effects() {
                var x: Int = 0;
                val a: Int[1..10] = x + { x = 1; 0 };
                return a;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream binOut = new ByteArrayOutputStream();
        ByteArrayOutputStream binErr = new ByteArrayOutputStream();
        int binCode = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", binFile.toString()},
            new PrintStream(binOut, true, StandardCharsets.UTF_8),
            new PrintStream(binErr, true, StandardCharsets.UTF_8)
        );
        String binStdout = binOut.toString(StandardCharsets.UTF_8);
        assertEquals(1, binCode, "Binary LHS x=0 captured before RHS mutates x=1; must fail with YAME-REF-001: " + binStdout);
        assertTrue(binStdout.contains("YAME-REF-001"), "Expected YAME-REF-001: " + binStdout);

        Path callFile = tempDir.resolve("ref_call_mutation_snapshot.yame");
        Files.writeString(callFile, """
            package test.codex;

            public fn requirePos(a: Int[1..10], b: Int) -> Int effects() {
                return a + b;
            }

            public fn badCall() -> Int effects() {
                var x: Int = 0;
                return requirePos(x, { x = 1; 0 });
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream callOut = new ByteArrayOutputStream();
        ByteArrayOutputStream callErr = new ByteArrayOutputStream();
        int callCode = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", callFile.toString()},
            new PrintStream(callOut, true, StandardCharsets.UTF_8),
            new PrintStream(callErr, true, StandardCharsets.UTF_8)
        );
        String callStdout = callOut.toString(StandardCharsets.UTF_8);
        assertEquals(1, callCode, "Call arg 0 x=0 captured before arg 1 mutates x=1; must fail with YAME-REF-001: " + callStdout);
        assertTrue(callStdout.contains("YAME-REF-001"), "Expected YAME-REF-001: " + callStdout);
    }

    @Test
    void tupleComponentMutationAfterEarlierValidElementStillPasses() throws Exception {
        Path file = tempDir.resolve("ref_tuple_mutation_valid.yame");
        Files.writeString(file, """
            package test.codex;

            public fn ok() -> Int[1..10] effects() {
                var x: Int = 5;
                val t = (x, { x = 0; 0 });
                val (a: Int[1..10], b: Int) = t;
                return a;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Tuple capturing x=5 before element 1 sets x=0 must satisfy Int[1..10]: " + stdout);
    }

    @Test
    void blockValuedTupleAbandoningMustResolveProtocolIsRejected() throws Exception {
        Path file = tempDir.resolve("proto_block_tuple_abandon.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn bad() -> Unit effects(PaymentWrite) {
                val pair = { (PaymentFlow.start(), 0) };
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Unresolved @must_resolve token returned in block-valued tuple must fail with YAME-PROTO-002: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + stdout);
    }

    @Test
    void discardedBlockTupleProtocolExprStmtIsRejected() throws Exception {
        Path file = tempDir.resolve("proto_block_tuple_discard.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn bad() -> Unit effects(PaymentWrite) {
                { (PaymentFlow.start(), 0) };
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Discarded block-valued tuple with unresolved @must_resolve token must fail with YAME-PROTO-002: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + stdout);
    }

    @Test
    void blockValuedTupleDestructureAndSingleTransitionResolvesCleanly() throws Exception {
        Path file = tempDir.resolve("proto_block_tuple_ok.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn ok() -> Unit effects(PaymentWrite) {
                val pair = { (PaymentFlow.start(), 0) };
                val (tok, n: Int) = pair;
                val done = tok.charge();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Resolving @must_resolve token destructured from block-valued tuple must pass: " + stdout);
    }

    @Test
    void blockValuedTupleDoubleTransitionViaDestructuredAliasesIsRejected() throws Exception {
        Path file = tempDir.resolve("proto_block_tuple_double_charge.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn bad() -> Unit effects(PaymentWrite) {
                val pair = { (PaymentFlow.start(), 0) };
                val (a, n1: Int) = pair;
                val (b, n2: Int) = pair;
                val c = a.charge();
                val d = b.charge();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Double charge via aliases destructured from block-valued tuple must fail with YAME-PROTO-004: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-004"), "Expected YAME-PROTO-004: " + stdout);
    }

    @Test
    void ordinaryFunctionReturningMustResolveProtocolAbandonedIsRejected() throws Exception {
        Path boundFile = tempDir.resolve("proto_fn_return_abandon.yame");
        Files.writeString(boundFile, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn make() -> PaymentFlow<Start> effects() {
                return PaymentFlow.start();
            }

            public fn bad() -> Unit effects(PaymentWrite) {
                val p = make();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        ByteArrayOutputStream err1 = new ByteArrayOutputStream();
        int code1 = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", boundFile.toString()},
            new PrintStream(out1, true, StandardCharsets.UTF_8),
            new PrintStream(err1, true, StandardCharsets.UTF_8)
        );
        String stdout1 = out1.toString(StandardCharsets.UTF_8);
        assertEquals(1, code1, "Abandoning @must_resolve token returned by ordinary function must fail with YAME-PROTO-002: " + stdout1);
        assertTrue(stdout1.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + stdout1);

        Path discardedFile = tempDir.resolve("proto_fn_return_discard.yame");
        Files.writeString(discardedFile, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn make() -> PaymentFlow<Start> effects() {
                return PaymentFlow.start();
            }

            public fn badDiscard() -> Unit effects(PaymentWrite) {
                make();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        ByteArrayOutputStream err2 = new ByteArrayOutputStream();
        int code2 = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", discardedFile.toString()},
            new PrintStream(out2, true, StandardCharsets.UTF_8),
            new PrintStream(err2, true, StandardCharsets.UTF_8)
        );
        String stdout2 = out2.toString(StandardCharsets.UTF_8);
        assertEquals(1, code2, "Discarding @must_resolve token returned by ordinary function must fail with YAME-PROTO-002: " + stdout2);
        assertTrue(stdout2.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + stdout2);
    }

    @Test
    void ordinaryFunctionReturningProtocolTupleAbandonedIsRejected() throws Exception {
        Path file = tempDir.resolve("proto_fn_return_tuple_abandon.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn makePair() -> (PaymentFlow<Start>, Int) effects() {
                return (PaymentFlow.start(), 0);
            }

            public fn bad() -> Unit effects(PaymentWrite) {
                val pair = makePair();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Abandoning tuple with @must_resolve token returned by function must fail with YAME-PROTO-002: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + stdout);
    }

    @Test
    void ordinaryFunctionReturningProtocolResolvedCleanlyPasses() throws Exception {
        Path file = tempDir.resolve("proto_fn_return_ok.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn make() -> PaymentFlow<Start> effects() {
                return PaymentFlow.start();
            }

            public fn makePair() -> (PaymentFlow<Start>, Int) effects() {
                return (PaymentFlow.start(), 0);
            }

            public fn makeDone() -> PaymentFlow<Done> effects(PaymentWrite) {
                val p = PaymentFlow.start();
                return p.charge();
            }

            public fn ok() -> Unit effects(PaymentWrite) {
                val p = make();
                val d1 = p.charge();
                val (tok, n: Int) = makePair();
                val d2 = tok.charge();
                val d3 = makeDone();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Resolving tokens returned from ordinary functions (scalar, tuple, final) must pass: " + stdout);
    }

    @Test
    void tupleParameterMustResolveProtocolAbandonedIsRejected() throws Exception {
        Path file = tempDir.resolve("proto_tuple_param_abandon.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn bad(pair: (PaymentFlow<Start>, Int)) -> Unit effects(PaymentWrite) {
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Abandoning @must_resolve protocol token inside tuple parameter must fail with YAME-PROTO-002: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + stdout);
    }

    @Test
    void nestedAliasedTupleParameterMustResolveProtocolAbandonedIsRejected() throws Exception {
        Path file = tempDir.resolve("proto_nested_alias_tuple_param_abandon.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public type Pay = PaymentFlow<Start>;
            public type Nested = ((Pay, Int), String);

            public fn bad(x: Nested) -> Unit effects(PaymentWrite) {
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Abandoning @must_resolve protocol token in nested aliased tuple parameter must fail with YAME-PROTO-002: " + stdout);
        assertTrue(stdout.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + stdout);
    }

    @Test
    void tupleParameterMustResolveProtocolResolvedCleanlyPasses() throws Exception {
        Path file = tempDir.resolve("proto_tuple_param_ok.yame");
        Files.writeString(file, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public type Pay = PaymentFlow<Start>;
            public type Nested = ((Pay, Int), String);

            public fn ok(pair: (PaymentFlow<Start>, Int)) -> Unit effects(PaymentWrite) {
                val (tok, n: Int) = pair;
                val d = tok.charge();
                return ();
            }

            public fn okNested(x: Nested) -> Unit effects(PaymentWrite) {
                val (inner, s: String) = x;
                val (tok, n: Int) = inner;
                val d = tok.charge();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, "Resolving tuple and nested aliased tuple protocol parameters must pass: " + stdout);
    }

    @Test
    void callbackRecordHelperAndPropagateMustResolveProtocolTracked() throws Exception {
        Path cbFile = tempDir.resolve("proto_cb_abandon.yame");
        Files.writeString(cbFile, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn badCb(maker: () -> PaymentFlow<Start>) -> Unit effects(PaymentWrite) {
                val p = maker();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream cbOut = new ByteArrayOutputStream();
        ByteArrayOutputStream cbErr = new ByteArrayOutputStream();
        int cbCode = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", cbFile.toString()},
            new PrintStream(cbOut, true, StandardCharsets.UTF_8),
            new PrintStream(cbErr, true, StandardCharsets.UTF_8)
        );
        String cbStdout = cbOut.toString(StandardCharsets.UTF_8);
        assertEquals(1, cbCode, "Abandoning @must_resolve token returned by callback must fail with YAME-PROTO-002: " + cbStdout);
        assertTrue(cbStdout.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + cbStdout);

        Path recAbandonFile = tempDir.resolve("proto_rec_param_abandon.yame");
        Files.writeString(recAbandonFile, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public record Wrap(tok: PaymentFlow<Start>);

            public fn badRec(w: Wrap) -> Unit effects(PaymentWrite) {
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream recOut = new ByteArrayOutputStream();
        ByteArrayOutputStream recErr = new ByteArrayOutputStream();
        int recCode = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", recAbandonFile.toString()},
            new PrintStream(recOut, true, StandardCharsets.UTF_8),
            new PrintStream(recErr, true, StandardCharsets.UTF_8)
        );
        String recStdout = recOut.toString(StandardCharsets.UTF_8);
        assertEquals(1, recCode, "Abandoning @must_resolve token inside record parameter must fail with YAME-PROTO-002: " + recStdout);
        assertTrue(recStdout.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + recStdout);

        Path helperDoubleFile = tempDir.resolve("proto_helper_consume_double.yame");
        Files.writeString(helperDoubleFile, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn finish(p: PaymentFlow<Start>) -> Unit effects(PaymentWrite) {
                val d = p.charge();
                return ();
            }

            public fn badDouble() -> Unit effects(PaymentWrite) {
                val a = PaymentFlow.start();
                finish(a);
                val d = a.charge();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream hdOut = new ByteArrayOutputStream();
        ByteArrayOutputStream hdErr = new ByteArrayOutputStream();
        int hdCode = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", helperDoubleFile.toString()},
            new PrintStream(hdOut, true, StandardCharsets.UTF_8),
            new PrintStream(hdErr, true, StandardCharsets.UTF_8)
        );
        String hdStdout = hdOut.toString(StandardCharsets.UTF_8);
        assertEquals(1, hdCode, "Using protocol token after passing it to finish(a) must fail with YAME-PROTO-004: " + hdStdout);
        assertTrue(hdStdout.contains("YAME-PROTO-004"), "Expected YAME-PROTO-004: " + hdStdout);

        Path propFile = tempDir.resolve("proto_propagate_unwrap.yame");
        Files.writeString(propFile, """
            package test.codex;

            @must_resolve
            protocol PaymentFlow {
                initial Start;
                states Start, Done;
                final Done;
                transition charge(Start) -> Done effects(PaymentWrite);
            }

            public fn openOrFail() -> Result<PaymentFlow<Start>, String> effects() {
                return Ok(PaymentFlow.start());
            }

            public fn badProp() -> Result<Unit, String> effects(PaymentWrite) {
                val tok = openOrFail()?;
                return Ok(());
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream propOut = new ByteArrayOutputStream();
        ByteArrayOutputStream propErr = new ByteArrayOutputStream();
        int propCode = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", propFile.toString()},
            new PrintStream(propOut, true, StandardCharsets.UTF_8),
            new PrintStream(propErr, true, StandardCharsets.UTF_8)
        );
        String propStdout = propOut.toString(StandardCharsets.UTF_8);
        assertEquals(1, propCode, "Abandoning @must_resolve token unwrapped via openOrFail()? must fail with YAME-PROTO-002: " + propStdout);
        assertTrue(propStdout.contains("YAME-PROTO-002"), "Expected YAME-PROTO-002: " + propStdout);
    }

    @Test
    void mismatchedBudgetKindAssignabilityIsRejected() throws Exception {
        Path file = tempDir.resolve("budget_kind_mismatch.yame");
        Files.writeString(file, """
            package test.codex;

            public fn convert(b: Budget<Retries>) -> Budget<Payment> effects() {
                return b;
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", file.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, "Assigning Budget<Retries> to Budget<Payment> must fail with YAME-TYPE-001/002: " + stdout);
        assertTrue(stdout.contains("YAME-TYPE-"), "Expected YAME-TYPE-* error: " + stdout);
    }

    @Test
    void functionTypeWithExtraEffectsOrDifferentSignatureCannotBeAssignedToPureFunctionType() throws Exception {
        Path effFile = tempDir.resolve("fn_type_effect_launder.yame");
        Files.writeString(effFile, """
            package test.codex;

            public fn bad(action: () -> Unit effects(PaymentWrite)) -> Unit effects() {
                val pure: () -> Unit effects() = action;
                pure();
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream effOut = new ByteArrayOutputStream();
        ByteArrayOutputStream effErr = new ByteArrayOutputStream();
        int effCode = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", effFile.toString()},
            new PrintStream(effOut, true, StandardCharsets.UTF_8),
            new PrintStream(effErr, true, StandardCharsets.UTF_8)
        );
        String effStdout = effOut.toString(StandardCharsets.UTF_8);
        assertEquals(1, effCode, "Assigning effectful function value to pure FunctionTypeExpr must fail: " + effStdout);
        assertTrue(effStdout.contains("YAME-TYPE-"), "Expected YAME-TYPE-* error: " + effStdout);

        Path sigFile = tempDir.resolve("fn_type_sig_mismatch.yame");
        Files.writeString(sigFile, """
            package test.codex;

            public fn badSig(f: (Int) -> Int effects()) -> Unit effects() {
                val g: (String) -> Bool effects() = f;
                return ();
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream sigOut = new ByteArrayOutputStream();
        ByteArrayOutputStream sigErr = new ByteArrayOutputStream();
        int sigCode = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", sigFile.toString()},
            new PrintStream(sigOut, true, StandardCharsets.UTF_8),
            new PrintStream(sigErr, true, StandardCharsets.UTF_8)
        );
        String sigStdout = sigOut.toString(StandardCharsets.UTF_8);
        assertEquals(1, sigCode, "Assigning (Int) -> Int to (String) -> Bool must fail: " + sigStdout);
        assertTrue(sigStdout.contains("YAME-TYPE-"), "Expected YAME-TYPE-* error: " + sigStdout);
    }

    @Test
    void budgetSpendAndSplitPreserveConcreteBudgetKind() throws Exception {
        Path badInstanceSpend = tempDir.resolve("budget_instance_spend_kind_mismatch.yame");
        Files.writeString(badInstanceSpend, """
            package test.codex;

            public fn convert(b: Budget<Retries>) -> Budget<Payment> effects() {
                return b.spend(1L);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        ByteArrayOutputStream err1 = new ByteArrayOutputStream();
        int code1 = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", badInstanceSpend.toString()},
            new PrintStream(out1, true, StandardCharsets.UTF_8),
            new PrintStream(err1, true, StandardCharsets.UTF_8)
        );
        String stdout1 = out1.toString(StandardCharsets.UTF_8);
        assertEquals(1, code1, "Returning b.spend(1L) on Budget<Retries> as Budget<Payment> must fail: " + stdout1);
        assertTrue(stdout1.contains("YAME-TYPE-"), "Expected YAME-TYPE-* error: " + stdout1);

        Path badStaticSpend = tempDir.resolve("budget_static_spend_kind_mismatch.yame");
        Files.writeString(badStaticSpend, """
            package test.codex;

            public fn convertStatic(b: Budget<Retries>) -> Budget<Payment> effects() {
                return Budget.spend(b, 1L);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        ByteArrayOutputStream err2 = new ByteArrayOutputStream();
        int code2 = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", badStaticSpend.toString()},
            new PrintStream(out2, true, StandardCharsets.UTF_8),
            new PrintStream(err2, true, StandardCharsets.UTF_8)
        );
        String stdout2 = out2.toString(StandardCharsets.UTF_8);
        assertEquals(1, code2, "Returning Budget.spend(b, 1L) on Budget<Retries> as Budget<Payment> must fail: " + stdout2);
        assertTrue(stdout2.contains("YAME-TYPE-"), "Expected YAME-TYPE-* error: " + stdout2);

        Path okSpend = tempDir.resolve("budget_spend_same_kind_ok.yame");
        Files.writeString(okSpend, """
            package test.codex;

            public fn ok(consume b: Budget<Fuel>) -> Budget<Fuel> effects() {
                return b.spend(1L);
            }
            """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out3 = new ByteArrayOutputStream();
        ByteArrayOutputStream err3 = new ByteArrayOutputStream();
        int code3 = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", okSpend.toString()},
            new PrintStream(out3, true, StandardCharsets.UTF_8),
            new PrintStream(err3, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, code3, "Returning b.spend(1L) on Budget<Fuel> as Budget<Fuel> must pass: " + out3.toString(StandardCharsets.UTF_8));
    }
}
