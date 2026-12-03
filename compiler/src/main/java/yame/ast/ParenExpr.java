package yame.ast;

import yame.diagnostic.SourceSpan;

public record ParenExpr(
    Expr inner,
    SourceSpan span
) implements Expr {}
