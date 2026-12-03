package yame.ast;

import yame.diagnostic.SourceSpan;

public record ForExpr(
    String varName,
    Expr iterable,
    boolean hasYield,
    BlockExpr body,
    SourceSpan span
) implements Expr {}
