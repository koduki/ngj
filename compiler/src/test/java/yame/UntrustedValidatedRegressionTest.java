package yame;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yame.cli.ExitCode;
import yame.cli.Main;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for P0/P1 findings in TypeChecker and IfcPcChecker around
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
}
