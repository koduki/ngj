package yame.oracle;

import yame.cli.ExitCode;
import yame.cli.Main;
import yame.runtime.UntrustedValue;
import yame.runtime.ValidatedValue;
import yame.runtime.ValidationError;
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
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Clean-room spec-derived black-box E2E & contract oracle suite for:
 * docs/specs/untrusted-validated-codegen/spec.md
 * docs/specs/untrusted-validated-codegen/acceptance.json
 *
 * Covers AC-1 through AC-7 across runtime null/blank invariants, Java 25 codegen,
 * Selective PC-Guard IFC enforcement, control flow & nested match lowering,
 * user declaration shadowing, negative diagnostics, and Valhalla V72 preview emission.
 */
public class UntrustedValidatedCodegenOracleTest {

    private static final int ACC_IDENTITY = 0x0020;
    private static final int JAVA_25_MAJOR = 69;
    private static final int VALHALLA_MAJOR = 72;
    private static final int PREVIEW_MINOR = 65535;

    private Path tempDir;
    private final Set<Path> cleanupPaths = new HashSet<>();

    @BeforeEach
    void setUp() throws Exception {
        tempDir = Files.createTempDirectory("yame-untrusted-validated-oracle-");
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
    // [AC-1] RUNTIME-ROUNDTRIP-01: Runtime null/blank invariants, construction,
    //        and accessor round-trips across String, Int, Long, Bool, and record
    // =========================================================================

    @Test
    @DisplayName("[AC-1] Enforce yame.runtime.{UntrustedValue,ValidatedValue,ValidationError} null/blank invariants and immutability")
    void ac1_runtimeNullBlankAndImmutabilityContracts() {
        assertTrue(UntrustedValue.class.isRecord(), "UntrustedValue must be a Java record");
        assertTrue(ValidatedValue.class.isRecord(), "ValidatedValue must be a Java record");
        assertTrue(ValidationError.class.isRecord(), "ValidationError must be a Java record");

        // UntrustedValue null-rejection & basic methods
        assertThrows(NullPointerException.class, () -> UntrustedValue.of(null),
            "UntrustedValue.of(null) must reject null");
        assertThrows(NullPointerException.class, () -> new UntrustedValue<>(null),
            "new UntrustedValue<>(null) must reject null");

        UntrustedValue<String> untrusted = UntrustedValue.of("  abc  ");
        assertEquals("  abc  ", untrusted.raw());
        assertEquals(untrusted, new UntrustedValue<>("  abc  "));

        ValidatedValue<String> passed = untrusted.validate(s -> !s.isBlank(), "must not be blank");
        assertEquals("  abc  ", passed.value());
        assertThrows(IllegalArgumentException.class,
            () -> untrusted.validate(s -> s.length() > 100, "too short"),
            "validate predicate failure must throw IllegalArgumentException");
        assertThrows(NullPointerException.class,
            () -> untrusted.validate(null, "err"),
            "validate(null, ...) must throw NullPointerException");

        ValidatedValue<String> sanitized = untrusted.sanitize(String::trim);
        assertEquals("abc", sanitized.get());
        assertThrows(NullPointerException.class,
            () -> untrusted.sanitize(null),
            "sanitize(null) must throw NullPointerException");
        assertThrows(NullPointerException.class,
            () -> untrusted.sanitize(s -> null),
            "sanitize returning null must fail ValidatedValue non-null check");

        // ValidatedValue null-rejection & accessors
        assertThrows(NullPointerException.class, () -> ValidatedValue.of(null),
            "ValidatedValue.of(null) must reject null");
        assertThrows(NullPointerException.class, () -> new ValidatedValue<>(null),
            "new ValidatedValue<>(null) must reject null");

        ValidatedValue<Integer> validatedInt = ValidatedValue.of(42);
        assertEquals(42, validatedInt.value());
        assertEquals(42, validatedInt.get());
        assertEquals(validatedInt, new ValidatedValue<>(42));

        // ValidationError blank/null code rejection & null message normalization
        assertThrows(IllegalArgumentException.class, () -> new ValidationError(null, "msg"),
            "ValidationError(null, ...) must reject null code");
        assertThrows(IllegalArgumentException.class, () -> new ValidationError("", "msg"),
            "ValidationError(\"\", ...) must reject empty code");
        assertThrows(IllegalArgumentException.class, () -> new ValidationError("   ", "msg"),
            "ValidationError(\"   \", ...) must reject blank code");

        ValidationError normalized = new ValidationError("CODE", null);
        assertEquals("CODE", normalized.code());
        assertEquals("", normalized.message(),
            "ValidationError null message must normalize to empty string");

        ValidationError full = new ValidationError("ERR_01", "invalid payload");
        assertEquals("ERR_01", full.code());
        assertEquals("invalid payload", full.message());
    }

    @Test
    @DisplayName("[AC-1] Compile (--target=java25) and execute round-trips for Untrusted, Validated, and ValidationError across String, Int, Long, Bool, and user record")
    void ac1_compileAndExecuteWrapperAndErrorRoundTrips() throws Exception {
        String source = """
            package oracle.untrusted.ac1;

            public record Payload(id: Int, tag: String);

            // String round-trips
            public fn wrapUntrustedStrCtor(s: String) -> Untrusted<String> effects() {
                val u: Untrusted<String> = Untrusted(s);
                return u;
            }

            public fn wrapUntrustedStrOf(s: String) -> Untrusted<String> effects() {
                val u = Untrusted.of(s);
                return u;
            }

            public fn readUntrustedStrField(u: Untrusted<String>) -> String effects() {
                val extracted = u.raw;
                return extracted;
            }

            public fn readUntrustedStrMethod(u: Untrusted<String>) -> String effects() {
                return u.raw();
            }

            public fn wrapValidatedStrCtor(s: String) -> Validated<String> effects() {
                val v: Validated<String> = Validated(s);
                return v;
            }

            public fn wrapValidatedStrOf(s: String) -> Validated<String> effects() {
                val v = Validated.of(s);
                return v;
            }

            public fn readValidatedStrAll(v: Validated<String>) -> List<String> effects() {
                val a = v.value;
                val b = v.value();
                val c = v.get();
                return listOf(a, b, c);
            }

            // Int round-trips
            public fn wrapUntrustedInt(n: Int) -> Untrusted<Int> effects() {
                return Untrusted(n);
            }

            public fn wrapUntrustedIntOf(n: Int) -> Untrusted<Int> effects() {
                return Untrusted.of(n);
            }

            public fn readUntrustedIntBoth(u: Untrusted<Int>) -> Int effects() {
                return u.raw + u.raw();
            }

            public fn wrapValidatedInt(n: Int) -> Validated<Int> effects() {
                return Validated(n);
            }

            public fn wrapValidatedIntOf(n: Int) -> Validated<Int> effects() {
                return Validated.of(n);
            }

            public fn readValidatedIntAll(v: Validated<Int>) -> Int effects() {
                return v.value + v.value() + v.get();
            }

            // Long (2-slot) round-trips
            public fn wrapUntrustedLong(n: Long) -> Untrusted<Long> effects() {
                return Untrusted(n);
            }

            public fn wrapUntrustedLongOf(n: Long) -> Untrusted<Long> effects() {
                return Untrusted.of(n);
            }

            public fn readUntrustedLongBoth(u: Untrusted<Long>) -> Long effects() {
                return u.raw + u.raw();
            }

            public fn wrapValidatedLong(n: Long) -> Validated<Long> effects() {
                return Validated(n);
            }

            public fn wrapValidatedLongOf(n: Long) -> Validated<Long> effects() {
                return Validated.of(n);
            }

            public fn readValidatedLongAll(v: Validated<Long>) -> Long effects() {
                return v.value + v.value() + v.get();
            }

            // Bool round-trips
            public fn wrapUntrustedBool(b: Bool) -> Untrusted<Bool> effects() {
                return Untrusted(b);
            }

            public fn wrapUntrustedBoolOf(b: Bool) -> Untrusted<Bool> effects() {
                return Untrusted.of(b);
            }

            public fn readUntrustedBoolBoth(u: Untrusted<Bool>) -> Bool effects() {
                return u.raw && u.raw();
            }

            public fn wrapValidatedBool(b: Bool) -> Validated<Bool> effects() {
                return Validated(b);
            }

            public fn wrapValidatedBoolOf(b: Bool) -> Validated<Bool> effects() {
                return Validated.of(b);
            }

            public fn readValidatedBoolAll(v: Validated<Bool>) -> Bool effects() {
                return v.value && v.value() && v.get();
            }

            // User record round-trips
            public fn makePayload(id: Int, tag: String) -> Payload effects() {
                return Payload(id, tag);
            }

            public fn wrapUntrustedRec(p: Payload) -> Untrusted<Payload> effects() {
                return Untrusted(p);
            }

            public fn wrapUntrustedRecOf(p: Payload) -> Untrusted<Payload> effects() {
                return Untrusted.of(p);
            }

            public fn readUntrustedRec(u: Untrusted<Payload>) -> Bool effects() {
                val p1: Payload = u.raw;
                val p2: Payload = u.raw();
                return (p1 == p2) && (p1.id == p2.id);
            }

            public fn wrapValidatedRec(p: Payload) -> Validated<Payload> effects() {
                return Validated(p);
            }

            public fn wrapValidatedRecOf(p: Payload) -> Validated<Payload> effects() {
                return Validated.of(p);
            }

            public fn readValidatedRecTag(v: Validated<Payload>) -> String effects() {
                val p1 = v.value;
                val p2 = v.value();
                val p3 = v.get();
                return p1.tag + ":" + p2.tag + ":" + p3.tag;
            }

            // Built-in ValidationError construction & accessors
            public fn makeError(code: String, msg: String) -> ValidationError effects() {
                val e = ValidationError(code, msg);
                return e;
            }

            public fn readErrorAll(e: ValidationError) -> List<String> effects() {
                val c1 = e.code;
                val c2 = e.code();
                val m1 = e.message;
                val m2 = e.message();
                return listOf(c1, c2, m1, m2);
            }
            """;

        Path yameFile = writeFile("Ac1RoundTrips.yame", source);
        Path outDir = tempDir.resolve("ac1-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-1 java25 build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            // String
            Object uStr1 = invokeFn(loader, "oracle.untrusted.ac1.wrapUntrustedStrCtor$Fn",
                new Class<?>[]{String.class}, "raw-text");
            assertEquals(UntrustedValue.of("raw-text"), uStr1);
            Object uStr2 = invokeFn(loader, "oracle.untrusted.ac1.wrapUntrustedStrOf$Fn",
                new Class<?>[]{String.class}, "raw-of");
            assertEquals(UntrustedValue.of("raw-of"), uStr2);
            assertEquals("from-java", invokeFn(loader, "oracle.untrusted.ac1.readUntrustedStrField$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of("from-java")));
            assertEquals("from-java-2", invokeFn(loader, "oracle.untrusted.ac1.readUntrustedStrMethod$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of("from-java-2")));

            Object vStr1 = invokeFn(loader, "oracle.untrusted.ac1.wrapValidatedStrCtor$Fn",
                new Class<?>[]{String.class}, "clean-text");
            assertEquals(ValidatedValue.of("clean-text"), vStr1);
            Object vStr2 = invokeFn(loader, "oracle.untrusted.ac1.wrapValidatedStrOf$Fn",
                new Class<?>[]{String.class}, "clean-of");
            assertEquals(ValidatedValue.of("clean-of"), vStr2);
            assertEquals(List.of("ok", "ok", "ok"), invokeFn(loader, "oracle.untrusted.ac1.readValidatedStrAll$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of("ok")));

            // Int
            assertEquals(UntrustedValue.of(17), invokeFn(loader, "oracle.untrusted.ac1.wrapUntrustedInt$Fn",
                new Class<?>[]{int.class}, 17));
            assertEquals(UntrustedValue.of(-9), invokeFn(loader, "oracle.untrusted.ac1.wrapUntrustedIntOf$Fn",
                new Class<?>[]{int.class}, -9));
            assertEquals(30, invokeFn(loader, "oracle.untrusted.ac1.readUntrustedIntBoth$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(15)));
            assertEquals(ValidatedValue.of(25), invokeFn(loader, "oracle.untrusted.ac1.wrapValidatedInt$Fn",
                new Class<?>[]{int.class}, 25));
            assertEquals(ValidatedValue.of(99), invokeFn(loader, "oracle.untrusted.ac1.wrapValidatedIntOf$Fn",
                new Class<?>[]{int.class}, 99));
            assertEquals(21, invokeFn(loader, "oracle.untrusted.ac1.readValidatedIntAll$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of(7)));

            // Long
            long bigVal = 9_000_000_123L;
            assertEquals(UntrustedValue.of(bigVal), invokeFn(loader, "oracle.untrusted.ac1.wrapUntrustedLong$Fn",
                new Class<?>[]{long.class}, bigVal));
            assertEquals(UntrustedValue.of(-bigVal), invokeFn(loader, "oracle.untrusted.ac1.wrapUntrustedLongOf$Fn",
                new Class<?>[]{long.class}, -bigVal));
            assertEquals(bigVal * 2L, invokeFn(loader, "oracle.untrusted.ac1.readUntrustedLongBoth$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(bigVal)));
            assertEquals(ValidatedValue.of(bigVal), invokeFn(loader, "oracle.untrusted.ac1.wrapValidatedLong$Fn",
                new Class<?>[]{long.class}, bigVal));
            assertEquals(ValidatedValue.of(42L), invokeFn(loader, "oracle.untrusted.ac1.wrapValidatedLongOf$Fn",
                new Class<?>[]{long.class}, 42L));
            assertEquals(bigVal * 3L, invokeFn(loader, "oracle.untrusted.ac1.readValidatedLongAll$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of(bigVal)));

            // Bool
            assertEquals(UntrustedValue.of(true), invokeFn(loader, "oracle.untrusted.ac1.wrapUntrustedBool$Fn",
                new Class<?>[]{boolean.class}, true));
            assertEquals(UntrustedValue.of(false), invokeFn(loader, "oracle.untrusted.ac1.wrapUntrustedBoolOf$Fn",
                new Class<?>[]{boolean.class}, false));
            assertEquals(Boolean.TRUE, invokeFn(loader, "oracle.untrusted.ac1.readUntrustedBoolBoth$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(true)));
            assertEquals(Boolean.FALSE, invokeFn(loader, "oracle.untrusted.ac1.readUntrustedBoolBoth$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(false)));
            assertEquals(ValidatedValue.of(true), invokeFn(loader, "oracle.untrusted.ac1.wrapValidatedBool$Fn",
                new Class<?>[]{boolean.class}, true));
            assertEquals(ValidatedValue.of(false), invokeFn(loader, "oracle.untrusted.ac1.wrapValidatedBoolOf$Fn",
                new Class<?>[]{boolean.class}, false));
            assertEquals(Boolean.TRUE, invokeFn(loader, "oracle.untrusted.ac1.readValidatedBoolAll$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of(true)));
            assertEquals(Boolean.FALSE, invokeFn(loader, "oracle.untrusted.ac1.readValidatedBoolAll$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of(false)));

            // User record Payload
            Class<?> payloadCls = loader.loadClass("oracle.untrusted.ac1.Payload");
            Object payload = invokeFn(loader, "oracle.untrusted.ac1.makePayload$Fn",
                new Class<?>[]{int.class, String.class}, 101, "alpha");
            assertInstanceOf(payloadCls, payload);

            Object uRec1 = invokeFn(loader, "oracle.untrusted.ac1.wrapUntrustedRec$Fn",
                new Class<?>[]{payloadCls}, payload);
            assertEquals(UntrustedValue.of(payload), uRec1);
            Object uRec2 = invokeFn(loader, "oracle.untrusted.ac1.wrapUntrustedRecOf$Fn",
                new Class<?>[]{payloadCls}, payload);
            assertEquals(UntrustedValue.of(payload), uRec2);
            assertEquals(Boolean.TRUE, invokeFn(loader, "oracle.untrusted.ac1.readUntrustedRec$Fn",
                new Class<?>[]{UntrustedValue.class}, uRec1));

            Object vRec1 = invokeFn(loader, "oracle.untrusted.ac1.wrapValidatedRec$Fn",
                new Class<?>[]{payloadCls}, payload);
            assertEquals(ValidatedValue.of(payload), vRec1);
            Object vRec2 = invokeFn(loader, "oracle.untrusted.ac1.wrapValidatedRecOf$Fn",
                new Class<?>[]{payloadCls}, payload);
            assertEquals(ValidatedValue.of(payload), vRec2);
            assertEquals("alpha:alpha:alpha", invokeFn(loader, "oracle.untrusted.ac1.readValidatedRecTag$Fn",
                new Class<?>[]{ValidatedValue.class}, vRec1));

            // Built-in ValidationError
            Object errObj = invokeFn(loader, "oracle.untrusted.ac1.makeError$Fn",
                new Class<?>[]{String.class, String.class}, "E_SYNTAX", "unexpected token");
            assertEquals(new ValidationError("E_SYNTAX", "unexpected token"), errObj);
            assertEquals(List.of("E_JAVA", "E_JAVA", "from java", "from java"),
                invokeFn(loader, "oracle.untrusted.ac1.readErrorAll$Fn",
                    new Class<?>[]{ValidationError.class}, new ValidationError("E_JAVA", "from java")));
        }
    }

    // =========================================================================
    // [AC-2] IFC-E2E-01: End-to-end validator Result<Validated<T>, ValidationError>
    //        consumed by FsWrite caller via ? and match on both Ok and Err paths
    // =========================================================================

    @Test
    @DisplayName("[AC-2] Execute end-to-end validateInput + FsWrite callers using ? propagation and match unwrapping on Ok and Err paths")
    void ac2_endToEndValidatorWithFsWriteViaTryAndMatch() throws Exception {
        String source = """
            package oracle.untrusted.ac2;

            public record AuditPacket(rawName: Untrusted<String>, safeKind: String);

            public fn persistAudit(line: String) -> String effects(FsWrite) {
                return "FS_WROTE:" + line;
            }

            public fn validateInput(raw: Untrusted<String>) -> Result<Validated<String>, ValidationError> effects() {
                val trimmed = raw.raw().trim();
                if (trimmed.isEmpty()) {
                    return Err(ValidationError("EMPTY_INPUT", "input must not be blank"));
                }
                if (trimmed.contains("..")) {
                    return Err(ValidationError("PATH_TRAVERSAL", "parent traversal rejected"));
                }
                return Ok(Validated(trimmed));
            }

            public fn validateInputAlt(raw: Untrusted<String>) -> Result<Validated<String>, ValidationError> effects() {
                val text = raw.raw;
                if (text.isEmpty()) {
                    return Err(ValidationError("EMPTY_ALT", "empty"));
                }
                return Ok(Validated.of(text));
            }

            public fn processWithTry(raw: Untrusted<String>) -> Result<String, ValidationError> effects(FsWrite) {
                val clean: Validated<String> = validateInput(raw)?;
                val value = clean.value;
                if (value == "admin") {
                    return Ok(persistAudit("ADMIN:" + value));
                } else {
                    return Ok(persistAudit("USER:" + value));
                }
            }

            public fn processWithMatch(raw: Untrusted<String>) -> Result<String, ValidationError> effects(FsWrite) {
                val clean = match (validateInput(raw)) {
                    case Ok(v) => { v },
                    case Err(e) => { return Err(e); }
                };
                val text = clean.get();
                if (text.startsWith("svc-")) {
                    return Ok(persistAudit("SVC:" + clean.value()));
                } else {
                    return Ok(persistAudit("STD:" + text));
                }
            }

            public fn processAltTry(raw: Untrusted<String>) -> Result<String, ValidationError> effects(FsWrite) {
                val clean = validateInputAlt(raw)?;
                return Ok(persistAudit("ALT:" + clean.value()));
            }

            public fn makePacket(rawName: Untrusted<String>, safeKind: String) -> AuditPacket effects() {
                return AuditPacket(rawName, safeKind);
            }

            public fn processSafeSiblingField(pkt: AuditPacket) -> String effects(FsWrite) {
                if (pkt.safeKind == "commit") {
                    return persistAudit("SAFE:" + pkt.safeKind);
                } else {
                    return "IGNORED:" + pkt.safeKind;
                }
            }
            """;

        Path yameFile = writeFile("Ac2EndToEnd.yame", source);
        Path outDir = tempDir.resolve("ac2-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-2 java25 build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            // Direct validateInput invocation with UntrustedValue.of(...)
            Object directOk = invokeFn(loader, "oracle.untrusted.ac2.validateInput$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of("  report.txt  "));
            assertEquals(ValidatedValue.of("report.txt"), unwrapOkOrFail(directOk));

            Object directErr = invokeFn(loader, "oracle.untrusted.ac2.validateInput$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of("   "));
            assertEquals(new ValidationError("EMPTY_INPUT", "input must not be blank"), unwrapErrOrFail(directErr));

            // ? propagation path: Ok & Err
            Object tryUser = invokeFn(loader, "oracle.untrusted.ac2.processWithTry$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of("  alice  "));
            assertEquals("FS_WROTE:USER:alice", unwrapOkOrFail(tryUser));

            Object tryAdmin = invokeFn(loader, "oracle.untrusted.ac2.processWithTry$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of("admin"));
            assertEquals("FS_WROTE:ADMIN:admin", unwrapOkOrFail(tryAdmin));

            Object tryBlankErr = invokeFn(loader, "oracle.untrusted.ac2.processWithTry$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(" \t "));
            assertEquals(new ValidationError("EMPTY_INPUT", "input must not be blank"), unwrapErrOrFail(tryBlankErr));

            Object tryTraversalErr = invokeFn(loader, "oracle.untrusted.ac2.processWithTry$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of("../etc/passwd"));
            assertEquals(new ValidationError("PATH_TRAVERSAL", "parent traversal rejected"), unwrapErrOrFail(tryTraversalErr));

            // match unwrapping path: Ok & Err
            Object matchSvc = invokeFn(loader, "oracle.untrusted.ac2.processWithMatch$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(" svc-worker "));
            assertEquals("FS_WROTE:SVC:svc-worker", unwrapOkOrFail(matchSvc));

            Object matchStd = invokeFn(loader, "oracle.untrusted.ac2.processWithMatch$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of("guest"));
            assertEquals("FS_WROTE:STD:guest", unwrapOkOrFail(matchStd));

            Object matchErr = invokeFn(loader, "oracle.untrusted.ac2.processWithMatch$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(".."));
            assertEquals(new ValidationError("PATH_TRAVERSAL", "parent traversal rejected"), unwrapErrOrFail(matchErr));

            // Alt validator using .raw and Validated.of(...)
            Object altOk = invokeFn(loader, "oracle.untrusted.ac2.processAltTry$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of("payload"));
            assertEquals("FS_WROTE:ALT:payload", unwrapOkOrFail(altOk));
            Object altErr = invokeFn(loader, "oracle.untrusted.ac2.processAltTry$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(""));
            assertEquals(new ValidationError("EMPTY_ALT", "empty"), unwrapErrOrFail(altErr));

            // Safe sibling field on record containing Untrusted<String> field
            Class<?> pktCls = loader.loadClass("oracle.untrusted.ac2.AuditPacket");
            Object pktCommit = invokeFn(loader, "oracle.untrusted.ac2.makePacket$Fn",
                new Class<?>[]{UntrustedValue.class, String.class}, UntrustedValue.of("tainted"), "commit");
            assertEquals("FS_WROTE:SAFE:commit", invokeFn(loader, "oracle.untrusted.ac2.processSafeSiblingField$Fn",
                new Class<?>[]{pktCls}, pktCommit));

            Object pktSkip = invokeFn(loader, "oracle.untrusted.ac2.makePacket$Fn",
                new Class<?>[]{UntrustedValue.class, String.class}, UntrustedValue.of("tainted"), "dryrun");
            assertEquals("IGNORED:dryrun", invokeFn(loader, "oracle.untrusted.ac2.processSafeSiblingField$Fn",
                new Class<?>[]{pktCls}, pktSkip));
        }
    }

    // =========================================================================
    // [AC-3] IF-UNWRAP-01: if (verified) on Validated<Bool> without VerifyError
    // =========================================================================

    @Test
    @DisplayName("[AC-3] Compile (--target=java25) and execute if (verified) on Validated<Bool> across true and false branches without VerifyError")
    void ac3_ifUnwrapValidatedBoolBothBranchesNoVerifyError() throws Exception {
        String source = """
            package oracle.untrusted.ac3;

            public fn authorizeCharge() -> String effects(PaymentWrite) {
                return "CHARGED";
            }

            public fn validateFlag(raw: Untrusted<Bool>) -> Result<Validated<Bool>, ValidationError> effects() {
                if (raw.raw) {
                    return Ok(Validated(true));
                } else {
                    return Ok(Validated.of(false));
                }
            }

            public fn ifStmtDirect(verified: Validated<Bool>) -> String effects() {
                if (verified) {
                    return "TRUE_PATH";
                } else {
                    return "FALSE_PATH";
                }
            }

            public fn ifExprDirect(verified: Validated<Bool>) -> Int effects() {
                return if (verified) { 101 } else { 202 };
            }

            public fn ifUnitNoElse(verified: Validated<Bool>) -> Int effects() {
                var acc: Int = 10;
                if (verified) {
                    acc = 99;
                }
                return acc;
            }

            public fn dispatchValidatedIf(raw: Untrusted<Bool>) -> Result<String, ValidationError> effects(PaymentWrite) {
                val verified: Validated<Bool> = validateFlag(raw)?;
                if (verified) {
                    return Ok(authorizeCharge());
                } else {
                    return Ok("SKIPPED");
                }
            }
            """;

        Path yameFile = writeFile("Ac3IfUnwrap.yame", source);
        Path outDir = tempDir.resolve("ac3-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-3 java25 build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals("TRUE_PATH", invokeFn(loader, "oracle.untrusted.ac3.ifStmtDirect$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of(true)));
            assertEquals("FALSE_PATH", invokeFn(loader, "oracle.untrusted.ac3.ifStmtDirect$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of(false)));

            assertEquals(101, invokeFn(loader, "oracle.untrusted.ac3.ifExprDirect$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of(true)));
            assertEquals(202, invokeFn(loader, "oracle.untrusted.ac3.ifExprDirect$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of(false)));

            assertEquals(99, invokeFn(loader, "oracle.untrusted.ac3.ifUnitNoElse$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of(true)));
            assertEquals(10, invokeFn(loader, "oracle.untrusted.ac3.ifUnitNoElse$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of(false)));

            Object truePay = invokeFn(loader, "oracle.untrusted.ac3.dispatchValidatedIf$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(true));
            assertEquals("CHARGED", unwrapOkOrFail(truePay));

            Object falsePay = invokeFn(loader, "oracle.untrusted.ac3.dispatchValidatedIf$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(false));
            assertEquals("SKIPPED", unwrapOkOrFail(falsePay));
        }
    }

    // =========================================================================
    // [AC-4] MATCH-NESTED-01: match patterns Ok(Validated(v)),
    //        Err(ValidationError(c, m)), Some(Validated(v)), Validated(v),
    //        Untrusted(v), and ValidationError(c, m) across reference & primitive types
    // =========================================================================

    @Test
    @DisplayName("[AC-4] Compile (--target=java25) and execute nested & direct match patterns on Validated, Untrusted, and ValidationError across String, Int, and Bool")
    void ac4_matchPatternsNestedAndPrimitiveTypes() throws Exception {
        String source = """
            package oracle.untrusted.ac4;

            // case Ok(Validated(v)) and case Err(ValidationError(c, m))
            public fn matchResultStr(isOk: Bool, s: String) -> String effects() {
                val res: Result<Validated<String>, ValidationError> = if (isOk) {
                    Ok(Validated(s))
                } else {
                    Err(ValidationError("E_STR", s))
                };
                return match (res) {
                    case Ok(Validated(v)) => { "OK:" + v },
                    case Err(ValidationError(c, m)) => { "ERR:" + c + ":" + m }
                };
            }

            public fn matchResultInt(isOk: Bool, n: Int) -> Int effects() {
                val res: Result<Validated<Int>, ValidationError> = if (isOk) {
                    Ok(Validated(n))
                } else {
                    Err(ValidationError("E_INT", "bad int"))
                };
                return match (res) {
                    case Ok(Validated(v)) => { v * 10 },
                    case Err(ValidationError(c, m)) => {
                        if (c == "E_INT" && m == "bad int") { -1 } else { -2 }
                    }
                };
            }

            public fn matchResultBool(isOk: Bool, b: Bool) -> String effects() {
                val res: Result<Validated<Bool>, ValidationError> = if (isOk) {
                    Ok(Validated(b))
                } else {
                    Err(ValidationError("E_BOOL", "bad bool"))
                };
                return match (res) {
                    case Ok(Validated(v)) => { if (v) { "OK_TRUE" } else { "OK_FALSE" } },
                    case Err(ValidationError(c, m)) => { "ERR:" + c + ":" + m }
                };
            }

            // case Some(Validated(v))
            public fn matchOptionValidatedStr(present: Bool, s: String) -> String effects() {
                val opt: Option<Validated<String>> = if (present) { Some(Validated(s)) } else { None() };
                return match (opt) {
                    case Some(Validated(v)) => { "SOME:" + v },
                    case None() => { "NONE" }
                };
            }

            public fn matchOptionValidatedInt(present: Bool, n: Int) -> Int effects() {
                val opt: Option<Validated<Int>> = if (present) { Some(Validated(n)) } else { None() };
                return match (opt) {
                    case Some(Validated(v)) => { v + 100 },
                    case None() => { -99 }
                };
            }

            public fn matchOptionValidatedBool(present: Bool, b: Bool) -> Bool effects() {
                val opt: Option<Validated<Bool>> = if (present) { Some(Validated(b)) } else { None() };
                return match (opt) {
                    case Some(Validated(v)) => { v },
                    case None() => { false }
                };
            }

            // Direct case Validated(v)
            public fn matchValidatedStr(v: Validated<String>) -> String effects() {
                return match (v) {
                    case Validated(inner) => { "V_STR:" + inner }
                };
            }

            public fn matchValidatedInt(v: Validated<Int>) -> Int effects() {
                return match (v) {
                    case Validated(inner) => { inner + 5 }
                };
            }

            public fn matchValidatedBool(v: Validated<Bool>) -> Bool effects() {
                return match (v) {
                    case Validated(inner) => { !inner }
                };
            }

            // Direct case Untrusted(v)
            public fn matchUntrustedStr(u: Untrusted<String>) -> String effects() {
                return match (u) {
                    case Untrusted(raw) => { "U_STR:" + raw }
                };
            }

            public fn matchUntrustedInt(u: Untrusted<Int>) -> Int effects() {
                return match (u) {
                    case Untrusted(raw) => { raw * 3 }
                };
            }

            public fn matchUntrustedBool(u: Untrusted<Bool>) -> Bool effects() {
                return match (u) {
                    case Untrusted(raw) => { raw }
                };
            }

            // Direct case ValidationError(c, m)
            public fn matchValidationError(e: ValidationError) -> String effects() {
                return match (e) {
                    case ValidationError(c, m) => { c + "=" + m }
                };
            }
            """;

        Path yameFile = writeFile("Ac4MatchPatterns.yame", source);
        Path outDir = tempDir.resolve("ac4-out");
        CliRun buildRes = runCli("build", "--format=json", "--target=java25", "--out=" + outDir, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "AC-4 java25 build must succeed: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            // Ok(Validated(v)) & Err(ValidationError(c, m))
            assertEquals("OK:hello", invokeFn(loader, "oracle.untrusted.ac4.matchResultStr$Fn",
                new Class<?>[]{boolean.class, String.class}, true, "hello"));
            assertEquals("ERR:E_STR:bad", invokeFn(loader, "oracle.untrusted.ac4.matchResultStr$Fn",
                new Class<?>[]{boolean.class, String.class}, false, "bad"));

            assertEquals(70, invokeFn(loader, "oracle.untrusted.ac4.matchResultInt$Fn",
                new Class<?>[]{boolean.class, int.class}, true, 7));
            assertEquals(-1, invokeFn(loader, "oracle.untrusted.ac4.matchResultInt$Fn",
                new Class<?>[]{boolean.class, int.class}, false, 0));

            assertEquals("OK_TRUE", invokeFn(loader, "oracle.untrusted.ac4.matchResultBool$Fn",
                new Class<?>[]{boolean.class, boolean.class}, true, true));
            assertEquals("OK_FALSE", invokeFn(loader, "oracle.untrusted.ac4.matchResultBool$Fn",
                new Class<?>[]{boolean.class, boolean.class}, true, false));
            assertEquals("ERR:E_BOOL:bad bool", invokeFn(loader, "oracle.untrusted.ac4.matchResultBool$Fn",
                new Class<?>[]{boolean.class, boolean.class}, false, false));

            // Some(Validated(v))
            assertEquals("SOME:val", invokeFn(loader, "oracle.untrusted.ac4.matchOptionValidatedStr$Fn",
                new Class<?>[]{boolean.class, String.class}, true, "val"));
            assertEquals("NONE", invokeFn(loader, "oracle.untrusted.ac4.matchOptionValidatedStr$Fn",
                new Class<?>[]{boolean.class, String.class}, false, "ignored"));

            assertEquals(142, invokeFn(loader, "oracle.untrusted.ac4.matchOptionValidatedInt$Fn",
                new Class<?>[]{boolean.class, int.class}, true, 42));
            assertEquals(-99, invokeFn(loader, "oracle.untrusted.ac4.matchOptionValidatedInt$Fn",
                new Class<?>[]{boolean.class, int.class}, false, 42));

            assertEquals(Boolean.TRUE, invokeFn(loader, "oracle.untrusted.ac4.matchOptionValidatedBool$Fn",
                new Class<?>[]{boolean.class, boolean.class}, true, true));
            assertEquals(Boolean.FALSE, invokeFn(loader, "oracle.untrusted.ac4.matchOptionValidatedBool$Fn",
                new Class<?>[]{boolean.class, boolean.class}, false, true));

            // Direct Validated(v)
            assertEquals("V_STR:ok", invokeFn(loader, "oracle.untrusted.ac4.matchValidatedStr$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of("ok")));
            assertEquals(20, invokeFn(loader, "oracle.untrusted.ac4.matchValidatedInt$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of(15)));
            assertEquals(Boolean.FALSE, invokeFn(loader, "oracle.untrusted.ac4.matchValidatedBool$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of(true)));
            assertEquals(Boolean.TRUE, invokeFn(loader, "oracle.untrusted.ac4.matchValidatedBool$Fn",
                new Class<?>[]{ValidatedValue.class}, ValidatedValue.of(false)));

            // Direct Untrusted(v)
            assertEquals("U_STR:raw", invokeFn(loader, "oracle.untrusted.ac4.matchUntrustedStr$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of("raw")));
            assertEquals(27, invokeFn(loader, "oracle.untrusted.ac4.matchUntrustedInt$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(9)));
            assertEquals(Boolean.TRUE, invokeFn(loader, "oracle.untrusted.ac4.matchUntrustedBool$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(true)));
            assertEquals(Boolean.FALSE, invokeFn(loader, "oracle.untrusted.ac4.matchUntrustedBool$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(false)));

            // Direct ValidationError(c, m)
            assertEquals("E_CODE=msg text", invokeFn(loader, "oracle.untrusted.ac4.matchValidationError$Fn",
                new Class<?>[]{ValidationError.class}, new ValidationError("E_CODE", "msg text")));
        }
    }

    // =========================================================================
    // [AC-5] SHADOW-COMPAT-01: User-defined enum/record ValidationError and
    //        user-defined fn validate(...) cleanly shadow built-ins
    // =========================================================================

    @Test
    @DisplayName("[AC-5] User-defined enum/record ValidationError and fn validate(...) shadow built-ins cleanly")
    void ac5_shadowingUserEnumRecordValidationErrorAndValidateFn() throws Exception {
        // 1. Module-local enum ValidationError + user fn validate(...)
        String enumShadowSrc = """
            package oracle.untrusted.ac5.enumshadow;

            public enum ValidationError {
                InvalidZero(),
                OutOfRange(value: Int)
            }

            public fn validate(raw: Untrusted<Int>) -> Result<Validated<Int>, ValidationError> effects() {
                val n = raw.raw;
                if (n == 0) {
                    return Err(ValidationError.InvalidZero());
                }
                if (n < 0) {
                    return Err(ValidationError.OutOfRange(n));
                }
                return Ok(Validated(n));
            }

            public fn writePort(port: Int) -> String effects(FsWrite) {
                return "PORT:" + port.toString();
            }

            public fn applyPort(raw: Untrusted<Int>) -> Result<String, ValidationError> effects(FsWrite) {
                val verified = validate(raw)?;
                if (verified.value > 8000) {
                    return Ok(writePort(verified.value));
                } else {
                    return Ok("LOW:" + verified.value.toString());
                }
            }

            public fn describeResult(raw: Untrusted<Int>) -> String effects() {
                return match (validate(raw)) {
                    case Ok(Validated(v)) => { "OK:" + v.toString() },
                    case Err(e) => {
                        match (e) {
                            case InvalidZero() => { "ERR:ZERO" },
                            case OutOfRange(n) => { "ERR:NEG:" + n.toString() }
                        }
                    }
                };
            }
            """;

        Path enumFile = writeFile("Ac5EnumShadow.yame", enumShadowSrc);
        Path enumOut = tempDir.resolve("ac5-enum-out");
        CliRun enumBuild = runCli("build", "--format=json", "--target=java25", "--out=" + enumOut, enumFile.toString());
        assertEquals(ExitCode.SUCCESS, enumBuild.exitCode,
            "Shadowing enum ValidationError + fn validate must build cleanly: " + enumBuild.stdout + "\n" + enumBuild.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{enumOut.toUri().toURL()}, getClass().getClassLoader())) {
            Object okPort = invokeFn(loader, "oracle.untrusted.ac5.enumshadow.applyPort$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(8443));
            assertEquals("PORT:8443", unwrapOkOrFail(okPort));

            Object errZero = invokeFn(loader, "oracle.untrusted.ac5.enumshadow.applyPort$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(0));
            Object errVal = unwrapErrOrFail(errZero);
            assertNotEquals(ValidationError.class, errVal.getClass(),
                "Shadowed ValidationError must NOT use built-in yame.runtime.ValidationError");
            assertTrue(errVal.getClass().getName().startsWith("oracle.untrusted.ac5.enumshadow.ValidationError"),
                "Expected module-local enum ValidationError, got: " + errVal.getClass().getName());

            assertEquals("ERR:ZERO", invokeFn(loader, "oracle.untrusted.ac5.enumshadow.describeResult$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(0)));
            assertEquals("ERR:NEG:-5", invokeFn(loader, "oracle.untrusted.ac5.enumshadow.describeResult$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(-5)));
            assertEquals("OK:12", invokeFn(loader, "oracle.untrusted.ac5.enumshadow.describeResult$Fn",
                new Class<?>[]{UntrustedValue.class}, UntrustedValue.of(12)));
        }

        // 2. Module-local record ValidationError + arbitrary user fn validate(...)
        String recordShadowSrc = """
            package oracle.untrusted.ac5.recshadow;

            public record ValidationError(reason: String, severity: Int);

            public fn validate(raw: String) -> Result<Validated<String>, ValidationError> effects() {
                if (raw.isEmpty()) {
                    return Err(ValidationError("empty", 9));
                }
                return Ok(Validated(raw));
            }

            public fn runCheck(raw: String) -> Result<String, ValidationError> effects() {
                val ok = validate(raw)?;
                return Ok(ok.value);
            }

            public fn readCustomError(e: ValidationError) -> String effects() {
                return e.reason + "#" + e.severity.toString();
            }
            """;

        Path recFile = writeFile("Ac5RecordShadow.yame", recordShadowSrc);
        Path recOut = tempDir.resolve("ac5-rec-out");
        CliRun recBuild = runCli("build", "--format=json", "--target=java25", "--out=" + recOut, recFile.toString());
        assertEquals(ExitCode.SUCCESS, recBuild.exitCode,
            "Shadowing record ValidationError + fn validate must build cleanly: " + recBuild.stdout + "\n" + recBuild.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{recOut.toUri().toURL()}, getClass().getClassLoader())) {
            Object okRes = invokeFn(loader, "oracle.untrusted.ac5.recshadow.runCheck$Fn",
                new Class<?>[]{String.class}, "valid-data");
            assertEquals("valid-data", unwrapOkOrFail(okRes));

            Object errRes = invokeFn(loader, "oracle.untrusted.ac5.recshadow.runCheck$Fn",
                new Class<?>[]{String.class}, "");
            Object customErr = unwrapErrOrFail(errRes);
            Class<?> customCls = loader.loadClass("oracle.untrusted.ac5.recshadow.ValidationError");
            assertInstanceOf(customCls, customErr,
                "Module-local record ValidationError must shadow built-in yame.runtime.ValidationError");
            assertEquals("empty", customCls.getMethod("reason").invoke(customErr));
            assertEquals(9, customCls.getMethod("severity").invoke(customErr));
            assertEquals("empty#9", invokeFn(loader, "oracle.untrusted.ac5.recshadow.readCustomError$Fn",
                new Class<?>[]{customCls}, customErr));
        }

        // 3. Negative shadowing isolation checks: built-in ValidationError fields must not leak into shadowed record
        String shadowFieldLeak = """
            package oracle.untrusted.ac5.badleak;
            public record ValidationError(reason: String, severity: Int);
            public fn bad(e: ValidationError) -> String effects() {
                return e.code;
            }
            """;
        assertCheckInvalidWithDiagnostic(writeFile("ac5_shadow_field_leak.yame", shadowFieldLeak), "YAME-TYPE-025");

        String shadowCtorMismatch = """
            package oracle.untrusted.ac5.badctor;
            public enum ValidationError { OnlyOne() }
            public fn bad() -> ValidationError effects() {
                return ValidationError("CODE", "msg");
            }
            """;
        CliRun shadowCtorRes = runCli("check", "--format=json",
            writeFile("ac5_shadow_ctor.yame", shadowCtorMismatch).toString());
        assertEquals(ExitCode.INVALID, shadowCtorRes.exitCode,
            "Shadowed enum ValidationError must prevent falling back to built-in ValidationError(String, String): "
                + shadowCtorRes.stdout);
    }

    // =========================================================================
    // [AC-6] IFC-TYPE-NEG-01: YAME-IFC-PC-001, YAME-SCHEMA-001,
    //        YAME-TYPE-025, YAME-TYPE-014, YAME-TYPE-002
    // =========================================================================

    @Test
    @DisplayName("[AC-6] Reject tainted branching (YAME-IFC-PC-001), @derive/@boundary_schema Untrusted/Validated fields (YAME-SCHEMA-001), unknown members (YAME-TYPE-025), and invalid arity/types (YAME-TYPE-014/002)")
    void ac6_negativeIfcPcGuardSchemaAndTypeDiagnostics() throws Exception {
        // 1. YAME-IFC-PC-001: Privileged effects under Untrusted.raw / .raw() / Validated(raw.raw()) / Validated<Untrusted<Bool>>
        List<String> ifcPcViolations = List.of(
            // raw.raw field
            """
            package oracle.untrusted.ac6.pc1;
            public fn writeIt() -> Int effects(FsWrite) { return 1; }
            public fn bad(raw: Untrusted<Bool>) -> Int effects(FsWrite) {
                if (raw.raw) { return writeIt(); } else { return 0; }
            }
            """,
            // raw.raw() method
            """
            package oracle.untrusted.ac6.pc2;
            public fn chargeIt() -> Int effects(PaymentWrite) { return 1; }
            public fn bad(raw: Untrusted<Bool>) -> Int effects(PaymentWrite) {
                if (raw.raw()) { return chargeIt(); } else { return 0; }
            }
            """,
            // String raw.raw() comparison
            """
            package oracle.untrusted.ac6.pc3;
            public fn writeIt() -> Int effects(FsWrite) { return 1; }
            public fn bad(raw: Untrusted<String>) -> Int effects(FsWrite) {
                if (raw.raw() == "go") { return writeIt(); } else { return 0; }
            }
            """,
            // Validated(raw.raw()) laundering attempt
            """
            package oracle.untrusted.ac6.pc4;
            public fn writeIt() -> Int effects(FsWrite) { return 1; }
            public fn bad(raw: Untrusted<Bool>) -> Int effects(FsWrite) {
                val v = Validated(raw.raw());
                if (v) { return writeIt(); } else { return 0; }
            }
            """,
            // Validated.of(raw.raw()) laundering attempt
            """
            package oracle.untrusted.ac6.pc5;
            public fn chargeIt() -> Int effects(PaymentWrite) { return 1; }
            public fn bad(raw: Untrusted<Bool>) -> Int effects(PaymentWrite) {
                val v = Validated.of(raw.raw());
                if (v) { return chargeIt(); } else { return 0; }
            }
            """,
            // Validated(raw.raw).value() laundering attempt
            """
            package oracle.untrusted.ac6.pc6;
            public fn writeIt() -> Int effects(FsWrite) { return 1; }
            public fn bad(raw: Untrusted<Bool>) -> Int effects(FsWrite) {
                val v = Validated(raw.raw);
                if (v.value()) { return writeIt(); } else { return 0; }
            }
            """,
            // Validated<Untrusted<Bool>> parameter (.value())
            """
            package oracle.untrusted.ac6.pc7;
            public fn chargeIt() -> Int effects(PaymentWrite) { return 1; }
            public fn bad(v: Validated<Untrusted<Bool>>) -> Int effects(PaymentWrite) {
                if (v.value()) { return chargeIt(); } else { return 0; }
            }
            """,
            // Validated<Untrusted<Bool>> parameter (.value.raw)
            """
            package oracle.untrusted.ac6.pc8;
            public fn chargeIt() -> Int effects(PaymentWrite) { return 1; }
            public fn bad(v: Validated<Untrusted<Bool>>) -> Int effects(PaymentWrite) {
                if (v.value.raw) { return chargeIt(); } else { return 0; }
            }
            """,
            // Validated<Untrusted<Bool>> returned via Result and unwrapped via ?
            """
            package oracle.untrusted.ac6.pc9;
            public fn chargeIt() -> Int effects(PaymentWrite) { return 1; }
            public fn fakeValidate(raw: Untrusted<Bool>) -> Result<Validated<Untrusted<Bool>>, ValidationError> effects() {
                return Ok(Validated(raw));
            }
            public fn bad(raw: Untrusted<Bool>) -> Result<Int, ValidationError> effects(PaymentWrite) {
                val v = fakeValidate(raw)?;
                if (v.value().raw()) { return Ok(chargeIt()); } else { return Ok(0); }
            }
            """,
            // Destructuring case Untrusted(flag) must propagate UNTRUSTED taint
            """
            package oracle.untrusted.ac6.pc10;
            public fn writeIt() -> Int effects(FsWrite) { return 1; }
            public fn bad(raw: Untrusted<Bool>) -> Int effects(FsWrite) {
                return match (raw) {
                    case Untrusted(flag) => {
                        if (flag) { writeIt() } else { 0 }
                    }
                };
            }
            """,
            // Record parameter with Untrusted field
            """
            package oracle.untrusted.ac6.pc11;
            public record Req(flag: Untrusted<Bool>, safeFlag: Bool);
            public fn writeIt() -> Int effects(FsWrite) { return 1; }
            public fn bad(req: Req) -> Int effects(FsWrite) {
                if (req.flag.raw) { return writeIt(); } else { return 0; }
            }
            """
        );
        for (int i = 0; i < ifcPcViolations.size(); i++) {
            assertCheckInvalidWithDiagnostic(
                writeFile("ac6_ifc_pc_" + i + ".yame", ifcPcViolations.get(i)),
                "YAME-IFC-PC-001"
            );
        }

        // 2. YAME-SCHEMA-001: @derive(JsonCodec) and @boundary_schema rejecting Untrusted<T> and Validated<T>
        List<String> schemaViolations = List.of(
            """
            package oracle.untrusted.ac6.sch1;
            @derive(JsonCodec)
            public record BadUntrusted(raw: Untrusted<String>);
            """,
            """
            package oracle.untrusted.ac6.sch2;
            @derive(JsonCodec)
            public record BadValidated(clean: Validated<Int>);
            """,
            """
            package oracle.untrusted.ac6.sch3;
            @boundary_schema
            public record BadBoundaryUntrusted(raw: Untrusted<String>);
            """,
            """
            package oracle.untrusted.ac6.sch4;
            @boundary_schema
            public record BadBoundaryValidated(clean: Validated<String>);
            """,
            """
            package oracle.untrusted.ac6.sch5;
            @derive(JsonCodec)
            public enum BadEnumUntrusted {
                Payload(raw: Untrusted<String>),
                Empty()
            }
            """,
            """
            package oracle.untrusted.ac6.sch6;
            @boundary_schema
            public enum BadEnumValidated {
                Payload(clean: Validated<Int>),
                Empty()
            }
            """
        );
        for (int i = 0; i < schemaViolations.size(); i++) {
            assertCheckInvalidWithDiagnostic(
                writeFile("ac6_schema_" + i + ".yame", schemaViolations.get(i)),
                "YAME-SCHEMA-001"
            );
        }

        // 3. YAME-TYPE-025: unknown field or method on Untrusted<T>, Validated<T>, and built-in ValidationError
        List<String> unknownMemberCases = List.of(
            "package oracle.untrusted.ac6.m1;\npublic fn f(u: Untrusted<String>) -> String effects() { return u.unknownField; }\n",
            "package oracle.untrusted.ac6.m2;\npublic fn f(u: Untrusted<String>) -> String effects() { return u.unknownMethod(); }\n",
            "package oracle.untrusted.ac6.m3;\npublic fn f(u: Untrusted<String>) -> String effects() { return u.value; }\n",
            "package oracle.untrusted.ac6.m4;\npublic fn f(u: Untrusted<String>) -> String effects() { return u.get(); }\n",
            "package oracle.untrusted.ac6.m5;\npublic fn f(v: Validated<String>) -> String effects() { return v.unknownField; }\n",
            "package oracle.untrusted.ac6.m6;\npublic fn f(v: Validated<String>) -> String effects() { return v.unknownMethod(); }\n",
            "package oracle.untrusted.ac6.m7;\npublic fn f(v: Validated<String>) -> String effects() { return v.raw; }\n",
            "package oracle.untrusted.ac6.m8;\npublic fn f(v: Validated<String>) -> String effects() { return v.raw(); }\n",
            "package oracle.untrusted.ac6.m9;\npublic fn f(e: ValidationError) -> String effects() { return e.unknownField; }\n",
            "package oracle.untrusted.ac6.m10;\npublic fn f(e: ValidationError) -> String effects() { return e.unknownMethod(); }\n"
        );
        for (int i = 0; i < unknownMemberCases.size(); i++) {
            assertCheckInvalidWithDiagnostic(
                writeFile("ac6_member_" + i + ".yame", unknownMemberCases.get(i)),
                "YAME-TYPE-025"
            );
        }

        // 4. YAME-TYPE-014: invalid type argument count & invalid constructor arity
        List<String> arityCases = List.of(
            "package oracle.untrusted.ac6.a1;\npublic fn f(u: Untrusted<Int, String>) -> Int effects() { return 0; }\n",
            "package oracle.untrusted.ac6.a2;\npublic fn f(v: Validated<Int, String>) -> Int effects() { return 0; }\n",
            "package oracle.untrusted.ac6.a3;\npublic fn f(u: Untrusted) -> Int effects() { return 0; }\n",
            "package oracle.untrusted.ac6.a4;\npublic fn f(v: Validated) -> Int effects() { return 0; }\n",
            "package oracle.untrusted.ac6.a5;\npublic fn f() -> Untrusted<String> effects() { return Untrusted(); }\n",
            "package oracle.untrusted.ac6.a6;\npublic fn f() -> Untrusted<String> effects() { return Untrusted(\"a\", \"b\"); }\n",
            "package oracle.untrusted.ac6.a7;\npublic fn f() -> Untrusted<String> effects() { return Untrusted.of(); }\n",
            "package oracle.untrusted.ac6.a8;\npublic fn f() -> Untrusted<String> effects() { return Untrusted.of(\"a\", \"b\"); }\n",
            "package oracle.untrusted.ac6.a9;\npublic fn f() -> Validated<String> effects() { return Validated(); }\n",
            "package oracle.untrusted.ac6.a10;\npublic fn f() -> Validated<String> effects() { return Validated(\"a\", \"b\"); }\n",
            "package oracle.untrusted.ac6.a11;\npublic fn f() -> Validated<String> effects() { return Validated.of(); }\n",
            "package oracle.untrusted.ac6.a12;\npublic fn f() -> Validated<String> effects() { return Validated.of(\"a\", \"b\"); }\n",
            "package oracle.untrusted.ac6.a13;\npublic fn f() -> ValidationError effects() { return ValidationError(\"only_one\"); }\n",
            "package oracle.untrusted.ac6.a14;\npublic fn f() -> ValidationError effects() { return ValidationError(); }\n",
            "package oracle.untrusted.ac6.a15;\npublic fn f() -> ValidationError effects() { return ValidationError(\"a\", \"b\", \"c\"); }\n"
        );
        for (int i = 0; i < arityCases.size(); i++) {
            assertCheckInvalidWithDiagnostic(
                writeFile("ac6_arity_" + i + ".yame", arityCases.get(i)),
                "YAME-TYPE-014"
            );
        }

        // 5. YAME-TYPE-002: non-String argument to built-in ValidationError(code, message)
        List<String> typeMismatchCases = List.of(
            "package oracle.untrusted.ac6.t1;\npublic fn f() -> ValidationError effects() { return ValidationError(123, \"msg\"); }\n",
            "package oracle.untrusted.ac6.t2;\npublic fn f() -> ValidationError effects() { return ValidationError(\"CODE\", 456); }\n"
        );
        for (int i = 0; i < typeMismatchCases.size(); i++) {
            assertCheckInvalidWithDiagnostic(
                writeFile("ac6_type_" + i + ".yame", typeMismatchCases.get(i)),
                "YAME-TYPE-002"
            );
        }
    }

    // =========================================================================
    // [AC-7] VALHALLA-TARGET-01: --target=valhalla emits V72 + preview minor
    //        65535 without compiler errors (do NOT execute V72 on host JDK 25)
    // =========================================================================

    @Test
    @DisplayName("[AC-7] Compile with --target=valhalla and verify major version 72 (V72) and preview minor 65535 on generated classfiles (JDK 28 EA execution NOT RUN locally)")
    void ac7_valhallaTargetEmitsMajor72PreviewClassfiles() throws Exception {
        String source = """
            package oracle.untrusted.ac7;

            public record AuditEnvelope(raw: Untrusted<String>, verified: Validated<Int>, error: ValidationError);

            public enum GateDecision {
                Approved(flag: Validated<Bool>),
                Rejected(reason: ValidationError)
            }

            public fn validateNonEmpty(raw: Untrusted<String>) -> Result<Validated<String>, ValidationError> effects() {
                val trimmed = raw.raw().trim();
                if (trimmed.isEmpty()) {
                    return Err(ValidationError("EMPTY", "blank input"));
                }
                return Ok(Validated(trimmed));
            }

            public fn handleDecision(decision: GateDecision) -> String effects() {
                return match (decision) {
                    case Approved(Validated(flag)) => { if (flag) { "ALLOW" } else { "DENY" } },
                    case Rejected(ValidationError(code, msg)) => { code + ":" + msg }
                };
            }

            public fn inspectEnvelope(env: AuditEnvelope) -> String effects() {
                return env.error.code() + ":" + env.verified.value.toString();
            }
            """;

        Path yameFile = writeFile("Ac7Valhalla.yame", source);
        Path valhallaOut = tempDir.resolve("ac7-valhalla-out");
        CliRun valhallaBuild = runYamecSubprocess(
            Map.of("YAME_SKIP_JDK_CHECK", "true"),
            Set.of("YAME_RUNTIME_CLASS_VERSION"),
            "build", "--format=json", "--target=valhalla", "--out=" + valhallaOut, yameFile.toString()
        );
        assertEquals(ExitCode.SUCCESS, valhallaBuild.exitCode,
            "Valhalla build must succeed without compiler errors: " + valhallaBuild.stdout + "\n" + valhallaBuild.stderr);

        List<Path> outputFiles = extractOutputPaths(parseJsonObject(valhallaBuild.stdout));
        assertFalse(outputFiles.isEmpty(), "Valhalla build must emit .class output_files");

        boolean sawAuditEnvelope = false;
        boolean sawGateDecision = false;
        boolean sawGateDecisionVariant = false;
        boolean sawFnHelper = false;
        for (Path cf : outputFiles) {
            String fileName = cf.getFileName().toString();
            assertTrue(fileName.endsWith(".class"), "Expected .class output file: " + cf);
            ClassHeader hdr = parseClassHeader(Files.readAllBytes(cf));
            assertEquals(VALHALLA_MAJOR, hdr.majorVersion(),
                "Valhalla classfile must emit major version 72 (V72): " + fileName);

            if (fileName.endsWith("$Fn.class")) {
                sawFnHelper = true;
                assertEquals(0, hdr.minorVersion(),
                    "Helper $Fn class must emit minor version 0: " + fileName);
            }
            if (fileName.equals("AuditEnvelope.class")) {
                sawAuditEnvelope = true;
                assertEquals(PREVIEW_MINOR, hdr.minorVersion(),
                    "Valhalla record AuditEnvelope must emit preview minor version 65535: " + fileName);
                assertEquals(0, hdr.accessFlags() & ACC_IDENTITY,
                    "Valhalla record AuditEnvelope must omit ACC_IDENTITY: " + fileName);
            }
            if (fileName.equals("GateDecision.class") || fileName.startsWith("GateDecision$")) {
                if (fileName.equals("GateDecision.class")) {
                    sawGateDecision = true;
                } else {
                    sawGateDecisionVariant = true;
                }
                assertEquals(PREVIEW_MINOR, hdr.minorVersion(),
                    "Valhalla enum/variant must emit preview minor version 65535: " + fileName);
                assertEquals(0, hdr.accessFlags() & ACC_IDENTITY,
                    "Valhalla enum/variant must omit ACC_IDENTITY: " + fileName);
            }
        }
        assertTrue(sawFnHelper, "Expected *$Fn.class helper in Valhalla build outputs");
        assertTrue(sawAuditEnvelope, "Expected AuditEnvelope.class in Valhalla build outputs");
        assertTrue(sawGateDecision, "Expected GateDecision.class in Valhalla build outputs");
        assertTrue(sawGateDecisionVariant, "Expected GateDecision$*.class variants in Valhalla build outputs");

        // Also confirm --target=valhalla-compat emits major 69, minor 0 with ACC_IDENTITY cleanly
        Path compatOut = tempDir.resolve("ac7-compat-out");
        CliRun compatBuild = runCli("build", "--format=json", "--target=valhalla-compat", "--out=" + compatOut, yameFile.toString());
        assertEquals(ExitCode.SUCCESS, compatBuild.exitCode,
            "valhalla-compat build must succeed cleanly: " + compatBuild.stdout + "\n" + compatBuild.stderr);
        for (Path cf : extractOutputPaths(parseJsonObject(compatBuild.stdout))) {
            if (cf.getFileName().toString().equals("AuditEnvelope.class")) {
                ClassHeader hdr = parseClassHeader(Files.readAllBytes(cf));
                assertEquals(JAVA_25_MAJOR, hdr.majorVersion(), "valhalla-compat must emit major 69");
                assertEquals(0, hdr.minorVersion(), "valhalla-compat must emit minor 0");
                assertNotEquals(0, hdr.accessFlags() & ACC_IDENTITY, "valhalla-compat must set ACC_IDENTITY");
            }
        }
    }

    // =========================================================================
    // Helper utilities (public CLI / black-box inspection only)
    // =========================================================================

    private Path writeFile(String name, String content) throws IOException {
        Path p = tempDir.resolve(name);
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
            "Expected diagnostic " + expectedDiagId + " in output for " + file.getFileName() + ":\n" + run.stdout);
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
