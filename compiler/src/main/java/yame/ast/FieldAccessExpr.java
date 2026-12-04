package yame.ast;

import yame.diagnostic.SourceSpan;

public record FieldAccessExpr(
    Expr object,
    String fieldName,
    SourceSpan span
) implements Expr {}
