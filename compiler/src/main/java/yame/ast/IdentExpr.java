package yame.ast;

import yame.diagnostic.SourceSpan;

public record IdentExpr(
    String name,
    SourceSpan span
) implements Expr {}
