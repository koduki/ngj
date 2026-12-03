package yame.ast;

import yame.SymbolInfo;

import java.util.List;

/**
 * Utility for finding symbols in AST.
 */
public final class SymbolFinder {
    
    public SymbolInfo find(CompilationUnit unit, String symbolId) {
        var modulePath = unit.modulePath();
        
        for (var decl : unit.declarations()) {
            var info = findInDecl(decl, symbolId, modulePath);
            if (info != null) {
                return info;
            }
        }
        
        return null;
    }
    
    private SymbolInfo findInDecl(TopLevelDecl decl, String symbolId, String modulePath) {
        return switch (decl) {
            case FnDecl fn -> {
                var id = modulePath + "." + fn.name();
                if (id.equals(symbolId) || fn.name().equals(symbolId)) {
                    yield new SymbolInfo(
                        id,
                        fn.isExtern() ? "extern_function" : "function",
                        fn.name(),
                        modulePath,
                        fn.returnType(),
                        fn.effects(),
                        fn.isPublic() ? "public" : "private",
                        fn.signature()
                    );
                }
                yield null;
            }
            case DataDecl data -> {
                var id = modulePath + "." + data.name();
                if (id.equals(symbolId) || data.name().equals(symbolId)) {
                    yield new SymbolInfo(
                        id,
                        "data",
                        data.name(),
                        modulePath,
                        null,
                        List.of(),
                        data.isPublic() ? "pub" : "private",
                        "data " + data.name()
                    );
                }
                yield null;
            }
            case RecordDecl record -> {
                var id = modulePath + "." + record.name();
                if (id.equals(symbolId) || record.name().equals(symbolId)) {
                    yield new SymbolInfo(
                        id,
                        "record",
                        record.name(),
                        modulePath,
                        null,
                        List.of(),
                        record.isPublic() ? "public" : "private",
                        "record " + record.name()
                    );
                }
                yield null;
            }
            case EnumDecl enumDecl -> {
                var id = modulePath + "." + enumDecl.name();
                if (id.equals(symbolId) || enumDecl.name().equals(symbolId)) {
                    yield new SymbolInfo(
                        id,
                        "enum",
                        enumDecl.name(),
                        modulePath,
                        null,
                        List.of(),
                        enumDecl.isPublic() ? "public" : "private",
                        "enum " + enumDecl.name()
                    );
                }
                for (var variant : enumDecl.variants()) {
                    var variantId = id + "." + variant.name();
                    if (variantId.equals(symbolId) || variant.name().equals(symbolId)) {
                        yield new SymbolInfo(
                            variantId,
                            "variant",
                            variant.name(),
                            modulePath,
                            null,
                            List.of(),
                            enumDecl.isPublic() ? "public" : "private",
                            enumDecl.name() + "." + variant.name()
                        );
                    }
                }
                yield null;
            }
            case TypeAliasDecl alias -> {
                var id = modulePath + "." + alias.name();
                if (id.equals(symbolId) || alias.name().equals(symbolId)) {
                    yield new SymbolInfo(
                        id,
                        "type",
                        alias.name(),
                        modulePath,
                        alias.targetType(),
                        List.of(),
                        alias.isPublic() ? "public" : "private",
                        "type " + alias.name() + " = " + alias.targetType()
                    );
                }
                yield null;
            }
            case ProtocolDecl proto -> {
                var id = modulePath + "." + proto.name();
                if (id.equals(symbolId) || proto.name().equals(symbolId)) {
                    yield new SymbolInfo(
                        id,
                        "protocol",
                        proto.name(),
                        modulePath,
                        null,
                        List.of(),
                        proto.isPublic() ? "public" : "private",
                        "protocol " + proto.name()
                    );
                }
                yield null;
            }
            case SpecFnDecl specFn -> {
                var id = modulePath + "." + specFn.name();
                if (id.equals(symbolId) || specFn.name().equals(symbolId)) {
                    yield new SymbolInfo(
                        id,
                        specFn.isPredicate() ? "spec_predicate" : "spec_fn",
                        specFn.name(),
                        modulePath,
                        specFn.returnType(),
                        List.of(),
                        specFn.isPublic() ? "public" : "private",
                        (specFn.isPredicate() ? "spec predicate " : "spec fn ") + specFn.name()
                    );
                }
                yield null;
            }
            case LemmaDecl lemma -> {
                var id = modulePath + "." + lemma.name();
                if (id.equals(symbolId) || lemma.name().equals(symbolId)) {
                    yield new SymbolInfo(
                        id,
                        "lemma",
                        lemma.name(),
                        modulePath,
                        null,
                        List.of(),
                        lemma.isPublic() ? "public" : "private",
                        "lemma " + lemma.name()
                    );
                }
                yield null;
            }
        };
    }
}
