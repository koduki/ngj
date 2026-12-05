package yame.oracle;

import yame.cli.ExitCode;
import yame.cli.Main;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.classfile.ClassFile;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Clean-room spec-derived black-box E2E & contract oracle suite for:
 * docs/specs/protocol-codegen/spec.md
 * docs/specs/protocol-codegen/acceptance.json
 *
 * Covers AC-1 through AC-6 across yame.runtime.ProtocolToken invariants,
 * Java 25 protocol lowering, branching/chained/overloaded @must_resolve workflows,
 * composite nesting (record, enum, Option, Result, tuple, lambda, List, Java interop),
 * cross-module & refines protocols, negative diagnostics, and Valhalla V72 / V69 emission.
 */
public class ProtocolCodegenOracleTest {

    private static final String PROTOCOL_TOKEN_CLASS = "yame.runtime.ProtocolToken";
    private static final int ACC_IDENTITY = 0x0020;
    private static final int ACC_INTERFACE = 0x0200;
    private static final int JAVA_25_MAJOR = 69;
    private static final int VALHALLA_MAJOR = 72;
    private static final int PREVIEW_MINOR = 65535;

    private Path tempDir;
    private final Set<Path> cleanupPaths = new HashSet<>();

    @BeforeEach
    void setUp() throws Exception {
        tempDir = Files.createTempDirectory("yame-protocol-codegen-oracle-");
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
    // [AC-1] PROTO-RUNTIME-01: ProtocolToken record contract, thread-safe
    //        monotonic start(), transition() validation, and YAME factories,
    //        static/instance transitions, non-consuming .state(), and ==/!=
    // =========================================================================

    @Test
    @DisplayName("[AC-1] Enforce yame.runtime.ProtocolToken record invariants, monotonic thread-safe start(), of(), and transition() validation")
    void ac1_protocolTokenRuntimeReflectiveContract() throws Exception {
        Class<?> tokenClass = loadProtocolTokenClass();
        assertTrue(tokenClass.isRecord(), "yame.runtime.ProtocolToken must be a Java record");

        Constructor<?> ctor = tokenClass.getConstructor(String.class, String.class, long.class);
        Method startMethod = tokenClass.getMethod("start", String.class, String.class);
        Method ofMethod = tokenClass.getMethod("of", String.class, String.class, long.class);
        Method transitionMethod = tokenClass.getMethod("transition", String.class, String.class, String.class);
        Method protocolNameMethod = tokenClass.getMethod("protocolName");
        Method stateMethod = tokenClass.getMethod("state");
        Method instanceIdMethod = tokenClass.getMethod("instanceId");

        // Monotonic start() IDs >= 1L
        Object t1 = startMethod.invoke(null, "OrderFlow", "Created");
        Object t2 = startMethod.invoke(null, "OrderFlow", "Created");
        assertNotNull(t1);
        assertNotNull(t2);
        assertEquals("OrderFlow", protocolNameMethod.invoke(t1));
        assertEquals("Created", stateMethod.invoke(t1));
        long id1 = (Long) instanceIdMethod.invoke(t1);
        long id2 = (Long) instanceIdMethod.invoke(t2);
        assertTrue(id1 >= 1L, "start() instanceId must be >= 1L, got: " + id1);
        assertTrue(id2 > id1, "start() instanceId must be strictly monotonic: id1=" + id1 + ", id2=" + id2);

        // Concurrent thread-safety of start()
        int threadCount = 8;
        int perThread = 50;
        Set<Long> concurrentIds = ConcurrentHashMap.newKeySet();
        List<Throwable> threadErrors = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < threadCount; i++) {
            Thread worker = new Thread(() -> {
                ready.countDown();
                try {
                    go.await();
                    for (int j = 0; j < perThread; j++) {
                        Object tok = startMethod.invoke(null, "ConcurrentFlow", "Init");
                        long id = (Long) instanceIdMethod.invoke(tok);
                        assertTrue(id >= 1L, "Concurrent start() instanceId must be >= 1L");
                        concurrentIds.add(id);
                    }
                } catch (Throwable ex) {
                    threadErrors.add(ex);
                }
            });
            workers.add(worker);
            worker.start();
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS), "Worker threads must become ready");
        go.countDown();
        for (Thread worker : workers) {
            worker.join(10_000);
            assertFalse(worker.isAlive(), "Worker thread must terminate");
        }
        assertTrue(threadErrors.isEmpty(), "Concurrent start() failed: " + threadErrors);
        assertEquals(threadCount * perThread, concurrentIds.size(),
            "Concurrent start() must generate unique monotonic instance IDs");

        // of() and compact constructor + structural equality
        Object zeroId = ofMethod.invoke(null, "OrderFlow", "Paid", 0L);
        assertEquals("OrderFlow", protocolNameMethod.invoke(zeroId));
        assertEquals("Paid", stateMethod.invoke(zeroId));
        assertEquals(0L, instanceIdMethod.invoke(zeroId));

        Object explicit42 = ofMethod.invoke(null, "OrderFlow", "Paid", 42L);
        Object ctor42 = ctor.newInstance("OrderFlow", "Paid", 42L);
        assertEquals(explicit42, ctor42);
        assertEquals(explicit42.hashCode(), ctor42.hashCode());
        assertNotEquals(explicit42, ofMethod.invoke(null, "OrderFlow", "Created", 42L));
        assertNotEquals(explicit42, ofMethod.invoke(null, "OrderFlow", "Paid", 43L));
        assertNotEquals(explicit42, ofMethod.invoke(null, "OtherFlow", "Paid", 42L));
        assertTrue(explicit42.toString().contains("OrderFlow") && explicit42.toString().contains("Paid"));

        // transition() preserves protocolName & instanceId and leaves source token immutable
        Object t1Paid = transitionMethod.invoke(t1, "OrderFlow", "Created", "Paid");
        assertEquals("OrderFlow", protocolNameMethod.invoke(t1Paid));
        assertEquals("Paid", stateMethod.invoke(t1Paid));
        assertEquals(id1, instanceIdMethod.invoke(t1Paid));
        assertEquals("Created", stateMethod.invoke(t1), "transition() must not mutate source ProtocolToken");

        Object t1Fulfilled = transitionMethod.invoke(t1Paid, "OrderFlow", "Paid", "Fulfilled");
        assertEquals("OrderFlow", protocolNameMethod.invoke(t1Fulfilled));
        assertEquals("Fulfilled", stateMethod.invoke(t1Fulfilled));
        assertEquals(id1, instanceIdMethod.invoke(t1Fulfilled));

        // IllegalArgumentException checks
        assertInvocationCause(IllegalArgumentException.class, () -> ctor.newInstance(null, "Created", 1L));
        assertInvocationCause(IllegalArgumentException.class, () -> ctor.newInstance("", "Created", 1L));
        assertInvocationCause(IllegalArgumentException.class, () -> ctor.newInstance("   ", "Created", 1L));
        assertInvocationCause(IllegalArgumentException.class, () -> ctor.newInstance("OrderFlow", null, 1L));
        assertInvocationCause(IllegalArgumentException.class, () -> ctor.newInstance("OrderFlow", "", 1L));
        assertInvocationCause(IllegalArgumentException.class, () -> ctor.newInstance("OrderFlow", "\t ", 1L));
        assertInvocationCause(IllegalArgumentException.class, () -> ctor.newInstance("OrderFlow", "Created", -1L));
        assertInvocationCause(IllegalArgumentException.class, () -> ctor.newInstance("OrderFlow", "Created", Long.MIN_VALUE));

        assertInvocationCause(IllegalArgumentException.class, () -> startMethod.invoke(null, null, "Created"));
        assertInvocationCause(IllegalArgumentException.class, () -> startMethod.invoke(null, "   ", "Created"));
        assertInvocationCause(IllegalArgumentException.class, () -> startMethod.invoke(null, "OrderFlow", null));
        assertInvocationCause(IllegalArgumentException.class, () -> startMethod.invoke(null, "OrderFlow", ""));

        assertInvocationCause(IllegalArgumentException.class, () -> ofMethod.invoke(null, "OrderFlow", "Created", -5L));
        assertInvocationCause(IllegalArgumentException.class, () -> ofMethod.invoke(null, "", "Created", 5L));

        assertInvocationCause(IllegalArgumentException.class, () -> transitionMethod.invoke(t1, null, "Created", "Paid"));
        assertInvocationCause(IllegalArgumentException.class, () -> transitionMethod.invoke(t1, "  ", "Created", "Paid"));
        assertInvocationCause(IllegalArgumentException.class, () -> transitionMethod.invoke(t1, "OrderFlow", null, "Paid"));
        assertInvocationCause(IllegalArgumentException.class, () -> transitionMethod.invoke(t1, "OrderFlow", "", "Paid"));
        assertInvocationCause(IllegalArgumentException.class, () -> transitionMethod.invoke(t1, "OrderFlow", "Created", null));
        assertInvocationCause(IllegalArgumentException.class, () -> transitionMethod.invoke(t1, "OrderFlow", "Created", " "));

        // IllegalStateException checks on transition()
        assertInvocationCause(IllegalStateException.class, () -> transitionMethod.invoke(t1, "OtherFlow", "Created", "Paid"));
        assertInvocationCause(IllegalStateException.class, () -> transitionMethod.invoke(t1, "OrderFlow", "Paid", "Fulfilled"));
    }

    @Test
    @DisplayName("[AC-1] Compile (--target=java25) and execute start/init/open/new, static & instance transitions, non-consuming flow.state(), shadowing transition state(), and ==/!= value equality")
    void ac1_compileAndExecuteFactoriesTransitionsStateAndEquality() throws Exception {
        String source = """
            package oracle.proto.ac1;

            @must_resolve
            public protocol OrderFlow {
                initial Created;
                states Paid;
                final Fulfilled, Cancelled;

                transition pay(Created) -> Paid effects();
                transition fulfill(Paid) -> Fulfilled effects();
                transition cancel(Created) -> Cancelled effects();
            }

            public protocol InitFlow {
                initial Ready;
                final Done;

                transition finish(Ready) -> Done effects();
            }

            public protocol OpenFlow {
                initial Connected;
                final Closed;

                transition close(Connected) -> Closed effects();
            }

            public protocol NewFlow {
                initial Fresh;
                final Retired;

                transition retire(Fresh) -> Retired effects();
            }

            public protocol BuiltinNamedFlow {
                initial Init;
                states Joined;
                final Done;

                transition join(Init) -> Joined effects();
                transition split(Joined) -> Done effects();
                transition get(Init) -> Done effects();
            }

            public protocol ShadowStateFlow {
                initial Alpha;
                final Beta;

                transition state(Alpha) -> Beta effects();
            }

            public fn runStaticTransitions() -> List<String> effects() {
                val f0: OrderFlow<Created> = OrderFlow.start();
                val s0: String = f0.state();
                val f1: OrderFlow<Paid> = OrderFlow.pay(consume f0);
                val s1: String = f1.state();
                val f2: OrderFlow<Fulfilled> = OrderFlow.fulfill(consume f1);
                val s2: String = f2.state();
                return listOf(s0, s1, s2);
            }

            public fn runInstanceTransitions() -> List<String> effects() {
                val f0 = OrderFlow.start();
                val s0 = f0.state();
                val f1 = f0.pay();
                val s1 = f1.state();
                val f2 = f1.fulfill();
                val s2 = f2.state();
                return listOf(s0, s1, s2);
            }

            public fn advanceOrder(consume flow: OrderFlow<Created>) -> OrderFlow<Fulfilled> effects() {
                val paid = OrderFlow.pay(consume flow);
                return paid.fulfill();
            }

            public fn cancelOrder(consume flow: OrderFlow<Created>) -> OrderFlow<Cancelled> effects() {
                return OrderFlow.cancel(consume flow);
            }

            public fn startInit() -> InitFlow<Ready> effects() {
                return InitFlow.init();
            }

            public fn finishInit() -> InitFlow<Done> effects() {
                val f = InitFlow.init();
                return f.finish();
            }

            public fn startOpen() -> OpenFlow<Connected> effects() {
                return OpenFlow.open();
            }

            public fn finishOpen() -> OpenFlow<Closed> effects() {
                return OpenFlow.open().close();
            }

            public fn startNew() -> NewFlow<Fresh> effects() {
                return NewFlow.new();
            }

            public fn finishNew() -> NewFlow<Retired> effects() {
                val f = NewFlow.new();
                return NewFlow.retire(consume f);
            }

            public fn runBuiltinNamedTransitions() -> List<String> effects() {
                val a = BuiltinNamedFlow.start().join().split();
                val b = BuiltinNamedFlow.start().get();
                return listOf(a.state(), b.state());
            }

            public fn runShadowStateTransition() -> ShadowStateFlow<Beta> effects() {
                val f = ShadowStateFlow.start();
                return f.state();
            }

            public fn compareTokens(a: InitFlow<Ready>, b: InitFlow<Ready>) -> List<Bool> effects() {
                return listOf(a == b, a != b);
            }

            public fn compareDistinctStarts() -> List<Bool> effects() {
                val a = InitFlow.start();
                val b = InitFlow.start();
                return listOf(a == b, a != b);
            }
            """;

        Path yameFile = writeFile("Ac1ProtocolRuntime.yame", source);
        Path outDir = tempDir.resolve("ac1-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-1 java25 build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        Class<?> tokenClass = loadProtocolTokenClass();
        Method ofMethod = tokenClass.getMethod("of", String.class, String.class, long.class);
        Method protocolNameMethod = tokenClass.getMethod("protocolName");
        Method stateMethod = tokenClass.getMethod("state");
        Method instanceIdMethod = tokenClass.getMethod("instanceId");

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals(List.of("Created", "Paid", "Fulfilled"),
                invokeFn(loader, "oracle.proto.ac1.runStaticTransitions$Fn", new Class<?>[]{}));
            assertEquals(List.of("Created", "Paid", "Fulfilled"),
                invokeFn(loader, "oracle.proto.ac1.runInstanceTransitions$Fn", new Class<?>[]{}));

            // Instance ID preservation across transitions from Java-supplied token
            Object inputOrder = ofMethod.invoke(null, "OrderFlow", "Created", 555L);
            Object fulfilled = invokeFn(loader, "oracle.proto.ac1.advanceOrder$Fn",
                new Class<?>[]{tokenClass}, inputOrder);
            assertTokenEquals(tokenClass, "OrderFlow", "Fulfilled", 555L, fulfilled);

            Object cancelInput = ofMethod.invoke(null, "OrderFlow", "Created", 777L);
            Object cancelled = invokeFn(loader, "oracle.proto.ac1.cancelOrder$Fn",
                new Class<?>[]{tokenClass}, cancelInput);
            assertTokenEquals(tokenClass, "OrderFlow", "Cancelled", 777L, cancelled);

            // .init(), .open(), .new() factories and transitions
            Object initTok = invokeFn(loader, "oracle.proto.ac1.startInit$Fn", new Class<?>[]{});
            assertEquals("InitFlow", protocolNameMethod.invoke(initTok));
            assertEquals("Ready", stateMethod.invoke(initTok));
            assertTrue((Long) instanceIdMethod.invoke(initTok) >= 1L);
            Object initDone = invokeFn(loader, "oracle.proto.ac1.finishInit$Fn", new Class<?>[]{});
            assertEquals("Done", stateMethod.invoke(initDone));

            Object openTok = invokeFn(loader, "oracle.proto.ac1.startOpen$Fn", new Class<?>[]{});
            assertEquals("OpenFlow", protocolNameMethod.invoke(openTok));
            assertEquals("Connected", stateMethod.invoke(openTok));
            assertTrue((Long) instanceIdMethod.invoke(openTok) >= 1L);
            Object openClosed = invokeFn(loader, "oracle.proto.ac1.finishOpen$Fn", new Class<?>[]{});
            assertEquals("Closed", stateMethod.invoke(openClosed));

            Object newTok = invokeFn(loader, "oracle.proto.ac1.startNew$Fn", new Class<?>[]{});
            assertEquals("NewFlow", protocolNameMethod.invoke(newTok));
            assertEquals("Fresh", stateMethod.invoke(newTok));
            assertTrue((Long) instanceIdMethod.invoke(newTok) >= 1L);
            Object newRetired = invokeFn(loader, "oracle.proto.ac1.finishNew$Fn", new Class<?>[]{});
            assertEquals("Retired", stateMethod.invoke(newRetired));

            // Built-in name collision dispatch & user transition state() shadowing
            assertEquals(List.of("Done", "Done"),
                invokeFn(loader, "oracle.proto.ac1.runBuiltinNamedTransitions$Fn", new Class<?>[]{}));
            Object shadowed = invokeFn(loader, "oracle.proto.ac1.runShadowStateTransition$Fn", new Class<?>[]{});
            assertEquals("ShadowStateFlow", protocolNameMethod.invoke(shadowed));
            assertEquals("Beta", stateMethod.invoke(shadowed));

            // == and != value equality
            Object eqA = ofMethod.invoke(null, "InitFlow", "Ready", 91L);
            Object eqB = ofMethod.invoke(null, "InitFlow", "Ready", 91L);
            Object diffId = ofMethod.invoke(null, "InitFlow", "Ready", 92L);
            assertEquals(List.of(Boolean.TRUE, Boolean.FALSE),
                invokeFn(loader, "oracle.proto.ac1.compareTokens$Fn", new Class<?>[]{tokenClass, tokenClass}, eqA, eqB));
            assertEquals(List.of(Boolean.FALSE, Boolean.TRUE),
                invokeFn(loader, "oracle.proto.ac1.compareTokens$Fn", new Class<?>[]{tokenClass, tokenClass}, eqA, diffId));
            assertEquals(List.of(Boolean.FALSE, Boolean.TRUE),
                invokeFn(loader, "oracle.proto.ac1.compareDistinctStarts$Fn", new Class<?>[]{}));
        }
    }

    // =========================================================================
    // [AC-2] PROTO-BRANCH-01: Branching @must_resolve workflows across
    //        if/else, early return, ? propagation, chained start().step(),
    //        and overloaded transition names across distinct states
    // =========================================================================

    @Test
    @DisplayName("[AC-2] Compile (--target=java25) and execute branching @must_resolve workflows across if/else, early return, ? propagation, chained start().step(), and overloaded transitions")
    void ac2_branchingTryChainAndOverloadedTransitions() throws Exception {
        String source = """
            package oracle.proto.ac2;

            @must_resolve
            public protocol OrderFlow {
                initial Created;
                states Paid;
                final Fulfilled, Cancelled;

                transition pay(Created) -> Paid effects();
                transition fulfill(Paid) -> Fulfilled effects();
                transition cancel(Created) -> Cancelled effects();
            }

            @must_resolve
            public protocol OverloadFlow {
                initial StepA;
                states StepB;
                final StepC;

                transition step(StepA) -> StepB effects();
                transition step(StepB) -> StepC effects();
            }

            @must_resolve
            public protocol DualPathFlow {
                initial Start;
                states Ready;
                final Done;

                transition fast(Start) -> Ready effects();
                transition slow(Start) -> Ready effects();
                transition finish(Ready) -> Done effects();
            }

            fn maybeOpenOrder(ok: Bool) -> Result<OrderFlow<Created>, String> effects() {
                if (ok) {
                    return Ok(OrderFlow.start());
                } else {
                    return Err("OPEN_FAILED");
                }
            }

            fn maybeCode(ok: Bool) -> Result<Int, String> effects() {
                if (ok) {
                    return Ok(42);
                } else {
                    return Err("CODE_FAILED");
                }
            }

            public fn runIfElseAndEarlyReturn(
                consume flow: OrderFlow<Created>,
                failEarly: Bool,
                approve: Bool
            ) -> Result<String, String> effects() {
                if (failEarly) {
                    val cancelled = OrderFlow.cancel(consume flow);
                    return Err("EARLY:" + cancelled.state());
                }
                if (approve) {
                    val paid = OrderFlow.pay(consume flow);
                    val done = paid.fulfill();
                    return Ok("APPROVED:" + done.state());
                } else {
                    val cancelled = flow.cancel();
                    return Ok("DECLINED:" + cancelled.state());
                }
            }

            public fn convergeBranchIntermediate(useFast: Bool) -> String effects() {
                val flow = DualPathFlow.start();
                val ready = if (useFast) {
                    flow.fast()
                } else {
                    flow.slow()
                };
                val midState = ready.state();
                val done = ready.finish();
                return midState + "->" + done.state();
            }

            public fn runTryPropagationWorkflow(openOk: Bool, codeOk: Bool) -> Result<String, String> effects() {
                val flow = maybeOpenOrder(openOk)?;
                val done = flow.pay().fulfill();
                val code = maybeCode(codeOk)?;
                return Ok(done.state() + ":" + code.toString());
            }

            public fn runChainedAndOverloaded() -> List<String> effects() {
                val chained = OverloadFlow.start().step().step();
                val a = OverloadFlow.start();
                val b = OverloadFlow.step(consume a);
                val mid = b.state();
                val c = OverloadFlow.step(consume b);
                val aAliasSource = OverloadFlow.start();
                val alias = aAliasSource;
                val bAlias = alias.step();
                val cAlias = bAlias.step();
                return listOf(chained.state(), mid, c.state(), cAlias.state());
            }
            """;

        Path yameFile = writeFile("Ac2Branching.yame", source);
        Path outDir = tempDir.resolve("ac2-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-2 java25 build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        Class<?> tokenClass = loadProtocolTokenClass();
        Method startMethod = tokenClass.getMethod("start", String.class, String.class);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            // Early return branch
            Object earlyErr = invokeFn(loader, "oracle.proto.ac2.runIfElseAndEarlyReturn$Fn",
                new Class<?>[]{tokenClass, boolean.class, boolean.class},
                startMethod.invoke(null, "OrderFlow", "Created"), true, true);
            assertEquals("EARLY:Cancelled", unwrapErrOrFail(earlyErr));

            // if / else approve branch
            Object approvedOk = invokeFn(loader, "oracle.proto.ac2.runIfElseAndEarlyReturn$Fn",
                new Class<?>[]{tokenClass, boolean.class, boolean.class},
                startMethod.invoke(null, "OrderFlow", "Created"), false, true);
            assertEquals("APPROVED:Fulfilled", unwrapOkOrFail(approvedOk));

            // if / else decline branch
            Object declinedOk = invokeFn(loader, "oracle.proto.ac2.runIfElseAndEarlyReturn$Fn",
                new Class<?>[]{tokenClass, boolean.class, boolean.class},
                startMethod.invoke(null, "OrderFlow", "Created"), false, false);
            assertEquals("DECLINED:Cancelled", unwrapOkOrFail(declinedOk));

            // Converging branches sharing instance identity to Ready -> Done
            assertEquals("Ready->Done", invokeFn(loader, "oracle.proto.ac2.convergeBranchIntermediate$Fn",
                new Class<?>[]{boolean.class}, true));
            assertEquals("Ready->Done", invokeFn(loader, "oracle.proto.ac2.convergeBranchIntermediate$Fn",
                new Class<?>[]{boolean.class}, false));

            // ? propagation on Ok/Ok, Err(open), Err(code)
            assertEquals("Fulfilled:42", unwrapOkOrFail(
                invokeFn(loader, "oracle.proto.ac2.runTryPropagationWorkflow$Fn",
                    new Class<?>[]{boolean.class, boolean.class}, true, true)));
            assertEquals("OPEN_FAILED", unwrapErrOrFail(
                invokeFn(loader, "oracle.proto.ac2.runTryPropagationWorkflow$Fn",
                    new Class<?>[]{boolean.class, boolean.class}, false, true)));
            assertEquals("CODE_FAILED", unwrapErrOrFail(
                invokeFn(loader, "oracle.proto.ac2.runTryPropagationWorkflow$Fn",
                    new Class<?>[]{boolean.class, boolean.class}, true, false)));

            // Chained start().step().step() + overloaded step across StepA->StepB->StepC
            assertEquals(List.of("StepC", "StepB", "StepC", "StepC"),
                invokeFn(loader, "oracle.proto.ac2.runChainedAndOverloaded$Fn", new Class<?>[]{}));
        }
    }

    // =========================================================================
    // [AC-3] PROTO-COMPOSITE-01: ProtocolToken nested inside record, enum
    //        variants (equals + match), Option, Result, tuples with destructuring,
    //        lambdas (param/capture/return), List (for/head), and Java $Fn interop
    // =========================================================================

    @Test
    @DisplayName("[AC-3] Compile (--target=java25) and execute ProtocolToken inside record, enum (equals + match), Option, Result, tuples, lambdas, List, and Java $Fn.invoke")
    void ac3_compositeTypesLambdasListsAndJavaInterop() throws Exception {
        String source = """
            package oracle.proto.ac3;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;

                transition close(Open) -> Closed effects();
            }

            public protocol TagFlow {
                initial Start;
                final Done;

                transition step(Start) -> Done effects();
            }

            public record ConnBox(label: String, conn: Conn<Open>);
            public record TagBox(label: String, flow: TagFlow<Start>);

            public enum FlowHolder {
                OpenConn(tag: String, conn: Conn<Open>),
                ClosedConn(conn: Conn<Closed>),
                Empty()
            }

            public enum TagHolder {
                Active(tag: String, flow: TagFlow<Start>),
                Inactive()
            }

            // Record round-trips
            public fn makeConnBox(label: String) -> ConnBox effects() {
                return ConnBox(label, Conn.open());
            }

            public fn consumeConnBox(box: ConnBox) -> String effects() {
                val closed = box.conn.close();
                return box.label + ":" + closed.state();
            }

            public fn tagBoxesEqual(a: TagBox, b: TagBox) -> Bool effects() {
                return a == b;
            }

            // Enum match + structural equality
            public fn matchFlowHolder(holder: FlowHolder) -> String effects() {
                return match (holder) {
                    case OpenConn(tag, c) => { tag + ":" + c.close().state() },
                    case ClosedConn(c) => { "CLOSED:" + c.state() },
                    case Empty() => { "EMPTY" }
                };
            }

            public fn tagHoldersEqual(a: TagHolder, b: TagHolder) -> Bool effects() {
                return a == b;
            }

            // Option<Proto<S>>
            public fn makeOptionConn(present: Bool) -> Option<Conn<Open>> effects() {
                if (present) {
                    return Some(Conn.open());
                } else {
                    return None();
                }
            }

            public fn consumeOptionConn(opt: Option<Conn<Open>>) -> String effects() {
                return match (opt) {
                    case Some(c) => { "SOME:" + c.close().state() },
                    case None() => { "NONE" }
                };
            }

            // Result<Proto<S>, E>
            public fn makeResultConn(ok: Bool) -> Result<Conn<Open>, String> effects() {
                if (ok) {
                    return Ok(Conn.open());
                } else {
                    return Err("ERR_CONN");
                }
            }

            public fn consumeResultViaTry(ok: Bool) -> Result<String, String> effects() {
                val c = makeResultConn(ok)?;
                return Ok("TRY:" + c.close().state());
            }

            public fn consumeResultViaMatch(res: Result<Conn<Open>, String>) -> String effects() {
                return match (res) {
                    case Ok(c) => { "OK:" + c.close().state() },
                    case Err(e) => { "ERR:" + e }
                };
            }

            // Tuples (Proto<S>, Int) with destructuring
            public fn makeConnPair(code: Int) -> (Conn<Open>, Int) effects() {
                return (Conn.open(), code);
            }

            public fn runLocalTupleDestructure(code: Int) -> String effects() {
                val pair: (Conn<Open>, Int) = makeConnPair(code);
                val (c, n: Int) = pair;
                return c.close().state() + ":" + n.toString();
            }

            public fn acceptTupleParam(pair: (Conn<Open>, Int)) -> String effects() {
                val (c, n: Int) = pair;
                return c.close().state() + "#" + n.toString();
            }

            // Lambdas: param, capture, return
            public fn runLambdaComposite(prefix: String) -> List<String> effects() {
                val items: List<TagFlow<Start>> = listOf(TagFlow.start(), TagFlow.start());

                // Lambda taking Proto<S> param & returning Proto<S2>
                val mappedDone: List<TagFlow<Done>> = List.map(items, (t: TagFlow<Start>) => { t.step() });
                val doneStates: List<String> = List.map(mappedDone, (d: TagFlow<Done>) => { d.state() });

                // Lambda returning Proto<S>
                val created: List<TagFlow<Start>> = List.map(listOf(1), (n: Int) => { TagFlow.start() });
                val createdState: String = match (created.head()) {
                    case Some(t) => { t.state() },
                    case None() => { "NONE" }
                };

                // Lambda capturing Proto<S> (both List.map and receiver .filter)
                val captured: TagFlow<Start> = TagFlow.start();
                val withCapture: List<String> = List.map(listOf(prefix), (p: String) => { p + ":" + captured.state() });
                val filteredCount: Int = items.append(captured).filter((t: TagFlow<Start>) => { t == captured }).length();

                // @must_resolve protocol inside pure lambda
                val resolvedInLambda: List<String> = List.map(listOf(1), (n: Int) => { Conn.open().close().state() });

                return doneStates
                    .concat(withCapture)
                    .append(createdState)
                    .append(filteredCount.toString())
                    .concat(resolvedInLambda);
            }

            // List<Proto<S>> with for-yield, for-stmt, and head()
            public fn runListComposite() -> List<String> effects() {
                val items: List<TagFlow<Start>> = listOf(TagFlow.start(), TagFlow.start());
                val statesYield: List<String> = for (item <- items) yield {
                    item.step().state()
                };
                for (item <- items) {
                    val moved = item.step();
                    val ignoredState = moved.state();
                };
                val headLabel: String = match (items.head()) {
                    case Some(first) => { "HEAD:" + first.state() },
                    case None() => { "HEAD:NONE" }
                };
                return statesYield.append(headLabel);
            }

            // Direct Java interop entrypoints
            public fn acceptJavaToken(consume c: Conn<Open>) -> Conn<Closed> effects() {
                return c.close();
            }
            """;

        Path yameFile = writeFile("Ac3Composite.yame", source);
        Path outDir = tempDir.resolve("ac3-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-3 java25 build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        Class<?> tokenClass = loadProtocolTokenClass();
        Method startMethod = tokenClass.getMethod("start", String.class, String.class);
        Method ofMethod = tokenClass.getMethod("of", String.class, String.class, long.class);
        Method instanceIdMethod = tokenClass.getMethod("instanceId");

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            // Record nesting + structural equals
            Class<?> connBoxClass = loader.loadClass("oracle.proto.ac3.ConnBox");
            Object builtBox = invokeFn(loader, "oracle.proto.ac3.makeConnBox$Fn",
                new Class<?>[]{String.class}, "box-1");
            assertInstanceOf(connBoxClass, builtBox);
            assertEquals("box-1:Closed", invokeFn(loader, "oracle.proto.ac3.consumeConnBox$Fn",
                new Class<?>[]{connBoxClass}, builtBox));

            Class<?> tagBoxClass = loader.loadClass("oracle.proto.ac3.TagBox");
            Constructor<?> tagBoxCtor = tagBoxClass.getConstructor(String.class, tokenClass);
            Object tok10 = ofMethod.invoke(null, "TagFlow", "Start", 10L);
            Object tok10Copy = ofMethod.invoke(null, "TagFlow", "Start", 10L);
            Object tok11 = ofMethod.invoke(null, "TagFlow", "Start", 11L);
            Object tb1 = tagBoxCtor.newInstance("same", tok10);
            Object tb2 = tagBoxCtor.newInstance("same", tok10Copy);
            Object tb3 = tagBoxCtor.newInstance("same", tok11);
            assertEquals(tb1, tb2, "Record containing ProtocolToken must implement structural equals");
            assertEquals(tb1.hashCode(), tb2.hashCode());
            assertNotEquals(tb1, tb3);
            assertEquals(Boolean.TRUE, invokeFn(loader, "oracle.proto.ac3.tagBoxesEqual$Fn",
                new Class<?>[]{tagBoxClass, tagBoxClass}, tb1, tb2));
            assertEquals(Boolean.FALSE, invokeFn(loader, "oracle.proto.ac3.tagBoxesEqual$Fn",
                new Class<?>[]{tagBoxClass, tagBoxClass}, tb1, tb3));

            // Enum variants (structural equals + match)
            Class<?> flowHolderClass = loader.loadClass("oracle.proto.ac3.FlowHolder");
            Class<?> openConnClass = loader.loadClass("oracle.proto.ac3.FlowHolder$OpenConn");
            Class<?> closedConnClass = loader.loadClass("oracle.proto.ac3.FlowHolder$ClosedConn");
            Class<?> emptyClass = loader.loadClass("oracle.proto.ac3.FlowHolder$Empty");
            Object openTokA = ofMethod.invoke(null, "Conn", "Open", 200L);
            Object openTokB = ofMethod.invoke(null, "Conn", "Open", 200L);
            Object openHolderA = openConnClass.getConstructor(String.class, tokenClass).newInstance("v1", openTokA);
            Object openHolderB = openConnClass.getConstructor(String.class, tokenClass).newInstance("v1", openTokB);
            Object closedHolder = closedConnClass.getConstructor(tokenClass)
                .newInstance(ofMethod.invoke(null, "Conn", "Closed", 201L));
            Object emptyHolder = emptyClass.getConstructor().newInstance();

            assertEquals(openHolderA, openHolderB, "Enum variant with ProtocolToken must implement structural equals");
            assertEquals(openHolderA.hashCode(), openHolderB.hashCode());
            assertNotEquals(openHolderA, closedHolder);

            assertEquals("v1:Closed", invokeFn(loader, "oracle.proto.ac3.matchFlowHolder$Fn",
                new Class<?>[]{flowHolderClass}, openHolderA));
            assertEquals("CLOSED:Closed", invokeFn(loader, "oracle.proto.ac3.matchFlowHolder$Fn",
                new Class<?>[]{flowHolderClass}, closedHolder));
            assertEquals("EMPTY", invokeFn(loader, "oracle.proto.ac3.matchFlowHolder$Fn",
                new Class<?>[]{flowHolderClass}, emptyHolder));

            Class<?> tagHolderClass = loader.loadClass("oracle.proto.ac3.TagHolder");
            Class<?> activeTagClass = loader.loadClass("oracle.proto.ac3.TagHolder$Active");
            Object th1 = activeTagClass.getConstructor(String.class, tokenClass).newInstance("x", tok10);
            Object th2 = activeTagClass.getConstructor(String.class, tokenClass).newInstance("x", tok10Copy);
            Object th3 = activeTagClass.getConstructor(String.class, tokenClass).newInstance("x", tok11);
            assertEquals(Boolean.TRUE, invokeFn(loader, "oracle.proto.ac3.tagHoldersEqual$Fn",
                new Class<?>[]{tagHolderClass, tagHolderClass}, th1, th2));
            assertEquals(Boolean.FALSE, invokeFn(loader, "oracle.proto.ac3.tagHoldersEqual$Fn",
                new Class<?>[]{tagHolderClass, tagHolderClass}, th1, th3));

            // Option<Proto<S>>
            Object optSome = invokeFn(loader, "oracle.proto.ac3.makeOptionConn$Fn",
                new Class<?>[]{boolean.class}, true);
            Object optNone = invokeFn(loader, "oracle.proto.ac3.makeOptionConn$Fn",
                new Class<?>[]{boolean.class}, false);
            assertInstanceOf(Optional.class, optSome);
            assertTrue(((Optional<?>) optSome).isPresent());
            assertEquals("SOME:Closed", invokeFn(loader, "oracle.proto.ac3.consumeOptionConn$Fn",
                new Class<?>[]{Optional.class}, optSome));
            assertEquals("NONE", invokeFn(loader, "oracle.proto.ac3.consumeOptionConn$Fn",
                new Class<?>[]{Optional.class}, optNone));
            assertEquals("SOME:Closed", invokeFn(loader, "oracle.proto.ac3.consumeOptionConn$Fn",
                new Class<?>[]{Optional.class}, Optional.of(startMethod.invoke(null, "Conn", "Open"))));

            // Result<Proto<S>, E>
            assertEquals("TRY:Closed", unwrapOkOrFail(
                invokeFn(loader, "oracle.proto.ac3.consumeResultViaTry$Fn", new Class<?>[]{boolean.class}, true)));
            assertEquals("ERR_CONN", unwrapErrOrFail(
                invokeFn(loader, "oracle.proto.ac3.consumeResultViaTry$Fn", new Class<?>[]{boolean.class}, false)));

            Object resOk = invokeFn(loader, "oracle.proto.ac3.makeResultConn$Fn",
                new Class<?>[]{boolean.class}, true);
            Object resErr = invokeFn(loader, "oracle.proto.ac3.makeResultConn$Fn",
                new Class<?>[]{boolean.class}, false);
            Method matchResultMethod = null;
            for (Method m : loader.loadClass("oracle.proto.ac3.consumeResultViaMatch$Fn").getMethods()) {
                if (m.getName().equals("invoke") && m.getParameterCount() == 1) {
                    matchResultMethod = m;
                    break;
                }
            }
            assertNotNull(matchResultMethod, "consumeResultViaMatch$Fn must expose a 1-arg invoke method");
            assertEquals("OK:Closed", matchResultMethod.invoke(null, resOk));
            assertEquals("ERR:ERR_CONN", matchResultMethod.invoke(null, resErr));

            // Tuples (Proto<S>, Int) with destructuring
            assertEquals("Closed:99", invokeFn(loader, "oracle.proto.ac3.runLocalTupleDestructure$Fn",
                new Class<?>[]{int.class}, 99));
            Object pairFromYame = invokeFn(loader, "oracle.proto.ac3.makeConnPair$Fn",
                new Class<?>[]{int.class}, 123);
            Method acceptTupleMethod = null;
            for (Method m : loader.loadClass("oracle.proto.ac3.acceptTupleParam$Fn").getMethods()) {
                if (m.getName().equals("invoke") && m.getParameterCount() == 1) {
                    acceptTupleMethod = m;
                    break;
                }
            }
            assertNotNull(acceptTupleMethod, "acceptTupleParam$Fn must expose a 1-arg invoke method");
            assertEquals("Closed#123", acceptTupleMethod.invoke(null, pairFromYame));

            // Lambdas (param, capture, return)
            assertEquals(List.of("Done", "Done", "cap:Start", "Start", "1", "Closed"),
                invokeFn(loader, "oracle.proto.ac3.runLambdaComposite$Fn",
                    new Class<?>[]{String.class}, "cap"));

            // List<Proto<S>> (for-yield, for, head)
            assertEquals(List.of("Done", "Done", "HEAD:Start"),
                invokeFn(loader, "oracle.proto.ac3.runListComposite$Fn", new Class<?>[]{}));

            // Java-constructed ProtocolToken.start(...) passed directly into $Fn.invoke(ProtocolToken)
            Object javaStarted = startMethod.invoke(null, "Conn", "Open");
            long startedId = (Long) instanceIdMethod.invoke(javaStarted);
            Object javaClosed = invokeFn(loader, "oracle.proto.ac3.acceptJavaToken$Fn",
                new Class<?>[]{tokenClass}, javaStarted);
            assertTokenEquals(tokenClass, "Conn", "Closed", startedId, javaClosed);
        }
    }

    // =========================================================================
    // [AC-4] PROTO-MOD-REFINE-01: Cross-module protocols (import, qualified,
    //        colliding names in disjoint packages) & protocol refines
    // =========================================================================

    @Test
    @DisplayName("[AC-4] Compile (--target=java25) and execute cross-module protocols (import, Conn<Open>, qualified calls, colliding names) and protocol Sub refines Super (declared + inherited transitions)")
    void ac4_crossModuleAndProtocolRefinementExecution() throws Exception {
        Path srcTree = tempDir.resolve("ac4-src");

        writeRelFile(srcTree, "mod_a/Conn.yame", """
            package a;

            @must_resolve
            public protocol Conn {
                initial Open;
                final Closed;

                transition close(Open) -> Closed effects(Net);
            }
            """);

        writeRelFile(srcTree, "mod_b/Client.yame", """
            package b;

            import a.Conn;

            public fn closeAnnotated(consume c: Conn<Open>) -> Conn<Closed> effects(Net) {
                return c.close();
            }

            public fn runImportedUnqualified() -> String effects(Net) {
                val c: Conn<Open> = Conn.open();
                val before = c.state();
                val closed: Conn<Closed> = Conn.close(consume c);
                return before + "->" + closed.state();
            }

            public fn runQualified() -> String effects(Net) {
                val c = a.Conn.open();
                val closed = a.Conn.close(consume c);
                return closed.state();
            }
            """);

        // Colliding protocol names in disjoint packages
        writeRelFile(srcTree, "collide_alpha/Conn.yame", """
            package collide.alpha;

            public protocol Conn {
                initial Open;
                final Closed;

                transition close(Open) -> Closed effects();
            }
            """);

        writeRelFile(srcTree, "collide_beta/Conn.yame", """
            package collide.beta;

            public protocol Conn {
                initial Open;
                states Draining;
                final Done;

                transition drain(Open) -> Draining effects();
                transition complete(Draining) -> Done effects();
            }
            """);

        writeRelFile(srcTree, "collide_app/App.yame", """
            package collide.app;

            import collide.alpha.Conn;

            public fn runDisjointColliding() -> List<String> effects() {
                val alphaOpen: Conn<Open> = Conn.open();
                val alphaClosed: Conn<Closed> = Conn.close(consume alphaOpen);

                val betaOpen = collide.beta.Conn.open();
                val betaDraining = collide.beta.Conn.drain(consume betaOpen);
                val sBeta = betaDraining.state();
                val betaDone = betaDraining.complete();
                return listOf(alphaClosed.state(), sBeta, betaDone.state());
            }
            """);

        // protocol Sub refines Super (declared and inherited transitions)
        writeRelFile(srcTree, "refine/Flows.yame", """
            package oracle.proto.refine;

            public protocol BaseFlow {
                initial Init;
                states Verified;
                final Committed, Aborted;

                transition verify(Init) -> Verified effects();
                transition commit(Verified) -> Committed effects();
                transition abort(Init) -> Aborted effects();
            }

            public protocol AuditedFlow refines BaseFlow {
                initial Init;
                states Logged, Verified;
                final Committed, Aborted;

                transition logStart(Init) -> Logged effects();
                transition verify(Logged) -> Verified effects();
            }

            public fn runDeclaredAndInheritedInstance() -> String effects() {
                val s0: AuditedFlow<Init> = AuditedFlow.start();
                val s1: AuditedFlow<Logged> = s0.logStart();
                val s1State = s1.state();
                val s2: AuditedFlow<Verified> = s1.verify();
                val s2State = s2.state();
                val s3: AuditedFlow<Committed> = s2.commit();
                return s1State + "->" + s2State + "->" + s3.state();
            }

            public fn runDeclaredAndInheritedStatic() -> String effects() {
                val s0 = AuditedFlow.start();
                val s1 = AuditedFlow.logStart(consume s0);
                val s2 = AuditedFlow.verify(consume s1);
                val s3 = AuditedFlow.commit(consume s2);
                return s3.state();
            }

            public fn runInheritedAbort() -> String effects() {
                val s0 = AuditedFlow.start();
                val aborted = AuditedFlow.abort(consume s0);
                return aborted.state();
            }
            """);

        Path outDir = tempDir.resolve("ac4-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, srcTree.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-4 multi-file java25 build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        Class<?> tokenClass = loadProtocolTokenClass();
        Method startMethod = tokenClass.getMethod("start", String.class, String.class);
        Method stateMethod = tokenClass.getMethod("state");

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            Object javaOpen = startMethod.invoke(null, "Conn", "Open");
            Object closedFromJava = invokeFn(loader, "b.closeAnnotated$Fn",
                new Class<?>[]{tokenClass}, javaOpen);
            assertEquals("Closed", stateMethod.invoke(closedFromJava));

            assertEquals("Open->Closed", invokeFn(loader, "b.runImportedUnqualified$Fn", new Class<?>[]{}));
            assertEquals("Closed", invokeFn(loader, "b.runQualified$Fn", new Class<?>[]{}));
            assertEquals(List.of("Closed", "Draining", "Done"),
                invokeFn(loader, "collide.app.runDisjointColliding$Fn", new Class<?>[]{}));

            assertEquals("Logged->Verified->Committed",
                invokeFn(loader, "oracle.proto.refine.runDeclaredAndInheritedInstance$Fn", new Class<?>[]{}));
            assertEquals("Committed",
                invokeFn(loader, "oracle.proto.refine.runDeclaredAndInheritedStatic$Fn", new Class<?>[]{}));
            assertEquals("Aborted",
                invokeFn(loader, "oracle.proto.refine.runInheritedAbort$Fn", new Class<?>[]{}));
        }
    }

    // =========================================================================
    // [AC-5] PROTO-DIAG-NEG-01: Negative diagnostics across all required IDs
    // =========================================================================

    @Test
    @DisplayName("[AC-5] Enforce YAME-TYPE-025, YAME-TYPE-014, YAME-TYPE-002, YAME-TYPE-004, YAME-PROTO-004, YAME-PROTO-002, YAME-PROTO-003, YAME-SCHEMA-001, YAME-EFFECT-001, and YAME-IFC-PC-001")
    void ac5_negativeProtocolDiagnostics() throws Exception {
        String orderHeader = """
            @must_resolve
            public protocol OrderFlow {
                initial Created;
                states Paid;
                final Fulfilled, Cancelled;

                transition pay(Created) -> Paid effects();
                transition fulfill(Paid) -> Fulfilled effects();
                transition cancel(Created) -> Cancelled effects();
            }
            """;

        // 1. YAME-TYPE-025: unknown static/instance methods & field access (including flow.state field)
        List<String> type025Cases = List.of(
            "package neg.t025.a;\n" + orderHeader + """
                public fn bad() -> Unit effects() {
                    val x = OrderFlow.noSuchFactory();
                    return ();
                }
                """,
            "package neg.t025.b;\n" + orderHeader + """
                public fn bad(consume f: OrderFlow<Created>) -> Unit effects() {
                    val x = OrderFlow.noSuchAction(consume f);
                    return ();
                }
                """,
            "package neg.t025.c;\n" + orderHeader + """
                public fn bad(consume f: OrderFlow<Created>) -> Unit effects() {
                    val x = f.noSuchMethod();
                    return ();
                }
                """,
            "package neg.t025.d;\n" + orderHeader + """
                public fn bad(f: OrderFlow<Fulfilled>) -> String effects() {
                    return f.noSuchField;
                }
                """,
            "package neg.t025.e;\n" + orderHeader + """
                public fn bad(f: OrderFlow<Fulfilled>) -> String effects() {
                    return f.state;
                }
                """
        );
        for (int i = 0; i < type025Cases.size(); i++) {
            assertCheckInvalidWithDiagnostic(writeFile("ac5_t025_" + i + ".yame", type025Cases.get(i)), "YAME-TYPE-025");
        }

        // 2. YAME-TYPE-014: invalid arity on factories, static/instance transitions, .state(1), and Proto<A, B>
        List<String> type014Cases = List.of(
            "package neg.t014.a;\n" + orderHeader + """
                public fn bad() -> OrderFlow<Created> effects() {
                    return OrderFlow.start(1);
                }
                """,
            "package neg.t014.b;\n" + orderHeader + """
                public fn bad() -> OrderFlow<Created> effects() {
                    return OrderFlow.init(1);
                }
                """,
            "package neg.t014.c;\n" + orderHeader + """
                public fn bad() -> OrderFlow<Created> effects() {
                    return OrderFlow.open(1);
                }
                """,
            "package neg.t014.d;\n" + orderHeader + """
                public fn bad() -> OrderFlow<Created> effects() {
                    return OrderFlow.new(1);
                }
                """,
            "package neg.t014.e;\n" + orderHeader + """
                public fn bad() -> OrderFlow<Paid> effects() {
                    return OrderFlow.pay();
                }
                """,
            "package neg.t014.f;\n" + orderHeader + """
                public fn bad(consume f: OrderFlow<Created>) -> OrderFlow<Paid> effects() {
                    return OrderFlow.pay(consume f, 1);
                }
                """,
            "package neg.t014.g;\n" + orderHeader + """
                public fn bad(consume f: OrderFlow<Created>) -> OrderFlow<Paid> effects() {
                    return f.pay(1);
                }
                """,
            "package neg.t014.h;\n" + orderHeader + """
                public fn bad(f: OrderFlow<Fulfilled>) -> String effects() {
                    return f.state(1);
                }
                """,
            "package neg.t014.i;\n" + orderHeader + """
                public fn bad(f: OrderFlow<Created, Paid>) -> Unit effects() {
                    return ();
                }
                """
        );
        for (int i = 0; i < type014Cases.size(); i++) {
            assertCheckInvalidWithDiagnostic(writeFile("ac5_t014_" + i + ".yame", type014Cases.get(i)), "YAME-TYPE-014");
        }

        // 3. YAME-TYPE-002: state mismatch & cross-module colliding protocol mismatch
        List<String> type002Cases = List.of(
            "package neg.t002.a;\n" + orderHeader + """
                public fn bad() -> OrderFlow<Fulfilled> effects() {
                    val f: OrderFlow<Fulfilled> = OrderFlow.start();
                    return f;
                }
                """,
            "package neg.t002.b;\n" + orderHeader + """
                fn needsPaid(consume f: OrderFlow<Paid>) -> OrderFlow<Fulfilled> effects() {
                    return f.fulfill();
                }
                public fn bad(consume f: OrderFlow<Created>) -> OrderFlow<Fulfilled> effects() {
                    return needsPaid(consume f);
                }
                """,
            "package neg.t002.c;\n" + orderHeader + """
                public protocol OtherFlow {
                    initial Created;
                    final Done;
                    transition pay(Created) -> Done effects();
                }
                public fn bad(consume f: OrderFlow<Created>) -> OtherFlow<Done> effects() {
                    return OtherFlow.pay(consume f);
                }
                """
        );
        for (int i = 0; i < type002Cases.size(); i++) {
            assertCheckInvalidWithDiagnostic(writeFile("ac5_t002_" + i + ".yame", type002Cases.get(i)), "YAME-TYPE-002");
        }

        // Cross-module colliding protocol mismatch -> YAME-TYPE-002
        Path collideNegDir = tempDir.resolve("ac5-collide-neg");
        writeRelFile(collideNegDir, "A.yame", """
            package neg.collide.a;
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }
            """);
        writeRelFile(collideNegDir, "B.yame", """
            package neg.collide.b;
            public protocol Conn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects();
            }
            """);
        writeRelFile(collideNegDir, "ConsumerB.yame", """
            package neg.collide.consumer;
            import neg.collide.b.Conn;
            public fn acceptBeta(consume c: Conn<Open>) -> Conn<Closed> effects() {
                return c.close();
            }
            """);
        writeRelFile(collideNegDir, "Caller.yame", """
            package neg.collide.c;
            import neg.collide.a.Conn;
            import neg.collide.consumer.acceptBeta;
            public fn bad() -> Unit effects() {
                val aOpen: Conn<Open> = Conn.open();
                val res = acceptBeta(consume aOpen);
                return ();
            }
            """);
        assertCheckInvalidWithDiagnostic(collideNegDir, "YAME-TYPE-002");

        // 4. YAME-TYPE-004: undeclared protocol state parameter
        String undeclaredState = "package neg.t004;\n" + orderHeader + """
            public fn bad(f: OrderFlow<NoSuchState>) -> Unit effects() {
                return ();
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac5_t004.yame", undeclaredState), "YAME-TYPE-004");

        // 5. YAME-PROTO-004: invalid transition from current state & use-after-consume (including flow.state())
        List<String> proto004Cases = List.of(
            "package neg.p004.a;\n" + orderHeader + """
                public fn bad(consume f: OrderFlow<Created>) -> OrderFlow<Fulfilled> effects() {
                    return f.fulfill();
                }
                """,
            "package neg.p004.b;\n" + orderHeader + """
                public fn bad(consume f: OrderFlow<Created>) -> OrderFlow<Fulfilled> effects() {
                    return OrderFlow.fulfill(consume f);
                }
                """,
            "package neg.p004.c;\n" + orderHeader + """
                public fn bad(consume f: OrderFlow<Created>) -> OrderFlow<Cancelled> effects() {
                    val paid = OrderFlow.pay(consume f);
                    val done = paid.fulfill();
                    return OrderFlow.cancel(consume f);
                }
                """,
            "package neg.p004.d;\n" + orderHeader + """
                public fn bad(consume f: OrderFlow<Created>) -> String effects() {
                    val paid = OrderFlow.pay(consume f);
                    val done = paid.fulfill();
                    return f.state();
                }
                """
        );
        for (int i = 0; i < proto004Cases.size(); i++) {
            assertCheckInvalidWithDiagnostic(writeFile("ac5_p004_" + i + ".yame", proto004Cases.get(i)), "YAME-PROTO-004");
        }

        // 6. YAME-PROTO-002: abandoning @must_resolve on normal exit, ?, early return, and discarded Proto.start().state()
        List<String> proto002Cases = List.of(
            "package neg.p002.a;\n" + orderHeader + """
                public fn bad() -> Int effects() {
                    val f = OrderFlow.start();
                    return 0;
                }
                """,
            "package neg.p002.b;\n" + orderHeader + """
                public fn bad(step: Result<Int, String>) -> Result<Int, String> effects() {
                    val f = OrderFlow.start();
                    val v = step?;
                    val done = f.pay().fulfill();
                    return Ok(v);
                }
                """,
            "package neg.p002.c;\n" + orderHeader + """
                public fn bad(flag: Bool) -> Int effects() {
                    val f = OrderFlow.start();
                    if (flag) {
                        return 0;
                    }
                    val done = f.pay().fulfill();
                    return 1;
                }
                """,
            "package neg.p002.d;\n" + orderHeader + """
                public fn bad() -> String effects() {
                    val s = OrderFlow.start().state();
                    return s;
                }
                """
        );
        for (int i = 0; i < proto002Cases.size(); i++) {
            assertCheckInvalidWithDiagnostic(writeFile("ac5_p002_" + i + ".yame", proto002Cases.get(i)), "YAME-PROTO-002");
        }

        // 7. YAME-PROTO-003: refines trace-inclusion bypass
        String badRefine = """
            package neg.p003;

            public protocol BaseGate {
                initial Start;
                states Checked;
                final Done;

                transition check(Start) -> Checked effects();
                transition finish(Checked) -> Done effects();
            }

            public protocol BypassGate refines BaseGate {
                initial Start;
                states Checked;
                final Done;

                transition check(Start) -> Checked effects();
                transition finish(Checked) -> Done effects();
                transition bypass(Start) -> Done effects();
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac5_p003.yame", badRefine), "YAME-PROTO-003");

        // 8. YAME-SCHEMA-001: protocol field in @derive(JsonCodec) and @boundary_schema
        List<String> schema001Cases = List.of(
            "package neg.s001.a;\n" + orderHeader + """
                @derive(JsonCodec)
                public record BadJsonRec(flow: OrderFlow<Created>);
                """,
            "package neg.s001.b;\n" + orderHeader + """
                @boundary_schema
                public record BadBoundaryRec(flow: OrderFlow<Created>);
                """,
            "package neg.s001.c;\n" + orderHeader + """
                @derive(JsonCodec)
                public enum BadJsonEnum {
                    Hold(flow: OrderFlow<Created>),
                    Empty()
                }
                """
        );
        for (int i = 0; i < schema001Cases.size(); i++) {
            assertCheckInvalidWithDiagnostic(writeFile("ac5_s001_" + i + ".yame", schema001Cases.get(i)), "YAME-SCHEMA-001");
        }

        // 9. YAME-EFFECT-001: missing effect on cross-module pkg.Proto and refines transition
        Path effCrossDir = tempDir.resolve("ac5-eff-cross");
        writeRelFile(effCrossDir, "NetProto.yame", """
            package neg.eff.a;
            public protocol NetConn {
                initial Open;
                final Closed;
                transition close(Open) -> Closed effects(Net);
            }
            """);
        writeRelFile(effCrossDir, "Caller.yame", """
            package neg.eff.b;
            import neg.eff.a.NetConn;
            public fn bad(consume c: NetConn<Open>) -> NetConn<Closed> effects() {
                return neg.eff.a.NetConn.close(consume c);
            }
            """);
        assertCheckInvalidWithDiagnostic(effCrossDir, "YAME-EFFECT-001");

        String effRefineInherited = """
            package neg.eff.refine1;

            public protocol BaseDbFlow {
                initial Init;
                states Prepared;
                final Committed;

                transition prepare(Init) -> Prepared effects();
                transition commit(Prepared) -> Committed effects(DbWrite);
            }

            public protocol AuditedDbFlow refines BaseDbFlow {
                initial Init;
                states Logged, Prepared;
                final Committed;

                transition log(Init) -> Logged effects();
                transition prepare(Logged) -> Prepared effects();
            }

            public fn bad() -> AuditedDbFlow<Committed> effects() {
                val s = AuditedDbFlow.start().log().prepare();
                return s.commit();
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac5_eff_refine_inherited.yame", effRefineInherited), "YAME-EFFECT-001");

        String effRefineInheritedStatic = """
            package neg.eff.refine1s;

            public protocol BaseDbFlow {
                initial Init;
                states Prepared;
                final Committed;

                transition prepare(Init) -> Prepared effects();
                transition commit(Prepared) -> Committed effects(DbWrite);
            }

            public protocol AuditedDbFlow refines BaseDbFlow {
                initial Init;
                states Logged, Prepared;
                final Committed;

                transition log(Init) -> Logged effects();
                transition prepare(Logged) -> Prepared effects();
            }

            public fn bad() -> AuditedDbFlow<Committed> effects() {
                val s = AuditedDbFlow.start().log().prepare();
                return AuditedDbFlow.commit(consume s);
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac5_eff_refine_inherited_static.yame", effRefineInheritedStatic), "YAME-EFFECT-001");

        String effRefineDeclared = """
            package neg.eff.refine2;

            public protocol BaseFlow {
                initial Init;
                final Done;
                transition finish(Init) -> Done effects();
            }

            public protocol AuditedFlow refines BaseFlow {
                initial Init;
                states Audited;
                final Done;
                transition audit(Init) -> Audited effects(DbWrite);
                transition finish(Audited) -> Done effects();
            }

            public fn bad() -> AuditedFlow<Done> effects() {
                val s0 = AuditedFlow.start();
                val s1 = AuditedFlow.audit(consume s0);
                return s1.finish();
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac5_eff_refine_declared.yame", effRefineDeclared), "YAME-EFFECT-001");

        // 10. YAME-IFC-PC-001: privileged protocol transition under Untrusted guard
        String ifcPcViolation = """
            package neg.ifc;

            public protocol PayFlow {
                initial Created;
                final Paid, Skipped;

                transition charge(Created) -> Paid effects(PaymentWrite);
                transition skip(Created) -> Skipped effects();
            }

            public fn bad(raw: Untrusted<Bool>, consume flow: PayFlow<Created>) -> String effects(PaymentWrite) {
                if (raw.raw()) {
                    return PayFlow.charge(consume flow).state();
                } else {
                    return PayFlow.skip(consume flow).state();
                }
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac5_ifc_pc.yame", ifcPcViolation), "YAME-IFC-PC-001");
    }

    // =========================================================================
    // [AC-6] VALHALLA-TARGET-01: --target=valhalla emits V72 + minor 65535
    //        (ACC_IDENTITY==0 on record/enum/variants, minor 0 on *$Fn, zero
    //        .class for ProtocolDecl) and --target=valhalla-compat emits V69
    //        executable bytecode (JDK 28 EA runtime is NOT RUN locally)
    // =========================================================================

    @Test
    @DisplayName("[AC-6] Emit major-72 preview classfiles (minor 65535, ACC_IDENTITY==0 on record/enum/variants, minor 0 on *$Fn, zero .class for ProtocolDecl) under --target=valhalla and executable V69 under --target=valhalla-compat (JDK 28 EA NOT RUN locally)")
    void ac6_valhallaV72AndValhallaCompatV69() throws Exception {
        String source = """
            package oracle.proto.ac6;

            public protocol AuthFlow {
                initial Open;
                final Closed;

                transition close(Open) -> Closed effects();
            }

            public record SessionRecord(name: String, flow: AuthFlow<Open>);

            public enum SessionChoice {
                Active(flow: AuthFlow<Open>),
                Closed(flow: AuthFlow<Closed>),
                Empty()
            }

            public fn step(consume flow: AuthFlow<Open>) -> AuthFlow<Closed> effects() {
                return flow.close();
            }

            public fn inspectRecord(rec: SessionRecord) -> String effects() {
                val closed = rec.flow.close();
                return rec.name + ":" + closed.state();
            }

            public fn inspectChoice(ch: SessionChoice) -> String effects() {
                return match (ch) {
                    case Active(f) => { "ACTIVE:" + f.close().state() },
                    case Closed(f) => { "CLOSED:" + f.state() },
                    case Empty() => { "EMPTY" }
                };
            }
            """;

        Path yameFile = writeFile("Ac6Valhalla.yame", source);

        // 1. --target=valhalla -> V72 preview inspection only (DO NOT load/execute V72 on host JDK 25)
        Path valhallaOut = tempDir.resolve("ac6-valhalla-out");
        CliRun valhallaBuild = runYamecSubprocess(
            Map.of("YAME_SKIP_JDK_CHECK", "true"),
            Set.of("YAME_RUNTIME_CLASS_VERSION"),
            "build", "--format=json", "--target=valhalla", "--out=" + valhallaOut, yameFile.toString()
        );
        assertEquals(ExitCode.SUCCESS, valhallaBuild.exitCode,
            "Valhalla build must succeed: " + valhallaBuild.stdout + "\n" + valhallaBuild.stderr);

        List<Path> valhallaFiles = extractOutputPaths(parseJsonObject(valhallaBuild.stdout));
        assertFalse(valhallaFiles.isEmpty(), "Valhalla build must emit .class output_files");

        // Zero .class emitted for ProtocolDecl itself
        assertFalse(hasClassFileNamed(valhallaFiles, "AuthFlow.class"),
            "ProtocolDecl AuthFlow must NOT emit AuthFlow.class in output_files: " + valhallaFiles);
        try (var walk = Files.walk(valhallaOut)) {
            List<Path> diskFiles = walk.filter(Files::isRegularFile).toList();
            assertFalse(hasClassFileNamed(diskFiles, "AuthFlow.class"),
                "ProtocolDecl AuthFlow must NOT emit AuthFlow.class on disk: " + diskFiles);
        }

        boolean sawRecord = false;
        boolean sawChoice = false;
        int choiceVariants = 0;
        boolean sawFn = false;

        for (Path cf : valhallaFiles) {
            String fileName = cf.getFileName().toString();
            assertTrue(fileName.endsWith(".class"), "Expected .class file: " + cf);
            ClassHeader hdr = parseClassHeader(Files.readAllBytes(cf));
            assertEquals(VALHALLA_MAJOR, hdr.majorVersion(),
                "Valhalla classfile must emit major version 72 (V72): " + fileName);

            if (fileName.endsWith("$Fn.class")) {
                sawFn = true;
                assertEquals(0, hdr.minorVersion(),
                    "Valhalla *$Fn helper must emit minor version 0: " + fileName);
            }
            if (fileName.equals("SessionRecord.class")) {
                sawRecord = true;
                assertEquals(PREVIEW_MINOR, hdr.minorVersion(),
                    "Valhalla record holding ProtocolToken must emit preview minor 65535");
                assertEquals(0, hdr.accessFlags() & ACC_IDENTITY,
                    "Valhalla record holding ProtocolToken must omit ACC_IDENTITY");
            }
            if (fileName.equals("SessionChoice.class")) {
                sawChoice = true;
                assertEquals(PREVIEW_MINOR, hdr.minorVersion(),
                    "Valhalla enum holding ProtocolToken must emit preview minor 65535");
                assertEquals(0, hdr.accessFlags() & ACC_IDENTITY,
                    "Valhalla enum holding ProtocolToken must omit ACC_IDENTITY");
            }
            if (fileName.startsWith("SessionChoice$")) {
                choiceVariants++;
                assertEquals(PREVIEW_MINOR, hdr.minorVersion(),
                    "Valhalla enum variant holding ProtocolToken must emit preview minor 65535: " + fileName);
                assertEquals(0, hdr.accessFlags() & ACC_IDENTITY,
                    "Valhalla enum variant holding ProtocolToken must omit ACC_IDENTITY: " + fileName);
            }
        }

        assertTrue(sawFn, "Expected *$Fn.class in Valhalla output");
        assertTrue(sawRecord, "Expected SessionRecord.class in Valhalla output");
        assertTrue(sawChoice, "Expected SessionChoice.class in Valhalla output");
        assertEquals(3, choiceVariants, "Expected 3 SessionChoice$* variant classes in Valhalla output");

        // 2. --target=valhalla-compat -> V69, minor 0, ACC_IDENTITY on concrete classes, executable on JDK 25
        Path compatOut = tempDir.resolve("ac6-compat-out");
        CliRun compatBuild = runYamecSubprocess(
            Map.of(),
            Set.of("YAME_SKIP_JDK_CHECK", "YAME_RUNTIME_CLASS_VERSION"),
            "build", "--format=json", "--target=valhalla-compat", "--out=" + compatOut, yameFile.toString()
        );
        assertEquals(ExitCode.SUCCESS, compatBuild.exitCode,
            "valhalla-compat build must succeed without YAME_SKIP_JDK_CHECK: " + compatBuild.stdout + "\n" + compatBuild.stderr);

        List<Path> compatFiles = extractOutputPaths(parseJsonObject(compatBuild.stdout));
        assertFalse(hasClassFileNamed(compatFiles, "AuthFlow.class"),
            "ProtocolDecl AuthFlow must NOT emit AuthFlow.class in valhalla-compat");

        boolean sawCompatRecord = false;
        boolean sawCompatChoice = false;
        for (Path cf : compatFiles) {
            String fileName = cf.getFileName().toString();
            ClassHeader hdr = parseClassHeader(Files.readAllBytes(cf));
            assertEquals(JAVA_25_MAJOR, hdr.majorVersion(), "valhalla-compat must emit major 69: " + fileName);
            assertEquals(0, hdr.minorVersion(), "valhalla-compat must emit minor 0: " + fileName);
            if ((hdr.accessFlags() & ACC_INTERFACE) == 0) {
                assertNotEquals(0, hdr.accessFlags() & ACC_IDENTITY,
                    "valhalla-compat non-interface class must set ACC_IDENTITY: " + fileName);
            }
            if (fileName.equals("SessionRecord.class")) {
                sawCompatRecord = true;
            }
            if (fileName.equals("SessionChoice.class")) {
                sawCompatChoice = true;
            }
        }
        assertTrue(sawCompatRecord && sawCompatChoice, "Expected SessionRecord.class and SessionChoice.class in compat output");

        // Execute V69 valhalla-compat classes in-process
        Class<?> tokenClass = loadProtocolTokenClass();
        Method ofMethod = tokenClass.getMethod("of", String.class, String.class, long.class);
        try (URLClassLoader loader = new URLClassLoader(new URL[]{compatOut.toUri().toURL()}, getClass().getClassLoader())) {
            Object openTok = ofMethod.invoke(null, "AuthFlow", "Open", 321L);
            Object closedTok = invokeFn(loader, "oracle.proto.ac6.step$Fn",
                new Class<?>[]{tokenClass}, openTok);
            assertTokenEquals(tokenClass, "AuthFlow", "Closed", 321L, closedTok);

            Class<?> recCls = loader.loadClass("oracle.proto.ac6.SessionRecord");
            Object recObj = recCls.getConstructor(String.class, tokenClass).newInstance("sess", openTok);
            assertEquals("sess:Closed", invokeFn(loader, "oracle.proto.ac6.inspectRecord$Fn",
                new Class<?>[]{recCls}, recObj));

            Class<?> choiceCls = loader.loadClass("oracle.proto.ac6.SessionChoice");
            Class<?> activeCls = loader.loadClass("oracle.proto.ac6.SessionChoice$Active");
            Object activeObj = activeCls.getConstructor(tokenClass).newInstance(openTok);
            assertEquals("ACTIVE:Closed", invokeFn(loader, "oracle.proto.ac6.inspectChoice$Fn",
                new Class<?>[]{choiceCls}, activeObj));
        }
    }

    // =========================================================================
    // Helper utilities (public CLI / reflective black-box inspection only)
    // =========================================================================

    private static Class<?> loadProtocolTokenClass() {
        try {
            return Class.forName(PROTOCOL_TOKEN_CLASS);
        } catch (ClassNotFoundException e) {
            fail("Missing runtime class " + PROTOCOL_TOKEN_CLASS + ": " + e.getMessage());
            return null;
        }
    }

    private static void assertTokenEquals(
        Class<?> tokenClass,
        String expectedProtocol,
        String expectedState,
        long expectedInstanceId,
        Object actual
    ) throws Exception {
        assertNotNull(actual, "Expected non-null ProtocolToken");
        assertTrue(tokenClass.isInstance(actual), "Expected instance of " + tokenClass.getName() + ", got " + actual.getClass());
        assertEquals(expectedProtocol, tokenClass.getMethod("protocolName").invoke(actual));
        assertEquals(expectedState, tokenClass.getMethod("state").invoke(actual));
        assertEquals(expectedInstanceId, tokenClass.getMethod("instanceId").invoke(actual));
    }

    @FunctionalInterface
    private interface ThrowingAction {
        void run() throws Throwable;
    }

    private static void assertInvocationCause(Class<? extends Throwable> expectedCause, ThrowingAction action) {
        Throwable caught = assertThrows(Throwable.class, action::run,
            "Expected exception with cause " + expectedCause.getSimpleName());
        Throwable cause = caught instanceof InvocationTargetException ite && ite.getCause() != null
            ? ite.getCause()
            : caught;
        assertInstanceOf(expectedCause, cause,
            "Expected " + expectedCause.getName() + ", got " + cause.getClass().getName() + ": " + cause.getMessage());
    }

    private static boolean hasClassFileNamed(List<Path> files, String simpleClassFileName) {
        return files.stream().anyMatch(p -> p.getFileName().toString().equals(simpleClassFileName));
    }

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
        boolean finished = proc.waitFor(120, TimeUnit.SECONDS);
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

    private void assertCheckInvalidWithDiagnostic(Path fileOrDir, String expectedDiagId, String... extraFlags) {
        List<String> args = new ArrayList<>();
        args.add("check");
        args.add("--format=json");
        args.add("--diagnostic-detail=agent");
        args.addAll(List.of(extraFlags));
        args.add(fileOrDir.toString());
        CliRun run = runCli(args.toArray(String[]::new));
        assertEquals(ExitCode.INVALID, run.exitCode,
            "Expected exit code 1 (INVALID) with " + expectedDiagId + " for " + fileOrDir.getFileName()
                + ", got " + run.exitCode + "\nstdout:\n" + run.stdout + "\nstderr:\n" + run.stderr);
        Map<String, Object> root = parseJsonObject(run.stdout);
        assertTrue(hasDiagnostic(root, expectedDiagId),
            "Expected diagnostic " + expectedDiagId + " in output for " + fileOrDir.getFileName() + ":\n" + run.stdout);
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
        fail("Expected Result.Err(...), got: " + resultObj);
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
                    if (pos >= input.length()) {
                        fail("Unterminated escape");
                    }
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
            if (peek('-')) {
                pos++;
            }
            while (pos < input.length() && Character.isDigit(input.charAt(pos))) {
                pos++;
            }
            boolean isFloat = false;
            if (peek('.')) {
                isFloat = true;
                pos++;
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) {
                    pos++;
                }
            }
            if (peek('e') || peek('E')) {
                isFloat = true;
                pos++;
                if (peek('+') || peek('-')) {
                    pos++;
                }
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) {
                    pos++;
                }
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
