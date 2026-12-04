package yame.typechecker;

import yame.ast.*;

import java.util.*;

/**
 * Shared front-end semantic table produced by {@link TypeChecker} after Pass 2
 * and consumed by all Phase 2–4 specialized checkers, verification condition
 * generators, and code generation.
 *
 * Eliminates ad-hoc per-pass expression type inference and duplicate type-alias
 * expansion by exposing a single canonical {@link TypeNormalizer} alongside
 * the resolved {@code Expr -> TypeExpr} map, cross-module qualified symbol
 * targets, and {@code @java_adapter} descriptors recorded during type checking.
 */
public final class TypedProgram {
    private final TypeNormalizer normalizer;
    private final IdentityHashMap<Expr, TypeExpr> exprTypes;
    private final Map<String, FnDecl> fnDecls;
    private final Map<String, RecordDecl> recordDecls;
    private final Map<String, DataDecl> dataDecls;
    private final Map<String, EnumDecl> enumDecls;
    private final Map<String, ProtocolDecl> protocolDecls;
    private final Map<String, SpecFnDecl> specFnDecls;
    private final Map<String, TypeAliasDecl> typeAliases;

    private final IdentityHashMap<TopLevelDecl, String> declModules;
    private final IdentityHashMap<CallExpr, FnDecl> callTargets;
    private final IdentityHashMap<CallExpr, TopLevelDecl> callConstructorTargets;
    private final IdentityHashMap<ConstructorExpr, TopLevelDecl> constructorTargets;
    private final IdentityHashMap<ConstructorPattern, TopLevelDecl> patternTargets;
    private final IdentityHashMap<TypeExpr, TopLevelDecl> typeTargets;
    private final IdentityHashMap<FnDecl, JavaInteropResolver.ResolvedJavaAdapter> javaAdapters;
    private final Map<String, FnDecl> qualifiedFnDecls;
    private final Map<String, RecordDecl> qualifiedRecordDecls;
    private final Map<String, DataDecl> qualifiedDataDecls;
    private final Map<String, EnumDecl> qualifiedEnumDecls;
    private final Map<String, TypeAliasDecl> qualifiedTypeAliases;
    private final Map<String, ProtocolDecl> qualifiedProtocolDecls;
    private final Map<String, SpecFnDecl> qualifiedSpecFnDecls;

    public TypedProgram(
        TypeNormalizer normalizer,
        IdentityHashMap<Expr, TypeExpr> exprTypes,
        Map<String, FnDecl> fnDecls,
        Map<String, RecordDecl> recordDecls,
        Map<String, DataDecl> dataDecls,
        Map<String, EnumDecl> enumDecls,
        Map<String, ProtocolDecl> protocolDecls,
        Map<String, SpecFnDecl> specFnDecls,
        Map<String, TypeAliasDecl> typeAliases
    ) {
        this(
            normalizer,
            exprTypes,
            fnDecls,
            recordDecls,
            dataDecls,
            enumDecls,
            protocolDecls,
            specFnDecls,
            typeAliases,
            new IdentityHashMap<>(),
            new IdentityHashMap<>(),
            new IdentityHashMap<>(),
            new IdentityHashMap<>(),
            new IdentityHashMap<>(),
            new IdentityHashMap<>(),
            new IdentityHashMap<>(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of()
        );
    }

    public TypedProgram(
        TypeNormalizer normalizer,
        IdentityHashMap<Expr, TypeExpr> exprTypes,
        Map<String, FnDecl> fnDecls,
        Map<String, RecordDecl> recordDecls,
        Map<String, DataDecl> dataDecls,
        Map<String, EnumDecl> enumDecls,
        Map<String, ProtocolDecl> protocolDecls,
        Map<String, SpecFnDecl> specFnDecls,
        Map<String, TypeAliasDecl> typeAliases,
        IdentityHashMap<TopLevelDecl, String> declModules,
        IdentityHashMap<CallExpr, FnDecl> callTargets,
        IdentityHashMap<ConstructorExpr, TopLevelDecl> constructorTargets,
        IdentityHashMap<ConstructorPattern, TopLevelDecl> patternTargets,
        IdentityHashMap<TypeExpr, TopLevelDecl> typeTargets,
        IdentityHashMap<FnDecl, JavaInteropResolver.ResolvedJavaAdapter> javaAdapters,
        Map<String, FnDecl> qualifiedFnDecls,
        Map<String, RecordDecl> qualifiedRecordDecls,
        Map<String, DataDecl> qualifiedDataDecls,
        Map<String, EnumDecl> qualifiedEnumDecls,
        Map<String, TypeAliasDecl> qualifiedTypeAliases
    ) {
        this(
            normalizer,
            exprTypes,
            fnDecls,
            recordDecls,
            dataDecls,
            enumDecls,
            protocolDecls,
            specFnDecls,
            typeAliases,
            declModules,
            callTargets,
            new IdentityHashMap<>(),
            constructorTargets,
            patternTargets,
            typeTargets,
            javaAdapters,
            qualifiedFnDecls,
            qualifiedRecordDecls,
            qualifiedDataDecls,
            qualifiedEnumDecls,
            qualifiedTypeAliases,
            Map.of(),
            Map.of()
        );
    }

    public TypedProgram(
        TypeNormalizer normalizer,
        IdentityHashMap<Expr, TypeExpr> exprTypes,
        Map<String, FnDecl> fnDecls,
        Map<String, RecordDecl> recordDecls,
        Map<String, DataDecl> dataDecls,
        Map<String, EnumDecl> enumDecls,
        Map<String, ProtocolDecl> protocolDecls,
        Map<String, SpecFnDecl> specFnDecls,
        Map<String, TypeAliasDecl> typeAliases,
        IdentityHashMap<TopLevelDecl, String> declModules,
        IdentityHashMap<CallExpr, FnDecl> callTargets,
        IdentityHashMap<CallExpr, TopLevelDecl> callConstructorTargets,
        IdentityHashMap<ConstructorExpr, TopLevelDecl> constructorTargets,
        IdentityHashMap<ConstructorPattern, TopLevelDecl> patternTargets,
        IdentityHashMap<TypeExpr, TopLevelDecl> typeTargets,
        IdentityHashMap<FnDecl, JavaInteropResolver.ResolvedJavaAdapter> javaAdapters,
        Map<String, FnDecl> qualifiedFnDecls,
        Map<String, RecordDecl> qualifiedRecordDecls,
        Map<String, DataDecl> qualifiedDataDecls,
        Map<String, EnumDecl> qualifiedEnumDecls,
        Map<String, TypeAliasDecl> qualifiedTypeAliases,
        Map<String, ProtocolDecl> qualifiedProtocolDecls,
        Map<String, SpecFnDecl> qualifiedSpecFnDecls
    ) {
        this.normalizer = normalizer != null ? normalizer : TypeNormalizer.ofAliases(typeAliases);
        this.exprTypes = exprTypes != null ? new IdentityHashMap<>(exprTypes) : new IdentityHashMap<>();
        this.fnDecls = fnDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(fnDecls)) : Map.of();
        this.recordDecls = recordDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(recordDecls)) : Map.of();
        this.dataDecls = dataDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(dataDecls)) : Map.of();
        this.enumDecls = enumDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(enumDecls)) : Map.of();
        this.protocolDecls = protocolDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(protocolDecls)) : Map.of();
        this.specFnDecls = specFnDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(specFnDecls)) : Map.of();
        this.typeAliases = typeAliases != null ? Collections.unmodifiableMap(new LinkedHashMap<>(typeAliases)) : Map.of();

        this.declModules = declModules != null ? new IdentityHashMap<>(declModules) : new IdentityHashMap<>();
        this.callTargets = callTargets != null ? new IdentityHashMap<>(callTargets) : new IdentityHashMap<>();
        this.callConstructorTargets = callConstructorTargets != null ? new IdentityHashMap<>(callConstructorTargets) : new IdentityHashMap<>();
        this.constructorTargets = constructorTargets != null ? new IdentityHashMap<>(constructorTargets) : new IdentityHashMap<>();
        this.patternTargets = patternTargets != null ? new IdentityHashMap<>(patternTargets) : new IdentityHashMap<>();
        this.typeTargets = typeTargets != null ? new IdentityHashMap<>(typeTargets) : new IdentityHashMap<>();
        this.javaAdapters = javaAdapters != null ? new IdentityHashMap<>(javaAdapters) : new IdentityHashMap<>();
        this.qualifiedFnDecls = qualifiedFnDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(qualifiedFnDecls)) : Map.of();
        this.qualifiedRecordDecls = qualifiedRecordDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(qualifiedRecordDecls)) : Map.of();
        this.qualifiedDataDecls = qualifiedDataDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(qualifiedDataDecls)) : Map.of();
        this.qualifiedEnumDecls = qualifiedEnumDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(qualifiedEnumDecls)) : Map.of();
        this.qualifiedTypeAliases = qualifiedTypeAliases != null ? Collections.unmodifiableMap(new LinkedHashMap<>(qualifiedTypeAliases)) : Map.of();
        this.qualifiedProtocolDecls = qualifiedProtocolDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(qualifiedProtocolDecls)) : Map.of();
        this.qualifiedSpecFnDecls = qualifiedSpecFnDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(qualifiedSpecFnDecls)) : Map.of();
    }

    public static TypedProgram empty() {
        return new TypedProgram(
            TypeNormalizer.ofAliases(Map.of()),
            new IdentityHashMap<>(),
            Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of()
        );
    }

    /**
     * Builds a declaration-indexed {@link TypedProgram} directly from parsed compilation units
     * (used as a safe fallback when specialized checkers are invoked standalone in unit tests).
     */
    public static TypedProgram fromUnits(List<CompilationUnit> units) {
        Map<String, FnDecl> fns = new LinkedHashMap<>();
        Map<String, RecordDecl> recs = new LinkedHashMap<>();
        Map<String, DataDecl> datas = new LinkedHashMap<>();
        Map<String, EnumDecl> enums = new LinkedHashMap<>();
        Map<String, ProtocolDecl> protos = new LinkedHashMap<>();
        Map<String, SpecFnDecl> specs = new LinkedHashMap<>();
        Map<String, TypeAliasDecl> aliases = new LinkedHashMap<>();

        IdentityHashMap<TopLevelDecl, String> declMods = new IdentityHashMap<>();
        Map<String, FnDecl> qFns = new LinkedHashMap<>();
        Map<String, RecordDecl> qRecs = new LinkedHashMap<>();
        Map<String, DataDecl> qDatas = new LinkedHashMap<>();
        Map<String, EnumDecl> qEnums = new LinkedHashMap<>();
        Map<String, TypeAliasDecl> qAliases = new LinkedHashMap<>();
        Map<String, ProtocolDecl> qProtos = new LinkedHashMap<>();
        Map<String, SpecFnDecl> qSpecs = new LinkedHashMap<>();

        if (units != null) {
            for (CompilationUnit unit : units) {
                String mod = unit.modulePath() != null ? unit.modulePath() : "";
                for (TopLevelDecl decl : unit.declarations()) {
                    declMods.put(decl, mod);
                    if (decl instanceof FnDecl fn) {
                        fns.putIfAbsent(fn.name(), fn);
                        qFns.put(qualify(mod, fn.name()), fn);
                    } else if (decl instanceof RecordDecl r) {
                        recs.putIfAbsent(r.name(), r);
                        qRecs.put(qualify(mod, r.name()), r);
                    } else if (decl instanceof DataDecl d) {
                        datas.putIfAbsent(d.name(), d);
                        qDatas.put(qualify(mod, d.name()), d);
                    } else if (decl instanceof EnumDecl e) {
                        enums.putIfAbsent(e.name(), e);
                        qEnums.put(qualify(mod, e.name()), e);
                    } else if (decl instanceof ProtocolDecl p) {
                        protos.putIfAbsent(p.name(), p);
                        qProtos.put(qualify(mod, p.name()), p);
                    } else if (decl instanceof SpecFnDecl s) {
                        specs.putIfAbsent(s.name(), s);
                        qSpecs.put(qualify(mod, s.name()), s);
                    } else if (decl instanceof TypeAliasDecl ta) {
                        aliases.putIfAbsent(ta.name(), ta);
                        qAliases.put(qualify(mod, ta.name()), ta);
                    }
                }
            }
        }
        TypeNormalizer norm = new TypeNormalizer(
            aliases, recs, datas, enums,
            new IdentityHashMap<>(), declMods, qAliases, qRecs, qDatas, qEnums
        );
        return new TypedProgram(
            norm,
            new IdentityHashMap<>(),
            fns, recs, datas, enums, protos, specs, aliases,
            declMods,
            new IdentityHashMap<>(),
            new IdentityHashMap<>(),
            new IdentityHashMap<>(),
            new IdentityHashMap<>(),
            new IdentityHashMap<>(),
            new IdentityHashMap<>(),
            qFns, qRecs, qDatas, qEnums, qAliases, qProtos, qSpecs
        );
    }

    private static String qualify(String modulePath, String name) {
        return (modulePath == null || modulePath.isEmpty()) ? name : modulePath + "." + name;
    }

    public TypeNormalizer normalizer() {
        return normalizer;
    }

    public TypeExpr rawTypeOf(Expr expr) {
        Expr cur = expr;
        while (cur != null) {
            TypeExpr t = exprTypes.get(cur);
            if (t != null) return t;
            if (cur instanceof ParenExpr p) {
                cur = p.inner();
            } else {
                break;
            }
        }
        return null;
    }

    public TypeExpr typeOf(Expr expr) {
        TypeExpr raw = rawTypeOf(expr);
        return raw != null ? normalizer.resolve(raw) : null;
    }

    public TypeExpr resolveAlias(TypeExpr type) {
        return normalizer.resolve(type);
    }

    public TypeExpr resolveFieldType(TypeExpr ownerType, String fieldName) {
        return normalizer.resolveFieldType(ownerType, fieldName);
    }

    public Map<String, FnDecl> fnDecls() {
        return fnDecls;
    }

    public Map<String, RecordDecl> recordDecls() {
        return recordDecls;
    }

    public Map<String, DataDecl> dataDecls() {
        return dataDecls;
    }

    public Map<String, EnumDecl> enumDecls() {
        return enumDecls;
    }

    public Map<String, ProtocolDecl> protocolDecls() {
        return protocolDecls;
    }

    public Map<String, SpecFnDecl> specFnDecls() {
        return specFnDecls;
    }

    public Map<String, TypeAliasDecl> typeAliases() {
        return typeAliases;
    }

    public String moduleOf(TopLevelDecl decl) {
        return decl != null ? declModules.get(decl) : null;
    }

    public String qualifiedName(TopLevelDecl decl) {
        if (decl == null) return null;
        String mod = moduleOf(decl);
        String name = switch (decl) {
            case FnDecl fn -> fn.name();
            case RecordDecl r -> r.name();
            case DataDecl d -> d.name();
            case EnumDecl e -> e.name();
            case TypeAliasDecl ta -> ta.name();
            case ProtocolDecl p -> p.name();
            case SpecFnDecl s -> s.name();
            case LemmaDecl l -> l.name();
        };
        return qualify(mod, name);
    }

    public FnDecl resolveCallTarget(CallExpr call) {
        return call != null ? callTargets.get(call) : null;
    }

    public TopLevelDecl resolveCallConstructorTarget(CallExpr call) {
        return call != null ? callConstructorTargets.get(call) : null;
    }

    public TopLevelDecl resolveConstructorTarget(ConstructorExpr ctor) {
        return ctor != null ? constructorTargets.get(ctor) : null;
    }

    public TopLevelDecl resolvePatternTarget(ConstructorPattern pat) {
        return pat != null ? patternTargets.get(pat) : null;
    }

    public TopLevelDecl resolveTypeTarget(TypeExpr type) {
        return type != null ? typeTargets.get(type) : null;
    }

    public IdentityHashMap<TypeExpr, TopLevelDecl> typeTargets() {
        return new IdentityHashMap<>(typeTargets);
    }

    public IdentityHashMap<TopLevelDecl, String> declModules() {
        return new IdentityHashMap<>(declModules);
    }

    public JavaInteropResolver.ResolvedJavaAdapter resolveJavaAdapter(FnDecl fn) {
        return fn != null ? javaAdapters.get(fn) : null;
    }

    public Map<String, FnDecl> qualifiedFnDecls() {
        return qualifiedFnDecls;
    }

    public Map<String, RecordDecl> qualifiedRecordDecls() {
        return qualifiedRecordDecls;
    }

    public Map<String, DataDecl> qualifiedDataDecls() {
        return qualifiedDataDecls;
    }

    public Map<String, EnumDecl> qualifiedEnumDecls() {
        return qualifiedEnumDecls;
    }

    public Map<String, TypeAliasDecl> qualifiedTypeAliases() {
        return qualifiedTypeAliases;
    }

    public Map<String, ProtocolDecl> qualifiedProtocolDecls() {
        return qualifiedProtocolDecls;
    }

    public Map<String, SpecFnDecl> qualifiedSpecFnDecls() {
        return qualifiedSpecFnDecls;
    }

    public int recordedExprCount() {
        return exprTypes.size();
    }
}
