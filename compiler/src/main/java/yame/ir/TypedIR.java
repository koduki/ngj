package yame.ir;

import yame.ast.LemmaDecl;
import yame.ast.ProtocolDecl;
import yame.ast.SpecFnDecl;
import yame.ast.TypeAliasDecl;
import yame.typechecker.TypedProgram;
import yame.typechecker.protocol.ProtocolAutomaton;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Typed IR metadata produced by {@link yame.typechecker.TypeChecker} for
 * downstream codegen, inspection, and verification gates.
 */
public final class TypedIR {
    private final Map<String, TypeAliasDecl> typeAliases;
    private final Map<String, ProtocolDecl> protocols;
    private final Map<String, ProtocolAutomaton> protocolAutomata;
    private final Map<String, SpecFnDecl> specFunctions;
    private final Map<String, LemmaDecl> lemmas;
    private final Set<String> boundarySchemaTypes;
    private final TypedProgram typedProgram;

    public TypedIR(
        Map<String, TypeAliasDecl> typeAliases,
        Map<String, ProtocolDecl> protocols,
        Map<String, ProtocolAutomaton> protocolAutomata,
        Map<String, SpecFnDecl> specFunctions,
        Map<String, LemmaDecl> lemmas,
        Set<String> boundarySchemaTypes
    ) {
        this(typeAliases, protocols, protocolAutomata, specFunctions, lemmas, boundarySchemaTypes, TypedProgram.empty());
    }

    public TypedIR(
        Map<String, TypeAliasDecl> typeAliases,
        Map<String, ProtocolDecl> protocols,
        Map<String, ProtocolAutomaton> protocolAutomata,
        Map<String, SpecFnDecl> specFunctions,
        Map<String, LemmaDecl> lemmas,
        Set<String> boundarySchemaTypes,
        TypedProgram typedProgram
    ) {
        this.typeAliases = Collections.unmodifiableMap(new LinkedHashMap<>(typeAliases));
        this.protocols = Collections.unmodifiableMap(new LinkedHashMap<>(protocols));
        this.protocolAutomata = Collections.unmodifiableMap(new LinkedHashMap<>(protocolAutomata));
        this.specFunctions = Collections.unmodifiableMap(new LinkedHashMap<>(specFunctions));
        this.lemmas = Collections.unmodifiableMap(new LinkedHashMap<>(lemmas));
        this.boundarySchemaTypes = Collections.unmodifiableSet(new LinkedHashSet<>(boundarySchemaTypes));
        this.typedProgram = typedProgram != null ? typedProgram : TypedProgram.empty();
    }

    public static TypedIR empty() {
        return new TypedIR(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Set.of(), TypedProgram.empty());
    }

    public Map<String, TypeAliasDecl> typeAliases() {
        return typeAliases;
    }

    public Map<String, ProtocolDecl> protocols() {
        return protocols;
    }

    public Map<String, ProtocolAutomaton> protocolAutomata() {
        return protocolAutomata;
    }

    public Map<String, SpecFnDecl> specFunctions() {
        return specFunctions;
    }

    public Map<String, LemmaDecl> lemmas() {
        return lemmas;
    }

    public Set<String> boundarySchemaTypes() {
        return boundarySchemaTypes;
    }

    public TypedProgram typedProgram() {
        return typedProgram;
    }
}
