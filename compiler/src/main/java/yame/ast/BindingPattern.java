package yame.ast;

import yame.diagnostic.SourceSpan;

public record BindingPattern(
    String name,
    SourceSpan span
) implements Pattern {}
