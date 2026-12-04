/**
 * YAME repository-specific Overlay guards (executed synchronously by Karakuri `run-all-guards.mjs`).
 *
 * Enforces YAME compiler determinism, Java suppression allowlists, exhaustive sealed AST switches,
 * canonical TypeNormalizer usage, and JDK 28 Valhalla / fatJar / Docker invariants.
 */
import fs from "node:fs";
import path from "node:path";

// Existing audited Java suppressions (new additions are blocked by default).
const ALLOWED_JAVA_SUPPRESSIONS = new Map([
  [
    "compiler/src/main/java/yame/typechecker/TypeChecker.java",
    new Set(['@SuppressWarnings("unchecked")']),
  ],
]);

// Exhaustive sealed AST hierarchies: forbid `default ->` on broad AST traversal switches.
const SEALED_EXPR_NODES = new Set([
  "LiteralExpr", "IdentExpr", "HoleExpr", "BinaryExpr", "UnaryExpr",
  "CallExpr", "FieldAccessExpr", "ConstructorExpr", "IfExpr",
  "MatchExpr", "BlockExpr", "PropagateExpr", "ParenExpr",
  "ForExpr", "WhileExpr", "LambdaExpr",
  "ScopeExpr", "ForkExpr", "ConsumeExpr", "TupleExpr",
]);

const SEALED_STMT_NODES = new Set([
  "ValStmt", "VarStmt", "AssignStmt", "ExprStmt", "LetStmt", "ReturnStmt",
  "TupleDestructureStmt", "InvariantStmt", "ProofStmt", "AssumeStmt",
]);

const SEALED_TYPE_EXPR_NODES = new Set([
  "SimpleTypeExpr", "GenericTypeExpr", "UnitTypeExpr",
  "CapabilityTypeExpr", "CaptureSetTypeExpr", "RefinedTypeExpr",
  "RangeTypeExpr", "FunctionTypeExpr", "TupleTypeExpr",
]);

function stripJavaLineNoise(line) {
  let out = "";
  let inStr = false;
  let inChar = false;
  for (let i = 0; i < line.length; i++) {
    const ch = line[i];
    const next = line[i + 1];
    if (!inStr && !inChar && ch === "/" && next === "/") break;
    if (!inChar && ch === '"' && line[i - 1] !== "\\") {
      inStr = !inStr;
      out += " ";
      continue;
    }
    if (!inStr && ch === "'" && line[i - 1] !== "\\") {
      inChar = !inChar;
      out += " ";
      continue;
    }
    out += inStr || inChar ? " " : ch;
  }
  return out;
}

function findNonExhaustiveAstSwitches(content) {
  const rawLines = content.replace(/\r\n/g, "\n").split("\n");
  const cleanLines = rawLines.map(stripJavaLineNoise);
  const hits = [];

  for (let i = 0; i < cleanLines.length; i++) {
    if (!/\bswitch\s*\(/.test(cleanLines[i])) continue;
    let depth = 0;
    let started = false;
    const exprCases = new Set();
    const stmtCases = new Set();
    const typeCases = new Set();
    let defaultLine = null;

    for (let j = i; j < cleanLines.length; j++) {
      const line = cleanLines[j];
      if (started && depth === 1) {
        for (const m of line.matchAll(/\bcase\s+([A-Z][A-Za-z0-9_]*)\b/g)) {
          const name = m[1];
          if (SEALED_EXPR_NODES.has(name)) exprCases.add(name);
          if (SEALED_STMT_NODES.has(name)) stmtCases.add(name);
          if (SEALED_TYPE_EXPR_NODES.has(name)) typeCases.add(name);
        }
        // Also capture comma-separated multi-patterns on the same case arm: `case Foo _, Bar _ ->`
        if (/^\s*case\b/.test(line)) {
          for (const m of line.matchAll(/,\s*([A-Z][A-Za-z0-9_]*)\b/g)) {
            const name = m[1];
            if (SEALED_EXPR_NODES.has(name)) exprCases.add(name);
            if (SEALED_STMT_NODES.has(name)) stmtCases.add(name);
            if (SEALED_TYPE_EXPR_NODES.has(name)) typeCases.add(name);
          }
        }
        if (/^\s*(?:case\s+null\s*,\s*)?default\s*(?:->|:)/.test(line)) {
          defaultLine = j + 1;
        }
      }
      for (const ch of line) {
        if (ch === "{") {
          depth += 1;
          started = true;
        } else if (ch === "}") {
          depth -= 1;
        }
      }
      if (started && depth <= 0) break;
    }

    if (defaultLine !== null) {
      if (exprCases.size >= 10) {
        hits.push({ line: defaultLine, kind: "Expr", matchedCount: exprCases.size, totalCount: SEALED_EXPR_NODES.size });
      } else if (stmtCases.size >= 5) {
        hits.push({ line: defaultLine, kind: "Statement", matchedCount: stmtCases.size, totalCount: SEALED_STMT_NODES.size });
      } else if (typeCases.size >= 5) {
        hits.push({ line: defaultLine, kind: "TypeExpr", matchedCount: typeCases.size, totalCount: SEALED_TYPE_EXPR_NODES.size });
      }
    }
  }
  return hits;
}

export function runRepoGuards({ repoRoot, files, shouldCheck, addViolation, readText }) {
  for (const rel of files) {
    if (!rel.endsWith(".java")) continue;

    const content = readText(rel);
    const lines = content.split("\n");

    lines.forEach((lineText, idx) => {
      const lineNo = idx + 1;

      // Guard 3: forbid new @SuppressWarnings in Java
      const supMatch = lineText.match(/@SuppressWarnings\([^)]*\)/);
      if (supMatch) {
        const allowed = ALLOWED_JAVA_SUPPRESSIONS.get(rel);
        if (!allowed || !allowed.has(supMatch[0])) {
          addViolation(
            "no-new-java-suppress",
            rel,
            lineNo,
            `Unapproved Java suppression '${supMatch[0]}'`,
            "Resolve the compiler/lint warning cleanly instead of adding @SuppressWarnings. If an unchecked generic cast truly requires it, ask the human to audit and allowlist it.",
          );
        }
      }

      // Guard 5: keep compiler core deterministic with zero LLM API dependencies
      if (rel.startsWith("compiler/src/main/java/")) {
        const llmMatch = lineText.match(/api\.openai\.com|generativelanguage\.googleapis\.com|api\.anthropic\.com/i);
        if (llmMatch) {
          addViolation(
            "no-compiler-llm-dependency",
            rel,
            lineNo,
            `External LLM endpoint reference '${llmMatch[0]}' is forbidden inside compiler core`,
            "Keep the YAME compiler deterministic and usable without an LLM (README.md / SPECIFICATION.md §1.1).",
          );
        }
      }
    });

    // Guard 10: forbid `default ->` catch-alls on broad sealed AST traversal switches
    if (
      rel.startsWith("compiler/src/main/java/yame/typechecker/") ||
      rel === "compiler/src/main/java/yame/Compiler.java" ||
      rel === "compiler/src/main/java/yame/codegen/Java25CodeGenerator.java"
    ) {
      for (const hit of findNonExhaustiveAstSwitches(content)) {
        addViolation(
          "no-non-exhaustive-ast-switch",
          rel,
          hit.line,
          `Non-exhaustive '${hit.kind}' switch uses 'default' catch-all (${hit.matchedCount}/${hit.totalCount} variants matched)`,
          `Remove 'default' and enumerate all permitted ${hit.kind} subtypes explicitly so javac enforces exhaustiveness when new AST nodes are added.`,
        );
      }
    }

    // Guard 11: forbid duplicating private type-alias resolvers outside TypeNormalizer
    if (
      rel.startsWith("compiler/src/main/java/yame/") &&
      rel !== "compiler/src/main/java/yame/typechecker/TypeNormalizer.java"
    ) {
      lines.forEach((lineText, idx) => {
        if (/\bprivate\s+TypeExpr\s+resolve(?:Type)?Alias\s*\(/.test(lineText)) {
          addViolation(
            "no-duplicate-type-alias-resolver",
            rel,
            idx + 1,
            "Duplicate private type-alias resolver method found outside TypeNormalizer.java",
            "Delegate type-alias normalization and parameter substitution to shared yame.typechecker.TypeNormalizer / TypedProgram instead of copying resolveTypeAlias.",
          );
        }
      });
    }
  }

  // Guard 4a: Root Gradle Valhalla & preview build invariants
  const rootGradleRel = "build.gradle.kts";
  const rootGradleAbs = path.join(repoRoot, rootGradleRel);
  if (fs.existsSync(rootGradleAbs) && shouldCheck(rootGradleRel)) {
    const gradleText = readText(rootGradleRel);
    const requiredChecks = [
      { re: /VALHALLA_JDK_VERSION\s*=\s*28\b/, msg: "VALHALLA_JDK_VERSION must remain 28 in build.gradle.kts" },
      { re: /"--enable-preview"/, msg: "build.gradle.kts must keep --enable-preview enabled for compilation and tests" },
    ];
    for (const check of requiredChecks) {
      if (!check.re.test(gradleText)) {
        addViolation(
          "valhalla-and-build-invariants",
          rootGradleRel,
          1,
          check.msg,
          "Restore the required Valhalla preview/build configuration in build.gradle.kts.",
        );
      }
    }
  }

  // Guard 4b: Compiler Gradle entrypoint & fatJar invariants
  const compilerGradleRel = "compiler/build.gradle.kts";
  const compilerGradleAbs = path.join(repoRoot, compilerGradleRel);
  if (fs.existsSync(compilerGradleAbs) && shouldCheck(compilerGradleRel)) {
    const compilerGradleText = readText(compilerGradleRel);
    const requiredChecks = [
      { re: /mainClass\.set\("yame\.cli\.Main"\)/, msg: 'compiler/build.gradle.kts must keep mainClass.set("yame.cli.Main")' },
      { re: /register<Jar>\("fatJar"\)/, msg: 'compiler/build.gradle.kts must keep the fatJar task for CI/container packaging' },
    ];
    for (const check of requiredChecks) {
      if (!check.re.test(compilerGradleText)) {
        addViolation(
          "valhalla-and-build-invariants",
          compilerGradleRel,
          1,
          check.msg,
          "Restore the CLI mainClass and fatJar task in compiler/build.gradle.kts.",
        );
      }
    }
  }

  // Guard 4c: Dockerfile preview entrypoint & non-root runtime invariants
  const dockerfileRel = "Dockerfile";
  const dockerfileAbs = path.join(repoRoot, dockerfileRel);
  if (fs.existsSync(dockerfileAbs) && shouldCheck(dockerfileRel)) {
    const dockerText = readText(dockerfileRel);
    const requiredChecks = [
      { re: /ENTRYPOINT\s*\[[^\]]*"--enable-preview"/, msg: 'Dockerfile runtime ENTRYPOINT must keep "--enable-preview"' },
      { re: /^USER\s+yame\b/m, msg: "Dockerfile runtime stage must run as non-root USER yame" },
    ];
    for (const check of requiredChecks) {
      if (!check.re.test(dockerText)) {
        addViolation(
          "valhalla-and-build-invariants",
          dockerfileRel,
          1,
          check.msg,
          "Restore --enable-preview ENTRYPOINT and non-root USER yame in Dockerfile.",
        );
      }
    }
  }
}
