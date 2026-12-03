package yame.ast;

import yame.diagnostic.SourceSpan;

public record LiteralPattern(
    LiteralExpr literal,
    SourceSpan span
) implements Pattern {}
