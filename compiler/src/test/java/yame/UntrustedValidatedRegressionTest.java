package yame;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yame.cli.ExitCode;
import yame.cli.Main;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for P0/P1 findings in TypeChecker, IfcPcChecker, and Java25CodeGenerator around
 * Untrusted<T>, Validated<T>, and built-in/shadowed ValidationError.
 */
class UntrustedValidatedRegressionTest {

    @TempDir
    Path tempDir;

    private record CliResult(int exitCode, String stdout, String stderr) {}

    private CliResult runCheck(Path target) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"check", "--format=json", "--diagnostic-detail=agent", target.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        return new CliResult(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private CliResult runBuildJava25(Path target, Path outDir) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(
            new String[]{"build", "--format=json", "--target=java25", "--out=" + outDir, target.toString()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        return new CliResult(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Object invokeFn(URLClassLoader loader, String className, Class<?>[] paramTypes, Object... args) throws Exception {
        Class<?> clazz = Class.forName(className, true, loader);
        Method invoke = clazz.getMethod("invoke", paramTypes);
        return invoke.invoke(null, args);
    }

    // =========================================================================
    // 1. [P0] IFC laundering bypass via toResult and refine
    // =========================================================================

    @Test
    void toResultCannotLaunderUntrustedValidatedViaPropagate() throws Exception {
        Path file = tempDir.resolve("to_result_launder_try.yame");
        Files.writeString(file, """
            package test.regression.p0.toresult1;

            public fn writeIt() -> Int effects(FsWrite) { return 1; }

            public fn bad(raw: Untrusted<Bool>) -> Result<Int, ValidationError> effects(FsWrite) {
                val res = toResult(Some(Validated(raw.raw)), ValidationError("E", "m"));
                val v = res?;
                if (v) {
                    return Ok(writeIt());
                } else {
                    return Ok(0);
                }
            }
            """, StandardCharsets.UTF_8);

        CliResult res = runCheck(file);
        assertEquals(ExitCode.INVALID, res.exitCode, "toResult laundering via ? must fail: " + res.stdout);
        assertTrue(res.stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + res.stdout);
    }

    @Test
    void toResultCannotLaunderUntrustedValidatedViaMatch() throws Exception {
        Path file = tempDir.resolve("to_result_launder_match.yame");
        Files.writeString(file, """
            package test.regression.p0.toresult2;

            public fn chargeIt() -> Int effects(PaymentWrite) { return 1; }

            public fn bad(raw: Untrusted<Bool>) -> Result<Int, ValidationError> effects(PaymentWrite) {
                val res = toResult(Some(Validated.of(raw.raw())), ValidationError("E", "m"));
                return match (res) {
                    case Ok(v) => {
                        if (v.value()) { Ok(chargeIt()) } else { Ok(0) }
                    },
                    case Err(e) => { Err(e) }
                };
            }
            """, StandardCharsets.UTF_8);

        CliResult res = runCheck(file);
        assertEquals(ExitCode.INVALID, res.exitCode, "toResult laundering via match must fail: " + res.stdout);
        assertTrue(res.stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + res.stdout);
    }

    @Test
    void refineCannotLaunderUntrustedValidated() throws Exception {
        Path file = tempDir.resolve("refine_launder.yame");
        Files.writeString(file, """
            package test.regression.p0.refine;

            public fn writeIt() -> Int effects(FsWrite) { return 1; }

            public fn bad(raw: Untrusted<Bool>) -> Result<Int, RefinementError> effects(FsWrite) {
                val v = refine::<Validated<Bool>>(Validated(raw.raw))?;
                if (v) {
                    return Ok(writeIt());
                } else {
                    return Ok(0);
                }
            }
            """, StandardCharsets.UTF_8);

        CliResult res = runCheck(file);
        assertEquals(ExitCode.INVALID, res.exitCode, "refine laundering must fail: " + res.stdout);
        assertTrue(res.stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + res.stdout);
    }

    @Test
    void toResultPreservesCleanValidatedSuccessFromValidator() throws Exception {
        Path file = tempDir.resolve("to_result_clean.yame");
        Files.writeString(file, """
            package test.regression.p0.toresultclean;

            public fn writeIt() -> Int effects(FsWrite) { return 1; }

            public fn validateFlag(raw: Untrusted<Bool>) -> Result<Validated<Bool>, ValidationError> effects() {
                if (raw.raw) {
                    return Ok(Validated(true));
                } else {
                    return Ok(Validated(false));
                }
            }

            public fn ok(raw: Untrusted<Bool>) -> Result<Int, ValidationError> effects(FsWrite) {
                val verified = validateFlag(raw)?;
                val v = toResult(Some(verified), ValidationError("E", "m"))?;
                if (v) {
                    return Ok(writeIt());
                } else {
                    return Ok(0);
                }
            }
            """, StandardCharsets.UTF_8);

        CliResult res = runCheck(file);
        assertEquals(ExitCode.SUCCESS, res.exitCode, "toResult on already-validated value must pass: " + res.stdout);
    }

    // =========================================================================
    // 2. [P0] Cross-module ValidationError shadowing isolation in IfcPcChecker
    // =========================================================================

    @Test
    void foreignUnimportedRecordValidationErrorDoesNotLeakIntoBuiltinModule() throws Exception {
        Path pkgDir = tempDir.resolve("cross_mod_builtin_err");
        Files.createDirectories(pkgDir);

        Files.writeString(pkgDir.resolve("ModA.yame"), """
            package test.regression.moda;

            public record ValidationError(rawSecret: Untrusted<String>, severity: Int);

            public fn makeModAErr(u: Untrusted<String>) -> ValidationError effects() {
                return ValidationError(u, 1);
            }
            """, StandardCharsets.UTF_8);

        Files.writeString(pkgDir.resolve("ModB.yame"), """
            package test.regression.modb;

            public fn writeIt(s: String) -> String effects(FsWrite) {
                return s;
            }

            public fn useBuiltinErr(code: String, msg: String) -> String effects(FsWrite) {
                val err: ValidationError = ValidationError(code, msg);
                if (err.code == "RETRY") {
                    return writeIt(err.message());
                } else {
                    return match (err) {
                        case ValidationError(c, m) => {
                            if (c == "FALLBACK") { writeIt(m) } else { m }
                        }
                    };
                }
            }
            """, StandardCharsets.UTF_8);

        CliResult res = runCheck(pkgDir);
        assertEquals(ExitCode.SUCCESS, res.exitCode,
            "Foreign unimported record ValidationError(Untrusted<String>, Int) must not leak into ModB built-in ValidationError: " + res.stdout);
    }

    @Test
    void foreignUnimportedEnumValidationErrorDoesNotShadowBuiltinModule() throws Exception {
        Path pkgDir = tempDir.resolve("cross_mod_enum_err");
        Files.createDirectories(pkgDir);

        Files.writeString(pkgDir.resolve("ModA.yame"), """
            package test.regression.enuma;

            public enum ValidationError {
                CustomFail(raw: Untrusted<String>)
            }
            """, StandardCharsets.UTF_8);

        Files.writeString(pkgDir.resolve("ModB.yame"), """
            package test.regression.enumb;

            public fn validateText(raw: Untrusted<String>) -> Result<Validated<String>, ValidationError> effects() {
                if (raw.raw.isEmpty()) {
                    return Err(ValidationError("EMPTY", "blank"));
                }
                return Ok(Validated(raw.raw));
            }

            public fn writeIt(s: String) -> String effects(FsWrite) { return s; }

            public fn run(raw: Untrusted<String>) -> Result<String, ValidationError> effects(FsWrite) {
                val clean = validateText(raw)?;
                if (clean.value == "go") {
                    return Ok(writeIt(clean.value()));
                } else {
                    return Ok("skip");
                }
            }
            """, StandardCharsets.UTF_8);

        CliResult res = runCheck(pkgDir);
        assertEquals(ExitCode.SUCCESS, res.exitCode,
            "Foreign unimported enum ValidationError must not break ModB built-in ValidationError: " + res.stdout);
    }

    // =========================================================================
    // 3. [P1] EnumDecl containing Untrusted<T> in containsUntrustedType & treeFromType
    // =========================================================================

    @Test
    void validatedEnumContainingUntrustedFieldIsRejectedByPcGuard() throws Exception {
        Path file = tempDir.resolve("validated_enum_untrusted.yame");
        Files.writeString(file, """
            package test.regression.p1.enum1;

            public enum RawChoice {
                Raw(flag: Untrusted<Bool>),
                Safe()
            }

            public fn writeIt() -> Int effects(FsWrite) { return 1; }

            public fn fakeValidate(c: RawChoice) -> Result<Validated<RawChoice>, ValidationError> effects() {
                return Ok(Validated(c));
            }

            public fn bad(c: RawChoice) -> Result<Int, ValidationError> effects(FsWrite) {
                val v = fakeValidate(c)?;
                return match (v.value) {
                    case Raw(flag) => {
                        if (flag.raw) { Ok(writeIt()) } else { Ok(0) }
                    },
                    case Safe() => { Ok(writeIt()) }
                };
            }
            """, StandardCharsets.UTF_8);

        CliResult res = runCheck(file);
        assertEquals(ExitCode.INVALID, res.exitCode,
            "Validated<RawChoice> containing Untrusted<Bool> must be rejected with YAME-IFC-PC-001: " + res.stdout);
        assertTrue(res.stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + res.stdout);
    }

    @Test
    void validatedGenericEnumContainingUntrustedFieldIsRejectedByPcGuard() throws Exception {
        Path file = tempDir.resolve("validated_generic_enum_untrusted.yame");
        Files.writeString(file, """
            package test.regression.p1.enum2;

            public enum GenericChoice<T> {
                Raw(flag: Untrusted<Bool>),
                Carry(v: Int)
            }

            public fn writeIt() -> Int effects(FsWrite) { return 1; }

            public fn bad(v: Validated<GenericChoice<Int>>) -> Int effects(FsWrite) {
                return match (v.value) {
                    case Raw(flag) => { if (flag.raw) { writeIt() } else { 0 } },
                    case Carry(n) => { if (n > 0) { writeIt() } else { 0 } }
                };
            }
            """, StandardCharsets.UTF_8);

        CliResult res = runCheck(file);
        assertEquals(ExitCode.INVALID, res.exitCode,
            "Validated<GenericChoice<Int>> with concrete Untrusted variant must trigger YAME-IFC-PC-001: " + res.stdout);
        assertTrue(res.stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + res.stdout);

        // Also test type-parameter-substituted generic enum via TypeChecker + IfcPcChecker directly
        String paramEnumSrc = """
            package test.regression.p1.enum2b;

            public enum BoxedChoice<T> {
                Wrap(v: T),
                Empty()
            }

            public fn writeIt() -> Int effects(FsWrite) { return 1; }

            public fn bad(v: Validated<BoxedChoice<Untrusted<Bool>>>) -> Int effects(FsWrite) {
                return match (v.value) {
                    case Wrap(flag) => { if (flag.raw) { writeIt() } else { 0 } },
                    case Empty() => { writeIt() }
                };
            }
            """;
        var lexer = new yame.parser.Lexer(paramEnumSrc, "BoxedChoice.yame");
        var parser = new yame.parser.Parser(lexer, "BoxedChoice.yame");
        var unit = parser.parse();
        assertTrue(parser.getDiagnostics().isEmpty(), "Parser diagnostics: " + parser.getDiagnostics());
        var tc = new yame.typechecker.TypeChecker();
        tc.check(unit);
        assertTrue(
            tc.getDiagnostics().stream().anyMatch(d -> "YAME-IFC-PC-001".equals(d.id())),
            "Expected YAME-IFC-PC-001 for Validated<BoxedChoice<Untrusted<Bool>>>: " + tc.getDiagnostics()
        );
    }

    @Test
    void enumParamPreservesCleanSafeVariantWhileTaintingUntrustedVariant() throws Exception {
        Path file = tempDir.resolve("enum_param_clean_safe_variant.yame");
        Files.writeString(file, """
            package test.regression.p1.enum3;

            public enum MixedChoice {
                Raw(flag: Untrusted<Bool>),
                Safe(ok: Bool)
            }

            public fn writeIt() -> Int effects(FsWrite) { return 1; }

            public fn safeOnly(c: MixedChoice) -> Int effects(FsWrite) {
                return match (c) {
                    case Safe(ok) => { if (ok) { writeIt() } else { 0 } },
                    case Raw(_) => { 0 }
                };
            }
            """, StandardCharsets.UTF_8);

        CliResult res = runCheck(file);
        assertEquals(ExitCode.SUCCESS, res.exitCode,
            "Branching on clean Safe variant of enum param should still pass: " + res.stdout);
    }

    @Test
    void enumParamEqualityWithUntrustedVariantTriggersPcGuard() throws Exception {
        Path file = tempDir.resolve("enum_param_eq_untrusted.yame");
        Files.writeString(file, """
            package test.regression.p1.enum4;

            public enum MixedChoice {
                Raw(flag: Untrusted<Bool>),
                Safe(ok: Bool)
            }

            public fn writeIt() -> Int effects(FsWrite) { return 1; }

            public fn bad(c: MixedChoice) -> Int effects(FsWrite) {
                if (c == MixedChoice.Safe(true)) {
                    return writeIt();
                } else {
                    return 0;
                }
            }
            """, StandardCharsets.UTF_8);

        CliResult res = runCheck(file);
        assertEquals(ExitCode.INVALID, res.exitCode,
            "Whole-value comparison on enum param with Untrusted variant must trigger YAME-IFC-PC-001: " + res.stdout);
        assertTrue(res.stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + res.stdout);
    }

    // =========================================================================
    // 4. [P1] TypeChecker cross-module & enum-shadowed ValidationError field access
    // =========================================================================

    @Test
    void crossModuleForeignRecordValidationErrorRejectsBuiltinCodeFieldAndMethod() throws Exception {
        Path pkgDirField = tempDir.resolve("cross_mod_field_gap");
        Files.createDirectories(pkgDirField);

        Files.writeString(pkgDirField.resolve("ModA.yame"), """
            package test.regression.tca;

            public record ValidationError(reason: String, severity: Int);

            public fn makeForeignErr() -> ValidationError effects() {
                return ValidationError("bad", 3);
            }
            """, StandardCharsets.UTF_8);

        Files.writeString(pkgDirField.resolve("ModB.yame"), """
            package test.regression.tcb;
            import test.regression.tca.makeForeignErr;

            public fn badField() -> String effects() {
                val e = makeForeignErr();
                return e.code;
            }
            """, StandardCharsets.UTF_8);

        CliResult fieldRes = runCheck(pkgDirField);
        assertEquals(ExitCode.INVALID, fieldRes.exitCode,
            "Accessing .code on foreign ModA ValidationError must fail: " + fieldRes.stdout);
        assertTrue(fieldRes.stdout.contains("YAME-TYPE-025"),
            "Expected YAME-TYPE-025 for foreign ValidationError.code: " + fieldRes.stdout);

        Path pkgDirMethod = tempDir.resolve("cross_mod_method_gap");
        Files.createDirectories(pkgDirMethod);
        Files.writeString(pkgDirMethod.resolve("ModA.yame"), Files.readString(pkgDirField.resolve("ModA.yame")));
        Files.writeString(pkgDirMethod.resolve("ModB.yame"), """
            package test.regression.tcb;
            import test.regression.tca.makeForeignErr;

            public fn badMethod() -> String effects() {
                val e = makeForeignErr();
                return e.code();
            }
            """, StandardCharsets.UTF_8);

        CliResult methodRes = runCheck(pkgDirMethod);
        assertEquals(ExitCode.INVALID, methodRes.exitCode,
            "Calling .code() on foreign ModA ValidationError must fail: " + methodRes.stdout);
        assertTrue(methodRes.stdout.contains("YAME-TYPE-025"),
            "Expected YAME-TYPE-025 for foreign ValidationError.code(): " + methodRes.stdout);
    }

    @Test
    void enumShadowedValidationErrorRejectsBuiltinCodeFieldAndMethod() throws Exception {
        Path fieldFile = tempDir.resolve("enum_shadow_field.yame");
        Files.writeString(fieldFile, """
            package test.regression.p1.enumfield;

            public enum ValidationError {
                OnlyOne()
            }

            public fn bad(e: ValidationError) -> String effects() {
                return e.code;
            }
            """, StandardCharsets.UTF_8);

        CliResult fieldRes = runCheck(fieldFile);
        assertEquals(ExitCode.INVALID, fieldRes.exitCode,
            "Accessing .code on enum-shadowed ValidationError must fail: " + fieldRes.stdout);
        assertTrue(fieldRes.stdout.contains("YAME-TYPE-025"),
            "Expected YAME-TYPE-025 for enum ValidationError.code: " + fieldRes.stdout);

        Path methodFile = tempDir.resolve("enum_shadow_method.yame");
        Files.writeString(methodFile, """
            package test.regression.p1.enummethod;

            public enum ValidationError {
                OnlyOne()
            }

            public fn bad(e: ValidationError) -> String effects() {
                return e.code();
            }
            """, StandardCharsets.UTF_8);

        CliResult methodRes = runCheck(methodFile);
        assertEquals(ExitCode.INVALID, methodRes.exitCode,
            "Calling .code() on enum-shadowed ValidationError must fail: " + methodRes.stdout);
        assertTrue(methodRes.stdout.contains("YAME-TYPE-025"),
            "Expected YAME-TYPE-025 for enum ValidationError.code(): " + methodRes.stdout);
    }

    // =========================================================================
    // 5. [P1] Cross-module ValidationError identity across TypeChecker, IfcPcChecker, Java25CodeGenerator
    // =========================================================================

    @Test
    void directionALocalRecordShadowsValidationErrorWhileCallingImportedBuiltinFunctionsOnJvm25() throws Exception {
        Path pkgDir = tempDir.resolve("dir_a_record_exec");
        Files.createDirectories(pkgDir);

        Files.writeString(pkgDir.resolve("DemoA.yame"), """
            package demo.a;

            public fn make() -> ValidationError effects() {
                return ValidationError("E1", "bad");
            }

            public fn makeResult(ok: Bool) -> Result<Validated<String>, ValidationError> effects() {
                if (ok) {
                    return Ok(Validated("good"));
                } else {
                    return Err(ValidationError("E2", "fail"));
                }
            }

            public fn acceptBuiltin(e: ValidationError) -> String effects() {
                return e.code() + ":" + e.message;
            }
            """, StandardCharsets.UTF_8);

        Files.writeString(pkgDir.resolve("DemoB.yame"), """
            package demo.b;
            import demo.a.make;
            import demo.a.makeResult;
            import demo.a.acceptBuiltin;

            public record ValidationError(reason: String, severity: Int);

            public fn runBuiltin() -> String effects() {
                val e = make();
                val viaProps = e.code + "|" + e.message;
                val viaMethods = e.code() + "|" + e.message();
                val echoed = acceptBuiltin(e);
                val fromRes = match (makeResult(false)) {
                    case Ok(v) => { v.value },
                    case Err(err) => { err.code + "/" + err.message() + "/" + acceptBuiltin(err) }
                };
                return viaProps + ";" + viaMethods + ";" + echoed + ";" + fromRes;
            }

            public fn runBoth() -> String effects() {
                val e = make();
                val localErr = ValidationError("oops", 2);
                val localPart = localErr.reason + "#" + localErr.severity.toString();
                val chained = make().code + "/" + make().message() + "/" + acceptBuiltin(make());
                return e.code() + ":" + e.message + " vs " + localPart + " -> " + acceptBuiltin(e) + " [" + chained + "]";
            }
            """, StandardCharsets.UTF_8);

        CliResult checkRes = runCheck(pkgDir);
        assertEquals(ExitCode.SUCCESS, checkRes.exitCode,
            "Direction A (record shadow + imported built-in ValidationError) must pass check: " + checkRes.stdout);

        Path outDir = tempDir.resolve("dir_a_record_out");
        CliResult buildRes = runBuildJava25(pkgDir, outDir);
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "Direction A (record shadow) must build for java25: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            Object res1 = invokeFn(loader, "demo.b.runBuiltin$Fn", new Class<?>[]{});
            assertEquals("E1|bad;E1|bad;E1:bad;E2/fail/E2:fail", res1);

            Object res2 = invokeFn(loader, "demo.b.runBoth$Fn", new Class<?>[]{});
            assertEquals("E1:bad vs oops#2 -> E1:bad [E1/bad/E1:bad]", res2);
        }
    }

    @Test
    void directionALocalEnumShadowsValidationErrorWhileCallingImportedBuiltinFunctionsOnJvm25() throws Exception {
        Path pkgDir = tempDir.resolve("dir_a_enum_exec");
        Files.createDirectories(pkgDir);

        Files.writeString(pkgDir.resolve("DemoA.yame"), """
            package demo.enuma;

            public fn make() -> ValidationError effects() {
                return ValidationError("E9", "broken");
            }

            public fn acceptBuiltin(e: ValidationError) -> String effects() {
                return e.code() + ":" + e.message;
            }
            """, StandardCharsets.UTF_8);

        Files.writeString(pkgDir.resolve("DemoB.yame"), """
            package demo.enumb;
            import demo.enuma.make;
            import demo.enuma.acceptBuiltin;

            public enum ValidationError {
                LocalErr(msg: String)
            }

            public fn runEnumShadow() -> String effects() {
                val e = make();
                val localErr = ValidationError.LocalErr("local-msg");
                val localText = match (localErr) {
                    case LocalErr(m) => { m }
                };
                return e.code + "/" + e.code() + "/" + e.message + "/" + e.message() + "/" + acceptBuiltin(e) + "/" + localText;
            }
            """, StandardCharsets.UTF_8);

        CliResult checkRes = runCheck(pkgDir);
        assertEquals(ExitCode.SUCCESS, checkRes.exitCode,
            "Direction A (enum shadow + imported built-in ValidationError) must pass check: " + checkRes.stdout);

        Path outDir = tempDir.resolve("dir_a_enum_out");
        CliResult buildRes = runBuildJava25(pkgDir, outDir);
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "Direction A (enum shadow) must build for java25: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            Object res = invokeFn(loader, "demo.enumb.runEnumShadow$Fn", new Class<?>[]{});
            assertEquals("E9/E9/broken/broken/E9:broken/local-msg", res);
        }
    }

    @Test
    void directionARejectsMixingLocalAndBuiltinValidationErrorTypesAndFields() throws Exception {
        String demoA = """
            package demo.nega;

            public fn make() -> ValidationError effects() {
                return ValidationError("E1", "bad");
            }

            public fn acceptBuiltin(e: ValidationError) -> String effects() {
                return e.code() + ":" + e.message;
            }
            """;

        // 1. Passing local demo.negb.ValidationError to demo.nega.acceptBuiltin(builtin ValidationError)
        Path case1 = tempDir.resolve("dir_a_neg_pass_local_to_builtin");
        Files.createDirectories(case1);
        Files.writeString(case1.resolve("DemoA.yame"), demoA, StandardCharsets.UTF_8);
        Files.writeString(case1.resolve("DemoB.yame"), """
            package demo.negb;
            import demo.nega.acceptBuiltin;

            public record ValidationError(reason: String, severity: Int);

            public fn bad() -> String effects() {
                val localErr = ValidationError("oops", 2);
                return acceptBuiltin(localErr);
            }
            """, StandardCharsets.UTF_8);
        CliResult r1 = runCheck(case1);
        assertEquals(ExitCode.INVALID, r1.exitCode,
            "Passing local demo.negb.ValidationError to acceptBuiltin must fail: " + r1.stdout);

        // 2. Passing imported built-in ValidationError to local function expecting demo.negb.ValidationError
        Path case2 = tempDir.resolve("dir_a_neg_pass_builtin_to_local");
        Files.createDirectories(case2);
        Files.writeString(case2.resolve("DemoA.yame"), demoA, StandardCharsets.UTF_8);
        Files.writeString(case2.resolve("DemoB.yame"), """
            package demo.negb;
            import demo.nega.make;

            public record ValidationError(reason: String, severity: Int);

            public fn takeLocal(e: ValidationError) -> String effects() {
                return e.reason;
            }

            public fn bad() -> String effects() {
                val e = make();
                return takeLocal(e);
            }
            """, StandardCharsets.UTF_8);
        CliResult r2 = runCheck(case2);
        assertEquals(ExitCode.INVALID, r2.exitCode,
            "Passing built-in ValidationError to local takeLocal(ValidationError) must fail: " + r2.stdout);

        // 3. Accessing .reason (local field) on imported built-in ValidationError
        Path case3 = tempDir.resolve("dir_a_neg_builtin_local_field");
        Files.createDirectories(case3);
        Files.writeString(case3.resolve("DemoA.yame"), demoA, StandardCharsets.UTF_8);
        Files.writeString(case3.resolve("DemoB.yame"), """
            package demo.negb;
            import demo.nega.make;

            public record ValidationError(reason: String, severity: Int);

            public fn bad() -> String effects() {
                val e = make();
                return e.reason;
            }
            """, StandardCharsets.UTF_8);
        CliResult r3 = runCheck(case3);
        assertEquals(ExitCode.INVALID, r3.exitCode,
            "Accessing .reason on built-in ValidationError must fail: " + r3.stdout);
        assertTrue(r3.stdout.contains("YAME-TYPE-025"), "Expected YAME-TYPE-025: " + r3.stdout);

        // 4. Accessing .code or .code() on local user record ValidationError
        Path case4 = tempDir.resolve("dir_a_neg_local_builtin_field");
        Files.createDirectories(case4);
        Files.writeString(case4.resolve("DemoA.yame"), demoA, StandardCharsets.UTF_8);
        Files.writeString(case4.resolve("DemoB.yame"), """
            package demo.negb;
            import demo.nega.make;

            public record ValidationError(reason: String, severity: Int);

            public fn bad() -> String effects() {
                val localErr = ValidationError("oops", 2);
                return localErr.code;
            }
            """, StandardCharsets.UTF_8);
        CliResult r4 = runCheck(case4);
        assertEquals(ExitCode.INVALID, r4.exitCode,
            "Accessing .code on local record ValidationError must fail: " + r4.stdout);
        assertTrue(r4.stdout.contains("YAME-TYPE-025"), "Expected YAME-TYPE-025: " + r4.stdout);

        Path case5 = tempDir.resolve("dir_a_neg_local_builtin_method");
        Files.createDirectories(case5);
        Files.writeString(case5.resolve("DemoA.yame"), demoA, StandardCharsets.UTF_8);
        Files.writeString(case5.resolve("DemoB.yame"), """
            package demo.negb;
            import demo.nega.make;

            public record ValidationError(reason: String, severity: Int);

            public fn bad() -> String effects() {
                val localErr = ValidationError("oops", 2);
                return localErr.code();
            }
            """, StandardCharsets.UTF_8);
        CliResult r5 = runCheck(case5);
        assertEquals(ExitCode.INVALID, r5.exitCode,
            "Calling .code() on local record ValidationError must fail: " + r5.stdout);
        assertTrue(r5.stdout.contains("YAME-TYPE-025"), "Expected YAME-TYPE-025: " + r5.stdout);
    }

    @Test
    void directionAIfcPreservesTaintSeparationBetweenImportedBuiltinAndShadowedLocalValidationError() throws Exception {
        // Case 1: demo.a returns clean built-in ValidationError, while demo.b declares local
        // record ValidationError(flag: Untrusted<Bool>).
        // Built-in e.code / e.code() stays clean (allowed in FsWrite guard), while localErr.flag stays tainted!
        Path cleanPkg = tempDir.resolve("dir_a_ifc_clean_builtin");
        Files.createDirectories(cleanPkg);
        Files.writeString(cleanPkg.resolve("DemoA.yame"), """
            package demo.ifca;

            public fn makeClean() -> ValidationError effects() {
                return ValidationError("OK", "clean");
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(cleanPkg.resolve("DemoB.yame"), """
            package demo.ifcb;
            import demo.ifca.makeClean;

            public record ValidationError(flag: Untrusted<Bool>);

            public fn writeIt(s: String) -> String effects(FsWrite) { return s; }

            public fn okCleanBuiltin() -> String effects(FsWrite) {
                val e = makeClean();
                if (e == makeClean() && e.code() == "OK") {
                    return writeIt(e.message);
                } else {
                    return "skip";
                }
            }
            """, StandardCharsets.UTF_8);
        CliResult cleanRes = runCheck(cleanPkg);
        assertEquals(ExitCode.SUCCESS, cleanRes.exitCode,
            "Imported clean built-in ValidationError must stay clean even when local ValidationError has Untrusted<Bool>: " + cleanRes.stdout);

        // Case 2: localErr.flag stays tainted
        Path localTaintPkg = tempDir.resolve("dir_a_ifc_local_taint");
        Files.createDirectories(localTaintPkg);
        Files.writeString(localTaintPkg.resolve("DemoA.yame"), Files.readString(cleanPkg.resolve("DemoA.yame")), StandardCharsets.UTF_8);
        Files.writeString(localTaintPkg.resolve("DemoB.yame"), """
            package demo.ifcb;
            import demo.ifca.makeClean;

            public record ValidationError(flag: Untrusted<Bool>);

            public fn writeIt(s: String) -> String effects(FsWrite) { return s; }

            public fn badLocalTaint(localErr: ValidationError) -> String effects(FsWrite) {
                if (localErr.flag.raw) {
                    return writeIt("bad");
                } else {
                    return "skip";
                }
            }
            """, StandardCharsets.UTF_8);
        CliResult localTaintRes = runCheck(localTaintPkg);
        assertEquals(ExitCode.INVALID, localTaintRes.exitCode,
            "Local shadowed ValidationError(flag: Untrusted<Bool>) must stay tainted: " + localTaintRes.stdout);
        assertTrue(localTaintRes.stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + localTaintRes.stdout);

        // Case 3: demo.a returns built-in ValidationError(raw.raw, "ok") called inside demo.b -> taint must not drop!
        Path builtinTaintPkg = tempDir.resolve("dir_a_ifc_builtin_taint");
        Files.createDirectories(builtinTaintPkg);
        Files.writeString(builtinTaintPkg.resolve("DemoA.yame"), """
            package demo.ifca2;

            public fn makeTainted(raw: Untrusted<String>) -> ValidationError effects() {
                return ValidationError(raw.raw, "ok");
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(builtinTaintPkg.resolve("DemoB.yame"), """
            package demo.ifcb2;
            import demo.ifca2.makeTainted;

            public record ValidationError(reason: String, severity: Int);

            public fn writeIt(s: String) -> String effects(FsWrite) { return s; }

            public fn badBuiltinTaint(raw: Untrusted<String>) -> String effects(FsWrite) {
                val e = makeTainted(raw);
                if (e.code() == "ADMIN") {
                    return writeIt("pwn");
                } else {
                    return "safe";
                }
            }
            """, StandardCharsets.UTF_8);
        CliResult builtinTaintRes = runCheck(builtinTaintPkg);
        assertEquals(ExitCode.INVALID, builtinTaintRes.exitCode,
            "Tainted built-in ValidationError returned from demo.a into shadowed demo.b must trigger YAME-IFC-PC-001: " + builtinTaintRes.stdout);
        assertTrue(builtinTaintRes.stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + builtinTaintRes.stdout);
    }

    @Test
    void directionBBuiltinModuleCallsImportedUserValidationErrorAndLocalBuiltinOnJvm25() throws Exception {
        Path pkgDir = tempDir.resolve("dir_b_exec");
        Files.createDirectories(pkgDir);

        Files.writeString(pkgDir.resolve("DemoA.yame"), """
            package demo.reva;

            public record ValidationError(reason: String);

            public fn makeUser() -> ValidationError effects() {
                return ValidationError("custom");
            }

            public fn acceptUser(e: ValidationError) -> String effects() {
                return e.reason;
            }
            """, StandardCharsets.UTF_8);

        Files.writeString(pkgDir.resolve("DemoB.yame"), """
            package demo.revb;
            import demo.reva.makeUser;
            import demo.reva.acceptUser;

            public fn runReverse() -> String effects() {
                val u = makeUser();
                val b = ValidationError("B1", "msg");
                return u.reason + "|" + acceptUser(u) + "|" + b.code + "|" + b.code() + "|" + b.message + "|" + b.message();
            }
            """, StandardCharsets.UTF_8);

        CliResult checkRes = runCheck(pkgDir);
        assertEquals(ExitCode.SUCCESS, checkRes.exitCode,
            "Direction B must pass check: " + checkRes.stdout);

        Path outDir = tempDir.resolve("dir_b_out");
        CliResult buildRes = runBuildJava25(pkgDir, outDir);
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "Direction B must build for java25: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            Object res = invokeFn(loader, "demo.revb.runReverse$Fn", new Class<?>[]{});
            assertEquals("custom|custom|B1|B1|msg|msg", res);
        }

        // Negative Direction B: u.code rejected with YAME-TYPE-025, and passing b (built-in) to acceptUser rejected
        Path negFieldDir = tempDir.resolve("dir_b_neg_field");
        Files.createDirectories(negFieldDir);
        Files.writeString(negFieldDir.resolve("DemoA.yame"), Files.readString(pkgDir.resolve("DemoA.yame")), StandardCharsets.UTF_8);
        Files.writeString(negFieldDir.resolve("DemoB.yame"), """
            package demo.revb;
            import demo.reva.makeUser;

            public fn badField() -> String effects() {
                val u = makeUser();
                return u.code;
            }
            """, StandardCharsets.UTF_8);
        CliResult negFieldRes = runCheck(negFieldDir);
        assertEquals(ExitCode.INVALID, negFieldRes.exitCode,
            "Direction B u.code must fail: " + negFieldRes.stdout);
        assertTrue(negFieldRes.stdout.contains("YAME-TYPE-025"), "Expected YAME-TYPE-025: " + negFieldRes.stdout);

        Path negPassDir = tempDir.resolve("dir_b_neg_pass");
        Files.createDirectories(negPassDir);
        Files.writeString(negPassDir.resolve("DemoA.yame"), Files.readString(pkgDir.resolve("DemoA.yame")), StandardCharsets.UTF_8);
        Files.writeString(negPassDir.resolve("DemoB.yame"), """
            package demo.revb;
            import demo.reva.acceptUser;

            public fn badPass() -> String effects() {
                val b = ValidationError("B1", "msg");
                return acceptUser(b);
            }
            """, StandardCharsets.UTF_8);
        CliResult negPassRes = runCheck(negPassDir);
        assertEquals(ExitCode.INVALID, negPassRes.exitCode,
            "Direction B passing built-in ValidationError to acceptUser(demo.reva.ValidationError) must fail: " + negPassRes.stdout);
    }

    // =========================================================================
    // 6. [P0/P1] Pre-push reviewer regressions: aliases, wrapper match, default pkg, enum variant, standalone TypeNormalizer
    // =========================================================================

    @Test
    void typeAliasesToBuiltinValidationErrorValidatedUntrustedCompileAndRunOnJvm25() throws Exception {
        Path file = tempDir.resolve("builtin_type_aliases.yame");
        Files.writeString(file, """
            package demo.alias;

            type VErr = ValidationError;
            type SafeBool = Validated<Bool>;
            type RawStr = Untrusted<String>;

            public fn runAliases() -> String effects() {
                val b: SafeBool = Validated(true);
                val flag = if (b) { "T" } else { "F" };
                val bMatched = match (b) {
                    case Validated(v) => { if (v) { "M1" } else { "M0" } }
                };
                val r: RawStr = Untrusted("hi");
                val rMatched = match (r) {
                    case Untrusted(s) => { s }
                };
                val e: VErr = ValidationError("A1", "aliased");
                val eMatched = match (e) {
                    case ValidationError(c, m) => { c + ":" + m }
                };
                return flag + "|" + b.value.toString() + "|" + b.value().toString() + "|" + bMatched
                    + "|" + r.raw + "|" + r.raw() + "|" + rMatched
                    + "|" + e.code + "|" + e.code() + "|" + e.message + "|" + e.message() + "|" + eMatched;
            }
            """, StandardCharsets.UTF_8);

        CliResult checkRes = runCheck(file);
        assertEquals(ExitCode.SUCCESS, checkRes.exitCode,
            "Aliases to built-in ValidationError/Validated/Untrusted must pass check: " + checkRes.stdout);

        Path outDir = tempDir.resolve("builtin_type_aliases_out");
        CliResult buildRes = runBuildJava25(file, outDir);
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "Aliases to built-in wrappers/ValidationError must build for java25: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            Object res = invokeFn(loader, "demo.alias.runAliases$Fn", new Class<?>[]{});
            assertEquals("T|true|true|M1|hi|hi|hi|A1|A1|aliased|aliased|A1:aliased", res);
        }
    }

    @Test
    void locallyShadowedValidatedAndUntrustedStillMatchImportedBuiltinWrappersOnJvm25() throws Exception {
        Path pkgDir = tempDir.resolve("shadow_wrapper_match");
        Files.createDirectories(pkgDir);

        Files.writeString(pkgDir.resolve("WrapA.yame"), """
            package demo.wrapa;

            public fn makeVal() -> Validated<String> effects() {
                return Validated("clean");
            }

            public fn makeRaw() -> Untrusted<Int> effects() {
                return Untrusted(42);
            }
            """, StandardCharsets.UTF_8);

        Files.writeString(pkgDir.resolve("WrapB.yame"), """
            package demo.wrapb;
            import demo.wrapa.makeVal;
            import demo.wrapa.makeRaw;

            public record Validated(tag: String);
            public record Untrusted(tag: String);

            public fn runMatch() -> String effects() {
                val v = makeVal();
                val u = makeRaw();
                val vStr = match (v) {
                    case Validated(s) => { s }
                };
                val uStr = match (u) {
                    case Untrusted(n) => { n.toString() }
                };
                val localV = Validated("lv");
                val localU = Untrusted("lu");
                return vStr + "|" + uStr + "|" + localV.tag + "|" + localU.tag;
            }
            """, StandardCharsets.UTF_8);

        CliResult checkRes = runCheck(pkgDir);
        assertEquals(ExitCode.SUCCESS, checkRes.exitCode,
            "Locally shadowed Validated/Untrusted matching imported built-in wrappers must pass check: " + checkRes.stdout);

        Path outDir = tempDir.resolve("shadow_wrapper_match_out");
        CliResult buildRes = runBuildJava25(pkgDir, outDir);
        assertEquals(ExitCode.SUCCESS, buildRes.exitCode,
            "Locally shadowed Validated/Untrusted matching imported built-in wrappers must build: " + buildRes.stdout + "\n" + buildRes.stderr);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            Object res = invokeFn(loader, "demo.wrapb.runMatch$Fn", new Class<?>[]{});
            assertEquals("clean|42|lv|lu", res);
        }
    }

    @Test
    void defaultPackageUserValidationErrorWorksAcrossNamedPackageBoundaryOnJvm25() throws Exception {
        String defaultSrc = """
            package placeholder;

            public record ValidationError(detail: String);

            public fn makeDefaultErr() -> ValidationError effects() {
                return ValidationError("from-default");
            }

            public fn makeDefaultOpt() -> Option<ValidationError> effects() {
                return Some(ValidationError("opt-default"));
            }
            """;
        var defParser = new yame.parser.Parser(new yame.parser.Lexer(defaultSrc, "DefaultErr.yame"), "DefaultErr.yame");
        var parsedDef = defParser.parse();
        assertTrue(defParser.getDiagnostics().isEmpty(), "Parser diagnostics: " + defParser.getDiagnostics());
        var defaultUnit = new yame.ast.CompilationUnit(
            new yame.ast.ModuleDecl("", parsedDef.span()),
            parsedDef.imports(), parsedDef.declarations(), parsedDef.span()
        );

        String callerSrc = """
            package demo.calldef;
            import placeholder.makeDefaultErr;
            import placeholder.makeDefaultOpt;

            public fn runDefaultBoundary() -> String effects() {
                val d = makeDefaultErr();
                val fromOpt = match (makeDefaultOpt()) {
                    case Some(e) => { e.detail },
                    case None() => { "none" }
                };
                val b = ValidationError("B1", "builtin");
                return d.detail + "|" + fromOpt + "|" + b.code + ":" + b.message();
            }
            """;
        var callerParser = new yame.parser.Parser(new yame.parser.Lexer(callerSrc, "Caller.yame"), "Caller.yame");
        var parsedCaller = callerParser.parse();
        assertTrue(callerParser.getDiagnostics().isEmpty(), "Parser diagnostics: " + callerParser.getDiagnostics());
        var rewiredImports = parsedCaller.imports().stream()
            .map(imp -> new yame.ast.ImportDecl("", imp.names(), imp.isWildcard(), imp.span()))
            .toList();
        var callerUnit = new yame.ast.CompilationUnit(
            parsedCaller.moduleDecl(), rewiredImports, parsedCaller.declarations(), parsedCaller.span()
        );

        var units = java.util.List.of(defaultUnit, callerUnit);
        var tc = new yame.typechecker.TypeChecker();
        tc.checkAll(units);
        assertTrue(tc.getDiagnostics().isEmpty(),
            "Default-package ValidationError imported into named package must pass TypeChecker: " + tc.getDiagnostics());

        Path outDir = tempDir.resolve("default_pkg_valerr_out");
        Files.createDirectories(outDir);
        var gen = new yame.codegen.Java25CodeGenerator();
        gen.setTarget("java25");
        gen.setOutputDir(outDir);
        gen.setTypedProgram(tc.getTypedIR().typedProgram());
        gen.registerUnits(units);
        gen.generate(defaultUnit);
        gen.generate(callerUnit);

        try (URLClassLoader loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            Object res = invokeFn(loader, "demo.calldef.runDefaultBoundary$Fn", new Class<?>[]{});
            assertEquals("from-default|opt-default|B1:builtin", res);
        }
    }

    @Test
    void ifcPreservesBuiltinValidationErrorTaintDespiteInScopeEnumVariantAndDefaultPkgRecord() throws Exception {
        // (a) In-scope enum defines a variant named ValidationError(tag, extra);
        // built-in ValidationError("clean", raw.raw) must NOT drop .message taint (direct field, method, and pattern match)
        Path variantCase = tempDir.resolve("ifc_enum_variant_valerr");
        Files.createDirectories(variantCase);
        Files.writeString(variantCase.resolve("Mod.yame"), """
            package demo.ifcv;

            public enum OtherErr {
                ValidationError(tag: String, extra: Int)
            }

            public fn writeIt(s: String) -> String effects(FsWrite) { return s; }

            public fn badField(raw: Untrusted<String>) -> String effects(FsWrite) {
                val err = ValidationError("clean", raw.raw);
                if (err.message == "x") {
                    return writeIt("pwn");
                } else {
                    return "ok";
                }
            }
            """, StandardCharsets.UTF_8);
        CliResult vFieldRes = runCheck(variantCase);
        assertEquals(ExitCode.INVALID, vFieldRes.exitCode,
            "In-scope enum variant named ValidationError must not drop built-in ValidationError.message taint: " + vFieldRes.stdout);
        assertTrue(vFieldRes.stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + vFieldRes.stdout);

        Path variantPatCase = tempDir.resolve("ifc_enum_variant_valerr_pat");
        Files.createDirectories(variantPatCase);
        Files.writeString(variantPatCase.resolve("Mod.yame"), """
            package demo.ifcvp;

            public enum OtherErr {
                ValidationError(tag: String, extra: Int)
            }

            public fn writeIt(s: String) -> String effects(FsWrite) { return s; }

            public fn badPat(raw: Untrusted<String>) -> String effects(FsWrite) {
                val err = ValidationError("clean", raw.raw);
                return match (err) {
                    case ValidationError(c, m) => {
                        if (m == "x") { writeIt("pwn") } else { c }
                    }
                };
            }
            """, StandardCharsets.UTF_8);
        CliResult vPatRes = runCheck(variantPatCase);
        assertEquals(ExitCode.INVALID, vPatRes.exitCode,
            "Pattern match on built-in ValidationError must not be hijacked by in-scope enum variant ValidationError: " + vPatRes.stdout);
        assertTrue(vPatRes.stdout.contains("YAME-IFC-PC-001"), "Expected YAME-IFC-PC-001: " + vPatRes.stdout);

        // (b) Unimported default-package record ValidationError(reason, severity) must not hijack
        // built-in ValidationError(raw.raw, "clean") in another package
        String defRecSrc = """
            package placeholder;
            public record ValidationError(reason: String, severity: Int);
            """;
        var defRecParser = new yame.parser.Parser(new yame.parser.Lexer(defRecSrc, "DefaultRec.yame"), "DefaultRec.yame");
        var parsedDefRec = defRecParser.parse();
        assertTrue(defRecParser.getDiagnostics().isEmpty(), "Parser diagnostics: " + defRecParser.getDiagnostics());
        var defaultRecUnit = new yame.ast.CompilationUnit(
            new yame.ast.ModuleDecl("", parsedDefRec.span()),
            parsedDefRec.imports(), parsedDefRec.declarations(), parsedDefRec.span()
        );

        String otherPkgSrc = """
            package demo.other;

            public fn writeIt(s: String) -> String effects(FsWrite) { return s; }

            public fn bad(raw: Untrusted<String>) -> String effects(FsWrite) {
                val err = ValidationError(raw.raw, "clean");
                if (err.code == "ADMIN") {
                    return writeIt("pwn");
                } else {
                    return "ok";
                }
            }
            """;
        var otherParser = new yame.parser.Parser(new yame.parser.Lexer(otherPkgSrc, "OtherPkg.yame"), "OtherPkg.yame");
        var otherUnit = otherParser.parse();
        assertTrue(otherParser.getDiagnostics().isEmpty(), "Parser diagnostics: " + otherParser.getDiagnostics());

        var tc = new yame.typechecker.TypeChecker();
        tc.checkAll(java.util.List.of(defaultRecUnit, otherUnit));
        assertTrue(
            tc.getDiagnostics().stream().anyMatch(d -> "YAME-IFC-PC-001".equals(d.id())),
            "Unimported default-package record ValidationError must not drop built-in ValidationError.code taint: " + tc.getDiagnostics()
        );
    }

    @Test
    void standaloneTypeNormalizerAndIfcPcCheckerRespectUserShadowedValidationErrorWithoutTypeTargets() throws Exception {
        String src = """
            package demo.standalone;

            public record ValidationError(reason: String, flag: Untrusted<Bool>);

            public fn writeIt() -> Int effects(FsWrite) { return 1; }

            public fn bad(e: ValidationError) -> Int effects(FsWrite) {
                if (e.flag.raw) {
                    return writeIt();
                } else {
                    return 0;
                }
            }
            """;
        var lexer = new yame.parser.Lexer(src, "Standalone.yame");
        var parser = new yame.parser.Parser(lexer, "Standalone.yame");
        var unit = parser.parse();
        assertTrue(parser.getDiagnostics().isEmpty(), "Parser diagnostics: " + parser.getDiagnostics());

        var normalizer = yame.typechecker.TypeNormalizer.fromUnits(java.util.List.of(unit));
        var valErrType = new yame.ast.SimpleTypeExpr("ValidationError", null);
        var reasonType = normalizer.resolveFieldType(valErrType, "reason");
        assertTrue(reasonType instanceof yame.ast.SimpleTypeExpr s && "String".equals(s.name()),
            "Standalone TypeNormalizer.fromUnits must resolve shadowed record field 'reason', got: " + reasonType);
        assertEquals(null, normalizer.resolveFieldType(valErrType, "code"),
            "Standalone TypeNormalizer.fromUnits must NOT resolve built-in 'code' on shadowed record ValidationError");

        var ifc = new yame.typechecker.IfcPcChecker();
        ifc.checkAll(java.util.List.of(unit));
        assertTrue(
            ifc.getDiagnostics().stream().anyMatch(d -> "YAME-IFC-PC-001".equals(d.id())),
            "Standalone IfcPcChecker.checkAll(units) must detect YAME-IFC-PC-001 on shadowed ValidationError.flag: " + ifc.getDiagnostics()
        );
    }

    @Test
    void recursiveTypesCrossingValidatedTerminateWithoutStackOverflow() throws Exception {
        Path cleanFile = tempDir.resolve("RecursiveValidatedClean.yame");
        Files.writeString(cleanFile, """
            package demo.recval;

            public record Node(next: Option<Validated<Node>>);
            public record ResultNode(next: Option<Result<Validated<ResultNode>, ValidationError>>);
            public enum RecEnum {
                Step(next: Validated<RecEnum>),
                End()
            }

            public fn run(n: Node, rn: ResultNode, re: RecEnum) -> Int effects() {
                return 1;
            }
            """, StandardCharsets.UTF_8);

        CliResult cleanRes = runCheck(cleanFile);
        assertEquals(ExitCode.SUCCESS, cleanRes.exitCode,
            "Recursive types crossing Validated/Result<Validated> must pass check without StackOverflowError: " + cleanRes.stdout + "\n" + cleanRes.stderr);

        Path taintedFile = tempDir.resolve("RecursiveValidatedTainted.yame");
        Files.writeString(taintedFile, """
            package demo.recvaltainted;

            public record TaintedNode(flag: Untrusted<Bool>, next: Option<Validated<TaintedNode>>);

            public fn pay() -> Int effects(PaymentWrite) { return 1; }

            public fn bad(v: Validated<TaintedNode>) -> Int effects(PaymentWrite) {
                if (v.value.flag.raw) {
                    return pay();
                } else {
                    return 0;
                }
            }
            """, StandardCharsets.UTF_8);

        CliResult taintedRes = runCheck(taintedFile);
        assertEquals(ExitCode.INVALID, taintedRes.exitCode,
            "Recursive tainted record inside Validated must still emit YAME-IFC-PC-001 without StackOverflowError: " + taintedRes.stdout);
        assertTrue(taintedRes.stdout.contains("YAME-IFC-PC-001"),
            "Expected YAME-IFC-PC-001 for Validated<TaintedNode>, got: " + taintedRes.stdout);
    }
}

