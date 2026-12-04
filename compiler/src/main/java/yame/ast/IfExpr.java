package yame.ast;

import yame.diagnostic.SourceSpan;

public record IfExpr(
    Expr condition,
    BlockExpr thenBranch,
    Expr elseBranch,  // Can be BlockExpr or another IfExpr
    SourceSpan span
) implements Expr {}
