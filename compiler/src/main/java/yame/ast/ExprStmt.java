package yame.ast;

import yame.diagnostic.SourceSpan;

public record ExprStmt(
    Expr expr,
    SourceSpan span
) implements Statement {}
