package yame.ast;

import yame.diagnostic.SourceSpan;

public record ReturnStmt(
    Expr value,
    SourceSpan span
) implements Statement {}
