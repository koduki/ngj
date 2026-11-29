package ngj.typechecker;

import ngj.ast.*;

import java.util.*;

/**
 * Shared front-end semantic table produced by {@link TypeChecker} after Pass 2
 * and consumed by all Phase 2–4 specialized checkers, verification condition
 * generators, and code generation.
 *
 * Eliminates ad-hoc per-pass expression type inference and duplicate type-alias
 * expansion by exposing a single canonical {@link TypeNormalizer} alongside
 * the resolved {@code Expr -> TypeExpr} map recorded during type checking.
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
        this.normalizer = normalizer != null ? normalizer : TypeNormalizer.ofAliases(typeAliases);
        this.exprTypes = exprTypes != null ? new IdentityHashMap<>(exprTypes) : new IdentityHashMap<>();
        this.fnDecls = fnDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(fnDecls)) : Map.of();
        this.recordDecls = recordDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(recordDecls)) : Map.of();
        this.dataDecls = dataDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(dataDecls)) : Map.of();
        this.enumDecls = enumDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(enumDecls)) : Map.of();
        this.protocolDecls = protocolDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(protocolDecls)) : Map.of();
        this.specFnDecls = specFnDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(specFnDecls)) : Map.of();
        this.typeAliases = typeAliases != null ? Collections.unmodifiableMap(new LinkedHashMap<>(typeAliases)) : Map.of();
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
        if (units != null) {
            for (CompilationUnit unit : units) {
                for (TopLevelDecl decl : unit.declarations()) {
                    if (decl instanceof FnDecl fn) fns.put(fn.name(), fn);
                    else if (decl instanceof RecordDecl r) recs.put(r.name(), r);
                    else if (decl instanceof DataDecl d) datas.put(d.name(), d);
                    else if (decl instanceof EnumDecl e) enums.put(e.name(), e);
                    else if (decl instanceof ProtocolDecl p) protos.put(p.name(), p);
                    else if (decl instanceof SpecFnDecl s) specs.put(s.name(), s);
                    else if (decl instanceof TypeAliasDecl ta) aliases.put(ta.name(), ta);
                }
            }
        }
        TypeNormalizer norm = new TypeNormalizer(aliases, recs, datas, enums);
        return new TypedProgram(norm, new IdentityHashMap<>(), fns, recs, datas, enums, protos, specs, aliases);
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

    public int recordedExprCount() {
        return exprTypes.size();
    }
}
