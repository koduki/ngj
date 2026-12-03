package yame.ast;

import yame.diagnostic.SourceSpan;

public record ConsumeExpr(
    Expr target,
    SourceSpan span
) implements Expr {}
