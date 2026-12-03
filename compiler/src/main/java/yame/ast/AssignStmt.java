package yame.ast;

import yame.diagnostic.SourceSpan;

public record AssignStmt(
    String name,
    Expr value,
    SourceSpan span
) implements Statement {}
