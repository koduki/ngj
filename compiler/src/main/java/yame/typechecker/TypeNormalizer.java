package yame.typechecker;

import yame.ast.*;

import java.util.*;

/**
 * Single canonical type-alias expander, type-parameter substituter, and field-type resolver
 * shared across all YAME compiler analysis passes, verification condition generation,
 * obligation collection, and JVM code generation.
 */
public final class TypeNormalizer {
    private final Map<String, TypeAliasDecl> typeAliases;
    private final Map<String, RecordDecl> recordDecls;
    private final Map<String, DataDecl> dataDecls;
    private final Map<String, EnumDecl> enumDecls;
    private final IdentityHashMap<TypeExpr, TopLevelDecl> typeTargets;
    private final IdentityHashMap<TopLevelDecl, String> declModules;
    private final Map<String, TypeAliasDecl> qualifiedTypeAliases;
    private final Map<String, RecordDecl> qualifiedRecordDecls;
    private final Map<String, DataDecl> qualifiedDataDecls;
    private final Map<String, EnumDecl> qualifiedEnumDecls;
    private final boolean hasResolvedTypeTargets;

    public TypeNormalizer(
        Map<String, TypeAliasDecl> typeAliases,
        Map<String, RecordDecl> recordDecls,
        Map<String, DataDecl> dataDecls,
        Map<String, EnumDecl> enumDecls
    ) {
        this(typeAliases, recordDecls, dataDecls, enumDecls,
            new IdentityHashMap<>(), new IdentityHashMap<>(),
            Map.of(), Map.of(), Map.of(), Map.of(), false);
    }

    public TypeNormalizer(
        Map<String, TypeAliasDecl> typeAliases,
        Map<String, RecordDecl> recordDecls,
        Map<String, DataDecl> dataDecls,
        Map<String, EnumDecl> enumDecls,
        IdentityHashMap<TypeExpr, TopLevelDecl> typeTargets,
        IdentityHashMap<TopLevelDecl, String> declModules,
        Map<String, TypeAliasDecl> qualifiedTypeAliases,
        Map<String, RecordDecl> qualifiedRecordDecls,
        Map<String, DataDecl> qualifiedDataDecls,
        Map<String, EnumDecl> qualifiedEnumDecls
    ) {
        this(
            typeAliases, recordDecls, dataDecls, enumDecls,
            typeTargets, declModules,
            qualifiedTypeAliases, qualifiedRecordDecls, qualifiedDataDecls, qualifiedEnumDecls,
            typeTargets != null && !typeTargets.isEmpty()
        );
    }

    public TypeNormalizer(
        Map<String, TypeAliasDecl> typeAliases,
        Map<String, RecordDecl> recordDecls,
        Map<String, DataDecl> dataDecls,
        Map<String, EnumDecl> enumDecls,
        IdentityHashMap<TypeExpr, TopLevelDecl> typeTargets,
        IdentityHashMap<TopLevelDecl, String> declModules,
        Map<String, TypeAliasDecl> qualifiedTypeAliases,
        Map<String, RecordDecl> qualifiedRecordDecls,
        Map<String, DataDecl> qualifiedDataDecls,
        Map<String, EnumDecl> qualifiedEnumDecls,
        boolean hasResolvedTypeTargets
    ) {
        this.typeAliases = typeAliases != null ? Collections.unmodifiableMap(new LinkedHashMap<>(typeAliases)) : Map.of();
        this.recordDecls = recordDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(recordDecls)) : Map.of();
        this.dataDecls = dataDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(dataDecls)) : Map.of();
        this.enumDecls = enumDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(enumDecls)) : Map.of();
        this.typeTargets = typeTargets != null ? new IdentityHashMap<>(typeTargets) : new IdentityHashMap<>();
        this.declModules = declModules != null ? new IdentityHashMap<>(declModules) : new IdentityHashMap<>();
        this.qualifiedTypeAliases = qualifiedTypeAliases != null ? Collections.unmodifiableMap(new LinkedHashMap<>(qualifiedTypeAliases)) : Map.of();
        this.qualifiedRecordDecls = qualifiedRecordDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(qualifiedRecordDecls)) : Map.of();
        this.qualifiedDataDecls = qualifiedDataDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(qualifiedDataDecls)) : Map.of();
        this.qualifiedEnumDecls = qualifiedEnumDecls != null ? Collections.unmodifiableMap(new LinkedHashMap<>(qualifiedEnumDecls)) : Map.of();
        this.hasResolvedTypeTargets = hasResolvedTypeTargets;
    }

    private static String qualify(String modulePath, String name) {
        return (modulePath == null || modulePath.isEmpty()) ? name : modulePath + "." + name;
    }

    public static TypeNormalizer ofAliases(Map<String, TypeAliasDecl> typeAliases) {
        return new TypeNormalizer(typeAliases, Map.of(), Map.of(), Map.of());
    }

    public TopLevelDecl resolveTypeTarget(TypeExpr type) {
        return type != null ? typeTargets.get(type) : null;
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
        IdentityHashMap<TopLevelDecl, String> declMods = new IdentityHashMap<>();
        Map<String, TypeAliasDecl> qAliases = new LinkedHashMap<>();
        Map<String, RecordDecl> qRecs = new LinkedHashMap<>();
        Map<String, DataDecl> qDatas = new LinkedHashMap<>();
        Map<String, EnumDecl> qEnums = new LinkedHashMap<>();
        if (units != null) {
            for (CompilationUnit unit : units) {
                String mod = unit.modulePath() != null ? unit.modulePath() : "";
                for (TopLevelDecl decl : unit.declarations()) {
                    declMods.put(decl, mod);
                    if (decl instanceof TypeAliasDecl ta) {
                        aliases.putIfAbsent(ta.name(), ta);
                        qAliases.put(qualify(mod, ta.name()), ta);
                    } else if (decl instanceof RecordDecl r) {
                        recs.putIfAbsent(r.name(), r);
                        qRecs.put(qualify(mod, r.name()), r);
                    } else if (decl instanceof DataDecl d) {
                        datas.putIfAbsent(d.name(), d);
                        qDatas.put(qualify(mod, d.name()), d);
                    } else if (decl instanceof EnumDecl e) {
                        enums.putIfAbsent(e.name(), e);
                        qEnums.put(qualify(mod, e.name()), e);
                    }
                }
            }
        }
        return new TypeNormalizer(aliases, recs, datas, enums,
            new IdentityHashMap<>(), declMods, qAliases, qRecs, qDatas, qEnums);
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
        return resolve(type, new LinkedHashSet<>(), null);
    }

    private static final Set<String> BUILTIN_TYPE_NAMES = Set.of(
        "Int", "Long", "Bool", "String", "Unit", "Byte", "Float", "Double",
        "Option", "Result", "List", "Map", "Pair", "Secret", "Untrusted",
        "Validated", "Budget", "Arena", "AdapterError", "ValidationError", "MathInt"
    );

    private TypeAliasDecl findTypeAlias(TypeExpr typeNode, String name, String moduleContext) {
        TopLevelDecl target = typeTargets.get(typeNode);
        if (target != null) {
            return target instanceof TypeAliasDecl ta ? ta : null;
        }
        if (moduleContext != null) {
            TypeAliasDecl modAlias = qualifiedTypeAliases.get(qualify(moduleContext, name));
            if (modAlias != null) return modAlias;
            return null;
        }
        TypeAliasDecl qAlias = qualifiedTypeAliases.get(name);
        if (qAlias != null) return qAlias;
        if (!qualifiedTypeAliases.isEmpty() && BUILTIN_TYPE_NAMES.contains(name)) {
            return null;
        }
        return typeAliases.get(name);
    }

    private TypeExpr resolve(TypeExpr type, Set<String> seen, String moduleContext) {
        if (type == null) return null;
        return switch (type) {
            case SimpleTypeExpr s -> {
                TypeAliasDecl alias = findTypeAlias(s, s.name(), moduleContext);
                if (alias != null) {
                    String aliasMod = declModules.get(alias);
                    String seenKey = (aliasMod != null && !aliasMod.isEmpty())
                        ? aliasMod + "." + alias.name()
                        : alias.name();
                    if (seen.add(seenKey)) {
                        TypeExpr resolved = resolve(alias.targetType(), seen, aliasMod);
                        seen.remove(seenKey);
                        yield resolved;
                    }
                }
                yield s;
            }
            case GenericTypeExpr g -> {
                TypeAliasDecl alias = findTypeAlias(g, g.name(), moduleContext);
                if (alias != null) {
                    String aliasMod = declModules.get(alias);
                    String seenKey = (aliasMod != null && !aliasMod.isEmpty())
                        ? aliasMod + "." + alias.name()
                        : alias.name();
                    if (seen.add(seenKey)) {
                        Map<String, TypeExpr> subst = new LinkedHashMap<>();
                        for (int i = 0; i < Math.min(alias.typeParams().size(), g.typeArgs().size()); i++) {
                            subst.put(alias.typeParams().get(i), resolve(g.typeArgs().get(i), seen, moduleContext));
                        }
                        TypeExpr substituted = substituteTypeParams(alias.targetType(), subst, typeTargets);
                        TypeExpr resolved = resolve(substituted, seen, aliasMod);
                        seen.remove(seenKey);
                        yield resolved;
                    }
                }
                TopLevelDecl target = typeTargets.get(g);
                if (target instanceof ProtocolDecl) {
                    yield g;
                }
                List<TypeExpr> args = g.typeArgs().stream().map(a -> resolve(a, seen, moduleContext)).toList();
                boolean changed = false;
                for (int i = 0; i < args.size(); i++) {
                    if (args.get(i) != g.typeArgs().get(i)) {
                        changed = true;
                        break;
                    }
                }
                if (!changed) {
                    yield g;
                }
                GenericTypeExpr resolved = new GenericTypeExpr(g.name(), args, g.span());
                if (target != null) {
                    typeTargets.put(resolved, target);
                }
                yield resolved;
            }
            case UnitTypeExpr u -> u;
            case CapabilityTypeExpr c -> {
                TypeExpr inner = resolve(c.inner(), seen, moduleContext);
                yield inner == c.inner() ? c : new CapabilityTypeExpr(c.mode(), inner, c.span());
            }
            case CaptureSetTypeExpr cs -> cs;
            case RefinedTypeExpr r -> {
                TypeExpr base = resolve(r.baseType(), seen, moduleContext);
                yield base == r.baseType() ? r : new RefinedTypeExpr(r.binderName(), base, r.predicate(), r.span());
            }
            case RangeTypeExpr r -> {
                TypeExpr base = resolve(r.baseType(), seen, moduleContext);
                yield base == r.baseType() ? r : new RangeTypeExpr(
                    base, r.lowerBound(), r.upperBound(), r.upperInclusive(), r.span());
            }
            case FunctionTypeExpr f -> new FunctionTypeExpr(
                f.paramTypes().stream().map(p -> resolve(p, seen, moduleContext)).toList(),
                resolve(f.returnType(), seen, moduleContext),
                f.effects(),
                f.captureBounds(),
                f.span()
            );
            case TupleTypeExpr t -> new TupleTypeExpr(
                t.elements().stream().map(e -> resolve(e, seen, moduleContext)).toList(),
                t.span()
            );
        };
    }

    /**
     * Exhaustively substitutes generic type parameters across all {@link TypeExpr} forms.
     */
    public static TypeExpr substituteTypeParams(TypeExpr type, Map<String, TypeExpr> subst) {
        return substituteTypeParams(type, subst, null);
    }

    private static TypeExpr substituteTypeParams(
        TypeExpr type,
        Map<String, TypeExpr> subst,
        IdentityHashMap<TypeExpr, TopLevelDecl> typeTargets
    ) {
        if (type == null || subst == null || subst.isEmpty()) return type;
        return switch (type) {
            case SimpleTypeExpr s -> subst.getOrDefault(s.name(), s);
            case GenericTypeExpr g -> {
                GenericTypeExpr substituted = new GenericTypeExpr(
                    g.name(),
                    g.typeArgs().stream().map(a -> substituteTypeParams(a, subst, typeTargets)).toList(),
                    g.span()
                );
                TopLevelDecl target = typeTargets != null ? typeTargets.get(g) : null;
                if (target != null) {
                    typeTargets.put(substituted, target);
                }
                yield substituted;
            }
            case UnitTypeExpr u -> u;
            case CapabilityTypeExpr c -> new CapabilityTypeExpr(
                c.mode(), substituteTypeParams(c.inner(), subst, typeTargets), c.span());
            case CaptureSetTypeExpr cs -> cs;
            case RefinedTypeExpr r -> new RefinedTypeExpr(
                r.binderName(), substituteTypeParams(r.baseType(), subst, typeTargets), r.predicate(), r.span());
            case RangeTypeExpr r -> new RangeTypeExpr(
                substituteTypeParams(r.baseType(), subst, typeTargets),
                r.lowerBound(), r.upperBound(), r.upperInclusive(), r.span());
            case FunctionTypeExpr f -> new FunctionTypeExpr(
                f.paramTypes().stream().map(p -> substituteTypeParams(p, subst, typeTargets)).toList(),
                substituteTypeParams(f.returnType(), subst, typeTargets),
                f.effects(),
                f.captureBounds(),
                f.span()
            );
            case TupleTypeExpr t -> new TupleTypeExpr(
                t.elements().stream().map(e -> substituteTypeParams(e, subst, typeTargets)).toList(),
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
            case SimpleTypeExpr s -> resolveNamedDeclField(s, s.name(), fieldName);
            case GenericTypeExpr g -> {
                if (typeTargets.get(g) == null && g.typeArgs().size() == 1) {
                    if ("Untrusted".equals(g.name()) && "raw".equals(fieldName)) {
                        yield resolve(g.typeArgs().get(0));
                    }
                    if ("Validated".equals(g.name()) && "value".equals(fieldName)) {
                        yield resolve(g.typeArgs().get(0));
                    }
                }
                yield resolveNamedDeclField(g, g.name(), fieldName);
            }
            case UnitTypeExpr _, CapabilityTypeExpr _, CaptureSetTypeExpr _,
                 RefinedTypeExpr _, RangeTypeExpr _, FunctionTypeExpr _ -> null;
        };
    }

    private TypeExpr resolveNamedDeclField(TypeExpr typeNode, String typeName, String fieldName) {
        TopLevelDecl target = typeTargets.get(typeNode);
        if (target instanceof RecordDecl rec) {
            for (Param p : rec.params()) {
                if (p.name().equals(fieldName)) {
                    return resolve(p.type());
                }
            }
            return null;
        } else if (target instanceof DataDecl data) {
            for (FieldDecl f : data.fields()) {
                if (f.name().equals(fieldName)) {
                    return resolve(f.type());
                }
            }
            return null;
        } else if (target != null) {
            return null;
        }
        if (!hasResolvedTypeTargets) {
            RecordDecl rec = qualifiedRecordDecls.getOrDefault(typeName, recordDecls.get(typeName));
            if (rec != null) {
                for (Param p : rec.params()) {
                    if (p.name().equals(fieldName)) {
                        return resolve(p.type());
                    }
                }
                return null;
            }
            DataDecl data = qualifiedDataDecls.getOrDefault(typeName, dataDecls.get(typeName));
            if (data != null) {
                for (FieldDecl f : data.fields()) {
                    if (f.name().equals(fieldName)) {
                        return resolve(f.type());
                    }
                }
                return null;
            }
            EnumDecl enumDecl = qualifiedEnumDecls.getOrDefault(typeName, enumDecls.get(typeName));
            if (enumDecl != null) {
                return null;
            }
        }
        if ("AdapterError".equals(typeName)) {
            if ("errorType".equals(fieldName) || "message".equals(fieldName)) {
                return new SimpleTypeExpr("String", null);
            }
            return null;
        }
        if ("ValidationError".equals(typeName)) {
            if ("code".equals(fieldName) || "message".equals(fieldName)) {
                return new SimpleTypeExpr("String", null);
            }
            return null;
        }
        if (hasResolvedTypeTargets) {
            RecordDecl rec = qualifiedRecordDecls.getOrDefault(typeName, recordDecls.get(typeName));
            if (rec != null) {
                for (Param p : rec.params()) {
                    if (p.name().equals(fieldName)) {
                        return resolve(p.type());
                    }
                }
            }
            DataDecl data = qualifiedDataDecls.getOrDefault(typeName, dataDecls.get(typeName));
            if (data != null) {
                for (FieldDecl f : data.fields()) {
                    if (f.name().equals(fieldName)) {
                        return resolve(f.type());
                    }
                }
            }
        }
        return null;
    }
}
