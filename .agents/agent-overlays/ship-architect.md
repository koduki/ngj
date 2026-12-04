## YAME Domain Architecture Overlay
- **Specification & Pipeline Fidelity**: Verify every proposed design against `AGENTS.md`, `docs/SPECIFICATION.md`, `docs/EBNF.md`, `docs/AGENT_TOOLING.md`, `docs/VALIDATION.md`, and `.agents/ship.config.json`.
  - Enforce Value-first Valhalla invariants (value types without `ACC_IDENTITY`, no `null` in YAME core, structural equality, explicit `return` in functions, exhaustive `match`).
  - Preserve clean pipeline separation (`yame.parser` / `yame.ast` -> `yame.typechecker` -> `yame.ir` / `yame.codegen` -> `yame.cli` / `yame.diagnostic`) and keep the compiler deterministic with zero LLM or network dependencies.
  - Protect checkable authority boundaries (never expand effects, drop contracts, disable safety checks, or leak secrets/stack traces in CLI JSON diagnostics).
  - For Wave planning, treat parser/typechecker/exhaustiveness semantics, JEP 401/484 bytecode generation, effect/ownership/authority enforcement, and multi-phase compiler changes as `complex` (`inherit`).

### Compiler & Contract Integrity Checklist
For any design touching language semantics, bytecode generation, diagnostics, or CLI/agent APIs, explicitly specify:
- **Determinism & Revision Consistency**: Ensure compilation, context retrieval, and diagnostics are deterministic and reject stale `source_revision` / mismatched `policy_digest` rather than reusing stale caches.
- **Valhalla Value-vs-Identity Flag Fidelity**: Specify exact class-file flags (`ACC_IDENTITY` omitted on value types, preview minor version when emitting Valhalla value classes, `PermittedSubclasses` for sealed enums) and explicit `TARGET-02` failure on non-Valhalla runtimes without silent fallback.
- **Certainty & Hole Separation**: Keep `invalid` (definite error, exit 1) strictly separate from `incomplete` (typed hole / unresolved obligation, exit 2); never treat holes as `valid` or pure, and reject holes in release builds.
- **Authority & Secret Redaction Boundaries**: Ensure diagnostics, suggestions, and CLI outputs never leak environment variables, stack traces, or secret values, and classify any authority-expanding suggestion as `requires_review`.
- **Shared Front-End & Exhaustive AST Invariants**: Never duplicate `resolveTypeAlias` or `inferExprType` across analysis passes—reuse `TypedProgram` / `TypeNormalizer`. Forbid `default ->` catch-alls on exhaustive `sealed` AST (`Expr`, `Statement`, `TypeExpr`, `Pattern`) traversals, and prefer single-pass left-to-right value-tree (`ValueTree<T>`) evaluation so later mutations cannot corrupt earlier operands/elements.
- **Vertical Slicing (`scopeLimits`)**: When estimated production diff exceeds `3000` lines or `2` analysis passes (`recommendedMaxProductionLines: 3000`, `recommendedMaxAnalysisPasses: 2`), propose a dependency-ordered multi-PR vertical slice plan (shared front-end IR/`TypeNormalizer` first, then 1–2 analysis passes per PR).
