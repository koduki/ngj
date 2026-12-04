## YAME Compiler & Contract Boundary Checklist
Before finishing any compiler, CLI, or harness change:
- **Protected Oracle Paths**: Treat `compiler/src/test/java/yame/oracle/**` and `*OracleTest.java` alongside `tests/oracle/**` as strictly locked during implementation.
- **Determinism & Revision Consistency**: Keep compilation, diagnostics, and context output deterministic with zero LLM/network calls; enforce `source_revision` and `policy_digest` matching.
- **Valhalla Value-vs-Identity Fidelity**: Keep `record`/`data`/`enum` emitted as value classes (no `ACC_IDENTITY`), preserve `null` rejection (`YAME-NULL-001`), mandatory explicit `return` (`YAME-RETURN-001`), and `TARGET-02` non-Valhalla explicit failure.
- **Certainty & Hole Separation**: Never mark incomplete/hole programs as `valid` or pure; preserve exit codes `0` (`valid`), `1` (`invalid`), `2` (`incomplete`), `3` (`bad input`/`revision mismatch`), `4` (`internal error`).
- **Authority & Diagnostic Redaction**: Keep JSON on `stdout` and progress on `stderr`, never leak stack traces/env vars/secrets in normal diagnostics, and never silently relax effect/ownership/contract checks.
