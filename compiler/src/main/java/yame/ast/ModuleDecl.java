package yame.ast;

import yame.diagnostic.SourceSpan;

public record ModuleDecl(
    String path,
    SourceSpan span
) implements Node {}
