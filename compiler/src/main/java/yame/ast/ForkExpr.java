package yame.ast;

import yame.diagnostic.SourceSpan;

public record ForkExpr(
    BlockExpr body,
    SourceSpan span
) implements Expr {}
