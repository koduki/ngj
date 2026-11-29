package ngj.typechecker;

import ngj.ast.*;

import java.util.*;

/**
 * Single canonical type-alias expander, type-parameter substituter, and field-type resolver
 * shared across all NGJ compiler analysis passes, verification condition generation,
 * obligation collection, and JVM code generation.
 */
public final class TypeNormalizer {
    private final Map<String, TypeAliasDecl> typeAliases;
    private final Map<String, RecordDecl> recordDecls;
    private final Map<String, DataDecl> dataDecls;
    private final Map<String, EnumDecl> enumDecls;

    public TypeNormalizer(
        Map<String, TypeAliasDecl> typeAliases,
        Map<String, RecordDecl> recordDecls,
        Map<String, DataDecl> dataDecls,
        Map<String, EnumDecl> enumDecls
    ) {
        this.typeAliases = typeAliases != null ? Collections.unmodifiableMap(new LinkedHashMap<>(typeAliases)) : Map.of();
        this.recordDecls = recordDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(recordDecls)) : Map.of();
        this.dataDecls = dataDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(dataDecls)) : Map.of();
        this.enumDecls = enumDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(enumDecls)) : Map.of();
    }

    public static TypeNormalizer ofAliases(Map<String, TypeAliasDecl> typeAliases) {
        return new TypeNormalizer(typeAliases, Map.of(), Map.of(), Map.of());
    }

    public static TypeNormalizer fromDecls(
        Map<String, TypeAliasDecl> typeAliases,
        Map<String, TopLevelDecl> typeDecls
    ) {
        Map<String, RecordDecl> recs = new LinkedHashMap<>();
        Map<String, DataDecl> datas = new LinkedHashMap<>();
        Map<String, EnumDecl> enums = new LinkedHashMap<>();
        if (typeDecls != null) {
            for (var entry : typeDecls.entrySet()) {
                TopLevelDecl decl = entry.getValue();
                if (decl instanceof RecordDecl r) recs.put(entry.getKey(), r);
                else if (decl instanceof DataDecl d) datas.put(entry.getKey(), d);
                else if (decl instanceof EnumDecl e) enums.put(entry.getKey(), e);
            }
        }
        return new TypeNormalizer(typeAliases, recs, datas, enums);
    }

    public static TypeNormalizer fromUnits(List<CompilationUnit> units) {
        Map<String, TypeAliasDecl> aliases = new LinkedHashMap<>();
        Map<String, RecordDecl> recs = new LinkedHashMap<>();
        Map<String, DataDecl> datas = new LinkedHashMap<>();
        Map<String, EnumDecl> enums = new LinkedHashMap<>();
        if (units != null) {
            for (CompilationUnit unit : units) {
                for (TopLevelDecl decl : unit.declarations()) {
                    if (decl instanceof TypeAliasDecl ta) aliases.put(ta.name(), ta);
                    else if (decl instanceof RecordDecl r) recs.put(r.name(), r);
                    else if (decl instanceof DataDecl d) datas.put(d.name(), d);
                    else if (decl instanceof EnumDecl e) enums.put(e.name(), e);
                }
            }
        }
        return new TypeNormalizer(aliases, recs, datas, enums);
    }

    public Map<String, TypeAliasDecl> typeAliases() {
        return typeAliases;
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

    /**
     * Recursively expands simple and parameterized type aliases across all {@link TypeExpr}
     * constructs with cycle protection.
     */
    public TypeExpr resolve(TypeExpr type) {
        return resolve(type, new LinkedHashSet<>());
    }

    private TypeExpr resolve(TypeExpr type, Set<String> seen) {
        if (type == null) return null;
        return switch (type) {
            case SimpleTypeExpr s -> {
                TypeAliasDecl alias = typeAliases.get(s.name());
                if (alias != null && seen.add(s.name())) {
                    TypeExpr resolved = resolve(alias.targetType(), seen);
                    seen.remove(s.name());
                    yield resolved;
                }
                yield s;
            }
            case GenericTypeExpr g -> {
                TypeAliasDecl alias = typeAliases.get(g.name());
                if (alias != null && seen.add(g.name())) {
                    Map<String, TypeExpr> subst = new LinkedHashMap<>();
                    for (int i = 0; i < Math.min(alias.typeParams().size(), g.typeArgs().size()); i++) {
                        subst.put(alias.typeParams().get(i), resolve(g.typeArgs().get(i), seen));
                    }
                    TypeExpr substituted = substituteTypeParams(alias.targetType(), subst);
                    TypeExpr resolved = resolve(substituted, seen);
                    seen.remove(g.name());
                    yield resolved;
                }
                List<TypeExpr> args = g.typeArgs().stream().map(a -> resolve(a, seen)).toList();
                yield new GenericTypeExpr(g.name(), args, g.span());
            }
            case UnitTypeExpr u -> u;
            case CapabilityTypeExpr c -> new CapabilityTypeExpr(c.mode(), resolve(c.inner(), seen), c.span());
            case CaptureSetTypeExpr cs -> cs;
            case RefinedTypeExpr r -> new RefinedTypeExpr(
                r.binderName(), resolve(r.baseType(), seen), r.predicate(), r.span());
            case RangeTypeExpr r -> new RangeTypeExpr(
                resolve(r.baseType(), seen), r.lowerBound(), r.upperBound(), r.upperInclusive(), r.span());
            case FunctionTypeExpr f -> new FunctionTypeExpr(
                f.paramTypes().stream().map(p -> resolve(p, seen)).toList(),
                resolve(f.returnType(), seen),
                f.effects(),
                f.captureBounds(),
                f.span()
            );
            case TupleTypeExpr t -> new TupleTypeExpr(
                t.elements().stream().map(e -> resolve(e, seen)).toList(),
                t.span()
            );
        };
    }

    /**
     * Exhaustively substitutes generic type parameters across all {@link TypeExpr} forms.
     */
    public static TypeExpr substituteTypeParams(TypeExpr type, Map<String, TypeExpr> subst) {
        if (type == null || subst == null || subst.isEmpty()) return type;
        return switch (type) {
            case SimpleTypeExpr s -> subst.getOrDefault(s.name(), s);
            case GenericTypeExpr g -> new GenericTypeExpr(
                g.name(),
                g.typeArgs().stream().map(a -> substituteTypeParams(a, subst)).toList(),
                g.span()
            );
            case UnitTypeExpr u -> u;
            case CapabilityTypeExpr c -> new CapabilityTypeExpr(
                c.mode(), substituteTypeParams(c.inner(), subst), c.span());
            case CaptureSetTypeExpr cs -> cs;
            case RefinedTypeExpr r -> new RefinedTypeExpr(
                r.binderName(), substituteTypeParams(r.baseType(), subst), r.predicate(), r.span());
            case RangeTypeExpr r -> new RangeTypeExpr(
                substituteTypeParams(r.baseType(), subst),
                r.lowerBound(), r.upperBound(), r.upperInclusive(), r.span());
            case FunctionTypeExpr f -> new FunctionTypeExpr(
                f.paramTypes().stream().map(p -> substituteTypeParams(p, subst)).toList(),
                substituteTypeParams(f.returnType(), subst),
                f.effects(),
                f.captureBounds(),
                f.span()
            );
            case TupleTypeExpr t -> new TupleTypeExpr(
                t.elements().stream().map(e -> substituteTypeParams(e, subst)).toList(),
                t.span()
            );
        };
    }

    /**
     * Resolves aliases and peels outer capability/refinement/range wrappers to expose
     * the underlying structural carrier type.
     */
    public TypeExpr unwrapToCarrier(TypeExpr type) {
        TypeExpr cur = resolve(type);
        while (cur != null) {
            if (cur instanceof CapabilityTypeExpr c) {
                cur = resolve(c.inner());
            } else if (cur instanceof RefinedTypeExpr r) {
                cur = resolve(r.baseType());
            } else if (cur instanceof RangeTypeExpr r) {
                cur = resolve(r.baseType());
            } else {
                break;
            }
        }
        return cur;
    }

    /**
     * Resolves a field type on a record, data declaration, or tuple (numeric index field),
     * automatically expanding type aliases and capability/refinement wrappers.
     */
    public TypeExpr resolveFieldType(TypeExpr ownerType, String fieldName) {
        if (ownerType == null || fieldName == null) return null;
        TypeExpr carrier = unwrapToCarrier(ownerType);
        if (carrier == null) return null;
        return switch (carrier) {
            case TupleTypeExpr tup -> {
                try {
                    int idx = Integer.parseInt(fieldName);
                    if (idx >= 0 && idx < tup.elements().size()) {
                        yield resolve(tup.elements().get(idx));
                    }
                } catch (NumberFormatException ignored) {
                    // non-numeric field on tuple
                }
                yield null;
            }
            case SimpleTypeExpr s -> resolveNamedDeclField(s.name(), fieldName);
            case GenericTypeExpr g -> resolveNamedDeclField(g.name(), fieldName);
            case UnitTypeExpr _, CapabilityTypeExpr _, CaptureSetTypeExpr _,
                 RefinedTypeExpr _, RangeTypeExpr _, FunctionTypeExpr _ -> null;
        };
    }

    private TypeExpr resolveNamedDeclField(String typeName, String fieldName) {
        RecordDecl rec = recordDecls.get(typeName);
        if (rec != null) {
            for (Param p : rec.params()) {
                if (p.name().equals(fieldName)) {
                    return resolve(p.type());
                }
            }
        }
        DataDecl data = dataDecls.get(typeName);
        if (data != null) {
            for (FieldDecl f : data.fields()) {
                if (f.name().equals(fieldName)) {
                    return resolve(f.type());
                }
            }
        }
        return null;
    }
}
