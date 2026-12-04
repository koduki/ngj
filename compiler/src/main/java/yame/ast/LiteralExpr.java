package yame.ast;

import yame.diagnostic.SourceSpan;

public record LiteralExpr(
    LiteralKind kind,
    Object value,
    SourceSpan span
) implements Expr {
    public enum LiteralKind {
        INT,
        LONG,
        FLOAT,
        DOUBLE,
        BOOL,
        STRING,
        UNIT
    }
}
