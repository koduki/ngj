package yame;

import yame.cli.Main;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import java.util.Comparator;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression suite covering the 5 P1 protocol-codegen soundness fixes:
 * 1. Unparameterized protocol transition effect union & assignability rejection to state-specific targets.
 * 2. Cross-module non-protocol nominal type shadowing global ProtocolDecl & qualified label preservation.
 * 3. Protocol refines transition/state inheritance filtering excluded parent states and child-first shadowing.
 * 4. ForExpr (yield + element binding), ForkExpr (returned Task<Proto>), and LambdaExpr (captured outer consume).
 * 5. TypeNormalizer preserving ProtocolDecl state arguments when a TypeAliasDecl shares the state name.
 */
public class ProtocolCodegenRegressionTest {

    private Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        tempDir = Files.createTempDirectory("yame-protocol-regression-");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (tempDir != null && Files.exists(tempDir)) {
            try (var stream = Files.walk(tempDir)) {
                stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
    }

    private record CliResult(int exitCode, String stdout, String stderr) {}

    private CliResult runCli(String... args) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int code = Main.run(
            args,
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        return new CliResult(code, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
    }

    private Path writeYame(String relativePath, String content) throws IOException {
        Path file = tempDir.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private Object invokeCompiledFn(Path outDir, String className, Class<?>[] paramTypes, Object... args) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(
            new URL[]{outDir.toUri().toURL()},
            ProtocolCodegenRegressionTest.class.getClassLoader()
        )) {
            Class<?> cls = loader.loadClass(className);
            Method invoke = cls.getMethod("invoke", paramTypes);
            return invoke.invoke(null, args);
        }
    }

    // =========================================================================
    // P1-1: Unparameterized protocol transitions & assignability
    // =========================================================================

    @Test
    @DisplayName("[P1-1a] Unparameterized protocol transition requires effects across ALL matching candidate transitions")
    void unparameterizedProtocolTransitionRequiresAllCandidateEffects() throws Exception {
        Path src = writeYame("p1_effects.yame", """
            package p1_effects;

            public protocol Conn {
                initial Init;
                states Open;
                final Closed;
                transition step(Init) -> Open effects();
                transition step(Open) -> Closed effects(Net);
            }

            public fn advance(c: Conn) -> Conn effects() {
                return c.step();
            }
            """);

        CliResult res = runCli("check", "--format=json", src.toString());
        assertEquals(1, res.exitCode(), "Expected check failure for missing Net effect on ambiguous step(): " + res.stdout());
        assertTrue(res.stdout().contains("YAME-EFFECT-001"),
            "Expected YAME-EFFECT-001 for missing Net effect across candidate transitions, got: " + res.stdout());
    }

    @Test
    @DisplayName("[P1-1b] Unparameterized SimpleTypeExpr(Proto) cannot be assigned to state-specific GenericTypeExpr(Proto, [State])")
    void unparameterizedProtocolCannotAssignToStateSpecificProtocol() throws Exception {
        Path badSrc = writeYame("p1_assign_bad.yame", """
            package p1_assign_bad;

            public protocol Conn {
                initial Init;
                states Open;
                final Closed;
                transition open(Init) -> Open effects();
                transition close(Open) -> Closed effects();
            }

            public fn closeOpen(c: Conn<Open>) -> Conn<Closed> effects() {
                return c.close();
            }

            public fn badCaller(c: Conn) -> Conn<Closed> effects() {
                return closeOpen(consume c);
            }
            """);

        CliResult badRes = runCli("check", "--format=json", badSrc.toString());
        assertEquals(1, badRes.exitCode(), "Expected type error passing unparameterized Conn to Conn<Open>: " + badRes.stdout());
        assertTrue(badRes.stdout().contains("YAME-TYPE-002") || badRes.stdout().contains("YAME-TYPE-005"),
            "Expected YAME-TYPE-002/005, got: " + badRes.stdout());

        Path goodSrc = writeYame("p1_assign_good.yame", """
            package p1_assign_good;

            public protocol Conn {
                initial Init;
                states Open;
                final Closed;
                transition open(Init) -> Open effects();
                transition close(Open) -> Closed effects();
            }

            public fn acceptAny(c: Conn) -> String effects() {
                return c.state();
            }

            public fn acceptWildcard(c: Conn<_>) -> String effects() {
                return c.state();
            }

            public fn goodCaller() -> String effects() {
                val c0 = Conn.start();
                val c1 = c0.open();
                val s1 = acceptWildcard(c1);
                val d0 = Conn.start();
                val d1 = d0.open();
                val s2 = acceptAny(d1);
                return s1;
            }
            """);

        CliResult goodRes = runCli("check", "--format=json", goodSrc.toString());
        assertEquals(0, goodRes.exitCode(), "Passing Conn<Open> to Conn or Conn<_> must succeed: " + goodRes.stdout());
    }

    // =========================================================================
    // P1-2: Cross-module non-protocol nominal shadowing & qualified preservation
    // =========================================================================

    @Test
    @DisplayName("[P1-2a] Cross-module record sharing name with @must_resolve protocol does not leak protocol tracking or codegen")
    void crossModuleRecordWithSameNameAsProtocolDoesNotLeakProtocol() throws Exception {
        Path protoMod = writeYame("proto_mod/session.yame", """
            package proto_mod;

            @must_resolve
            public protocol Session {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects(Net);
            }
            """);

        Path recMod = writeYame("rec_mod/session.yame", """
            package rec_mod;

            public record Session(id: Int);

            public fn makeAndRead() -> Int effects() {
                val s = Session(42);
                return s.id;
            }
            """);

        Path outDir = tempDir.resolve("out-p2a");
        CliResult buildRes = runCli("build", "--target=java25", "--out=" + outDir, protoMod.toString(), recMod.toString());
        assertEquals(0, buildRes.exitCode(),
            "Record Session in rec_mod must not be misidentified as proto_mod.Session: " + buildRes.stdout() + buildRes.stderr());

        Object result = invokeCompiledFn(outDir, "rec_mod.makeAndRead$Fn", new Class<?>[]{});
        assertEquals(42, result);
    }

    @Test
    @DisplayName("[P1-2b] Chained instance transitions preserve qualified protocol identity across colliding modules in CapabilityChecker")
    void crossModuleChainedTransitionPreservesQualifiedProtocolIdentity() throws Exception {
        Path p1 = writeYame("mod_a/flow.yame", """
            package mod_a;

            public protocol Flow {
                initial A;
                states B;
                final C;
                transition step(A) -> B effects();
                transition finish(B) -> C effects(IO);
            }
            """);

        Path p2 = writeYame("mod_b/flow.yame", """
            package mod_b;

            public protocol Flow {
                initial A;
                states B;
                final C;
                transition step(A) -> B effects();
                transition finish(B) -> C effects(Net);
            }
            """);

        Path caller = writeYame("mod_c/app.yame", """
            package mod_c;
            import mod_b.Flow;

            public fn runFlow() -> String effects(IO) {
                val f0 = Flow.start();
                val f1 = f0.step();
                val f2 = f1.finish();
                return f2.state();
            }
            """);

        CliResult res = runCli("check", "--format=json", p1.toString(), p2.toString(), caller.toString());
        assertEquals(1, res.exitCode(),
            "Expected missing Net effect on mod_b.Flow.finish() (must not fall back to mod_a.Flow): " + res.stdout());
        assertTrue(res.stdout().contains("YAME-EFFECT-001"),
            "Expected YAME-EFFECT-001, got: " + res.stdout());
    }

    // =========================================================================
    // P1-3: protocol refines excluded parent states/transitions & child shadowing
    // =========================================================================

    @Test
    @DisplayName("[P1-3a] Refining protocol excludes parent-only states and transitions across TypeChecker and ProtocolChecker")
    void refinesProtocolExcludesParentOnlyStatesAndTransitions() throws Exception {
        Path badStateSrc = writeYame("p3_bad_state.yame", """
            package p3_bad_state;

            public protocol BaseConn {
                initial Init;
                states Auth, Open;
                final Closed;
                transition startAuth(Init) -> Auth effects(Net);
                transition finishAuth(Auth) -> Open effects();
                transition open(Init) -> Open effects();
                transition close(Open) -> Closed effects(Net);
            }

            public protocol SimpleConn refines BaseConn {
                initial Init;
                states Open;
                final Closed;
                transition open(Init) -> Open effects();
                transition close(Open) -> Closed effects();
            }

            public fn badState(c: SimpleConn<Auth>) -> String effects() {
                return c.state();
            }
            """);

        CliResult badStateRes = runCli("check", "--format=json", badStateSrc.toString());
        assertEquals(1, badStateRes.exitCode(), "Expected unknown state Auth on SimpleConn: " + badStateRes.stdout());
        assertTrue(badStateRes.stdout().contains("YAME-TYPE-004"),
            "Expected YAME-TYPE-004 for excluded parent state Auth, got: " + badStateRes.stdout());

        Path badTransitionSrc = writeYame("p3_bad_trans.yame", """
            package p3_bad_trans;

            public protocol BaseConn {
                initial Init;
                states Auth, Open;
                final Closed;
                transition startAuth(Init) -> Auth effects(Net);
                transition finishAuth(Auth) -> Open effects();
                transition open(Init) -> Open effects();
                transition close(Open) -> Closed effects(Net);
            }

            public protocol SimpleConn refines BaseConn {
                initial Init;
                states Open;
                final Closed;
                transition open(Init) -> Open effects();
                transition close(Open) -> Closed effects();
            }

            public fn badTransition() -> String effects(Net) {
                val c0 = SimpleConn.start();
                val c1 = c0.startAuth();
                return c1.state();
            }
            """);

        CliResult badTransRes = runCli("check", "--format=json", badTransitionSrc.toString());
        assertEquals(1, badTransRes.exitCode(), "Expected failure calling excluded parent transition startAuth: " + badTransRes.stdout());
        assertTrue(badTransRes.stdout().contains("YAME-TYPE-025") || badTransRes.stdout().contains("YAME-PROTO-004"),
            "Expected YAME-TYPE-025 or YAME-PROTO-004, got: " + badTransRes.stdout());
    }

    @Test
    @DisplayName("[P1-3b] Refining protocol child override shadows parent transition effects and executes cleanly")
    void refinesProtocolChildOverrideShadowsParentTransitionEffects() throws Exception {
        Path src = writeYame("p3_override.yame", """
            package p3_override;

            public protocol BaseConn {
                initial Init;
                states Auth, Open;
                final Closed;
                transition startAuth(Init) -> Auth effects(Net);
                transition finishAuth(Auth) -> Open effects();
                transition open(Init) -> Open effects();
                transition close(Open) -> Closed effects(Net);
            }

            public protocol SimpleConn refines BaseConn {
                initial Init;
                states Open;
                final Closed;
                transition open(Init) -> Open effects();
                transition close(Open) -> Closed effects();
            }

            public fn pureClose() -> String effects() {
                val c0 = SimpleConn.start();
                val c1 = c0.open();
                val c2 = c1.close();
                return c2.state();
            }
            """);

        Path outDir = tempDir.resolve("out-p3b");
        CliResult buildRes = runCli("build", "--target=java25", "--out=" + outDir, src.toString());
        assertEquals(0, buildRes.exitCode(),
            "Child pure override of close must shadow parent Net effect: " + buildRes.stdout() + buildRes.stderr());

        Object result = invokeCompiledFn(outDir, "p3_override.pureClose$Fn", new Class<?>[]{});
        assertEquals("Closed", result);
    }

    // =========================================================================
    // P1-4: ForExpr, ForkExpr, and LambdaExpr protocol token handling
    // =========================================================================

    @Test
    @DisplayName("[P1-4a] for-yield preserves @must_resolve ownership: returning succeeds, abandoning emits YAME-PROTO-002")
    void forYieldCreatingMustResolveProtocolTokensSucceeds() throws Exception {
        Path goodSrc = writeYame("p4_for_yield_good.yame", """
            package p4_for_yield_good;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }

            public fn openAll(xs: List<Int>) -> List<Conn<Open>> effects() {
                return for (x <- xs) yield {
                    Conn.open()
                };
            }
            """);

        CliResult goodRes = runCli("check", "--format=json", goodSrc.toString());
        assertEquals(0, goodRes.exitCode(),
            "for-yield returning @must_resolve protocol tokens to caller must succeed: " + goodRes.stdout());

        Path badSrc = writeYame("p4_for_yield_bad.yame", """
            package p4_for_yield_bad;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }

            public fn leakAll(xs: List<Int>) -> Int effects() {
                val opened = for (x <- xs) yield {
                    Conn.open()
                };
                return 0;
            }
            """);

        CliResult badRes = runCli("check", "--format=json", badSrc.toString());
        assertEquals(1, badRes.exitCode(),
            "Abandoning for-yield @must_resolve protocol tokens must fail: " + badRes.stdout());
        assertTrue(badRes.stdout().contains("YAME-PROTO-002"),
            "Expected YAME-PROTO-002 for abandoned for-yield @must_resolve tokens, got: " + badRes.stdout());

        Path callerLeakSrc = writeYame("p4_for_yield_caller_leak.yame", """
            package p4_for_yield_caller_leak;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }

            public fn openAll(xs: List<Int>) -> List<Conn<Open>> effects() {
                return for (x <- xs) yield {
                    Conn.open()
                };
            }

            public fn callerAbandons(xs: List<Int>) -> Int effects() {
                val cs = openAll(xs);
                return 0;
            }
            """);

        CliResult callerLeakRes = runCli("check", "--format=json", callerLeakSrc.toString());
        assertEquals(1, callerLeakRes.exitCode(),
            "Caller abandoning List<Conn<Open>> returned by openAll must fail: " + callerLeakRes.stdout());
        assertTrue(callerLeakRes.stdout().contains("YAME-PROTO-002"),
            "Expected YAME-PROTO-002 for caller abandoning List<Conn<Open>>, got: " + callerLeakRes.stdout());

        Path callerResolveSrc = writeYame("p4_for_yield_caller_resolve.yame", """
            package p4_for_yield_caller_resolve;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }

            public fn openAll(xs: List<Int>) -> List<Conn<Open>> effects() {
                return for (x <- xs) yield {
                    Conn.open()
                };
            }

            public fn callerClosesAll(xs: List<Int>) -> Int effects() {
                val cs = openAll(xs);
                for (c <- cs) {
                    val done = c.close();
                };
                return 0;
            }
            """);

        CliResult callerResolveRes = runCli("check", "--format=json", callerResolveSrc.toString());
        assertEquals(0, callerResolveRes.exitCode(),
            "Caller closing all elements of returned List<Conn<Open>> must succeed: " + callerResolveRes.stdout());

        Path outerAliasLoopSrc = writeYame("p4_for_yield_outer_alias.yame", """
            package p4_for_yield_outer_alias;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }

            public fn aliasOuterInZeroIterLoop(xs: List<Int>) -> Int effects() {
                val c = Conn.open();
                val cs = for (x <- xs) yield { c };
                for (d <- cs) {
                    val done = d.close();
                };
                return 0;
            }
            """);

        CliResult outerAliasRes = runCli("check", "--format=json", outerAliasLoopSrc.toString());
        assertEquals(1, outerAliasRes.exitCode(),
            "Closing outer @must_resolve token only inside a potentially zero-iteration loop must fail: " + outerAliasRes.stdout());
        assertTrue(outerAliasRes.stdout().contains("YAME-PROTO-004") || outerAliasRes.stdout().contains("YAME-PROTO-002"),
            "Expected YAME-PROTO-004 or YAME-PROTO-002 for outer token aliased in for-yield loop, got: " + outerAliasRes.stdout());
    }

    @Test
    @DisplayName("[P1-4b] fork preserves @must_resolve ownership: resolved/returned succeeds, abandoning in scope emits YAME-PROTO-002")
    void forkReturningMustResolveProtocolTokenSucceeds() throws Exception {
        Path goodSrc = writeYame("p4_fork_good.yame", """
            package p4_fork_good;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }

            public fn spawnClosed() -> Int effects() {
                val r = scope {
                    val t = fork {
                        val c = Conn.open();
                        c.close()
                    };
                };
                return 0;
            }
            """);

        CliResult goodRes = runCli("check", "--format=json", goodSrc.toString());
        assertEquals(0, goodRes.exitCode(),
            "fork returning final-state @must_resolve protocol token must succeed: " + goodRes.stdout());

        Path badSrc = writeYame("p4_fork_bad.yame", """
            package p4_fork_bad;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }

            public fn spawnAbandoned() -> Int effects() {
                val r = scope {
                    val t = fork {
                        Conn.open()
                    };
                };
                return 0;
            }
            """);

        CliResult badRes = runCli("check", "--format=json", badSrc.toString());
        assertEquals(1, badRes.exitCode(),
            "Abandoning fork @must_resolve protocol token in scope must fail: " + badRes.stdout());
        assertTrue(badRes.stdout().contains("YAME-PROTO-002"),
            "Expected YAME-PROTO-002 for abandoned fork @must_resolve token, got: " + badRes.stdout());

        Path badRetSrc = writeYame("p4_fork_bad_return.yame", """
            package p4_fork_bad_return;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }

            public fn spawnAbandonedReturn() -> Int effects() {
                val r = scope {
                    val t = fork {
                        return Conn.open();
                    };
                };
                return 0;
            }
            """);

        CliResult badRetRes = runCli("check", "--format=json", badRetSrc.toString());
        assertEquals(1, badRetRes.exitCode(),
            "Abandoning fork explicit-return @must_resolve token must fail: " + badRetRes.stdout());
        assertTrue(badRetRes.stdout().contains("YAME-PROTO-002"),
            "Expected YAME-PROTO-002 for abandoned fork explicit-return token, got: " + badRetRes.stdout());

        Path partialCloseForkSrc = writeYame("p4_fork_partial_close.yame", """
            package p4_fork_partial_close;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }

            public fn partialCloseInFork(b: Bool) -> Int effects() {
                val c = Conn.open();
                val s = scope {
                    val t = fork {
                        if (b) {
                            return 1;
                        }
                        val d = c.close();
                        return 0;
                    };
                };
                return 0;
            }
            """);

        CliResult partialCloseRes = runCli("check", "--format=json", partialCloseForkSrc.toString());
        assertEquals(1, partialCloseRes.exitCode(),
            "Fork returning early without resolving captured @must_resolve token on one path must fail: " + partialCloseRes.stdout());
        assertTrue(partialCloseRes.stdout().contains("YAME-PROTO-004") || partialCloseRes.stdout().contains("YAME-PROTO-002"),
            "Expected YAME-PROTO-004 or YAME-PROTO-002 for partial close across fork returns, got: " + partialCloseRes.stdout());

        Path joinSrc = writeYame("p4_fork_join.yame", """
            package p4_fork_join;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }

            public fn spawnAndJoin() -> Int effects() {
                val r = scope {
                    val t = fork {
                        Conn.open()
                    };
                    val joined = t.join();
                    match (joined) {
                        case Ok(c) => {
                            val closed = c.close();
                            0
                        }
                        case Err(_) => { 0 }
                    }
                };
                return 0;
            }
            """);

        CliResult joinRes = runCli("check", "--format=json", joinSrc.toString());
        assertEquals(0, joinRes.exitCode(),
            "Joining forked @must_resolve token and closing it must succeed: " + joinRes.stdout());

        Path matchTempSrc = writeYame("p4_match_temp.yame", """
            package p4_match_temp;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }

            public fn leakTempMatch() -> Int effects() {
                val n = match (Some(Conn.open())) {
                    case Some(c) => { 0 }
                    case None() => { 0 }
                };
                return n;
            }
            """);

        CliResult matchTempRes = runCli("check", "--format=json", matchTempSrc.toString());
        assertEquals(1, matchTempRes.exitCode(),
            "Abandoning temporary scrutinee @must_resolve token bound in match arm must fail: " + matchTempRes.stdout());
        assertTrue(matchTempRes.stdout().contains("YAME-PROTO-002"),
            "Expected YAME-PROTO-002 for abandoned temporary match scrutinee token, got: " + matchTempRes.stdout());

        Path shadowLoopSrc = writeYame("p4_for_shadow.yame", """
            package p4_for_shadow;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }

            public fn shadowLoopVar(xs: List<Conn<Open>>) -> Int effects() {
                val item = Conn.open();
                for (item <- xs) {
                    val d = item.close();
                };
                val closed = item.close();
                return 0;
            }
            """);

        CliResult shadowLoopRes = runCli("check", "--format=json", shadowLoopSrc.toString());
        assertEquals(0, shadowLoopRes.exitCode(),
            "Loop variable shadowing an outer protocol token must preserve outer binding: " + shadowLoopRes.stdout());
    }

    @Test
    @DisplayName("[P1-4c] Lambda consuming captured outer protocol token is rejected with YAME-PROTO-004")
    void lambdaConsumingCapturedOuterProtocolTokenRejectedWithProto004() throws Exception {
        Path src = writeYame("p4_lambda_capture.yame", """
            package p4_lambda_capture;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }

            public fn badCapture(xs: List<Int>) -> Int effects() {
                val c = Conn.open();
                val f = (x: Int) => {
                    val c2 = c.close();
                    return x;
                };
                val cFinal = c.close();
                return 0;
            }
            """);

        CliResult res = runCli("check", "--format=json", src.toString());
        assertEquals(1, res.exitCode(),
            "Consuming captured outer protocol token inside lambda must fail: " + res.stdout());
        assertTrue(res.stdout().contains("YAME-PROTO-004"),
            "Expected YAME-PROTO-004 for consuming captured outer protocol token inside lambda, got: " + res.stdout());
    }

    // =========================================================================
    // P1-5: TypeNormalizer preserving ProtocolDecl state args over TypeAliasDecl
    // =========================================================================

    @Test
    @DisplayName("[P1-5] TypeAliasDecl sharing a protocol state name does not rewrite Proto<State> in TypeNormalizer")
    void typeAliasSharingProtocolStateNameDoesNotRewriteProtocolState() throws Exception {
        Path src = writeYame("p5_state_alias.yame", """
            package p5_state_alias;

            public type Mid = Int;

            @must_resolve
            public protocol Pipeline {
                initial Start;
                states Mid;
                final Done;
                transition step(Start) -> Mid effects();
                transition finish(Mid) -> Done effects();
            }

            public fn completeMid(p: Pipeline<Mid>) -> Pipeline<Done> effects() {
                return p.finish();
            }

            public fn runPipeline() -> String effects() {
                val p0 = Pipeline.start();
                val p1 = p0.step();
                val p2 = completeMid(consume p1);
                return p2.state();
            }
            """);

        Path outDir = tempDir.resolve("out-p5");
        CliResult buildRes = runCli("build", "--target=java25", "--out=" + outDir, src.toString());
        assertEquals(0, buildRes.exitCode(),
            "type Mid = Int must not rewrite Pipeline<Mid> into Pipeline<Int>: " + buildRes.stdout() + buildRes.stderr());

        Object result = invokeCompiledFn(outDir, "p5_state_alias.runPipeline$Fn", new Class<?>[]{});
        assertEquals("Done", result);
    }

    @Test
    @DisplayName("[P1-6] Alias-qualified static protocol calls enforce effects and lower to ProtocolToken bytecode")
    void protocolAliasStaticCallEnforcesEffectsAndLowersToProtocolToken() throws Exception {
        Path badEffSrc = writeYame("p6_alias_eff.yame", """
            package p6_alias_eff;

            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects(Net);
            }

            public type Alias = Conn<Open>;

            public fn badPure() -> String effects() {
                val c = Alias.open();
                val d = Alias.close(consume c);
                return d.state();
            }
            """);

        CliResult badEffRes = runCli("check", "--format=json", badEffSrc.toString());
        assertEquals(1, badEffRes.exitCode(),
            "Alias-qualified static protocol transition with Net effect must fail in pure function: " + badEffRes.stdout());
        assertTrue(badEffRes.stdout().contains("YAME-EFFECT-001"),
            "Expected YAME-EFFECT-001 for Alias.close(consume c) in pure function, got: " + badEffRes.stdout());

        Path goodBuildSrc = writeYame("p6_alias_build.yame", """
            package p6_alias_build;

            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects(Net);
            }

            public type Alias = Conn<Open>;

            public fn runAlias() -> String effects(Net) {
                val c = Alias.open();
                val d = Alias.close(consume c);
                return d.state();
            }
            """);

        Path outDir = tempDir.resolve("out-p6");
        CliResult buildRes = runCli("build", "--target=java25", "--out=" + outDir, goodBuildSrc.toString());
        assertEquals(0, buildRes.exitCode(),
            "Alias-qualified protocol factory & static transition must compile cleanly: " + buildRes.stdout() + buildRes.stderr());

        Object result = invokeCompiledFn(outDir, "p6_alias_build.runAlias$Fn", new Class<?>[]{});
        assertEquals("Closed", result);
    }
}
