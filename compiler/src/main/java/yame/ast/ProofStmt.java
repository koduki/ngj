package yame.ast;

import yame.diagnostic.SourceSpan;

public record ProofStmt(
    BlockExpr body,
    SourceSpan span
) implements Statement {}
