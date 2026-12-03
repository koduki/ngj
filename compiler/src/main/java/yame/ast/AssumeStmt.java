package yame.ast;

import yame.diagnostic.SourceSpan;

public record AssumeStmt(
    Expr condition,
    SourceSpan span
) implements Statement {}
