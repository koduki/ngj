package yame.ast;

import yame.diagnostic.SourceSpan;

public record InvariantStmt(
    Expr condition,
    SourceSpan span
) implements Statement {}
