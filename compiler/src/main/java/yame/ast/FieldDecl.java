package yame.ast;

import yame.diagnostic.SourceSpan;

public record FieldDecl(
    String name,
    TypeExpr type,
    SourceSpan span
) implements Node {}
