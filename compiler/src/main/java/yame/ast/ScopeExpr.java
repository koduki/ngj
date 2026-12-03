package yame.ast;

import yame.diagnostic.SourceSpan;

public record ScopeExpr(
    BlockExpr body,
    SourceSpan span
) implements Expr {}
