package yame.ast;

import yame.diagnostic.SourceSpan;

public record WildcardPattern(
    SourceSpan span
) implements Pattern {}
