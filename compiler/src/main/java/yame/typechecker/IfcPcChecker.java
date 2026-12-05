package yame.typechecker;

import yame.ast.*;
import yame.diagnostic.*;

import java.util.*;

/**
 * Phase 3 Selective PC-Guard & Boundary Schema Checker (IFC-03):
 * - Tracks Untrusted<T> taint in if/match/while conditions
 * - Rejects privileged_effects inside untrusted PC (YAME-IFC-PC-001)
 * - Allows validated values from Result<Validated<T>, ValidationError>
 * - Validates @boundary_schema records/data/enums for serializability & cycles (YAME-SCHEMA-001)
 */
public final class IfcPcChecker {
    public static final Set<String> DEFAULT_PRIVILEGED_EFFECTS = Set.of(
        "PaymentWrite", "DbWrite", "FsWrite", "Net", "Declassify"
    );

    private static final Set<String> NON_SERIALIZABLE_TYPES = Set.of(
        "Arena", "OwnedBytes", "Bytes", "Slice", "Task", "Budget", "MutableList",
        "DbRead", "DbWrite", "FsRead", "FsWrite", "Net", "PaymentWrite", "Declassify"
    );

    private static final Set<String> UNSUPPORTED_SCHEMA_CARRIERS = Set.of(
        "Result", "Pair", "Untrusted", "Validated", "Byte", "Unit"
    );

    private static final Set<String> SERIALIZABLE_PRIMITIVES = Set.of(
        "Int", "Long", "Float", "Double", "Bool", "String"
    );

    private static final Set<String> SERIALIZABLE_GENERICS = Set.of(
        "Secret", "Option", "List", "Map"
    );

    private static final String TAG_FIELD = "$tag";

    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private final Set<String> privilegedEffects;
    private final Map<String, FnDecl> fnDecls = new LinkedHashMap<>();
    private final Map<String, TopLevelDecl> typeDecls = new LinkedHashMap<>();
    private final Map<String, ProtocolDecl> protocolDecls = new LinkedHashMap<>();
    private final Map<String, TypeAliasDecl> unitAliasDecls = new LinkedHashMap<>();
    private final Map<String, List<TopLevelDecl>> packageDecls = new LinkedHashMap<>();
    private final Map<String, TopLevelDecl> qualifiedAllDecls = new LinkedHashMap<>();
    private final IdentityHashMap<ProtocolDecl, CompilationUnit> protocolUnits = new IdentityHashMap<>();
    private TypedProgram typedProgram = TypedProgram.empty();
    private CompilationUnit currentUnit = null;

    private static String qualify(String modulePath, String name) {
        return (modulePath == null || modulePath.isEmpty()) ? name : modulePath + "." + name;
    }

    private static boolean isDeclPublic(TopLevelDecl decl) {
        return switch (decl) {
            case FnDecl fn -> fn.isPublic();
            case RecordDecl r -> r.isPublic();
            case DataDecl d -> d.isPublic();
            case EnumDecl e -> e.isPublic();
            case TypeAliasDecl ta -> ta.isPublic();
            case ProtocolDecl p -> p.isPublic();
            case SpecFnDecl s -> s.isPublic();
            case LemmaDecl l -> l.isPublic();
        };
    }

    private static String declName(TopLevelDecl decl) {
        return switch (decl) {
            case FnDecl fn -> fn.name();
            case RecordDecl r -> r.name();
            case DataDecl d -> d.name();
            case EnumDecl e -> e.name();
            case TypeAliasDecl ta -> ta.name();
            case ProtocolDecl p -> p.name();
            case SpecFnDecl s -> s.name();
            case LemmaDecl l -> l.name();
        };
    }

    public IfcPcChecker() {
        this(DEFAULT_PRIVILEGED_EFFECTS);
    }

    public IfcPcChecker(Set<String> privilegedEffects) {
        this.privilegedEffects = privilegedEffects != null && !privilegedEffects.isEmpty()
            ? Set.copyOf(privilegedEffects)
            : DEFAULT_PRIVILEGED_EFFECTS;
    }

    public List<Diagnostic> getDiagnostics() {
        return diagnostics;
    }

    private boolean hasResolvedTypeTargets = false;

    public void checkAll(List<CompilationUnit> units) {
        checkAllInternal(units, TypedProgram.fromUnits(units), false);
    }

    public void checkAll(List<CompilationUnit> units, TypedProgram typedProgram) {
        checkAllInternal(units, typedProgram != null ? typedProgram : TypedProgram.fromUnits(units), typedProgram != null);
    }

    private void checkAllInternal(List<CompilationUnit> units, TypedProgram typedProgram, boolean resolvedTypeTargets) {
        this.typedProgram = typedProgram;
        this.hasResolvedTypeTargets = resolvedTypeTargets;
        fnDecls.clear();
        typeDecls.clear();
        protocolDecls.clear();
        unitAliasDecls.clear();
        packageDecls.clear();
        qualifiedAllDecls.clear();
        protocolUnits.clear();
        currentUnit = null;

        for (var unit : units) {
            String mod = unit.modulePath() != null ? unit.modulePath() : "";
            for (var decl : unit.declarations()) {
                packageDecls.computeIfAbsent(mod, _ -> new ArrayList<>()).add(decl);
                qualifiedAllDecls.put(qualify(mod, declName(decl)), decl);
                if (decl instanceof ProtocolDecl proto) {
                    protocolUnits.put(proto, unit);
                }
            }
        }

        for (var unit : units) {
            currentUnit = unit;
            setupUnitScope(unit);
            for (var decl : unit.declarations()) {
                switch (decl) {
                    case RecordDecl r -> {
                        boolean hasDeriveJson = checkDeriveAnnotations(r.annotations(), r.span(), true);
                        if (hasBoundarySchema(r.annotations()) || hasDeriveJson) {
                            List<TypeExpr> types = r.params().stream().map(Param::type).toList();
                            if (hasDeriveJson) {
                                checkJsonCodecMapKeys(types, r.span());
                            }
                            checkBoundarySchema(r, r.name(), types, r.span(), hasBoundarySchema(r.annotations()) && !hasDeriveJson);
                        }
                    }
                    case EnumDecl e -> {
                        boolean hasDeriveJson = checkDeriveAnnotations(e.annotations(), e.span(), true);
                        if (hasBoundarySchema(e.annotations()) || hasDeriveJson) {
                            List<TypeExpr> types = new ArrayList<>();
                            for (var v : e.variants()) {
                                for (var f : v.fields()) types.add(f.type());
                            }
                            if (hasDeriveJson) {
                                checkJsonCodecMapKeys(types, e.span());
                            }
                            checkBoundarySchema(e, e.name(), types, e.span(), hasBoundarySchema(e.annotations()) && !hasDeriveJson);
                        }
                    }
                    case FnDecl fn -> {
                        checkDeriveAnnotations(fn.annotations(), fn.span(), false);
                        checkFn(fn);
                    }
                    case TypeAliasDecl ta -> checkDeriveAnnotations(ta.annotations(), ta.span(), false);
                    case ProtocolDecl p -> checkDeriveAnnotations(p.annotations(), p.span(), false);
                    case SpecFnDecl s -> checkDeriveAnnotations(s.annotations(), s.span(), false);
                    case LemmaDecl l -> checkDeriveAnnotations(l.annotations(), l.span(), false);
                    case DataDecl _ -> {}
                }
            }
        }
        currentUnit = null;
    }

    private void setupUnitScope(CompilationUnit unit) {
        String mod = unit.modulePath() != null ? unit.modulePath() : "";
        fnDecls.clear();
        typeDecls.clear();
        protocolDecls.clear();
        unitAliasDecls.clear();

        for (TopLevelDecl decl : packageDecls.getOrDefault(mod, List.of())) {
            String simple = declName(decl);
            bindDeclInScope(decl, simple);
            bindDeclInScope(decl, qualify(mod, simple));
        }
        for (ImportDecl imp : unit.imports()) {
            String impMod = imp.modulePath() != null ? imp.modulePath() : "";
            for (String importedName : imp.names()) {
                String qName = qualify(impMod, importedName);
                TopLevelDecl target = qualifiedAllDecls.get(qName);
                if (target != null && (isDeclPublic(target) || Objects.equals(impMod, mod))) {
                    bindDeclInScope(target, importedName);
                    bindDeclInScope(target, qName);
                }
            }
        }
    }

    private void bindDeclInScope(TopLevelDecl decl, String key) {
        switch (decl) {
            case FnDecl fn -> fnDecls.put(key, fn);
            case DataDecl d -> typeDecls.put(key, d);
            case RecordDecl r -> typeDecls.put(key, r);
            case EnumDecl e -> typeDecls.put(key, e);
            case ProtocolDecl p -> protocolDecls.put(key, p);
            case TypeAliasDecl ta -> unitAliasDecls.put(key, ta);
            case SpecFnDecl _, LemmaDecl _ -> {}
        }
    }

    private boolean hasBoundarySchema(List<Annotation> annotations) {
        return annotations.stream().anyMatch(a -> a.name().equals("boundary_schema"));
    }

    private boolean checkDeriveAnnotations(List<Annotation> annotations, SourceSpan declSpan, boolean allowedTarget) {
        boolean hasJsonCodec = false;
        for (var ann : annotations) {
            if (!"derive".equals(ann.name())) continue;
            SourceSpan errSpan = ann.span() != null ? ann.span() : declSpan;
            if (!allowedTarget) {
                diagnostics.add(Diagnostic.error(
                    "YAME-DERIVE-001",
                    "@derive is only supported on record and enum declarations",
                    errSpan
                ));
                continue;
            }
            if (ann.args().size() != 1 || !"JsonCodec".equals(ann.args().get(0))) {
                diagnostics.add(Diagnostic.error(
                    "YAME-DERIVE-001",
                    "Unsupported @derive argument: only @derive(JsonCodec) is supported",
                    errSpan
                ));
                continue;
            }
            hasJsonCodec = true;
        }
        return hasJsonCodec;
    }

    private void checkJsonCodecMapKeys(List<TypeExpr> fieldTypes, SourceSpan span) {
        for (var ft : fieldTypes) {
            checkJsonCodecMapKeyType(ft, span);
        }
    }

    private void checkJsonCodecMapKeyType(TypeExpr type, SourceSpan span) {
        TypeExpr resolved = typedProgram.resolveAlias(type);
        if (resolved == null) return;
        switch (resolved) {
            case GenericTypeExpr g -> {
                if ("Map".equals(g.name()) && !g.typeArgs().isEmpty()) {
                    TypeExpr keyCarrier = typedProgram.normalizer().unwrapToCarrier(
                        typedProgram.resolveAlias(g.typeArgs().get(0))
                    );
                    if (!(keyCarrier instanceof SimpleTypeExpr s && "String".equals(s.name()))) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-DERIVE-001",
                            "@derive(JsonCodec) requires Map<String, V> keys, got: " + g.typeArgs().get(0),
                            g.span() != null ? g.span() : span
                        ));
                    }
                }
                for (var arg : g.typeArgs()) {
                    checkJsonCodecMapKeyType(arg, span);
                }
            }
            case RefinedTypeExpr r -> checkJsonCodecMapKeyType(r.baseType(), span);
            case RangeTypeExpr r -> checkJsonCodecMapKeyType(r.baseType(), span);
            case CapabilityTypeExpr c -> checkJsonCodecMapKeyType(c.inner(), span);
            case TupleTypeExpr t -> {
                for (var elem : t.elements()) checkJsonCodecMapKeyType(elem, span);
            }
            case SimpleTypeExpr _, UnitTypeExpr _, CaptureSetTypeExpr _, FunctionTypeExpr _ -> {}
        }
    }

    private void checkBoundarySchema(
        TopLevelDecl rootDecl,
        String name,
        List<TypeExpr> fieldTypes,
        SourceSpan span,
        boolean checkMapKeyAsSchema
    ) {
        for (var ft : fieldTypes) {
            checkSerializableType(ft, span, checkMapKeyAsSchema);
        }
        // Cycle detection in @boundary_schema / @derive(JsonCodec) types
        if (hasSchemaCycle(rootDecl, Collections.newSetFromMap(new IdentityHashMap<>()))) {
            diagnostics.add(Diagnostic.error(
                "YAME-SCHEMA-001",
                "Schema type '" + name + "' contains an unsupported recursive cycle",
                span
            ));
        }
    }

    private boolean hasDeriveJsonCodec(List<Annotation> annotations) {
        return annotations.stream().anyMatch(a ->
            "derive".equals(a.name()) && a.args().size() == 1 && "JsonCodec".equals(a.args().get(0)));
    }

    private TopLevelDecl resolveSchemaTypeDecl(TypeExpr typeExpr, String name) {
        TopLevelDecl target = typedProgram.resolveTypeTarget(typeExpr);
        if (target != null) return target;
        if (name == null || name.isEmpty()) return null;
        target = qualifiedAllDecls.get(name);
        if (target != null) return target;
        target = typedProgram.qualifiedRecordDecls().get(name);
        if (target != null) return target;
        target = typedProgram.qualifiedDataDecls().get(name);
        if (target != null) return target;
        target = typedProgram.qualifiedEnumDecls().get(name);
        if (target != null) return target;
        target = typedProgram.qualifiedProtocolDecls().get(name);
        if (target != null) return target;
        target = typeDecls.get(name);
        if (target != null) return target;
        return protocolDecls.get(name);
    }

    private void checkSerializableType(TypeExpr type, SourceSpan span, boolean checkMapKeyAsSchema) {
        TypeExpr resolved = typedProgram.resolveAlias(type);
        if (resolved == null) return;
        SourceSpan errSpan = resolved.span() != null ? resolved.span() : span;
        switch (resolved) {
            case CapabilityTypeExpr _, CaptureSetTypeExpr _, FunctionTypeExpr _ -> diagnostics.add(Diagnostic.error(
                "YAME-SCHEMA-001",
                "@boundary_schema cannot contain capability or function field type: " + resolved,
                errSpan
            ));
            case TupleTypeExpr t -> diagnostics.add(Diagnostic.error(
                "YAME-SCHEMA-001",
                "@boundary_schema cannot contain unsupported tuple field type: " + t,
                errSpan
            ));
            case UnitTypeExpr _ -> diagnostics.add(Diagnostic.error(
                "YAME-SCHEMA-001",
                "@boundary_schema cannot contain unsupported Unit field type",
                errSpan
            ));
            case SimpleTypeExpr s -> {
                if (NON_SERIALIZABLE_TYPES.contains(s.name())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-SCHEMA-001",
                        "@boundary_schema cannot contain non-serializable resource type '" + s.name() + "'",
                        errSpan
                    ));
                } else if (UNSUPPORTED_SCHEMA_CARRIERS.contains(s.name())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-SCHEMA-001",
                        "@boundary_schema cannot contain unsupported carrier type '" + s.name() + "'",
                        errSpan
                    ));
                } else if (SERIALIZABLE_PRIMITIVES.contains(s.name())) {
                    // Primitive scalar type allowed
                } else {
                    TopLevelDecl target = resolveSchemaTypeDecl(s, s.name());
                    switch (target) {
                        case DataDecl _ -> diagnostics.add(Diagnostic.error(
                            "YAME-SCHEMA-001",
                            "@boundary_schema cannot contain non-serializable data type '" + s.name() + "'",
                            errSpan
                        ));
                        case ProtocolDecl _ -> diagnostics.add(Diagnostic.error(
                            "YAME-SCHEMA-001",
                            "@boundary_schema cannot contain protocol type '" + s.name() + "'",
                            errSpan
                        ));
                        case RecordDecl r -> {
                            if (!hasBoundarySchema(r.annotations()) && !hasDeriveJsonCodec(r.annotations())) {
                                diagnostics.add(Diagnostic.error(
                                    "YAME-SCHEMA-001",
                                    "Nested record '" + s.name() + "' must be annotated with @derive(JsonCodec) or @boundary_schema",
                                    errSpan
                                ));
                            }
                        }
                        case EnumDecl e -> {
                            if (!e.typeParams().isEmpty()) {
                                diagnostics.add(Diagnostic.error(
                                    "YAME-SCHEMA-001",
                                    "@boundary_schema cannot contain generic enum type '" + s.name() + "'",
                                    errSpan
                                ));
                            } else if (!hasBoundarySchema(e.annotations()) && !hasDeriveJsonCodec(e.annotations())) {
                                diagnostics.add(Diagnostic.error(
                                    "YAME-SCHEMA-001",
                                    "Nested enum '" + s.name() + "' must be annotated with @derive(JsonCodec) or @boundary_schema",
                                    errSpan
                                ));
                            }
                        }
                        case null -> diagnostics.add(Diagnostic.error(
                            "YAME-SCHEMA-001",
                            "@boundary_schema cannot contain non-serializable type '" + s.name() + "'",
                            errSpan
                        ));
                        case FnDecl _, SpecFnDecl _, LemmaDecl _, TypeAliasDecl _ -> diagnostics.add(Diagnostic.error(
                            "YAME-SCHEMA-001",
                            "@boundary_schema cannot contain non-serializable type '" + s.name() + "'",
                            errSpan
                        ));
                    }
                }
            }
            case GenericTypeExpr g -> {
                if (NON_SERIALIZABLE_TYPES.contains(g.name())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-SCHEMA-001",
                        "@boundary_schema cannot contain non-serializable resource type '" + g.name() + "'",
                        errSpan
                    ));
                } else if (UNSUPPORTED_SCHEMA_CARRIERS.contains(g.name())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-SCHEMA-001",
                        "@boundary_schema cannot contain unsupported carrier type '" + g.name() + "'",
                        errSpan
                    ));
                } else if (SERIALIZABLE_GENERICS.contains(g.name())) {
                    if ("Map".equals(g.name())) {
                        if (g.typeArgs().size() != 2) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-SCHEMA-001",
                                "@boundary_schema requires Map<String, V> with 2 type arguments, got " + g.typeArgs().size(),
                                errSpan
                            ));
                        } else if (checkMapKeyAsSchema) {
                            TypeExpr keyCarrier = typedProgram.normalizer().unwrapToCarrier(
                                typedProgram.resolveAlias(g.typeArgs().get(0))
                            );
                            if (!(keyCarrier instanceof SimpleTypeExpr s && "String".equals(s.name()))) {
                                diagnostics.add(Diagnostic.error(
                                    "YAME-SCHEMA-001",
                                    "@boundary_schema requires Map<String, V> keys, got: " + g.typeArgs().get(0),
                                    errSpan
                                ));
                            }
                        }
                    } else if (g.typeArgs().size() != 1) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-SCHEMA-001",
                            "@boundary_schema requires " + g.name() + "<T> with 1 type argument, got " + g.typeArgs().size(),
                            errSpan
                        ));
                    }
                    for (var arg : g.typeArgs()) {
                        checkSerializableType(arg, span, checkMapKeyAsSchema);
                    }
                } else {
                    TopLevelDecl target = resolveSchemaTypeDecl(g, g.name());
                    switch (target) {
                        case DataDecl _ -> diagnostics.add(Diagnostic.error(
                            "YAME-SCHEMA-001",
                            "@boundary_schema cannot contain non-serializable data type '" + g.name() + "'",
                            errSpan
                        ));
                        case EnumDecl _ -> diagnostics.add(Diagnostic.error(
                            "YAME-SCHEMA-001",
                            "@boundary_schema cannot contain generic enum type '" + g.name() + "'",
                            errSpan
                        ));
                        case RecordDecl _ -> diagnostics.add(Diagnostic.error(
                            "YAME-SCHEMA-001",
                            "@boundary_schema cannot contain generic record type '" + g.name() + "'",
                            errSpan
                        ));
                        case ProtocolDecl _ -> diagnostics.add(Diagnostic.error(
                            "YAME-SCHEMA-001",
                            "@boundary_schema cannot contain protocol type '" + g.name() + "'",
                            errSpan
                        ));
                        case null -> diagnostics.add(Diagnostic.error(
                            "YAME-SCHEMA-001",
                            "@boundary_schema cannot contain non-serializable generic type '" + g.name() + "'",
                            errSpan
                        ));
                        case FnDecl _, SpecFnDecl _, LemmaDecl _, TypeAliasDecl _ -> diagnostics.add(Diagnostic.error(
                            "YAME-SCHEMA-001",
                            "@boundary_schema cannot contain non-serializable generic type '" + g.name() + "'",
                            errSpan
                        ));
                    }
                }
            }
            case RefinedTypeExpr r -> checkSerializableType(r.baseType(), span, checkMapKeyAsSchema);
            case RangeTypeExpr r -> checkSerializableType(r.baseType(), span, checkMapKeyAsSchema);
        }
    }

    private boolean hasSchemaCycle(TopLevelDecl decl, Set<TopLevelDecl> visiting) {
        if (decl == null) return false;
        if (!visiting.add(decl)) {
            return true;
        }
        List<TypeExpr> refs = switch (decl) {
            case DataDecl d -> d.fields().stream().map(FieldDecl::type).toList();
            case RecordDecl r -> r.params().stream().map(Param::type).toList();
            case EnumDecl e -> e.variants().stream().flatMap(v -> v.fields().stream()).map(FieldDecl::type).toList();
            case FnDecl _, TypeAliasDecl _, ProtocolDecl _, SpecFnDecl _, LemmaDecl _ -> List.of();
        };
        for (var ref : refs) {
            for (TopLevelDecl dep : referencedDecls(ref)) {
                if (hasSchemaCycle(dep, visiting)) {
                    return true;
                }
            }
        }
        visiting.remove(decl);
        return false;
    }

    private List<TopLevelDecl> referencedDecls(TypeExpr t) {
        TypeExpr resolved = typedProgram.resolveAlias(t);
        if (resolved == null) return List.of();
        return switch (resolved) {
            case SimpleTypeExpr s -> {
                TopLevelDecl target = resolveSchemaTypeDecl(s, s.name());
                yield target != null ? List.of(target) : List.of();
            }
            case GenericTypeExpr g -> {
                List<TopLevelDecl> out = new ArrayList<>();
                TopLevelDecl target = resolveSchemaTypeDecl(g, g.name());
                if (target != null) out.add(target);
                for (var a : g.typeArgs()) out.addAll(referencedDecls(a));
                yield out;
            }
            case RefinedTypeExpr r -> referencedDecls(r.baseType());
            case RangeTypeExpr r -> referencedDecls(r.baseType());
            case CapabilityTypeExpr c -> referencedDecls(c.inner());
            case TupleTypeExpr tup -> tup.elements().stream().flatMap(e -> referencedDecls(e).stream()).toList();
            case UnitTypeExpr _, CaptureSetTypeExpr _, FunctionTypeExpr _ -> List.of();
        };
    }

    private record LeafTaint(boolean untrusted, boolean validatedResult, boolean validatedSuccess) {
        static final LeafTaint CLEAN = new LeafTaint(false, false, false);
        static final LeafTaint UNTRUSTED = new LeafTaint(true, false, false);
        static final LeafTaint VALIDATED_RESULT_CLEAN = new LeafTaint(false, true, false);
        static final LeafTaint VALIDATED_RESULT_UNTRUSTED = new LeafTaint(true, true, false);
        static final LeafTaint VALIDATED_SUCCESS = new LeafTaint(false, false, true);

        static LeafTaint of(boolean untrusted, boolean validatedResult, boolean validatedSuccess) {
            if (validatedSuccess) return VALIDATED_SUCCESS;
            if (!untrusted && !validatedResult) return CLEAN;
            if (untrusted && !validatedResult) return UNTRUSTED;
            if (!untrusted) return VALIDATED_RESULT_CLEAN;
            return VALIDATED_RESULT_UNTRUSTED;
        }

        static LeafTaint join(LeafTaint a, LeafTaint b) {
            LeafTaint la = a != null ? a : CLEAN;
            LeafTaint lb = b != null ? b : CLEAN;
            boolean u = la.untrusted || lb.untrusted;
            boolean vs = la.validatedSuccess && lb.validatedSuccess;
            boolean vr = la.validatedResult && lb.validatedResult;
            return of(u, vr, vs);
        }
    }

    private void checkFn(FnDecl fn) {
        Set<String> untrustedVars = new LinkedHashSet<>();
        Map<String, TypeExpr> varTypes = new LinkedHashMap<>();
        Set<String> validatedResultVars = new LinkedHashSet<>();
        Map<String, ValueTree<LeafTaint>> varTrees = new LinkedHashMap<>();
        for (var p : fn.params()) {
            TypeExpr resolved = typedProgram.resolveAlias(p.type());
            bindVarState(p.name(), resolved, treeFromType(resolved, false), untrustedVars, varTypes, validatedResultVars, varTrees);
        }
        if (fn.body() != null) {
            checkBlock(fn.body(), untrustedVars, varTypes, false, new LinkedHashSet<>(), validatedResultVars, varTrees);
        }
    }

    private boolean checkBlock(
        BlockExpr block,
        Set<String> untrustedVars,
        Map<String, TypeExpr> varTypes,
        boolean inUntrustedPc,
        Set<String> localDeclared,
        Set<String> validatedResultVars,
        Map<String, ValueTree<LeafTaint>> varTrees
    ) {
        if (block == null) return false;
        boolean curPc = inUntrustedPc;
        boolean exited = false;
        for (var stmt : block.statements()) {
            if (checkStmt(stmt, untrustedVars, varTypes, curPc, localDeclared, validatedResultVars, varTrees)) {
                curPc = true;
                exited = true;
            }
        }
        if (block.tailExpr() != null) {
            if (checkExpr(block.tailExpr(), untrustedVars, varTypes, curPc, validatedResultVars, varTrees)) {
                exited = true;
            }
        }
        return exited;
    }

    private boolean checkLocalBinding(
        String name,
        TypeExpr explicitType,
        Expr initializer,
        Set<String> untrustedVars,
        Map<String, TypeExpr> varTypes,
        boolean inUntrustedPc,
        Set<String> localDeclared,
        Set<String> validatedResultVars,
        Map<String, ValueTree<LeafTaint>> varTrees
    ) {
        boolean exited = checkExpr(initializer, untrustedVars, varTypes, inUntrustedPc, validatedResultVars, varTrees);
        boolean curPc = inUntrustedPc || exited;
        TypeExpr effectiveType = explicitType != null
            ? typedProgram.resolveAlias(explicitType)
            : inferExprType(initializer, varTypes);
        ValueTree<LeafTaint> initTree = evalExprTree(initializer, untrustedVars, varTypes, validatedResultVars, varTrees);
        initTree = applyTypeTaint(initTree, effectiveType);
        if (curPc) {
            initTree = taintTree(initTree);
        }
        localDeclared.add(name);
        bindVarState(name, effectiveType, initTree, untrustedVars, varTypes, validatedResultVars, varTrees);
        return exited;
    }

    private boolean checkStmt(
        Statement stmt,
        Set<String> untrustedVars,
        Map<String, TypeExpr> varTypes,
        boolean inUntrustedPc,
        Set<String> localDeclared,
        Set<String> validatedResultVars,
        Map<String, ValueTree<LeafTaint>> varTrees
    ) {
        if (stmt == null) return false;
        return switch (stmt) {
            case ValStmt val -> checkLocalBinding(
                val.name(), val.explicitType(), val.initializer(),
                untrustedVars, varTypes, inUntrustedPc, localDeclared, validatedResultVars, varTrees
            );
            case LetStmt let -> checkLocalBinding(
                let.name(), let.explicitType(), let.initializer(),
                untrustedVars, varTypes, inUntrustedPc, localDeclared, validatedResultVars, varTrees
            );
            case VarStmt varStmt -> checkLocalBinding(
                varStmt.name(), varStmt.explicitType(), varStmt.initializer(),
                untrustedVars, varTypes, inUntrustedPc, localDeclared, validatedResultVars, varTrees
            );
            case AssignStmt assign -> {
                boolean exited = checkExpr(assign.value(), untrustedVars, varTypes, inUntrustedPc, validatedResultVars, varTrees);
                boolean curPc = inUntrustedPc || exited;
                ValueTree<LeafTaint> rhsTree = evalExprTree(assign.value(), untrustedVars, varTypes, validatedResultVars, varTrees);
                rhsTree = applyTypeTaint(rhsTree, varTypes.get(assign.name()));
                ValueTree<LeafTaint> nextTree = mergeAssignedTree(varTrees.get(assign.name()), rhsTree, curPc);
                varTrees.put(assign.name(), nextTree);
                if (curPc || (!isValidatedSuccessTree(nextTree) && treeAnyUntrusted(nextTree))) {
                    untrustedVars.add(assign.name());
                }
                if (!curPc && isValidationResultTree(nextTree)) {
                    validatedResultVars.add(assign.name());
                } else {
                    validatedResultVars.remove(assign.name());
                }
                yield exited;
            }
            case TupleDestructureStmt td -> {
                boolean exited = checkExpr(td.initializer(), untrustedVars, varTypes, inUntrustedPc, validatedResultVars, varTrees);
                boolean curPc = inUntrustedPc || exited;
                Expr unwrappedInit = unwrapParen(td.initializer());
                TypeExpr initType = typedProgram.resolveAlias(inferExprType(td.initializer(), varTypes));
                TypeExpr initCarrier = typedProgram.normalizer().unwrapToCarrier(initType);
                TupleTypeExpr tupleType = initCarrier instanceof TupleTypeExpr tt ? tt : null;
                TupleExpr te = unwrappedInit instanceof TupleExpr t ? t : null;
                ValueTree<LeafTaint> initTree = evalExprTree(td.initializer(), untrustedVars, varTypes, validatedResultVars, varTrees);
                List<ValueTree<LeafTaint>> initElemTrees = initTree instanceof ValueTree.Tuple<LeafTaint> tup
                    ? tup.elements()
                    : null;
                boolean wholeInitUntrusted = initTree instanceof ValueTree.Leaf<LeafTaint> lf && lf.value().untrusted();

                List<TypeExpr> inferredElems = new ArrayList<>(td.names().size());
                List<ValueTree<LeafTaint>> elemTrees = new ArrayList<>(td.names().size());
                for (int i = 0; i < td.names().size(); i++) {
                    TypeExpr explicitType = i < td.explicitTypes().size() ? typedProgram.resolveAlias(td.explicitTypes().get(i)) : null;
                    TypeExpr inferredElem = explicitType != null
                        ? explicitType
                        : (te != null && i < te.elements().size()
                            ? inferExprType(te.elements().get(i), varTypes)
                            : (tupleType != null && i < tupleType.elements().size()
                                ? typedProgram.resolveAlias(tupleType.elements().get(i))
                                : null));
                    ValueTree<LeafTaint> elemTree;
                    if (te != null && i < te.elements().size()) {
                        elemTree = evalExprTree(te.elements().get(i), untrustedVars, varTypes, validatedResultVars, varTrees);
                    } else if (initElemTrees != null && i < initElemTrees.size()) {
                        elemTree = initElemTrees.get(i);
                    } else if (wholeInitUntrusted) {
                        elemTree = ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                    } else {
                        elemTree = treeFromType(inferredElem, false);
                    }
                    elemTree = refineTreeWithType(elemTree, inferredElem);
                    if (curPc) {
                        elemTree = taintTree(elemTree);
                    }
                    inferredElems.add(inferredElem);
                    elemTrees.add(elemTree);
                }
                for (int i = 0; i < td.names().size(); i++) {
                    String name = td.names().get(i);
                    localDeclared.add(name);
                    bindVarState(name, inferredElems.get(i), elemTrees.get(i), untrustedVars, varTypes, validatedResultVars, varTrees);
                }
                yield exited;
            }
            case ReturnStmt ret -> {
                boolean valExited = ret.value() != null && checkExpr(ret.value(), untrustedVars, varTypes, inUntrustedPc, validatedResultVars, varTrees);
                yield inUntrustedPc || valExited;
            }
            case ExprStmt es -> checkExpr(es.expr(), untrustedVars, varTypes, inUntrustedPc, validatedResultVars, varTrees);
            case InvariantStmt inv -> {
                checkExpr(inv.condition(), new LinkedHashSet<>(untrustedVars), new LinkedHashMap<>(varTypes),
                    inUntrustedPc, new LinkedHashSet<>(validatedResultVars), new LinkedHashMap<>(varTrees));
                yield false;
            }
            case AssumeStmt assume -> {
                checkExpr(assume.condition(), new LinkedHashSet<>(untrustedVars), new LinkedHashMap<>(varTypes),
                    inUntrustedPc, new LinkedHashSet<>(validatedResultVars), new LinkedHashMap<>(varTrees));
                yield false;
            }
            case ProofStmt proof -> {
                checkBlock(proof.body(), new LinkedHashSet<>(untrustedVars), new LinkedHashMap<>(varTypes),
                    inUntrustedPc, new LinkedHashSet<>(), new LinkedHashSet<>(validatedResultVars), new LinkedHashMap<>(varTrees));
                yield false;
            }
        };
    }

    private void retainValidatedOuterVars(Set<String> outerValidated, Set<String> branchValidated, Set<String> branchDeclared) {
        for (String name : List.copyOf(outerValidated)) {
            if (!branchDeclared.contains(name) && !branchValidated.contains(name)) {
                outerValidated.remove(name);
            }
        }
    }

    private void mergeOuterTrees(
        Map<String, ValueTree<LeafTaint>> outerTrees,
        Map<String, ValueTree<LeafTaint>> branchTrees,
        Set<String> branchDeclared
    ) {
        for (var entry : branchTrees.entrySet()) {
            String name = entry.getKey();
            if (!branchDeclared.contains(name) && outerTrees.containsKey(name)) {
                outerTrees.put(name, joinTrees(outerTrees.get(name), entry.getValue()));
            }
        }
    }

    private boolean checkExpr(
        Expr expr,
        Set<String> untrustedVars,
        Map<String, TypeExpr> varTypes,
        boolean inUntrustedPc,
        Set<String> validatedResultVars,
        Map<String, ValueTree<LeafTaint>> varTrees
    ) {
        if (expr == null) return false;
        return switch (expr) {
            case IfExpr ifExpr -> {
                boolean condExited = checkExpr(ifExpr.condition(), untrustedVars, varTypes, inUntrustedPc, validatedResultVars, varTrees);
                boolean pc = inUntrustedPc || condExited || isExprUntrusted(ifExpr.condition(), untrustedVars, varTypes, validatedResultVars, varTrees);
                Set<String> thenUntrusted = new LinkedHashSet<>(untrustedVars);
                Set<String> thenValidated = new LinkedHashSet<>(validatedResultVars);
                Map<String, ValueTree<LeafTaint>> thenTrees = new LinkedHashMap<>(varTrees);
                Set<String> thenDeclared = new LinkedHashSet<>();
                boolean thenExited = checkBlock(ifExpr.thenBranch(), thenUntrusted, new LinkedHashMap<>(varTypes), pc, thenDeclared, thenValidated, thenTrees);
                thenUntrusted.removeAll(thenDeclared);

                Set<String> elseUntrusted = new LinkedHashSet<>();
                Set<String> elseValidated = new LinkedHashSet<>(validatedResultVars);
                Map<String, ValueTree<LeafTaint>> elseTrees = new LinkedHashMap<>(varTrees);
                Set<String> elseDeclared = new LinkedHashSet<>();
                boolean elseExited = false;
                if (ifExpr.elseBranch() != null) {
                    Set<String> elseBranchUntrusted = new LinkedHashSet<>(untrustedVars);
                    Map<String, TypeExpr> elseVarTypes = new LinkedHashMap<>(varTypes);
                    if (ifExpr.elseBranch() instanceof BlockExpr eb) {
                        elseExited = checkBlock(eb, elseBranchUntrusted, elseVarTypes, pc, elseDeclared, elseValidated, elseTrees);
                        elseBranchUntrusted.removeAll(elseDeclared);
                    } else {
                        elseExited = checkExpr(ifExpr.elseBranch(), elseBranchUntrusted, elseVarTypes, pc, elseValidated, elseTrees);
                    }
                    elseUntrusted.addAll(elseBranchUntrusted);
                }

                untrustedVars.addAll(thenUntrusted);
                untrustedVars.addAll(elseUntrusted);
                retainValidatedOuterVars(validatedResultVars, thenValidated, thenDeclared);
                mergeOuterTrees(varTrees, thenTrees, thenDeclared);
                if (ifExpr.elseBranch() != null) {
                    retainValidatedOuterVars(validatedResultVars, elseValidated, elseDeclared);
                    mergeOuterTrees(varTrees, elseTrees, elseDeclared);
                }
                yield condExited || thenExited || elseExited;
            }
            case MatchExpr matchExpr -> {
                boolean scrutExited = checkExpr(matchExpr.scrutinee(), untrustedVars, varTypes, inUntrustedPc, validatedResultVars, varTrees);
                ValueTree<LeafTaint> scrutTree = evalExprTree(matchExpr.scrutinee(), untrustedVars, varTypes, validatedResultVars, varTrees);
                boolean validatedResult = isValidationResultTree(scrutTree);
                boolean scrutineeUntrusted = treeAnyUntrusted(scrutTree);
                TypeExpr scrutineeType = typedProgram.resolveAlias(inferExprType(matchExpr.scrutinee(), varTypes));
                Set<String> mergedArms = new LinkedHashSet<>();
                boolean anyArmExited = false;
                for (var arm : matchExpr.arms()) {
                    Set<String> armUntrusted = new LinkedHashSet<>(untrustedVars);
                    Set<String> armValidated = new LinkedHashSet<>(validatedResultVars);
                    Map<String, TypeExpr> armVarTypes = new LinkedHashMap<>(varTypes);
                    Map<String, ValueTree<LeafTaint>> armVarTrees = new LinkedHashMap<>(varTrees);
                    Set<String> armDeclared = new LinkedHashSet<>();
                    boolean validatedOk = validatedResult && isOkConstructorPattern(arm.pattern());
                    boolean armBranchesOnUntrusted = !validatedOk
                        && armBranchesOnUntrusted(arm.pattern(), matchExpr.arms().size(), scrutineeType, scrutTree);
                    boolean armPc = validatedOk
                        ? (inUntrustedPc || scrutExited)
                        : (inUntrustedPc || scrutExited || armBranchesOnUntrusted);
                    bindPatternTypes(
                        arm.pattern(),
                        scrutineeType,
                        scrutTree,
                        !validatedOk && armBranchesOnUntrusted,
                        validatedOk && !armPc,
                        armPc,
                        armUntrusted,
                        armVarTypes,
                        armValidated,
                        armVarTrees,
                        armDeclared
                    );
                    boolean armExited;
                    if (arm.body() instanceof BlockExpr eb) {
                        armExited = checkBlock(eb, armUntrusted, armVarTypes, armPc, armDeclared, armValidated, armVarTrees);
                    } else {
                        armExited = checkExpr(arm.body(), armUntrusted, armVarTypes, armPc, armValidated, armVarTrees);
                    }
                    boolean rejectOnlyFailureArm = validatedResult && !validatedOk && !inUntrustedPc && !scrutExited
                        && exprAlwaysReturns(arm.body());
                    if (armExited && !rejectOnlyFailureArm) {
                        anyArmExited = true;
                    }
                    if (validatedResult && validatedOk && scrutineeUntrusted && exprContainsReturn(arm.body())) {
                        // Exiting early on Ok means code after match executes on the untrusted Err path
                        anyArmExited = true;
                    }
                    armUntrusted.removeAll(armDeclared);
                    mergedArms.addAll(armUntrusted);
                    retainValidatedOuterVars(validatedResultVars, armValidated, armDeclared);
                    mergeOuterTrees(varTrees, armVarTrees, armDeclared);
                }
                untrustedVars.addAll(mergedArms);
                yield scrutExited || anyArmExited;
            }
            case WhileExpr whileExpr -> {
                Set<String> loopUntrusted = new LinkedHashSet<>(untrustedVars);
                Set<String> loopValidated = new LinkedHashSet<>(validatedResultVars);
                Map<String, ValueTree<LeafTaint>> loopTrees = new LinkedHashMap<>(varTrees);
                boolean loopPc = inUntrustedPc;
                boolean loopExited = false;
                int diagBaseline = diagnostics.size();
                while (true) {
                    while (diagnostics.size() > diagBaseline) {
                        diagnostics.remove(diagnostics.size() - 1);
                    }
                    Set<String> prev = new LinkedHashSet<>(loopUntrusted);
                    Set<String> prevValidated = new LinkedHashSet<>(loopValidated);
                    Map<String, ValueTree<LeafTaint>> prevTrees = new LinkedHashMap<>(loopTrees);
                    boolean prevLoopPc = loopPc;
                    boolean condExited = checkExpr(whileExpr.condition(), loopUntrusted, varTypes, loopPc, loopValidated, loopTrees);
                    boolean pc = loopPc || condExited || isExprUntrusted(whileExpr.condition(), loopUntrusted, varTypes, loopValidated, loopTrees);
                    Set<String> bodyUntrusted = new LinkedHashSet<>(loopUntrusted);
                    Set<String> bodyValidated = new LinkedHashSet<>(loopValidated);
                    Map<String, ValueTree<LeafTaint>> bodyTrees = new LinkedHashMap<>(loopTrees);
                    Set<String> bodyDeclared = new LinkedHashSet<>();
                    boolean bodyExited = checkBlock(whileExpr.body(), bodyUntrusted, new LinkedHashMap<>(varTypes), pc, bodyDeclared, bodyValidated, bodyTrees);
                    bodyUntrusted.removeAll(bodyDeclared);
                    loopUntrusted.addAll(bodyUntrusted);
                    retainValidatedOuterVars(loopValidated, bodyValidated, bodyDeclared);
                    mergeOuterTrees(loopTrees, bodyTrees, bodyDeclared);
                    if (condExited || bodyExited) {
                        loopExited = true;
                        loopPc = true;
                    }
                    if (loopUntrusted.equals(prev) && loopValidated.equals(prevValidated) && loopTrees.equals(prevTrees) && loopPc == prevLoopPc) {
                        break;
                    }
                }
                untrustedVars.addAll(loopUntrusted);
                validatedResultVars.retainAll(loopValidated);
                mergeOuterTrees(varTrees, loopTrees, Set.of());
                yield loopExited;
            }
            case CallExpr call -> {
                boolean curPc = inUntrustedPc;
                boolean exited = false;
                if (checkExpr(call.callee(), untrustedVars, varTypes, curPc, validatedResultVars, varTrees)) {
                    curPc = true;
                    exited = true;
                }
                for (var arg : call.args()) {
                    if (checkExpr(arg, untrustedVars, varTypes, curPc, validatedResultVars, varTrees)) {
                        curPc = true;
                        exited = true;
                    }
                }
                if (curPc) {
                    checkPrivilegedCall(call, varTypes);
                }
                yield exited;
            }
            case BlockExpr b -> {
                Set<String> blockUntrusted = new LinkedHashSet<>(untrustedVars);
                Set<String> blockValidated = new LinkedHashSet<>(validatedResultVars);
                Map<String, ValueTree<LeafTaint>> blockTrees = new LinkedHashMap<>(varTrees);
                Set<String> blockDeclared = new LinkedHashSet<>();
                boolean exited = checkBlock(b, blockUntrusted, new LinkedHashMap<>(varTypes), inUntrustedPc, blockDeclared, blockValidated, blockTrees);
                blockUntrusted.removeAll(blockDeclared);
                untrustedVars.addAll(blockUntrusted);
                retainValidatedOuterVars(validatedResultVars, blockValidated, blockDeclared);
                mergeOuterTrees(varTrees, blockTrees, blockDeclared);
                yield exited;
            }
            case ScopeExpr s -> {
                Set<String> scopeUntrusted = new LinkedHashSet<>(untrustedVars);
                Set<String> scopeValidated = new LinkedHashSet<>(validatedResultVars);
                Map<String, ValueTree<LeafTaint>> scopeTrees = new LinkedHashMap<>(varTrees);
                Set<String> scopeDeclared = new LinkedHashSet<>();
                boolean exited = checkBlock(s.body(), scopeUntrusted, new LinkedHashMap<>(varTypes), inUntrustedPc, scopeDeclared, scopeValidated, scopeTrees);
                scopeUntrusted.removeAll(scopeDeclared);
                untrustedVars.addAll(scopeUntrusted);
                retainValidatedOuterVars(validatedResultVars, scopeValidated, scopeDeclared);
                mergeOuterTrees(varTrees, scopeTrees, scopeDeclared);
                yield exited;
            }
            case ForkExpr f -> {
                Set<String> forkUntrusted = new LinkedHashSet<>(untrustedVars);
                Set<String> forkValidated = new LinkedHashSet<>(validatedResultVars);
                Map<String, ValueTree<LeafTaint>> forkTrees = new LinkedHashMap<>(varTrees);
                Set<String> forkDeclared = new LinkedHashSet<>();
                checkBlock(f.body(), forkUntrusted, new LinkedHashMap<>(varTypes), inUntrustedPc, forkDeclared, forkValidated, forkTrees);
                forkUntrusted.removeAll(forkDeclared);
                untrustedVars.addAll(forkUntrusted);
                retainValidatedOuterVars(validatedResultVars, forkValidated, forkDeclared);
                mergeOuterTrees(varTrees, forkTrees, forkDeclared);
                yield false;
            }
            case ForExpr f -> {
                boolean iterExited = checkExpr(f.iterable(), untrustedVars, varTypes, inUntrustedPc, validatedResultVars, varTrees);
                boolean iterUntrusted = isExprUntrusted(f.iterable(), untrustedVars, varTypes, validatedResultVars, varTrees);
                TypeExpr iterType = typedProgram.resolveAlias(inferExprType(f.iterable(), varTypes));
                TypeExpr elemType = extractCollectionElementType(iterType);
                ValueTree<LeafTaint> elemTree = iterUntrusted
                    ? ValueTree.ofLeaf(LeafTaint.UNTRUSTED)
                    : treeFromType(elemType, false);
                boolean loopPc = inUntrustedPc || iterExited || iterUntrusted;
                boolean loopExited = iterExited;
                Set<String> loopUntrusted = new LinkedHashSet<>(untrustedVars);
                Set<String> loopValidated = new LinkedHashSet<>(validatedResultVars);
                Map<String, TypeExpr> loopVarTypes = new LinkedHashMap<>(varTypes);
                Map<String, ValueTree<LeafTaint>> loopTrees = new LinkedHashMap<>(varTrees);
                bindVarState(f.varName(), elemType, elemTree, loopUntrusted, loopVarTypes, loopValidated, loopTrees);
                int diagBaseline = diagnostics.size();
                while (true) {
                    while (diagnostics.size() > diagBaseline) {
                        diagnostics.remove(diagnostics.size() - 1);
                    }
                    Set<String> prev = new LinkedHashSet<>(loopUntrusted);
                    Set<String> prevValidated = new LinkedHashSet<>(loopValidated);
                    Map<String, ValueTree<LeafTaint>> prevTrees = new LinkedHashMap<>(loopTrees);
                    boolean prevLoopPc = loopPc;
                    Set<String> bodyUntrusted = new LinkedHashSet<>(loopUntrusted);
                    Set<String> bodyValidated = new LinkedHashSet<>(loopValidated);
                    Map<String, ValueTree<LeafTaint>> bodyTrees = new LinkedHashMap<>(loopTrees);
                    Set<String> bodyDeclared = new LinkedHashSet<>();
                    bodyDeclared.add(f.varName());
                    boolean bodyExited = checkBlock(f.body(), bodyUntrusted, new LinkedHashMap<>(loopVarTypes), loopPc, bodyDeclared, bodyValidated, bodyTrees);
                    bodyUntrusted.removeAll(bodyDeclared);
                    loopUntrusted.addAll(bodyUntrusted);
                    retainValidatedOuterVars(loopValidated, bodyValidated, bodyDeclared);
                    mergeOuterTrees(loopTrees, bodyTrees, bodyDeclared);
                    if (bodyExited) {
                        loopExited = true;
                        loopPc = true;
                    }
                    if (loopUntrusted.equals(prev) && loopValidated.equals(prevValidated) && loopTrees.equals(prevTrees) && loopPc == prevLoopPc) {
                        break;
                    }
                }
                loopUntrusted.remove(f.varName());
                untrustedVars.addAll(loopUntrusted);
                validatedResultVars.retainAll(loopValidated);
                mergeOuterTrees(varTrees, loopTrees, Set.of(f.varName()));
                yield loopExited;
            }
            case BinaryExpr b -> {
                boolean curPc = inUntrustedPc;
                boolean leftExited = checkExpr(b.left(), untrustedVars, varTypes, curPc, validatedResultVars, varTrees);
                if (leftExited) {
                    curPc = true;
                }
                boolean rightPc = curPc;
                if (b.op() == BinaryExpr.BinaryOp.AND || b.op() == BinaryExpr.BinaryOp.OR) {
                    rightPc = curPc || isExprUntrusted(b.left(), untrustedVars, varTypes, validatedResultVars, varTrees);
                }
                boolean rightExited = checkExpr(b.right(), untrustedVars, varTypes, rightPc, validatedResultVars, varTrees);
                yield leftExited || rightExited;
            }
            case UnaryExpr u -> checkExpr(u.operand(), untrustedVars, varTypes, inUntrustedPc, validatedResultVars, varTrees);
            case ParenExpr p -> checkExpr(p.inner(), untrustedVars, varTypes, inUntrustedPc, validatedResultVars, varTrees);
            case PropagateExpr p -> {
                boolean innerExited = checkExpr(p.inner(), untrustedVars, varTypes, inUntrustedPc, validatedResultVars, varTrees);
                ValueTree<LeafTaint> innerTree = evalExprTree(p.inner(), untrustedVars, varTypes, validatedResultVars, varTrees);
                boolean untrustedInner;
                if (isValidationResultTree(innerTree)) {
                    untrustedInner = false;
                } else if (innerTree instanceof ValueTree.Fields<LeafTaint> fields && fields.field(TAG_FIELD) != null) {
                    untrustedInner = treeAnyUntrusted(fields.field(TAG_FIELD));
                } else {
                    untrustedInner = treeAnyUntrusted(innerTree);
                }
                yield inUntrustedPc || innerExited || untrustedInner;
            }
            case FieldAccessExpr fa -> checkExpr(fa.object(), untrustedVars, varTypes, inUntrustedPc, validatedResultVars, varTrees);
            case ConsumeExpr c -> checkExpr(c.target(), untrustedVars, varTypes, inUntrustedPc, validatedResultVars, varTrees);
            case TupleExpr t -> {
                boolean curPc = inUntrustedPc;
                boolean exited = false;
                for (var elem : t.elements()) {
                    if (checkExpr(elem, untrustedVars, varTypes, curPc, validatedResultVars, varTrees)) {
                        curPc = true;
                        exited = true;
                    }
                }
                yield exited;
            }
            case ConstructorExpr c -> {
                boolean curPc = inUntrustedPc;
                boolean exited = false;
                for (var field : c.fields()) {
                    if (checkExpr(field.value(), untrustedVars, varTypes, curPc, validatedResultVars, varTrees)) {
                        curPc = true;
                        exited = true;
                    }
                }
                yield exited;
            }
            case LambdaExpr l -> {
                Set<String> lambdaUntrusted = new LinkedHashSet<>(untrustedVars);
                Set<String> lambdaValidated = new LinkedHashSet<>(validatedResultVars);
                Map<String, TypeExpr> lambdaVarTypes = new LinkedHashMap<>(varTypes);
                Map<String, ValueTree<LeafTaint>> lambdaVarTrees = new LinkedHashMap<>(varTrees);
                Set<String> lambdaDeclared = new LinkedHashSet<>();
                for (var p : l.params()) {
                    lambdaDeclared.add(p.name());
                    TypeExpr resolved = typedProgram.resolveAlias(p.type());
                    bindVarState(p.name(), resolved, treeFromType(resolved, false), lambdaUntrusted, lambdaVarTypes, lambdaValidated, lambdaVarTrees);
                }
                checkBlock(l.body(), lambdaUntrusted, lambdaVarTypes, inUntrustedPc, lambdaDeclared, lambdaValidated, lambdaVarTrees);
                yield false;
            }
            case LiteralExpr _, IdentExpr _, HoleExpr _ -> false;
        };
    }

    private boolean armBranchesOnUntrusted(
        Pattern pattern,
        int armCount,
        TypeExpr scrutineeType,
        ValueTree<LeafTaint> scrutTree
    ) {
        if (scrutTree instanceof ValueTree.Leaf<LeafTaint> lf && lf.value().untrusted()) {
            return true;
        }
        if (armCount > 1 && (pattern instanceof WildcardPattern || pattern instanceof BindingPattern)) {
            return treeAnyUntrusted(scrutTree);
        }
        return patternBranchesOnUntrusted(pattern, scrutineeType, scrutTree);
    }

    private boolean patternBranchesOnUntrusted(
        Pattern pattern,
        TypeExpr expectedType,
        ValueTree<LeafTaint> valueTree
    ) {
        if (pattern == null) return false;
        TypeExpr resolvedExpected = typedProgram.resolveAlias(expectedType);
        return switch (pattern) {
            case WildcardPattern _, BindingPattern _ -> false;
            case LiteralPattern _ -> treeAnyUntrusted(valueTree) || isUntrustedType(resolvedExpected);
            case ConstructorPattern cp -> {
                String shortCtor = cp.typePath().contains(".")
                    ? cp.typePath().substring(cp.typePath().lastIndexOf('.') + 1)
                    : cp.typePath();
                if (isOkConstructorPattern(cp) && isValidationResultTree(valueTree)) {
                    yield false;
                }
                TypeExpr unwrapped = typedProgram.normalizer().unwrapToCarrier(resolvedExpected);
                boolean isBuiltinValidationErrPat = shortCtor.equals("ValidationError")
                    && (unwrapped == null
                        ? resolveEnumDeclByName("ValidationError") == null
                        : (typedProgram.resolveTypeTarget(unwrapped) == null
                            && (hasResolvedTypeTargets || resolveEnumDeclByName("ValidationError") == null)));
                boolean irrefutableProduct = !isUntrustedType(resolvedExpected)
                    && !(valueTree instanceof ValueTree.Leaf<LeafTaint> lf && lf.value().untrusted())
                    && (shortCtor.equals("Pair")
                        || shortCtor.equals("Validated")
                        || isBuiltinValidationErrPat
                        || resolveRecordDecl(shortCtor, unwrapped) != null
                        || resolveDataDecl(shortCtor, unwrapped) != null);
                boolean cleanTaggedSum = !isUntrustedType(resolvedExpected)
                    && valueTree instanceof ValueTree.Fields<LeafTaint> fields
                    && fields.field(TAG_FIELD) != null
                    && !treeAnyUntrusted(fields.field(TAG_FIELD));
                if (!irrefutableProduct && !cleanTaggedSum
                    && (treeAnyUntrusted(valueTree) || isUntrustedType(resolvedExpected))) {
                    yield true;
                }
                List<TypeExpr> fieldTypes = resolveConstructorPatternFieldTypes(shortCtor, resolvedExpected);
                for (int i = 0; i < cp.fields().size(); i++) {
                    var f = cp.fields().get(i);
                    String declaredFieldName = resolveConstructorPatternFieldName(shortCtor, resolvedExpected, f.name(), i);
                    TypeExpr fieldType = resolveConstructorPatternFieldType(shortCtor, resolvedExpected, declaredFieldName, i, fieldTypes);
                    ValueTree<LeafTaint> fieldTree = resolvePatternFieldTree(valueTree, shortCtor, declaredFieldName, f.name(), i, fieldType, false);
                    if (f.pattern() != null && patternBranchesOnUntrusted(f.pattern(), fieldType, fieldTree)) {
                        yield true;
                    }
                }
                yield false;
            }
        };
    }

    private void bindPatternTypes(
        Pattern pattern,
        TypeExpr expectedType,
        ValueTree<LeafTaint> valueTree,
        boolean parentUntrusted,
        boolean validatedOk,
        boolean inUntrustedPc,
        Set<String> armUntrusted,
        Map<String, TypeExpr> armVarTypes,
        Set<String> armValidated,
        Map<String, ValueTree<LeafTaint>> armVarTrees,
        Set<String> armDeclared
    ) {
        if (pattern == null) return;
        TypeExpr resolvedExpected = typedProgram.resolveAlias(expectedType);
        switch (pattern) {
            case BindingPattern bp -> {
                armDeclared.add(bp.name());
                ValueTree<LeafTaint> boundTree = resolveBoundPatternTree(
                    resolvedExpected, valueTree, parentUntrusted, validatedOk, inUntrustedPc);
                bindVarState(bp.name(), resolvedExpected, boundTree, armUntrusted, armVarTypes, armValidated, armVarTrees);
            }
            case ConstructorPattern cp -> {
                String shortCtor = cp.typePath().contains(".")
                    ? cp.typePath().substring(cp.typePath().lastIndexOf('.') + 1)
                    : cp.typePath();
                boolean thisValidatedOk = validatedOk
                    || (!inUntrustedPc && isOkConstructorPattern(cp) && isValidationResultTree(valueTree));
                boolean tagUntrusted = valueTree instanceof ValueTree.Fields<LeafTaint> flds
                    && treeAnyUntrusted(flds.field(TAG_FIELD));
                List<TypeExpr> fieldTypes = resolveConstructorPatternFieldTypes(shortCtor, resolvedExpected);
                for (int i = 0; i < cp.fields().size(); i++) {
                    var f = cp.fields().get(i);
                    String declaredFieldName = resolveConstructorPatternFieldName(shortCtor, resolvedExpected, f.name(), i);
                    TypeExpr fieldType = resolveConstructorPatternFieldType(shortCtor, resolvedExpected, declaredFieldName, i, fieldTypes);
                    ValueTree<LeafTaint> fieldTree = resolvePatternFieldTree(valueTree, shortCtor, declaredFieldName, f.name(), i, fieldType, thisValidatedOk);
                    boolean fieldParentUntrusted = !thisValidatedOk
                        && (parentUntrusted || tagUntrusted
                            || (valueTree instanceof ValueTree.Leaf<LeafTaint> lf && lf.value().untrusted()));
                    if (f.pattern() != null) {
                        bindPatternTypes(
                            f.pattern(),
                            fieldType,
                            fieldTree,
                            fieldParentUntrusted,
                            thisValidatedOk,
                            inUntrustedPc,
                            armUntrusted,
                            armVarTypes,
                            armValidated,
                            armVarTrees,
                            armDeclared
                        );
                    } else if (f.name() != null) {
                        armDeclared.add(f.name());
                        ValueTree<LeafTaint> boundTree = resolveBoundPatternTree(
                            fieldType, fieldTree, fieldParentUntrusted, thisValidatedOk, inUntrustedPc);
                        bindVarState(f.name(), fieldType, boundTree, armUntrusted, armVarTypes, armValidated, armVarTrees);
                    }
                }
            }
            case WildcardPattern _, LiteralPattern _ -> {}
        }
    }

    private ValueTree<LeafTaint> resolvePatternFieldTree(
        ValueTree<LeafTaint> parentTree,
        String shortCtor,
        String declaredFieldName,
        String rawFieldName,
        int index,
        TypeExpr fieldType,
        boolean validatedOk
    ) {
        if ("Untrusted".equals(shortCtor)) {
            return ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
        }
        if (validatedOk) {
            return ValueTree.ofLeaf(LeafTaint.VALIDATED_SUCCESS);
        }
        if (parentTree instanceof ValueTree.Fields<LeafTaint> fields) {
            ValueTree<LeafTaint> found = null;
            if (shortCtor != null) {
                if (shortCtor.equals("Some") || shortCtor.equals("Ok")) {
                    found = fields.field(shortCtor + ".value");
                    if (found == null && declaredFieldName != null) {
                        found = fields.field(shortCtor + "." + declaredFieldName);
                    }
                } else if (shortCtor.equals("Err")) {
                    found = fields.field("Err.error");
                    if (found == null && declaredFieldName != null) {
                        found = fields.field("Err." + declaredFieldName);
                    }
                } else {
                    if (declaredFieldName != null) {
                        found = fields.field(shortCtor + "." + declaredFieldName);
                    }
                    if (found == null && rawFieldName != null) {
                        found = fields.field(shortCtor + "." + rawFieldName);
                    }
                    if (found == null) {
                        found = fields.field(shortCtor + "." + index);
                    }
                }
            }
            if (found == null && declaredFieldName != null) {
                found = fields.field(declaredFieldName);
            }
            if (found == null && rawFieldName != null) {
                found = fields.field(rawFieldName);
            }
            if (found != null) {
                return refineTreeWithType(found, fieldType);
            }
            if (treeAnyUntrusted(fields.field(TAG_FIELD))) {
                return ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
            }
            return treeFromType(fieldType, false);
        }
        if (parentTree instanceof ValueTree.Tuple<LeafTaint> tup) {
            if (index >= 0 && index < tup.elements().size()) {
                return refineTreeWithType(tup.elements().get(index), fieldType);
            }
            if (treeAnyUntrusted(parentTree)) {
                return ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
            }
            return treeFromType(fieldType, false);
        }
        if (parentTree instanceof ValueTree.Leaf<LeafTaint> lf && lf.value().untrusted()) {
            return ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
        }
        return treeFromType(fieldType, false);
    }

    private ValueTree<LeafTaint> resolveBoundPatternTree(
        TypeExpr resolvedExpected,
        ValueTree<LeafTaint> valueTree,
        boolean parentUntrusted,
        boolean validatedOk,
        boolean inUntrustedPc
    ) {
        if (validatedOk && !inUntrustedPc) {
            return ValueTree.ofLeaf(LeafTaint.VALIDATED_SUCCESS);
        }
        ValueTree<LeafTaint> base = valueTree != null
            ? refineTreeWithType(valueTree, resolvedExpected)
            : treeFromType(resolvedExpected, false);
        base = applyTypeTaint(base, resolvedExpected);
        if (parentUntrusted) {
            base = taintTree(base);
        }
        if (inUntrustedPc) {
            base = clearValidatedOnTree(base);
        }
        return base;
    }

    private boolean isBuiltinCarrierType(TypeExpr carrier) {
        if (!hasResolvedTypeTargets || carrier == null || typedProgram.resolveTypeTarget(carrier) != null) {
            return false;
        }
        return switch (carrier) {
            case SimpleTypeExpr s -> "ValidationError".equals(s.name()) || "AdapterError".equals(s.name());
            case GenericTypeExpr g -> "Untrusted".equals(g.name())
                || "Validated".equals(g.name())
                || "Option".equals(g.name())
                || "Result".equals(g.name());
            case UnitTypeExpr _, CapabilityTypeExpr _, CaptureSetTypeExpr _,
                 RefinedTypeExpr _, RangeTypeExpr _, FunctionTypeExpr _, TupleTypeExpr _ -> false;
        };
    }

    private RecordDecl resolveRecordDecl(String ctorName, TypeExpr carrier) {
        if (carrier != null) {
            TopLevelDecl target = typedProgram.resolveTypeTarget(carrier);
            if (target != null) {
                return target instanceof RecordDecl tr ? tr : null;
            }
            if (isBuiltinCarrierType(carrier)) {
                return null;
            }
        }
        if (ctorName != null) {
            if (ctorName.contains(".")) {
                RecordDecl qRec = typedProgram.qualifiedRecordDecls().get(ctorName);
                if (qRec != null) return qRec;
                TopLevelDecl qDecl = qualifiedAllDecls.get(ctorName);
                if (qDecl instanceof RecordDecl r) return r;
            }
            TopLevelDecl decl = typeDecls.get(ctorName);
            if (decl instanceof RecordDecl r) return r;
        }
        String carrierName = carrierTypeName(carrier);
        if (carrierName != null) {
            if (carrierName.contains(".")) {
                RecordDecl qRec = typedProgram.qualifiedRecordDecls().get(carrierName);
                if (qRec != null) return qRec;
                TopLevelDecl qDecl = qualifiedAllDecls.get(carrierName);
                if (qDecl instanceof RecordDecl r) return r;
            }
            TopLevelDecl decl = typeDecls.get(carrierName);
            if (decl instanceof RecordDecl r) return r;
        }
        return null;
    }

    private DataDecl resolveDataDecl(String ctorName, TypeExpr carrier) {
        if (carrier != null) {
            TopLevelDecl target = typedProgram.resolveTypeTarget(carrier);
            if (target != null) {
                return target instanceof DataDecl td ? td : null;
            }
            if (isBuiltinCarrierType(carrier)) {
                return null;
            }
        }
        if (ctorName != null) {
            if (ctorName.contains(".")) {
                DataDecl qData = typedProgram.qualifiedDataDecls().get(ctorName);
                if (qData != null) return qData;
                TopLevelDecl qDecl = qualifiedAllDecls.get(ctorName);
                if (qDecl instanceof DataDecl d) return d;
            }
            TopLevelDecl decl = typeDecls.get(ctorName);
            if (decl instanceof DataDecl d) return d;
        }
        String carrierName = carrierTypeName(carrier);
        if (carrierName != null) {
            if (carrierName.contains(".")) {
                DataDecl qData = typedProgram.qualifiedDataDecls().get(carrierName);
                if (qData != null) return qData;
                TopLevelDecl qDecl = qualifiedAllDecls.get(carrierName);
                if (qDecl instanceof DataDecl d) return d;
            }
            TopLevelDecl decl = typeDecls.get(carrierName);
            if (decl instanceof DataDecl d) return d;
        }
        return null;
    }

    private record EnumVariantMatch(EnumDecl enumDecl, Variant variant) {}

    private EnumDecl resolveEnumDeclByName(String name) {
        if (name == null || name.isEmpty()) return null;
        if (name.contains(".")) {
            EnumDecl qEnum = typedProgram.qualifiedEnumDecls().get(name);
            if (qEnum != null) return qEnum;
            TopLevelDecl qDecl = qualifiedAllDecls.get(name);
            if (qDecl instanceof EnumDecl e) return e;
        }
        TopLevelDecl decl = typeDecls.get(name);
        if (decl instanceof EnumDecl e) return e;
        TypeAliasDecl unitAlias = unitAliasDecls.get(name);
        if (unitAlias != null) {
            TypeExpr carrier = typedProgram.normalizer().unwrapToCarrier(unitAlias.targetType());
            return resolveEnumDecl(carrier);
        }
        return null;
    }

    private EnumVariantMatch resolveEnumVariant(String path, TypeExpr hintType) {
        if (path == null || path.isEmpty()) return null;
        int dot = path.lastIndexOf('.');
        String shortName = dot >= 0 ? path.substring(dot + 1) : path;
        String qualifier = dot >= 0 ? path.substring(0, dot) : null;

        if (qualifier != null) {
            EnumDecl ed = resolveEnumDeclByName(qualifier);
            if (ed != null) {
                for (Variant v : ed.variants()) {
                    if (v.name().equals(shortName)) {
                        return new EnumVariantMatch(ed, v);
                    }
                }
            }
            return null;
        }

        if (hintType != null) {
            TypeExpr carrier = typedProgram.normalizer().unwrapToCarrier(hintType);
            EnumDecl ed = resolveEnumDecl(carrier);
            if (ed != null) {
                for (Variant v : ed.variants()) {
                    if (v.name().equals(shortName)) {
                        return new EnumVariantMatch(ed, v);
                    }
                }
            }
        }

        for (EnumDecl ed : allEnumDecls()) {
            for (Variant v : ed.variants()) {
                if (v.name().equals(shortName)) {
                    return new EnumVariantMatch(ed, v);
                }
            }
        }
        return null;
    }

    private EnumDecl resolveEnumDecl(TypeExpr carrier) {
        if (carrier != null) {
            TopLevelDecl target = typedProgram.resolveTypeTarget(carrier);
            if (target != null) {
                return target instanceof EnumDecl te ? te : null;
            }
            if (isBuiltinCarrierType(carrier)) {
                return null;
            }
        }
        String carrierName = carrierTypeName(carrier);
        if (carrierName == null) return null;
        if (carrierName.contains(".")) {
            EnumDecl qEnum = typedProgram.qualifiedEnumDecls().get(carrierName);
            if (qEnum != null) return qEnum;
            TopLevelDecl qDecl = qualifiedAllDecls.get(carrierName);
            if (qDecl instanceof EnumDecl e) return e;
        }
        TopLevelDecl decl = typeDecls.get(carrierName);
        if (decl instanceof EnumDecl e) return e;
        return null;
    }

    private Collection<EnumDecl> allEnumDecls() {
        List<EnumDecl> scoped = new ArrayList<>();
        Set<EnumDecl> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (TopLevelDecl decl : typeDecls.values()) {
            if (decl instanceof EnumDecl e && seen.add(e)) {
                scoped.add(e);
            }
        }
        return scoped;
    }

    private String carrierTypeName(TypeExpr carrier) {
        if (carrier == null) return null;
        return switch (carrier) {
            case SimpleTypeExpr s -> s.name();
            case GenericTypeExpr g -> g.name();
            case UnitTypeExpr _, CapabilityTypeExpr _, CaptureSetTypeExpr _,
                 RefinedTypeExpr _, RangeTypeExpr _, FunctionTypeExpr _, TupleTypeExpr _ -> null;
        };
    }

    private String resolveConstructorPatternFieldName(
        String ctorName,
        TypeExpr scrutineeType,
        String patternFieldName,
        int index
    ) {
        if (ctorName != null) {
            if (ctorName.equals("Some") || ctorName.equals("Ok")) {
                return patternFieldName != null ? patternFieldName : "value";
            }
            if (ctorName.equals("Err")) {
                return patternFieldName != null ? patternFieldName : "error";
            }
            if (ctorName.equals("Pair")) {
                if (patternFieldName != null) return patternFieldName;
                return index == 0 ? "first" : (index == 1 ? "second" : null);
            }
            if (ctorName.equals("Untrusted")) {
                return patternFieldName != null ? patternFieldName : "raw";
            }
            if (ctorName.equals("Validated")) {
                return patternFieldName != null ? patternFieldName : "value";
            }
        }
        TypeExpr unwrapped = typedProgram.normalizer().unwrapToCarrier(scrutineeType);
        RecordDecl rec = resolveRecordDecl(ctorName, unwrapped);
        if (rec != null) {
            if (patternFieldName != null) {
                for (var p : rec.params()) {
                    if (p.name().equals(patternFieldName)) return patternFieldName;
                }
            }
            if (index >= 0 && index < rec.params().size()) {
                return rec.params().get(index).name();
            }
        }
        DataDecl data = resolveDataDecl(ctorName, unwrapped);
        if (data != null) {
            if (patternFieldName != null) {
                for (var f : data.fields()) {
                    if (f.name().equals(patternFieldName)) return patternFieldName;
                }
            }
            if (index >= 0 && index < data.fields().size()) {
                return data.fields().get(index).name();
            }
        }
        EnumDecl matchedEnum = resolveEnumDecl(unwrapped);
        if (matchedEnum != null) {
            String found = findVariantFieldName(matchedEnum, ctorName, patternFieldName, index);
            if (found != null) return found;
        }
        if (!isBuiltinCarrierType(unwrapped)) {
            for (var e : allEnumDecls()) {
                String found = findVariantFieldName(e, ctorName, patternFieldName, index);
                if (found != null) return found;
            }
        }
        if ("ValidationError".equals(ctorName)
            && (unwrapped == null
                ? resolveEnumDeclByName("ValidationError") == null
                : (typedProgram.resolveTypeTarget(unwrapped) == null
                    && (hasResolvedTypeTargets || resolveEnumDeclByName("ValidationError") == null)))) {
            if (patternFieldName != null && (patternFieldName.equals("code") || patternFieldName.equals("message"))) {
                return patternFieldName;
            }
            return index == 0 ? "code" : (index == 1 ? "message" : patternFieldName);
        }
        return patternFieldName;
    }

    private String findVariantFieldName(EnumDecl e, String ctorName, String patternFieldName, int index) {
        for (var v : e.variants()) {
            if (v.name().equals(ctorName)) {
                if (patternFieldName != null) {
                    for (var f : v.fields()) {
                        if (f.name().equals(patternFieldName)) return patternFieldName;
                    }
                }
                if (index >= 0 && index < v.fields().size()) {
                    return v.fields().get(index).name();
                }
            }
        }
        return null;
    }

    private List<TypeExpr> resolveConstructorPatternFieldTypes(String ctorName, TypeExpr scrutineeType) {
        TypeExpr unwrapped = typedProgram.normalizer().unwrapToCarrier(scrutineeType);
        if (ctorName.equals("Some") && unwrapped instanceof GenericTypeExpr g && g.name().equals("Option") && !g.typeArgs().isEmpty()) {
            return List.of(typedProgram.resolveAlias(g.typeArgs().get(0)));
        }
        if (ctorName.equals("Ok") && unwrapped instanceof GenericTypeExpr g && g.name().equals("Result") && !g.typeArgs().isEmpty()) {
            return List.of(typedProgram.resolveAlias(g.typeArgs().get(0)));
        }
        if (ctorName.equals("Err") && unwrapped instanceof GenericTypeExpr g && g.name().equals("Result") && g.typeArgs().size() >= 2) {
            return List.of(typedProgram.resolveAlias(g.typeArgs().get(1)));
        }
        if (ctorName.equals("Pair") && unwrapped instanceof GenericTypeExpr g && g.name().equals("Pair") && !g.typeArgs().isEmpty()) {
            return g.typeArgs().stream().map(typedProgram::resolveAlias).toList();
        }
        if ((ctorName.equals("Untrusted") || ctorName.equals("Validated"))
            && unwrapped instanceof GenericTypeExpr g && g.name().equals(ctorName)
            && !g.typeArgs().isEmpty() && typedProgram.resolveTypeTarget(g) == null) {
            return List.of(typedProgram.resolveAlias(g.typeArgs().get(0)));
        }
        RecordDecl rec = resolveRecordDecl(ctorName, unwrapped);
        if (rec != null) {
            return rec.params().stream().map(p -> typedProgram.resolveAlias(p.type())).toList();
        }
        DataDecl data = resolveDataDecl(ctorName, unwrapped);
        if (data != null) {
            return data.fields().stream().map(f -> typedProgram.resolveAlias(f.type())).toList();
        }
        // Look up enum variant (prefer the scrutinee's declared enum first)
        EnumDecl matchedEnum = resolveEnumDecl(unwrapped);
        if (matchedEnum != null) {
            Map<String, TypeExpr> subst = buildEnumSubst(matchedEnum, unwrapped);
            for (var v : matchedEnum.variants()) {
                if (v.name().equals(ctorName)) {
                    return v.fields().stream()
                        .map(f -> typedProgram.resolveAlias(TypeNormalizer.substituteTypeParams(f.type(), subst)))
                        .toList();
                }
            }
        }
        if (!isBuiltinCarrierType(unwrapped)) {
            for (var e : allEnumDecls()) {
                Map<String, TypeExpr> subst = buildEnumSubst(e, unwrapped);
                for (var v : e.variants()) {
                    if (v.name().equals(ctorName)) {
                        return v.fields().stream()
                            .map(f -> typedProgram.resolveAlias(TypeNormalizer.substituteTypeParams(f.type(), subst)))
                            .toList();
                    }
                }
            }
        }
        if ("ValidationError".equals(ctorName)
            && (unwrapped == null
                ? resolveEnumDeclByName("ValidationError") == null
                : (typedProgram.resolveTypeTarget(unwrapped) == null
                    && (hasResolvedTypeTargets || resolveEnumDeclByName("ValidationError") == null)))) {
            return List.of(new SimpleTypeExpr("String", null), new SimpleTypeExpr("String", null));
        }
        return List.of();
    }

    private TypeExpr resolveConstructorPatternFieldType(
        String ctorName,
        TypeExpr scrutineeType,
        String fieldName,
        int index,
        List<TypeExpr> positionalTypes
    ) {
        if (fieldName != null) {
            if (scrutineeType != null) {
                TypeExpr viaScrutinee = typedProgram.resolveFieldType(scrutineeType, fieldName);
                if (viaScrutinee != null) {
                    return viaScrutinee;
                }
            }
            TypeExpr unwrapped = typedProgram.normalizer().unwrapToCarrier(scrutineeType);
            RecordDecl rec = resolveRecordDecl(ctorName, unwrapped);
            if (rec != null) {
                for (var p : rec.params()) {
                    if (p.name().equals(fieldName)) return typedProgram.resolveAlias(p.type());
                }
            }
            DataDecl data = resolveDataDecl(ctorName, unwrapped);
            if (data != null) {
                for (var f : data.fields()) {
                    if (f.name().equals(fieldName)) return typedProgram.resolveAlias(f.type());
                }
            }
            EnumDecl matchedEnum = resolveEnumDecl(unwrapped);
            if (matchedEnum != null) {
                Map<String, TypeExpr> subst = buildEnumSubst(matchedEnum, unwrapped);
                for (var v : matchedEnum.variants()) {
                    if (v.name().equals(ctorName)) {
                        for (var f : v.fields()) {
                            if (f.name().equals(fieldName)) {
                                return typedProgram.resolveAlias(TypeNormalizer.substituteTypeParams(f.type(), subst));
                            }
                        }
                    }
                }
            }
            if (!isBuiltinCarrierType(unwrapped)) {
                for (var e : allEnumDecls()) {
                    Map<String, TypeExpr> subst = buildEnumSubst(e, unwrapped);
                    for (var v : e.variants()) {
                        if (v.name().equals(ctorName)) {
                            for (var f : v.fields()) {
                                if (f.name().equals(fieldName)) {
                                    return typedProgram.resolveAlias(TypeNormalizer.substituteTypeParams(f.type(), subst));
                                }
                            }
                        }
                    }
                }
            }
            if (rec == null && data == null && matchedEnum == null) {
                TypeExpr viaCtor = typedProgram.resolveFieldType(new SimpleTypeExpr(ctorName, null), fieldName);
                if (viaCtor != null) {
                    return viaCtor;
                }
            }
        }
        return index < positionalTypes.size() ? positionalTypes.get(index) : null;
    }

    private Map<String, TypeExpr> buildEnumSubst(EnumDecl e, TypeExpr scrutineeType) {
        Map<String, TypeExpr> subst = new HashMap<>();
        if (scrutineeType instanceof GenericTypeExpr g && g.name().equals(e.name())) {
            for (int i = 0; i < Math.min(e.typeParams().size(), g.typeArgs().size()); i++) {
                subst.put(e.typeParams().get(i), g.typeArgs().get(i));
            }
        }
        return subst;
    }

    private TypeExpr extractCollectionElementType(TypeExpr iterType) {
        TypeExpr unwrapped = typedProgram.normalizer().unwrapToCarrier(iterType);
        if (unwrapped instanceof GenericTypeExpr g && !g.typeArgs().isEmpty()
            && (g.name().equals("List") || g.name().equals("Seq") || g.name().equals("Array") || g.name().equals("MutableList") || g.name().equals("Set"))) {
            return typedProgram.resolveAlias(g.typeArgs().get(0));
        }
        return null;
    }

    private TypeExpr inferExprType(Expr expr, Map<String, TypeExpr> varTypes) {
        if (expr == null) return null;
        return switch (expr) {
            case IdentExpr id -> {
                if (varTypes.containsKey(id.name())) {
                    yield typedProgram.resolveAlias(varTypes.get(id.name()));
                }
                FnDecl fn = fnDecls.get(id.name());
                if (fn != null) {
                    yield new FunctionTypeExpr(
                        fn.params().stream().map(Param::type).toList(),
                        fn.returnType(),
                        fn.effects(),
                        fn.captureBounds(),
                        fn.span()
                    );
                }
                yield typedProgram.typeOf(id);
            }
            case LambdaExpr l -> {
                Set<String> effs = new LinkedHashSet<>();
                Map<String, TypeExpr> lambdaTypes = new LinkedHashMap<>(varTypes);
                for (var p : l.params()) {
                    TypeExpr pt = typedProgram.resolveAlias(p.type());
                    if (pt != null) lambdaTypes.put(p.name(), pt);
                    else lambdaTypes.remove(p.name());
                }
                collectBlockEffects(l.body(), lambdaTypes, effs);
                yield new FunctionTypeExpr(
                    l.params().stream().map(Param::type).toList(),
                    inferBlockType(l.body(), lambdaTypes),
                    List.copyOf(effs),
                    List.of(),
                    l.span()
                );
            }
            case ParenExpr p -> inferExprType(p.inner(), varTypes);
            case ConsumeExpr c -> inferExprType(c.target(), varTypes);
            case PropagateExpr p -> {
                TypeExpr innerType = typedProgram.normalizer().unwrapToCarrier(inferExprType(p.inner(), varTypes));
                if (innerType instanceof GenericTypeExpr g
                    && (g.name().equals("Result") || g.name().equals("Option"))
                    && !g.typeArgs().isEmpty()) {
                    yield typedProgram.resolveAlias(g.typeArgs().get(0));
                }
                TypeExpr recorded = typedProgram.typeOf(p);
                yield recorded != null ? recorded : innerType;
            }
            case FieldAccessExpr fa -> {
                TypeExpr resolved = resolveFieldType(inferExprType(fa.object(), varTypes), fa.fieldName());
                yield resolved != null ? resolved : typedProgram.typeOf(fa);
            }
            case CallExpr c -> {
                FnDecl resolvedFn = typedProgram.resolveCallTarget(c);
                if (resolvedFn != null) {
                    yield typedProgram.resolveAlias(resolvedFn.returnType());
                }
                TypeExpr recordedCall = typedProgram.typeOf(c);
                if (recordedCall != null) {
                    yield recordedCall;
                }
                if (c.callee() instanceof IdentExpr id) {
                    if (varTypes.containsKey(id.name())) {
                        TypeExpr localCallee = typedProgram.normalizer().unwrapToCarrier(varTypes.get(id.name()));
                        if (localCallee instanceof FunctionTypeExpr fnType) {
                            yield typedProgram.resolveAlias(fnType.returnType());
                        }
                    }
                    FnDecl fn = fnDecls.get(id.name());
                    if (fn != null) {
                        yield typedProgram.resolveAlias(fn.returnType());
                    }
                    if (id.name().equals("validate")) {
                        TypeExpr argType = !c.args().isEmpty()
                            ? typedProgram.normalizer().unwrapToCarrier(inferExprType(c.args().get(0), varTypes))
                            : null;
                        TypeExpr inner = argType instanceof GenericTypeExpr g
                            && g.name().equals("Untrusted") && !g.typeArgs().isEmpty()
                            ? typedProgram.resolveAlias(g.typeArgs().get(0))
                            : new SimpleTypeExpr("_", c.span());
                        yield new GenericTypeExpr(
                            "Result",
                            List.of(
                                new GenericTypeExpr("Validated", List.of(inner), c.span()),
                                new SimpleTypeExpr("ValidationError", c.span())
                            ),
                            c.span()
                        );
                    }
                    if (id.name().equals("Untrusted") || id.name().equals("Validated")) {
                        TypeExpr argType = !c.args().isEmpty() ? inferExprType(c.args().get(0), varTypes) : null;
                        yield new GenericTypeExpr(
                            id.name(),
                            List.of(argType != null ? argType : new SimpleTypeExpr("_", c.span())),
                            c.span()
                        );
                    }
                    if (id.name().equals("ValidationError") && !typeDecls.containsKey(id.name())) {
                        yield new SimpleTypeExpr("ValidationError", c.span());
                    }
                    if (typeDecls.containsKey(id.name())) {
                        yield c.typeArgs().isEmpty()
                            ? new SimpleTypeExpr(id.name(), c.span())
                            : new GenericTypeExpr(id.name(), c.typeArgs(), c.span());
                    }
                }
                TypeExpr calleeType = typedProgram.normalizer().unwrapToCarrier(inferExprType(c.callee(), varTypes));
                if (calleeType instanceof FunctionTypeExpr fnType) {
                    yield typedProgram.resolveAlias(fnType.returnType());
                }
                TypeExpr recorded = typedProgram.typeOf(c);
                if (recorded != null) {
                    yield recorded;
                }
                Expr rawCallee = unwrapParen(c.callee());
                if (rawCallee instanceof IdentExpr id && !varTypes.containsKey(id.name()) && !fnDecls.containsKey(id.name())) {
                    if (id.name().equals("Some") && c.args().size() == 1) {
                        TypeExpr a0 = inferExprType(c.args().get(0), varTypes);
                        yield new GenericTypeExpr("Option",
                            List.of(a0 != null ? a0 : new SimpleTypeExpr("_", c.span())), c.span());
                    }
                    if (id.name().equals("None") && c.args().isEmpty()) {
                        yield new GenericTypeExpr("Option", List.of(new SimpleTypeExpr("_", c.span())), c.span());
                    }
                    if (id.name().equals("Ok") && c.args().size() == 1) {
                        TypeExpr a0 = inferExprType(c.args().get(0), varTypes);
                        yield new GenericTypeExpr("Result",
                            List.of(a0 != null ? a0 : new SimpleTypeExpr("_", c.span()), new SimpleTypeExpr("_", c.span())), c.span());
                    }
                    if (id.name().equals("Err") && c.args().size() == 1) {
                        TypeExpr a0 = inferExprType(c.args().get(0), varTypes);
                        yield new GenericTypeExpr("Result",
                            List.of(new SimpleTypeExpr("_", c.span()), a0 != null ? a0 : new SimpleTypeExpr("_", c.span())), c.span());
                    }
                    if (id.name().equals("Pair") && c.args().size() == 2) {
                        TypeExpr a0 = inferExprType(c.args().get(0), varTypes);
                        TypeExpr a1 = inferExprType(c.args().get(1), varTypes);
                        yield new GenericTypeExpr("Pair",
                            List.of(a0 != null ? a0 : new SimpleTypeExpr("_", c.span()),
                                a1 != null ? a1 : new SimpleTypeExpr("_", c.span())), c.span());
                    }
                    EnumVariantMatch em = resolveEnumVariant(id.name(), null);
                    if (em != null) {
                        yield new SimpleTypeExpr(em.enumDecl().name(), c.span());
                    }
                } else if (rawCallee instanceof FieldAccessExpr fa) {
                    if (unwrapParen(fa.object()) instanceof IdentExpr objId
                        && !varTypes.containsKey(objId.name())) {
                        if (objId.name().equals("Option") && fa.fieldName().equals("Some") && c.args().size() == 1) {
                            TypeExpr a0 = inferExprType(c.args().get(0), varTypes);
                            yield new GenericTypeExpr("Option",
                                List.of(a0 != null ? a0 : new SimpleTypeExpr("_", c.span())), c.span());
                        }
                        if (objId.name().equals("Option") && fa.fieldName().equals("None") && c.args().isEmpty()) {
                            yield new GenericTypeExpr("Option", List.of(new SimpleTypeExpr("_", c.span())), c.span());
                        }
                        if (objId.name().equals("Result") && fa.fieldName().equals("Ok") && c.args().size() == 1) {
                            TypeExpr a0 = inferExprType(c.args().get(0), varTypes);
                            yield new GenericTypeExpr("Result",
                                List.of(a0 != null ? a0 : new SimpleTypeExpr("_", c.span()), new SimpleTypeExpr("_", c.span())), c.span());
                        }
                        if (objId.name().equals("Result") && fa.fieldName().equals("Err") && c.args().size() == 1) {
                            TypeExpr a0 = inferExprType(c.args().get(0), varTypes);
                            yield new GenericTypeExpr("Result",
                                List.of(new SimpleTypeExpr("_", c.span()), a0 != null ? a0 : new SimpleTypeExpr("_", c.span())), c.span());
                        }
                        if ((objId.name().equals("Untrusted") || objId.name().equals("Validated"))
                            && fa.fieldName().equals("of") && c.args().size() == 1) {
                            TypeExpr a0 = inferExprType(c.args().get(0), varTypes);
                            yield new GenericTypeExpr(objId.name(),
                                List.of(a0 != null ? a0 : new SimpleTypeExpr("_", c.span())), c.span());
                        }
                        EnumVariantMatch em = resolveEnumVariant(objId.name() + "." + fa.fieldName(), null);
                        if (em != null) {
                            yield new SimpleTypeExpr(em.enumDecl().name(), c.span());
                        }
                    }
                    TypeExpr recvType = typedProgram.normalizer().unwrapToCarrier(inferExprType(fa.object(), varTypes));
                    if (recvType instanceof GenericTypeExpr g && typedProgram.resolveTypeTarget(g) == null
                        && !g.typeArgs().isEmpty()) {
                        if ("Untrusted".equals(g.name()) && "raw".equals(fa.fieldName())) {
                            yield typedProgram.resolveAlias(g.typeArgs().get(0));
                        }
                        if ("Validated".equals(g.name())
                            && ("value".equals(fa.fieldName()) || "get".equals(fa.fieldName()))) {
                            yield typedProgram.resolveAlias(g.typeArgs().get(0));
                        }
                    }
                    if (recvType instanceof SimpleTypeExpr s && "ValidationError".equals(s.name())
                        && typedProgram.resolveTypeTarget(s) == null
                        && (hasResolvedTypeTargets
                            || (resolveRecordDecl("ValidationError", null) == null
                                && resolveDataDecl("ValidationError", null) == null
                                && resolveEnumDeclByName("ValidationError") == null))
                        && ("code".equals(fa.fieldName()) || "message".equals(fa.fieldName()))) {
                        yield new SimpleTypeExpr("String", c.span());
                    }
                }
                yield null;
            }
            case ConstructorExpr c -> {
                TypeExpr recorded = typedProgram.typeOf(c);
                if (recorded != null) {
                    yield recorded;
                }
                EnumVariantMatch em = resolveEnumVariant(c.typePath(), null);
                if (em != null) {
                    yield new SimpleTypeExpr(em.enumDecl().name(), c.span());
                }
                String shortName = c.typePath().contains(".")
                    ? c.typePath().substring(c.typePath().lastIndexOf('.') + 1)
                    : c.typePath();
                yield new SimpleTypeExpr(shortName, c.span());
            }
            case TupleExpr t -> new TupleTypeExpr(
                t.elements().stream().map(e -> inferExprType(e, varTypes)).toList(),
                t.span()
            );
            case IfExpr i -> {
                TypeExpr thenT = inferExprType(i.thenBranch(), varTypes);
                TypeExpr elseT = inferExprType(i.elseBranch(), varTypes);
                if (thenT instanceof FunctionTypeExpr tf && elseT instanceof FunctionTypeExpr ef) {
                    Set<String> mergedEffs = new LinkedHashSet<>(tf.effects());
                    mergedEffs.addAll(ef.effects());
                    yield new FunctionTypeExpr(tf.paramTypes(), tf.returnType(), List.copyOf(mergedEffs), tf.captureBounds(), i.span());
                }
                TypeExpr inferred = thenT != null ? thenT : elseT;
                yield inferred != null ? inferred : typedProgram.typeOf(i);
            }
            case MatchExpr m -> {
                TypeExpr acc = null;
                for (var arm : m.arms()) {
                    TypeExpr at = inferExprType(arm.body(), varTypes);
                    if (acc instanceof FunctionTypeExpr af && at instanceof FunctionTypeExpr bf) {
                        Set<String> mergedEffs = new LinkedHashSet<>(af.effects());
                        mergedEffs.addAll(bf.effects());
                        acc = new FunctionTypeExpr(af.paramTypes(), af.returnType(), List.copyOf(mergedEffs), af.captureBounds(), m.span());
                    } else if (acc == null) {
                        acc = at;
                    }
                }
                yield acc != null ? acc : typedProgram.typeOf(m);
            }
            case BlockExpr b -> {
                TypeExpr inferred = inferBlockType(b, varTypes);
                yield inferred != null ? inferred : typedProgram.typeOf(b);
            }
            case LiteralExpr _, HoleExpr _, BinaryExpr _, UnaryExpr _,
                 ForExpr _, WhileExpr _, ScopeExpr _, ForkExpr _ -> typedProgram.typeOf(expr);
        };
    }

    private void collectBlockEffects(BlockExpr block, Map<String, TypeExpr> varTypes, Set<String> out) {
        if (block == null) return;
        Map<String, TypeExpr> localTypes = new LinkedHashMap<>(varTypes);
        for (var st : block.statements()) {
            switch (st) {
                case ValStmt v -> {
                    collectExprEffects(v.initializer(), localTypes, out);
                    TypeExpr t = v.explicitType() != null ? typedProgram.resolveAlias(v.explicitType()) : inferExprType(v.initializer(), localTypes);
                    if (t != null) localTypes.put(v.name(), t);
                }
                case LetStmt l -> {
                    collectExprEffects(l.initializer(), localTypes, out);
                    TypeExpr t = l.explicitType() != null ? typedProgram.resolveAlias(l.explicitType()) : inferExprType(l.initializer(), localTypes);
                    if (t != null) localTypes.put(l.name(), t);
                }
                case VarStmt v -> {
                    collectExprEffects(v.initializer(), localTypes, out);
                    TypeExpr t = v.explicitType() != null ? typedProgram.resolveAlias(v.explicitType()) : inferExprType(v.initializer(), localTypes);
                    if (t != null) localTypes.put(v.name(), t);
                }
                case AssignStmt a -> collectExprEffects(a.value(), localTypes, out);
                case TupleDestructureStmt td -> collectExprEffects(td.initializer(), localTypes, out);
                case ReturnStmt r -> collectExprEffects(r.value(), localTypes, out);
                case ExprStmt es -> collectExprEffects(es.expr(), localTypes, out);
                case InvariantStmt inv -> collectExprEffects(inv.condition(), localTypes, out);
                case AssumeStmt assume -> collectExprEffects(assume.condition(), localTypes, out);
                case ProofStmt proof -> collectBlockEffects(proof.body(), localTypes, out);
            }
        }
        collectExprEffects(block.tailExpr(), localTypes, out);
    }

    private void collectExprEffects(Expr expr, Map<String, TypeExpr> varTypes, Set<String> out) {
        if (expr == null) return;
        switch (expr) {
            case CallExpr call -> {
                FnDecl resolvedFn = typedProgram.resolveCallTarget(call);
                if (resolvedFn != null) {
                    out.addAll(resolvedFn.effects());
                }
                if (call.callee() instanceof IdentExpr id) {
                    if (id.name().equals("declassify")) out.add("Declassify");
                    if (resolvedFn == null) {
                        FnDecl fn = fnDecls.get(id.name());
                        if (fn != null) out.addAll(fn.effects());
                    }
                } else if (call.callee() instanceof FieldAccessExpr fa) {
                    if (fa.object() instanceof IdentExpr objId) {
                        if (isPrivilegedEffect(objId.name())) out.add(objId.name());
                    }
                    String qObjPath = extractQualifiedPath(fa.object());
                    String rootIdent = rootIdentName(fa.object());
                    ProtocolDecl staticProto = (qObjPath != null && (rootIdent == null || !varTypes.containsKey(rootIdent)))
                        ? resolveProtocolByName(qObjPath, currentUnit)
                        : null;
                    if (staticProto != null) {
                        boolean isFactory = fa.fieldName().equals("start") || fa.fieldName().equals("init")
                            || fa.fieldName().equals("open") || fa.fieldName().equals("new");
                        if (!(isFactory && call.args().isEmpty())) {
                            String knownFromState = extractArgProtocolState(call.args(), varTypes);
                            collectProtocolTransitionEffects(staticProto, fa.fieldName(), knownFromState, out);
                        }
                    } else {
                        ProtocolDecl instProto = protocolForExpr(fa.object(), varTypes);
                        if (instProto != null) {
                            TypeExpr recType = typedProgram.normalizer().unwrapToCarrier(inferExprType(fa.object(), varTypes));
                            collectProtocolTransitionEffects(instProto, fa.fieldName(), extractKnownFromState(recType), out);
                        }
                    }
                }
                TypeExpr calleeType = typedProgram.normalizer().unwrapToCarrier(inferExprType(call.callee(), varTypes));
                if (calleeType instanceof FunctionTypeExpr fnType) {
                    out.addAll(fnType.effects());
                }
                collectExprEffects(call.callee(), varTypes, out);
                for (var a : call.args()) collectExprEffects(a, varTypes, out);
            }
            case BlockExpr b -> collectBlockEffects(b, varTypes, out);
            case ScopeExpr s -> collectBlockEffects(s.body(), varTypes, out);
            case ForkExpr f -> collectBlockEffects(f.body(), varTypes, out);
            case IfExpr i -> {
                collectExprEffects(i.condition(), varTypes, out);
                collectBlockEffects(i.thenBranch(), varTypes, out);
                collectExprEffects(i.elseBranch(), varTypes, out);
            }
            case MatchExpr m -> {
                collectExprEffects(m.scrutinee(), varTypes, out);
                for (var arm : m.arms()) collectExprEffects(arm.body(), varTypes, out);
            }
            case WhileExpr w -> {
                collectExprEffects(w.condition(), varTypes, out);
                collectBlockEffects(w.body(), varTypes, out);
            }
            case ForExpr f -> {
                collectExprEffects(f.iterable(), varTypes, out);
                collectBlockEffects(f.body(), varTypes, out);
            }
            case BinaryExpr b -> {
                collectExprEffects(b.left(), varTypes, out);
                collectExprEffects(b.right(), varTypes, out);
            }
            case UnaryExpr u -> collectExprEffects(u.operand(), varTypes, out);
            case ParenExpr p -> collectExprEffects(p.inner(), varTypes, out);
            case PropagateExpr p -> collectExprEffects(p.inner(), varTypes, out);
            case ConsumeExpr c -> collectExprEffects(c.target(), varTypes, out);
            case FieldAccessExpr fa -> collectExprEffects(fa.object(), varTypes, out);
            case TupleExpr t -> { for (var e : t.elements()) collectExprEffects(e, varTypes, out); }
            case ConstructorExpr c -> { for (var f : c.fields()) collectExprEffects(f.value(), varTypes, out); }
            case LiteralExpr _, IdentExpr _, HoleExpr _, LambdaExpr _ -> {}
        }
    }

    private static String extractQualifiedPath(Expr expr) {
        if (expr instanceof IdentExpr id) {
            return id.name();
        }
        if (expr instanceof FieldAccessExpr fa) {
            String prefix = extractQualifiedPath(fa.object());
            return prefix != null ? prefix + "." + fa.fieldName() : null;
        }
        return null;
    }

    private static String rootIdentName(Expr expr) {
        Expr cur = expr;
        while (cur instanceof FieldAccessExpr fa) {
            cur = fa.object();
        }
        return cur instanceof IdentExpr id ? id.name() : null;
    }

    private ProtocolDecl resolveProtocolByName(String name, CompilationUnit unit) {
        if (name == null || name.isEmpty()) return null;
        ProtocolDecl q = typedProgram.qualifiedProtocolDecls().get(name);
        if (q != null) return q;
        TopLevelDecl qAll = qualifiedAllDecls.get(name);
        if (qAll != null) {
            if (qAll instanceof ProtocolDecl qp) return qp;
            if (qAll instanceof TypeAliasDecl ta) return resolveProtocolFromAlias(ta);
            return null;
        }
        if (name.contains(".")) {
            return null;
        }
        if (unit != null) {
            String mod = unit.modulePath() != null ? unit.modulePath() : "";
            TopLevelDecl sameMod = qualifiedAllDecls.get(qualify(mod, name));
            if (sameMod != null) {
                if (sameMod instanceof ProtocolDecl p) return p;
                if (sameMod instanceof TypeAliasDecl ta) return resolveProtocolFromAlias(ta);
                return null;
            }
            for (ImportDecl imp : unit.imports()) {
                if (imp.isWildcard() || imp.names().contains(name)) {
                    TopLevelDecl impDecl = qualifiedAllDecls.get(qualify(imp.modulePath(), name));
                    if (impDecl != null) {
                        if (impDecl instanceof ProtocolDecl impProto) return impProto;
                        if (impDecl instanceof TypeAliasDecl ta) return resolveProtocolFromAlias(ta);
                        return null;
                    }
                }
            }
        }
        ProtocolDecl fallback = protocolDecls.get(name);
        if (fallback != null) return fallback;
        TypeAliasDecl fallbackAlias = typedProgram.typeAliases().get(name);
        return fallbackAlias != null ? resolveProtocolFromAlias(fallbackAlias) : null;
    }

    private ProtocolDecl resolveProtocolFromAlias(TypeAliasDecl alias) {
        if (alias == null || alias.targetType() == null) return null;
        TypeExpr carrier = typedProgram.normalizer().unwrapToCarrier(alias.targetType());
        if (carrier == null) return null;
        TopLevelDecl target = typedProgram.resolveTypeTarget(carrier);
        if (target instanceof ProtocolDecl tp) {
            return tp;
        }
        if (target != null) {
            return null;
        }
        String targetName = switch (carrier) {
            case SimpleTypeExpr s -> s.name();
            case GenericTypeExpr g -> g.name();
            default -> null;
        };
        if (targetName == null || targetName.isEmpty()) return null;
        ProtocolDecl q = typedProgram.qualifiedProtocolDecls().get(targetName);
        return q != null ? q : protocolDecls.get(targetName);
    }

    private ProtocolDecl resolveParentProtocol(ProtocolDecl proto) {
        if (proto == null || proto.parentProtocol() == null || proto.parentProtocol().isEmpty()) {
            return null;
        }
        return resolveProtocolByName(proto.parentProtocol(), protocolUnits.get(proto));
    }

    private List<ProtocolDecl.Transition> collectProtocolTransitions(ProtocolDecl proto, String action) {
        if (proto == null || action == null) return List.of();
        Set<String> allowedStates = new LinkedHashSet<>(proto.states());
        Set<String> finalStates = new LinkedHashSet<>(proto.finalStates());
        List<ProtocolDecl.Transition> result = new ArrayList<>();
        Set<String> seenPairs = new HashSet<>();
        for (var tr : proto.transitions()) {
            if (tr.name().equals(action) && seenPairs.add(tr.fromState() + "\0" + tr.name())) {
                result.add(tr);
            }
        }
        Set<ProtocolDecl> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        visited.add(proto);
        ProtocolDecl cur = resolveParentProtocol(proto);
        while (cur != null && visited.add(cur)) {
            for (var tr : cur.transitions()) {
                if (tr.name().equals(action)
                    && allowedStates.contains(tr.fromState())
                    && allowedStates.contains(tr.toState())
                    && !finalStates.contains(tr.fromState())
                    && seenPairs.add(tr.fromState() + "\0" + tr.name())) {
                    result.add(tr);
                }
            }
            cur = resolveParentProtocol(cur);
        }
        return result;
    }

    private static String extractKnownFromState(TypeExpr carrier) {
        if (carrier instanceof GenericTypeExpr g && !g.typeArgs().isEmpty()
            && g.typeArgs().get(0) instanceof SimpleTypeExpr st
            && !"_".equals(st.name())) {
            return st.name();
        }
        return null;
    }

    private String extractArgProtocolState(List<Expr> args, Map<String, TypeExpr> varTypes) {
        if (args.isEmpty()) return null;
        Expr first = args.get(0);
        while (first instanceof ConsumeExpr || first instanceof ParenExpr) {
            if (first instanceof ConsumeExpr ce) first = ce.target();
            else if (first instanceof ParenExpr pe) first = pe.inner();
        }
        TypeExpr argType = inferExprType(first, varTypes);
        return extractKnownFromState(typedProgram.normalizer().unwrapToCarrier(argType));
    }

    private List<ProtocolDecl.Transition> matchProtocolTransitions(
        ProtocolDecl proto,
        String action,
        String knownFromState
    ) {
        List<ProtocolDecl.Transition> candidates = collectProtocolTransitions(proto, action);
        if (knownFromState != null) {
            List<ProtocolDecl.Transition> exact = new ArrayList<>();
            for (var tr : candidates) {
                if (tr.fromState().equals(knownFromState)) {
                    exact.add(tr);
                }
            }
            if (!exact.isEmpty()) {
                return exact;
            }
        }
        return candidates;
    }

    private void collectProtocolTransitionEffects(
        ProtocolDecl proto,
        String action,
        String knownFromState,
        Set<String> out
    ) {
        if (proto == null || action == null) return;
        for (var tr : matchProtocolTransitions(proto, action, knownFromState)) {
            out.addAll(tr.effects());
        }
    }

    private ProtocolDecl protocolForExpr(Expr expr, Map<String, TypeExpr> varTypes) {
        TypeExpr raw = inferExprType(expr, varTypes);
        if (raw == null) return null;
        TopLevelDecl rawTarget = typedProgram.resolveTypeTarget(raw);
        if (rawTarget instanceof ProtocolDecl tp) {
            return tp;
        }
        if (rawTarget != null && !(rawTarget instanceof TypeAliasDecl)) {
            return null;
        }
        TypeExpr t = typedProgram.normalizer().unwrapToCarrier(raw);
        if (t == null) return null;
        TopLevelDecl target = typedProgram.resolveTypeTarget(t);
        if (target instanceof ProtocolDecl tp) {
            return tp;
        }
        if (target != null) {
            return null;
        }
        String name = switch (t) {
            case SimpleTypeExpr s -> s.name();
            case GenericTypeExpr g -> g.name();
            case UnitTypeExpr _, CapabilityTypeExpr _, CaptureSetTypeExpr _,
                 RefinedTypeExpr _, RangeTypeExpr _, FunctionTypeExpr _, TupleTypeExpr _ -> null;
        };
        if (name == null) return null;
        return resolveProtocolByName(name, currentUnit);
    }

    private TypeExpr inferBlockType(BlockExpr block, Map<String, TypeExpr> varTypes) {
        if (block == null) return null;
        Map<String, TypeExpr> localTypes = new LinkedHashMap<>(varTypes);
        for (var st : block.statements()) {
            switch (st) {
                case ValStmt v -> {
                    TypeExpr t = v.explicitType() != null ? typedProgram.resolveAlias(v.explicitType()) : inferExprType(v.initializer(), localTypes);
                    if (t != null) localTypes.put(v.name(), t);
                }
                case LetStmt l -> {
                    TypeExpr t = l.explicitType() != null ? typedProgram.resolveAlias(l.explicitType()) : inferExprType(l.initializer(), localTypes);
                    if (t != null) localTypes.put(l.name(), t);
                }
                case VarStmt v -> {
                    TypeExpr t = v.explicitType() != null ? typedProgram.resolveAlias(v.explicitType()) : inferExprType(v.initializer(), localTypes);
                    if (t != null) localTypes.put(v.name(), t);
                }
                case AssignStmt _, TupleDestructureStmt _, ReturnStmt _, ExprStmt _,
                     InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
            }
        }
        return inferExprType(block.tailExpr(), localTypes);
    }

    private TypeExpr resolveFieldType(TypeExpr ownerType, String fieldName) {
        TypeExpr resolved = typedProgram.resolveFieldType(ownerType, fieldName);
        if (resolved != null || ownerType == null || fieldName == null) {
            return resolved;
        }
        TypeExpr unwrapped = typedProgram.normalizer().unwrapToCarrier(ownerType);
        if (unwrapped == null) return null;
        RecordDecl rec = resolveRecordDecl(null, unwrapped);
        if (rec != null) {
            for (var p : rec.params()) {
                if (p.name().equals(fieldName)) {
                    return typedProgram.resolveAlias(p.type());
                }
            }
        }
        DataDecl data = resolveDataDecl(null, unwrapped);
        if (data != null) {
            for (var f : data.fields()) {
                if (f.name().equals(fieldName)) {
                    return typedProgram.resolveAlias(f.type());
                }
            }
        }
        EnumDecl e = resolveEnumDecl(unwrapped);
        if (e != null) {
            Map<String, TypeExpr> subst = buildEnumSubst(e, unwrapped);
            for (var v : e.variants()) {
                for (var f : v.fields()) {
                    if (f.name().equals(fieldName)) {
                        return typedProgram.resolveAlias(TypeNormalizer.substituteTypeParams(f.type(), subst));
                    }
                }
            }
        }
        return null;
    }

    private boolean isPrivilegedEffect(String eff) {
        if (eff == null || eff.isEmpty()) return false;
        if (privilegedEffects.contains(eff)) return true;
        String noDots = eff.replace(".", "");
        if (privilegedEffects.contains(noDots)) return true;
        int dot = eff.indexOf('.');
        return dot > 0 && privilegedEffects.contains(eff.substring(0, dot));
    }

    private void checkPrivilegedCall(CallExpr call, Map<String, TypeExpr> varTypes) {
        boolean reportedDirectFn = false;
        FnDecl resolvedFn = typedProgram.resolveCallTarget(call);
        if (resolvedFn != null) {
            reportedDirectFn = true;
            for (var eff : resolvedFn.effects()) {
                if (isPrivilegedEffect(eff)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-IFC-PC-001",
                        "Privileged effect '" + eff + "' in call to '" + resolvedFn.name()
                            + "' cannot be executed under an Untrusted control-flow guard",
                        call.span()
                    ));
                }
            }
        }
        if (call.callee() instanceof IdentExpr id) {
            if (id.name().equals("declassify") && isPrivilegedEffect("Declassify")) {
                diagnostics.add(Diagnostic.error(
                    "YAME-IFC-PC-001",
                    "Privileged effect 'Declassify' cannot be invoked under an Untrusted control-flow guard",
                    call.span()
                ));
                return;
            }
            if (!reportedDirectFn) {
                var fn = fnDecls.get(id.name());
                if (fn != null) {
                    reportedDirectFn = true;
                    for (var eff : fn.effects()) {
                        if (isPrivilegedEffect(eff)) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-IFC-PC-001",
                                "Privileged effect '" + eff + "' in call to '" + id.name()
                                    + "' cannot be executed under an Untrusted control-flow guard",
                                call.span()
                            ));
                        }
                    }
                }
            }
        } else if (call.callee() instanceof FieldAccessExpr fa) {
            if (fa.object() instanceof IdentExpr objId) {
                if (isPrivilegedEffect(objId.name())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-IFC-PC-001",
                        "Privileged effect '" + objId.name() + "' cannot be executed under an Untrusted control-flow guard",
                        call.span()
                    ));
                }
            }
            String qObjPath = extractQualifiedPath(fa.object());
            String rootIdent = rootIdentName(fa.object());
            ProtocolDecl staticProto = (qObjPath != null && (rootIdent == null || !varTypes.containsKey(rootIdent)))
                ? resolveProtocolByName(qObjPath, currentUnit)
                : null;
            if (staticProto != null) {
                boolean isFactory = fa.fieldName().equals("start") || fa.fieldName().equals("init")
                    || fa.fieldName().equals("open") || fa.fieldName().equals("new");
                if (!(isFactory && call.args().isEmpty())) {
                    String knownFromState = extractArgProtocolState(call.args(), varTypes);
                    reportProtocolTransitionIfPrivileged(staticProto, fa.fieldName(), knownFromState, call.span());
                }
            } else {
                ProtocolDecl instProto = protocolForExpr(fa.object(), varTypes);
                if (instProto != null) {
                    TypeExpr recType = typedProgram.normalizer().unwrapToCarrier(inferExprType(fa.object(), varTypes));
                    reportProtocolTransitionIfPrivileged(instProto, fa.fieldName(), extractKnownFromState(recType), call.span());
                }
            }
        }
        if (!reportedDirectFn) {
            TypeExpr calleeType = typedProgram.normalizer().unwrapToCarrier(inferExprType(call.callee(), varTypes));
            if (calleeType instanceof FunctionTypeExpr fnType) {
                for (var eff : fnType.effects()) {
                    if (isPrivilegedEffect(eff)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-IFC-PC-001",
                            "Privileged effect '" + eff + "' in callback invocation cannot be executed under an Untrusted control-flow guard",
                            call.span()
                        ));
                    }
                }
            }
        }
    }

    private void reportProtocolTransitionIfPrivileged(
        ProtocolDecl proto,
        String action,
        String knownFromState,
        SourceSpan span
    ) {
        for (var tr : matchProtocolTransitions(proto, action, knownFromState)) {
            for (var eff : tr.effects()) {
                if (isPrivilegedEffect(eff)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-IFC-PC-001",
                        "Privileged effect '" + eff + "' in protocol transition '"
                            + proto.name() + "." + tr.name()
                            + "' cannot be executed under an Untrusted control-flow guard",
                        span
                    ));
                }
            }
        }
    }

    private boolean isUntrustedType(TypeExpr type) {
        TypeExpr resolved = typedProgram.resolveAlias(type);
        if (resolved == null) return false;
        return switch (resolved) {
            case GenericTypeExpr g -> g.name().equals("Untrusted");
            case SimpleTypeExpr s -> s.name().equals("Untrusted");
            case CapabilityTypeExpr c -> isUntrustedType(c.inner());
            case RefinedTypeExpr r -> isUntrustedType(r.baseType());
            case RangeTypeExpr r -> isUntrustedType(r.baseType());
            case UnitTypeExpr _, CaptureSetTypeExpr _, FunctionTypeExpr _, TupleTypeExpr _ -> false;
        };
    }

    private boolean isValidatedValueType(TypeExpr type) {
        return isValidatedValueType(type, new LinkedHashSet<>());
    }

    private boolean isValidatedValueType(TypeExpr type, Set<String> visiting) {
        TypeExpr resolved = typedProgram.resolveAlias(type);
        if (resolved == null) return false;
        return switch (resolved) {
            case GenericTypeExpr g -> g.name().equals("Validated")
                && typedProgram.resolveTypeTarget(g) == null
                && g.typeArgs().stream().noneMatch(arg -> containsUntrustedType(arg, visiting));
            case SimpleTypeExpr s -> s.name().equals("Validated")
                && typedProgram.resolveTypeTarget(s) == null;
            case CapabilityTypeExpr c -> isValidatedValueType(c.inner(), visiting);
            case RefinedTypeExpr r -> isValidatedValueType(r.baseType(), visiting);
            case RangeTypeExpr r -> isValidatedValueType(r.baseType(), visiting);
            case UnitTypeExpr _, CaptureSetTypeExpr _, FunctionTypeExpr _, TupleTypeExpr _ -> false;
        };
    }

    private boolean isValidationResultType(TypeExpr type) {
        return isValidationResultType(type, new LinkedHashSet<>());
    }

    private boolean isValidationResultType(TypeExpr type, Set<String> visiting) {
        TypeExpr resolved = typedProgram.resolveAlias(type);
        if (resolved == null) return false;
        return switch (resolved) {
            case GenericTypeExpr g -> g.name().equals("Result")
                && !g.typeArgs().isEmpty()
                && isValidatedValueType(g.typeArgs().get(0), visiting);
            case CapabilityTypeExpr c -> isValidationResultType(c.inner(), visiting);
            case RefinedTypeExpr r -> isValidationResultType(r.baseType(), visiting);
            case RangeTypeExpr r -> isValidationResultType(r.baseType(), visiting);
            case SimpleTypeExpr _, UnitTypeExpr _, CaptureSetTypeExpr _, FunctionTypeExpr _, TupleTypeExpr _ -> false;
        };
    }

    private boolean isOkConstructorPattern(Pattern pattern) {
        return pattern instanceof ConstructorPattern cp
            && (cp.typePath().equals("Ok") || cp.typePath().endsWith(".Ok"));
    }

    private boolean isDirectResultOrValidatedConstructor(CallExpr c) {
        Expr callee = unwrapParen(c.callee());
        if (callee instanceof IdentExpr id) {
            String n = id.name();
            return n.equals("Ok") || n.equals("Err") || n.equals("Some") || n.equals("None")
                || n.equals("Validated") || n.equals("Untrusted")
                || ((n.equals("toResult") || n.equals("refine")) && typedProgram.resolveCallTarget(c) == null);
        }
        if (callee instanceof FieldAccessExpr fa && unwrapParen(fa.object()) instanceof IdentExpr objId) {
            return (objId.name().equals("Result") && (fa.fieldName().equals("Ok") || fa.fieldName().equals("Err")))
                || (objId.name().equals("Option") && (fa.fieldName().equals("Some") || fa.fieldName().equals("None")))
                || ((objId.name().equals("Validated") || objId.name().equals("Untrusted")) && fa.fieldName().equals("of"));
        }
        return false;
    }

    private boolean isValidationResultExpr(
        Expr expr,
        Set<String> untrustedVars,
        Map<String, TypeExpr> varTypes,
        Set<String> validatedResultVars,
        Map<String, ValueTree<LeafTaint>> varTrees
    ) {
        return isValidationResultTree(evalExprTree(expr, untrustedVars, varTypes, validatedResultVars, varTrees));
    }

    private boolean isValidatedSuccessExpr(
        Expr expr,
        Set<String> untrustedVars,
        Map<String, TypeExpr> varTypes,
        Set<String> validatedResultVars,
        Map<String, ValueTree<LeafTaint>> varTrees
    ) {
        return isValidatedSuccessTree(evalExprTree(expr, untrustedVars, varTypes, validatedResultVars, varTrees));
    }

    private boolean blockAlwaysReturns(BlockExpr block) {
        if (block == null) return false;
        for (var stmt : block.statements()) {
            if (stmt instanceof ReturnStmt) return true;
            if (stmt instanceof ExprStmt es && exprAlwaysReturns(es.expr())) return true;
        }
        return block.tailExpr() != null && exprAlwaysReturns(block.tailExpr());
    }

    private boolean exprAlwaysReturns(Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case BlockExpr b -> blockAlwaysReturns(b);
            case ScopeExpr s -> blockAlwaysReturns(s.body());
            case IfExpr i -> i.elseBranch() != null
                && blockAlwaysReturns(i.thenBranch())
                && exprAlwaysReturns(i.elseBranch());
            case MatchExpr m -> !m.arms().isEmpty()
                && m.arms().stream().allMatch(arm -> exprAlwaysReturns(arm.body()));
            case ParenExpr p -> exprAlwaysReturns(p.inner());
            case LiteralExpr _, IdentExpr _, HoleExpr _, BinaryExpr _, UnaryExpr _,
                 CallExpr _, FieldAccessExpr _, ConstructorExpr _, PropagateExpr _,
                 ForExpr _, WhileExpr _, LambdaExpr _, ForkExpr _, ConsumeExpr _, TupleExpr _ -> false;
        };
    }

    private boolean blockContainsReturn(BlockExpr block) {
        if (block == null) return false;
        for (var stmt : block.statements()) {
            boolean inner = switch (stmt) {
                case ReturnStmt _ -> true;
                case ValStmt v -> exprContainsReturn(v.initializer());
                case LetStmt l -> exprContainsReturn(l.initializer());
                case VarStmt v -> exprContainsReturn(v.initializer());
                case AssignStmt a -> exprContainsReturn(a.value());
                case TupleDestructureStmt td -> exprContainsReturn(td.initializer());
                case ExprStmt es -> exprContainsReturn(es.expr());
                case InvariantStmt _, ProofStmt _, AssumeStmt _ -> false;
            };
            if (inner) return true;
        }
        return exprContainsReturn(block.tailExpr());
    }

    private boolean exprContainsReturn(Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case BlockExpr b -> blockContainsReturn(b);
            case ScopeExpr s -> blockContainsReturn(s.body());
            case IfExpr i -> exprContainsReturn(i.condition())
                || blockContainsReturn(i.thenBranch())
                || exprContainsReturn(i.elseBranch());
            case MatchExpr m -> exprContainsReturn(m.scrutinee())
                || m.arms().stream().anyMatch(arm -> exprContainsReturn(arm.body()));
            case WhileExpr w -> exprContainsReturn(w.condition()) || blockContainsReturn(w.body());
            case ForExpr f -> exprContainsReturn(f.iterable()) || blockContainsReturn(f.body());
            case CallExpr c -> exprContainsReturn(c.callee()) || c.args().stream().anyMatch(this::exprContainsReturn);
            case BinaryExpr b -> exprContainsReturn(b.left()) || exprContainsReturn(b.right());
            case UnaryExpr u -> exprContainsReturn(u.operand());
            case ParenExpr p -> exprContainsReturn(p.inner());
            case PropagateExpr p -> exprContainsReturn(p.inner());
            case FieldAccessExpr fa -> exprContainsReturn(fa.object());
            case ConsumeExpr c -> exprContainsReturn(c.target());
            case TupleExpr t -> t.elements().stream().anyMatch(this::exprContainsReturn);
            case ConstructorExpr c -> c.fields().stream().anyMatch(f -> exprContainsReturn(f.value()));
            case LiteralExpr _, IdentExpr _, HoleExpr _, LambdaExpr _, ForkExpr _ -> false;
        };
    }

    private boolean isExprUntrusted(
        Expr expr,
        Set<String> untrustedVars,
        Map<String, TypeExpr> varTypes,
        Set<String> validatedResultVars,
        Map<String, ValueTree<LeafTaint>> varTrees
    ) {
        if (expr == null) return false;
        ValueTree<LeafTaint> tree = evalExprTree(expr, untrustedVars, varTypes, validatedResultVars, varTrees);
        return !isValidatedSuccessTree(tree) && treeAnyUntrusted(tree);
    }

    private ValueTree<LeafTaint> evalExprTree(
        Expr expr,
        Set<String> untrustedVars,
        Map<String, TypeExpr> varTypes,
        Set<String> validatedResultVars,
        Map<String, ValueTree<LeafTaint>> varTrees
    ) {
        if (expr == null) return ValueTree.ofLeaf(LeafTaint.CLEAN);
        return switch (expr) {
            case ParenExpr p -> evalExprTree(p.inner(), untrustedVars, varTypes, validatedResultVars, varTrees);
            case ConsumeExpr c -> evalExprTree(c.target(), untrustedVars, varTypes, validatedResultVars, varTrees);
            case IdentExpr id -> {
                TypeExpr t = inferExprType(id, varTypes);
                if (isUntrustedType(t)) {
                    yield ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                }
                ValueTree<LeafTaint> stored = varTrees.get(id.name());
                if (stored != null) {
                    yield stored;
                }
                if (untrustedVars.contains(id.name())) {
                    yield ValueTree.ofLeaf(
                        validatedResultVars.contains(id.name())
                            ? LeafTaint.VALIDATED_RESULT_UNTRUSTED
                            : LeafTaint.UNTRUSTED
                    );
                }
                if (validatedResultVars.contains(id.name())) {
                    yield ValueTree.ofLeaf(LeafTaint.VALIDATED_RESULT_CLEAN);
                }
                if (!varTypes.containsKey(id.name()) && !fnDecls.containsKey(id.name())) {
                    if (id.name().equals("None")) {
                        yield ValueTree.ofFields(Map.of(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN)));
                    }
                    EnumVariantMatch em = resolveEnumVariant(id.name(), null);
                    if (em != null && em.variant().fields().isEmpty()) {
                        yield ValueTree.ofFields(Map.of(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN)));
                    }
                }
                yield treeFromType(t, false);
            }
            case FieldAccessExpr fa -> {
                Expr rawObj = unwrapParen(fa.object());
                if (rawObj instanceof IdentExpr objId
                    && !varTypes.containsKey(objId.name())
                    && !varTrees.containsKey(objId.name())) {
                    if (objId.name().equals("Option") && fa.fieldName().equals("None")) {
                        yield ValueTree.ofFields(Map.of(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN)));
                    }
                    EnumVariantMatch em = resolveEnumVariant(objId.name() + "." + fa.fieldName(), null);
                    if (em != null && em.variant().fields().isEmpty()) {
                        yield ValueTree.ofFields(Map.of(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN)));
                    }
                }
                ValueTree<LeafTaint> objTree = evalExprTree(fa.object(), untrustedVars, varTypes, validatedResultVars, varTrees);
                TypeExpr objType = inferExprType(fa.object(), varTypes);
                TypeExpr fieldType = resolveFieldType(objType, fa.fieldName());
                if (fieldType == null) {
                    fieldType = typedProgram.typeOf(fa);
                }
                if (objTree instanceof ValueTree.Tuple<LeafTaint> tup) {
                    Integer idx = parseTupleIndex(fa.fieldName());
                    if (idx == null && fa.fieldName().equals("first")) idx = 0;
                    else if (idx == null && fa.fieldName().equals("second")) idx = 1;
                    if (idx != null && idx >= 0 && idx < tup.elements().size()) {
                        yield refineTreeWithType(tup.elements().get(idx), fieldType);
                    }
                    yield treeAnyUntrusted(objTree)
                        ? ValueTree.ofLeaf(LeafTaint.UNTRUSTED)
                        : treeFromType(fieldType, false);
                }
                if (objTree instanceof ValueTree.Fields<LeafTaint> fields) {
                    ValueTree<LeafTaint> fTree = fields.field(fa.fieldName());
                    if (fTree == null) {
                        String suffix = "." + fa.fieldName();
                        for (var entry : fields.fields().entrySet()) {
                            if (entry.getKey().endsWith(suffix)) {
                                fTree = fTree == null ? entry.getValue() : joinTrees(fTree, entry.getValue());
                            }
                        }
                    }
                    if (fTree != null) {
                        ValueTree<LeafTaint> refined = refineTreeWithType(fTree, fieldType);
                        yield treeAnyUntrusted(fields.field(TAG_FIELD)) ? taintTree(refined) : refined;
                    }
                    if (treeAnyUntrusted(fields.field(TAG_FIELD))) {
                        yield ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                    }
                    yield treeFromType(fieldType, false);
                }
                if (objTree instanceof ValueTree.Leaf<LeafTaint> lf && lf.value().untrusted()) {
                    yield ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                }
                yield treeFromType(fieldType, false);
            }
            case TupleExpr t -> {
                if (t.elements().isEmpty()) {
                    yield ValueTree.ofLeaf(LeafTaint.CLEAN);
                }
                List<ValueTree<LeafTaint>> elems = new ArrayList<>(t.elements().size());
                for (var elem : t.elements()) {
                    elems.add(evalExprTree(elem, untrustedVars, varTypes, validatedResultVars, varTrees));
                }
                ValueTree<LeafTaint> tup = ValueTree.ofTuple(elems);
                yield tup != null ? tup : ValueTree.ofLeaf(LeafTaint.CLEAN);
            }
            case ConstructorExpr c -> {
                String shortName = c.typePath().contains(".")
                    ? c.typePath().substring(c.typePath().lastIndexOf('.') + 1)
                    : c.typePath();
                TopLevelDecl resolvedCtor = typedProgram.resolveConstructorTarget(c);
                TypeExpr typedCtor = typedProgram.typeOf(c);
                boolean isBuiltinValidationErrorCtor = resolvedCtor == null
                    && "ValidationError".equals(c.typePath())
                    && (typedCtor != null
                        ? isBuiltinCarrierType(typedProgram.normalizer().unwrapToCarrier(typedCtor))
                        : !typeDecls.containsKey("ValidationError"));
                EnumVariantMatch enumMatch = isBuiltinValidationErrorCtor ? null : resolveEnumVariant(c.typePath(), null);
                if (enumMatch != null) {
                    Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
                    fields.put(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN));
                    Variant variant = enumMatch.variant();
                    List<FieldDecl> vFields = variant.fields();
                    Set<String> declaredNames = new LinkedHashSet<>();
                    for (FieldDecl fd : vFields) declaredNames.add(fd.name());
                    for (int i = 0; i < c.fields().size(); i++) {
                        var field = c.fields().get(i);
                        ValueTree<LeafTaint> fTree = evalExprTree(field.value(), untrustedVars, varTypes, validatedResultVars, varTrees);
                        String fname = (field.name() != null && declaredNames.contains(field.name()))
                            ? field.name()
                            : (i < vFields.size() ? vFields.get(i).name() : field.name());
                        TypeExpr ft = null;
                        for (FieldDecl fd : vFields) {
                            if (fd.name().equals(fname)) {
                                ft = typedProgram.resolveAlias(fd.type());
                                break;
                            }
                        }
                        if (fname != null) {
                            fields.put(variant.name() + "." + fname, refineTreeWithType(fTree, ft));
                        }
                    }
                    ValueTree<LeafTaint> tree = ValueTree.ofFields(fields);
                    yield tree != null ? tree : ValueTree.ofLeaf(LeafTaint.CLEAN);
                }
                if (shortName.equals("Some") || shortName.equals("Ok") || shortName.equals("Err") || shortName.equals("None")) {
                    Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
                    fields.put(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN));
                    String defaultKey = shortName.equals("Err") ? "Err.error" : shortName + ".value";
                    for (var field : c.fields()) {
                        ValueTree<LeafTaint> fTree = evalExprTree(field.value(), untrustedVars, varTypes, validatedResultVars, varTrees);
                        String key = field.name() != null ? shortName + "." + field.name() : defaultKey;
                        fields.put(key, fTree);
                    }
                    ValueTree<LeafTaint> tree = ValueTree.ofFields(fields);
                    yield tree != null ? tree : ValueTree.ofLeaf(LeafTaint.CLEAN);
                }
                if (c.fields().isEmpty()) {
                    yield ValueTree.ofLeaf(LeafTaint.CLEAN);
                }
                RecordDecl ctorRec = isBuiltinValidationErrorCtor ? null
                    : (resolvedCtor instanceof RecordDecl rr ? rr : resolveRecordDecl(shortName, null));
                DataDecl ctorData = isBuiltinValidationErrorCtor ? null
                    : (resolvedCtor instanceof DataDecl dd ? dd : resolveDataDecl(shortName, null));
                TypeExpr ctorType = new SimpleTypeExpr(shortName, c.span());
                Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
                for (var field : c.fields()) {
                    ValueTree<LeafTaint> fTree = evalExprTree(field.value(), untrustedVars, varTypes, validatedResultVars, varTrees);
                    TypeExpr ft = null;
                    if (ctorRec != null) {
                        for (Param p : ctorRec.params()) {
                            if (p.name().equals(field.name())) {
                                ft = typedProgram.resolveAlias(p.type());
                                break;
                            }
                        }
                    } else if (ctorData != null) {
                        for (FieldDecl fd : ctorData.fields()) {
                            if (fd.name().equals(field.name())) {
                                ft = typedProgram.resolveAlias(fd.type());
                                break;
                            }
                        }
                    } else {
                        ft = resolveFieldType(ctorType, field.name());
                    }
                    fields.put(field.name(), refineTreeWithType(fTree, ft));
                }
                ValueTree<LeafTaint> tree = ValueTree.ofFields(fields);
                yield tree != null ? tree : ValueTree.ofLeaf(LeafTaint.CLEAN);
            }
            case CallExpr c -> {
                Expr rawCallee = unwrapParen(c.callee());
                TopLevelDecl ctorTarget = typedProgram.resolveCallConstructorTarget(c);
                if (ctorTarget instanceof RecordDecl rec && rec.params().size() == c.args().size()) {
                    Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
                    for (int i = 0; i < rec.params().size(); i++) {
                        ValueTree<LeafTaint> argTree = evalExprTree(c.args().get(i), untrustedVars, varTypes, validatedResultVars, varTrees);
                        TypeExpr ft = typedProgram.resolveAlias(rec.params().get(i).type());
                        fields.put(rec.params().get(i).name(), refineTreeWithType(argTree, ft));
                    }
                    ValueTree<LeafTaint> tree = ValueTree.ofFields(fields);
                    yield tree != null ? tree : ValueTree.ofLeaf(LeafTaint.CLEAN);
                }
                if (ctorTarget instanceof DataDecl data && data.fields().size() == c.args().size()) {
                    Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
                    for (int i = 0; i < data.fields().size(); i++) {
                        ValueTree<LeafTaint> argTree = evalExprTree(c.args().get(i), untrustedVars, varTypes, validatedResultVars, varTrees);
                        TypeExpr ft = typedProgram.resolveAlias(data.fields().get(i).type());
                        fields.put(data.fields().get(i).name(), refineTreeWithType(argTree, ft));
                    }
                    ValueTree<LeafTaint> tree = ValueTree.ofFields(fields);
                    yield tree != null ? tree : ValueTree.ofLeaf(LeafTaint.CLEAN);
                }
                if (rawCallee instanceof IdentExpr id && !varTypes.containsKey(id.name())) {
                    if (ctorTarget == null && "ValidationError".equals(id.name())
                        && !fnDecls.containsKey(id.name()) && c.args().size() == 2) {
                        TypeExpr typedCall = typedProgram.typeOf(c);
                        boolean isBuiltinValErr = typedCall != null
                            ? isBuiltinCarrierType(typedProgram.normalizer().unwrapToCarrier(typedCall))
                            : !typeDecls.containsKey("ValidationError");
                        if (isBuiltinValErr) {
                            Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
                            ValueTree<LeafTaint> codeTree = evalExprTree(c.args().get(0), untrustedVars, varTypes, validatedResultVars, varTrees);
                            ValueTree<LeafTaint> msgTree = evalExprTree(c.args().get(1), untrustedVars, varTypes, validatedResultVars, varTrees);
                            fields.put("code", codeTree != null ? codeTree : ValueTree.ofLeaf(LeafTaint.CLEAN));
                            fields.put("message", msgTree != null ? msgTree : ValueTree.ofLeaf(LeafTaint.CLEAN));
                            ValueTree<LeafTaint> tree = ValueTree.ofFields(fields);
                            yield tree != null ? tree : ValueTree.ofLeaf(LeafTaint.CLEAN);
                        }
                    }
                    RecordDecl rec = resolveRecordDecl(id.name(), null);
                    if (rec != null && rec.params().size() == c.args().size()) {
                        Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
                        for (int i = 0; i < rec.params().size(); i++) {
                            ValueTree<LeafTaint> argTree = evalExprTree(c.args().get(i), untrustedVars, varTypes, validatedResultVars, varTrees);
                            TypeExpr ft = typedProgram.resolveAlias(rec.params().get(i).type());
                            fields.put(rec.params().get(i).name(), refineTreeWithType(argTree, ft));
                        }
                        ValueTree<LeafTaint> tree = ValueTree.ofFields(fields);
                        yield tree != null ? tree : ValueTree.ofLeaf(LeafTaint.CLEAN);
                    }
                    DataDecl data = resolveDataDecl(id.name(), null);
                    if (data != null && data.fields().size() == c.args().size()) {
                        Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
                        for (int i = 0; i < data.fields().size(); i++) {
                            ValueTree<LeafTaint> argTree = evalExprTree(c.args().get(i), untrustedVars, varTypes, validatedResultVars, varTrees);
                            TypeExpr ft = typedProgram.resolveAlias(data.fields().get(i).type());
                            fields.put(data.fields().get(i).name(), refineTreeWithType(argTree, ft));
                        }
                        ValueTree<LeafTaint> tree = ValueTree.ofFields(fields);
                        yield tree != null ? tree : ValueTree.ofLeaf(LeafTaint.CLEAN);
                    }
                    if (!fnDecls.containsKey(id.name())) {
                        ValueTree<LeafTaint> wrapperTree = evalWrapperOrEnumCallTree(
                            id.name(), c.args(), untrustedVars, varTypes, validatedResultVars, varTrees);
                        if (wrapperTree != null) {
                            yield wrapperTree;
                        }
                    }
                } else if (rawCallee instanceof FieldAccessExpr fa
                    && unwrapParen(fa.object()) instanceof IdentExpr objId
                    && !varTypes.containsKey(objId.name())
                    && !varTrees.containsKey(objId.name())) {
                    ValueTree<LeafTaint> qualifiedTree = evalQualifiedWrapperOrEnumCallTree(
                        objId.name(), fa.fieldName(), c.args(), untrustedVars, varTypes, validatedResultVars, varTrees);
                    if (qualifiedTree != null) {
                        yield qualifiedTree;
                    }
                }
                boolean calleeUntrusted = treeAnyUntrusted(evalExprTree(c.callee(), untrustedVars, varTypes, validatedResultVars, varTrees));
                boolean anyArgUntrusted = false;
                for (var arg : c.args()) {
                    if (treeAnyUntrusted(evalExprTree(arg, untrustedVars, varTypes, validatedResultVars, varTrees))) {
                        anyArgUntrusted = true;
                    }
                }
                TypeExpr retType = inferExprType(c, varTypes);
                boolean isValCall = !isDirectResultOrValidatedConstructor(c)
                    && !calleeUntrusted
                    && isValidationResultType(retType);
                if (isValCall) {
                    yield ValueTree.ofLeaf(
                        anyArgUntrusted ? LeafTaint.VALIDATED_RESULT_UNTRUSTED : LeafTaint.VALIDATED_RESULT_CLEAN
                    );
                }
                if (calleeUntrusted || anyArgUntrusted || isUntrustedType(retType)) {
                    yield ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                }
                yield treeFromType(retType, false);
            }
            case PropagateExpr p -> {
                ValueTree<LeafTaint> innerTree = evalExprTree(p.inner(), untrustedVars, varTypes, validatedResultVars, varTrees);
                if (isValidationResultTree(innerTree)) {
                    yield ValueTree.ofLeaf(LeafTaint.VALIDATED_SUCCESS);
                }
                if (innerTree instanceof ValueTree.Fields<LeafTaint> fields && fields.field(TAG_FIELD) != null) {
                    boolean tagUntrusted = treeAnyUntrusted(fields.field(TAG_FIELD));
                    ValueTree<LeafTaint> payload = fields.field("Some.value");
                    if (payload == null) payload = fields.field("Ok.value");
                    if (payload != null) {
                        ValueTree<LeafTaint> refined = refineTreeWithType(payload, inferExprType(p, varTypes));
                        yield tagUntrusted ? taintTree(refined) : refined;
                    }
                    if (tagUntrusted) {
                        yield ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                    }
                    yield treeFromType(inferExprType(p, varTypes), false);
                }
                if (treeAnyUntrusted(innerTree)) {
                    yield ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                }
                yield treeFromType(inferExprType(p, varTypes), false);
            }
            case BinaryExpr b -> {
                boolean tainted = treeAnyUntrusted(evalExprTree(b.left(), untrustedVars, varTypes, validatedResultVars, varTrees))
                    || treeAnyUntrusted(evalExprTree(b.right(), untrustedVars, varTypes, validatedResultVars, varTrees));
                yield ValueTree.ofLeaf(tainted ? LeafTaint.UNTRUSTED : LeafTaint.CLEAN);
            }
            case UnaryExpr u -> {
                boolean tainted = treeAnyUntrusted(evalExprTree(u.operand(), untrustedVars, varTypes, validatedResultVars, varTrees));
                yield ValueTree.ofLeaf(tainted ? LeafTaint.UNTRUSTED : LeafTaint.CLEAN);
            }
            case IfExpr i -> {
                boolean condUntrusted = treeAnyUntrusted(evalExprTree(i.condition(), untrustedVars, varTypes, validatedResultVars, varTrees));
                ValueTree<LeafTaint> thenTree = evalBlockTree(i.thenBranch(), untrustedVars, varTypes, validatedResultVars, varTrees);
                ValueTree<LeafTaint> joined;
                if (i.elseBranch() != null) {
                    ValueTree<LeafTaint> elseTree = evalExprTree(i.elseBranch(), untrustedVars, varTypes, validatedResultVars, varTrees);
                    joined = joinTrees(thenTree, elseTree);
                } else {
                    joined = thenTree;
                }
                yield condUntrusted ? taintTree(joined) : joined;
            }
            case MatchExpr m -> {
                ValueTree<LeafTaint> scrutTree = evalExprTree(m.scrutinee(), untrustedVars, varTypes, validatedResultVars, varTrees);
                boolean validatedResult = isValidationResultTree(scrutTree);
                boolean scrutUntrusted = treeAnyUntrusted(scrutTree);
                TypeExpr scrutType = typedProgram.resolveAlias(inferExprType(m.scrutinee(), varTypes));
                ValueTree<LeafTaint> acc = null;
                for (var arm : m.arms()) {
                    boolean validatedOk = validatedResult && isOkConstructorPattern(arm.pattern());
                    if (validatedResult && !validatedOk && scrutUntrusted) {
                        if (!exprAlwaysReturns(arm.body())) {
                            ValueTree<LeafTaint> failTree = ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                            acc = acc == null ? failTree : joinTrees(acc, failTree);
                        }
                        continue;
                    }
                    boolean branchesOnUntrusted = !validatedOk
                        && armBranchesOnUntrusted(arm.pattern(), m.arms().size(), scrutType, scrutTree);
                    Set<String> armUntrusted = new LinkedHashSet<>(untrustedVars);
                    Set<String> armValidated = new LinkedHashSet<>(validatedResultVars);
                    Map<String, TypeExpr> armVarTypes = new LinkedHashMap<>(varTypes);
                    Map<String, ValueTree<LeafTaint>> armVarTrees = new LinkedHashMap<>(varTrees);
                    Set<String> armDeclared = new LinkedHashSet<>();
                    bindPatternTypes(
                        arm.pattern(),
                        scrutType,
                        scrutTree,
                        !validatedOk && branchesOnUntrusted,
                        validatedOk,
                        branchesOnUntrusted,
                        armUntrusted,
                        armVarTypes,
                        armValidated,
                        armVarTrees,
                        armDeclared
                    );
                    ValueTree<LeafTaint> armTree = evalExprTree(arm.body(), armUntrusted, armVarTypes, armValidated, armVarTrees);
                    if (branchesOnUntrusted) {
                        armTree = taintTree(armTree);
                    }
                    acc = acc == null ? armTree : joinTrees(acc, armTree);
                }
                yield acc != null ? acc : ValueTree.ofLeaf(LeafTaint.CLEAN);
            }
            case BlockExpr b -> evalBlockTree(b, untrustedVars, varTypes, validatedResultVars, varTrees);
            case ScopeExpr s -> evalBlockTree(s.body(), untrustedVars, varTypes, validatedResultVars, varTrees);
            case ForkExpr f -> evalBlockTree(f.body(), untrustedVars, varTypes, validatedResultVars, varTrees);
            case ForExpr f -> {
                if (treeAnyUntrusted(evalExprTree(f.iterable(), untrustedVars, varTypes, validatedResultVars, varTrees))) {
                    yield ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                }
                yield evalBlockTree(f.body(), untrustedVars, varTypes, validatedResultVars, varTrees);
            }
            case LambdaExpr l -> {
                Set<String> lambdaUntrusted = new LinkedHashSet<>(untrustedVars);
                Set<String> lambdaValidated = new LinkedHashSet<>(validatedResultVars);
                Map<String, TypeExpr> lambdaVarTypes = new LinkedHashMap<>(varTypes);
                Map<String, ValueTree<LeafTaint>> lambdaVarTrees = new LinkedHashMap<>(varTrees);
                for (var p : l.params()) {
                    TypeExpr resolved = typedProgram.resolveAlias(p.type());
                    bindVarState(p.name(), resolved, treeFromType(resolved, false),
                        lambdaUntrusted, lambdaVarTypes, lambdaValidated, lambdaVarTrees);
                }
                yield evalBlockTree(l.body(), lambdaUntrusted, lambdaVarTypes, lambdaValidated, lambdaVarTrees);
            }
            case LiteralExpr _, HoleExpr _, WhileExpr _ -> ValueTree.ofLeaf(LeafTaint.CLEAN);
        };
    }

    private ValueTree<LeafTaint> evalWrapperOrEnumCallTree(
        String name,
        List<Expr> args,
        Set<String> untrustedVars,
        Map<String, TypeExpr> varTypes,
        Set<String> validatedResultVars,
        Map<String, ValueTree<LeafTaint>> varTrees
    ) {
        if ((name.equals("Some") || name.equals("Ok")) && args.size() == 1) {
            ValueTree<LeafTaint> argTree = evalExprTree(args.get(0), untrustedVars, varTypes, validatedResultVars, varTrees);
            Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
            fields.put(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN));
            fields.put(name + ".value", argTree != null ? argTree : ValueTree.ofLeaf(LeafTaint.CLEAN));
            return ValueTree.ofFields(fields);
        }
        if (name.equals("Err") && args.size() == 1) {
            ValueTree<LeafTaint> argTree = evalExprTree(args.get(0), untrustedVars, varTypes, validatedResultVars, varTrees);
            Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
            fields.put(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN));
            fields.put("Err.error", argTree != null ? argTree : ValueTree.ofLeaf(LeafTaint.CLEAN));
            return ValueTree.ofFields(fields);
        }
        if (name.equals("None") && args.isEmpty()) {
            return ValueTree.ofFields(Map.of(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN)));
        }
        if (name.equals("Pair") && args.size() == 2) {
            ValueTree<LeafTaint> t0 = evalExprTree(args.get(0), untrustedVars, varTypes, validatedResultVars, varTrees);
            ValueTree<LeafTaint> t1 = evalExprTree(args.get(1), untrustedVars, varTypes, validatedResultVars, varTrees);
            ValueTree<LeafTaint> tup = ValueTree.ofTuple(List.of(
                t0 != null ? t0 : ValueTree.ofLeaf(LeafTaint.CLEAN),
                t1 != null ? t1 : ValueTree.ofLeaf(LeafTaint.CLEAN)
            ));
            return tup != null ? tup : ValueTree.ofLeaf(LeafTaint.CLEAN);
        }
        if (name.equals("toResult") && args.size() == 2) {
            ValueTree<LeafTaint> optTree = evalExprTree(args.get(0), untrustedVars, varTypes, validatedResultVars, varTrees);
            ValueTree<LeafTaint> errTree = evalExprTree(args.get(1), untrustedVars, varTypes, validatedResultVars, varTrees);
            Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
            if (optTree instanceof ValueTree.Fields<LeafTaint> optFields && optFields.field(TAG_FIELD) != null) {
                ValueTree<LeafTaint> tagTree = optFields.field(TAG_FIELD);
                fields.put(TAG_FIELD, tagTree);
                ValueTree<LeafTaint> payload = optFields.field("Some.value");
                if (payload != null) {
                    fields.put("Ok.value", treeAnyUntrusted(tagTree) ? taintTree(payload) : payload);
                } else if (treeAnyUntrusted(tagTree)) {
                    fields.put("Ok.value", ValueTree.ofLeaf(LeafTaint.UNTRUSTED));
                }
            } else if (treeAnyUntrusted(optTree)) {
                fields.put(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.UNTRUSTED));
                fields.put("Ok.value", ValueTree.ofLeaf(LeafTaint.UNTRUSTED));
            } else {
                fields.put(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN));
                fields.put("Ok.value", ValueTree.ofLeaf(LeafTaint.CLEAN));
            }
            fields.put("Err.error", errTree != null ? errTree : ValueTree.ofLeaf(LeafTaint.CLEAN));
            return ValueTree.ofFields(fields);
        }
        EnumVariantMatch enumMatch = resolveEnumVariant(name, null);
        if (enumMatch != null) {
            return buildEnumVariantCallTree(enumMatch.variant(), args, untrustedVars, varTypes, validatedResultVars, varTrees);
        }
        return null;
    }

    private ValueTree<LeafTaint> evalQualifiedWrapperOrEnumCallTree(
        String qualifier,
        String member,
        List<Expr> args,
        Set<String> untrustedVars,
        Map<String, TypeExpr> varTypes,
        Set<String> validatedResultVars,
        Map<String, ValueTree<LeafTaint>> varTrees
    ) {
        if (qualifier.equals("Option") && member.equals("Some") && args.size() == 1) {
            ValueTree<LeafTaint> argTree = evalExprTree(args.get(0), untrustedVars, varTypes, validatedResultVars, varTrees);
            Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
            fields.put(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN));
            fields.put("Some.value", argTree != null ? argTree : ValueTree.ofLeaf(LeafTaint.CLEAN));
            return ValueTree.ofFields(fields);
        }
        if (qualifier.equals("Option") && member.equals("None") && args.isEmpty()) {
            return ValueTree.ofFields(Map.of(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN)));
        }
        if (qualifier.equals("Result") && member.equals("Ok") && args.size() == 1) {
            ValueTree<LeafTaint> argTree = evalExprTree(args.get(0), untrustedVars, varTypes, validatedResultVars, varTrees);
            Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
            fields.put(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN));
            fields.put("Ok.value", argTree != null ? argTree : ValueTree.ofLeaf(LeafTaint.CLEAN));
            return ValueTree.ofFields(fields);
        }
        if (qualifier.equals("Result") && member.equals("Err") && args.size() == 1) {
            ValueTree<LeafTaint> argTree = evalExprTree(args.get(0), untrustedVars, varTypes, validatedResultVars, varTrees);
            Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
            fields.put(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN));
            fields.put("Err.error", argTree != null ? argTree : ValueTree.ofLeaf(LeafTaint.CLEAN));
            return ValueTree.ofFields(fields);
        }
        EnumVariantMatch enumMatch = resolveEnumVariant(qualifier + "." + member, null);
        if (enumMatch != null) {
            return buildEnumVariantCallTree(enumMatch.variant(), args, untrustedVars, varTypes, validatedResultVars, varTrees);
        }
        return null;
    }

    private ValueTree<LeafTaint> buildEnumVariantCallTree(
        Variant variant,
        List<Expr> args,
        Set<String> untrustedVars,
        Map<String, TypeExpr> varTypes,
        Set<String> validatedResultVars,
        Map<String, ValueTree<LeafTaint>> varTrees
    ) {
        Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
        fields.put(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN));
        List<FieldDecl> vFields = variant.fields();
        for (int i = 0; i < args.size(); i++) {
            ValueTree<LeafTaint> argTree = evalExprTree(args.get(i), untrustedVars, varTypes, validatedResultVars, varTrees);
            if (i < vFields.size()) {
                FieldDecl fd = vFields.get(i);
                TypeExpr ft = typedProgram.resolveAlias(fd.type());
                fields.put(variant.name() + "." + fd.name(), refineTreeWithType(argTree, ft));
            } else {
                fields.put(variant.name() + "." + i, argTree != null ? argTree : ValueTree.ofLeaf(LeafTaint.CLEAN));
            }
        }
        ValueTree<LeafTaint> tree = ValueTree.ofFields(fields);
        return tree != null ? tree : ValueTree.ofLeaf(LeafTaint.CLEAN);
    }

    private void evalLocalBinding(
        String name,
        TypeExpr explicitType,
        Expr initializer,
        boolean blockPcUntrusted,
        Set<String> localUntrusted,
        Map<String, TypeExpr> localTypes,
        Set<String> localValidated,
        Map<String, ValueTree<LeafTaint>> localTrees
    ) {
        TypeExpr t = explicitType != null
            ? typedProgram.resolveAlias(explicitType)
            : inferExprType(initializer, localTypes);
        ValueTree<LeafTaint> initTree = evalExprTree(initializer, localUntrusted, localTypes, localValidated, localTrees);
        initTree = applyTypeTaint(initTree, t);
        if (blockPcUntrusted) {
            initTree = taintTree(initTree);
        }
        bindVarState(name, t, initTree, localUntrusted, localTypes, localValidated, localTrees);
    }

    private ValueTree<LeafTaint> evalBlockTree(
        BlockExpr block,
        Set<String> untrustedVars,
        Map<String, TypeExpr> varTypes,
        Set<String> validatedResultVars,
        Map<String, ValueTree<LeafTaint>> varTrees
    ) {
        if (block == null) return ValueTree.ofLeaf(LeafTaint.CLEAN);
        Set<String> localUntrusted = new LinkedHashSet<>(untrustedVars);
        Set<String> localValidated = new LinkedHashSet<>(validatedResultVars);
        Map<String, TypeExpr> localTypes = new LinkedHashMap<>(varTypes);
        Map<String, ValueTree<LeafTaint>> localTrees = new LinkedHashMap<>(varTrees);
        ValueTree<LeafTaint> returnedAcc = null;
        boolean blockPcUntrusted = false;
        for (var stmt : block.statements()) {
            switch (stmt) {
                case ValStmt val -> evalLocalBinding(
                    val.name(), val.explicitType(), val.initializer(), blockPcUntrusted,
                    localUntrusted, localTypes, localValidated, localTrees
                );
                case LetStmt let -> evalLocalBinding(
                    let.name(), let.explicitType(), let.initializer(), blockPcUntrusted,
                    localUntrusted, localTypes, localValidated, localTrees
                );
                case VarStmt varStmt -> evalLocalBinding(
                    varStmt.name(), varStmt.explicitType(), varStmt.initializer(), blockPcUntrusted,
                    localUntrusted, localTypes, localValidated, localTrees
                );
                case AssignStmt assign -> {
                    ValueTree<LeafTaint> rhsTree = evalExprTree(assign.value(), localUntrusted, localTypes, localValidated, localTrees);
                    rhsTree = applyTypeTaint(rhsTree, localTypes.get(assign.name()));
                    ValueTree<LeafTaint> nextTree = mergeAssignedTree(localTrees.get(assign.name()), rhsTree, blockPcUntrusted);
                    localTrees.put(assign.name(), nextTree);
                    if (blockPcUntrusted || (!isValidatedSuccessTree(nextTree) && treeAnyUntrusted(nextTree))) {
                        localUntrusted.add(assign.name());
                    }
                    if (!blockPcUntrusted && isValidationResultTree(nextTree)) {
                        localValidated.add(assign.name());
                    } else {
                        localValidated.remove(assign.name());
                    }
                }
                case TupleDestructureStmt td -> {
                    Expr unwrappedInit = unwrapParen(td.initializer());
                    TypeExpr initType = typedProgram.resolveAlias(inferExprType(td.initializer(), localTypes));
                    TypeExpr initCarrier = typedProgram.normalizer().unwrapToCarrier(initType);
                    TupleTypeExpr tupleType = initCarrier instanceof TupleTypeExpr tt ? tt : null;
                    TupleExpr te = unwrappedInit instanceof TupleExpr t ? t : null;
                    ValueTree<LeafTaint> initTree = evalExprTree(td.initializer(), localUntrusted, localTypes, localValidated, localTrees);
                    List<ValueTree<LeafTaint>> initElemTrees = initTree instanceof ValueTree.Tuple<LeafTaint> tup
                        ? tup.elements()
                        : null;
                    boolean wholeInitUntrusted = initTree instanceof ValueTree.Leaf<LeafTaint> lf && lf.value().untrusted();

                    List<TypeExpr> inferredElems = new ArrayList<>(td.names().size());
                    List<ValueTree<LeafTaint>> elemTrees = new ArrayList<>(td.names().size());
                    for (int i = 0; i < td.names().size(); i++) {
                        TypeExpr explicitType = i < td.explicitTypes().size() ? typedProgram.resolveAlias(td.explicitTypes().get(i)) : null;
                        TypeExpr inferredElem = explicitType != null
                            ? explicitType
                            : (te != null && i < te.elements().size()
                                ? inferExprType(te.elements().get(i), localTypes)
                                : (tupleType != null && i < tupleType.elements().size()
                                    ? typedProgram.resolveAlias(tupleType.elements().get(i))
                                    : null));
                        ValueTree<LeafTaint> elemTree;
                        if (te != null && i < te.elements().size()) {
                            elemTree = evalExprTree(te.elements().get(i), localUntrusted, localTypes, localValidated, localTrees);
                        } else if (initElemTrees != null && i < initElemTrees.size()) {
                            elemTree = initElemTrees.get(i);
                        } else if (wholeInitUntrusted) {
                            elemTree = ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                        } else {
                            elemTree = treeFromType(inferredElem, false);
                        }
                        elemTree = refineTreeWithType(elemTree, inferredElem);
                        if (blockPcUntrusted) {
                            elemTree = taintTree(elemTree);
                        }
                        inferredElems.add(inferredElem);
                        elemTrees.add(elemTree);
                    }
                    for (int i = 0; i < td.names().size(); i++) {
                        bindVarState(td.names().get(i), inferredElems.get(i), elemTrees.get(i),
                            localUntrusted, localTypes, localValidated, localTrees);
                    }
                }
                case ReturnStmt ret -> {
                    if (ret.value() != null) {
                        ValueTree<LeafTaint> retTree = evalExprTree(ret.value(), localUntrusted, localTypes, localValidated, localTrees);
                        if (blockPcUntrusted) {
                            retTree = taintTree(retTree);
                        }
                        returnedAcc = returnedAcc == null ? retTree : joinTrees(returnedAcc, retTree);
                    }
                }
                case ExprStmt es -> {
                    if (es.expr() instanceof IfExpr || es.expr() instanceof MatchExpr || es.expr() instanceof BlockExpr) {
                        ValueTree<LeafTaint> stmtTree = evalExprTree(es.expr(), localUntrusted, localTypes, localValidated, localTrees);
                        if (treeAnyUntrusted(stmtTree) && exprContainsReturn(es.expr())) {
                            blockPcUntrusted = true;
                            returnedAcc = returnedAcc == null ? stmtTree : joinTrees(returnedAcc, stmtTree);
                        }
                    }
                }
                case InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
            }
        }
        ValueTree<LeafTaint> tailTree = block.tailExpr() != null
            ? evalExprTree(block.tailExpr(), localUntrusted, localTypes, localValidated, localTrees)
            : null;
        if (tailTree != null && blockPcUntrusted) {
            tailTree = taintTree(tailTree);
        }
        if (returnedAcc != null && tailTree != null) {
            return joinTrees(returnedAcc, tailTree);
        }
        if (tailTree != null) {
            return tailTree;
        }
        if (returnedAcc != null) {
            return returnedAcc;
        }
        return blockPcUntrusted ? ValueTree.ofLeaf(LeafTaint.UNTRUSTED) : ValueTree.ofLeaf(LeafTaint.CLEAN);
    }

    private void bindVarState(
        String name,
        TypeExpr effectiveType,
        ValueTree<LeafTaint> tree,
        Set<String> untrustedVars,
        Map<String, TypeExpr> varTypes,
        Set<String> validatedResultVars,
        Map<String, ValueTree<LeafTaint>> varTrees
    ) {
        if (effectiveType != null) {
            varTypes.put(name, effectiveType);
        } else {
            varTypes.remove(name);
        }
        ValueTree<LeafTaint> effectiveTree = tree != null ? tree : treeFromType(effectiveType, false);
        varTrees.put(name, effectiveTree);
        if (isValidatedSuccessTree(effectiveTree)) {
            untrustedVars.remove(name);
            validatedResultVars.remove(name);
        } else {
            if (isUntrustedType(effectiveType) || treeAnyUntrusted(effectiveTree)) {
                untrustedVars.add(name);
            } else {
                untrustedVars.remove(name);
            }
            if (isValidationResultTree(effectiveTree)) {
                validatedResultVars.add(name);
            } else {
                validatedResultVars.remove(name);
            }
        }
    }

    private ValueTree<LeafTaint> mergeAssignedTree(
        ValueTree<LeafTaint> prevTree,
        ValueTree<LeafTaint> rhsTree,
        boolean inUntrustedPc
    ) {
        ValueTree<LeafTaint> rhs = rhsTree != null ? rhsTree : ValueTree.ofLeaf(LeafTaint.CLEAN);
        if (inUntrustedPc) {
            return taintTree(rhs);
        }
        if (rhs instanceof ValueTree.Tuple<LeafTaint> || rhs instanceof ValueTree.Fields<LeafTaint>) {
            return rhs;
        }
        if (isValidationResultTree(rhs) || isValidatedSuccessTree(rhs)) {
            return rhs;
        }
        if (prevTree != null && treeAnyUntrusted(prevTree)) {
            return ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
        }
        return rhs;
    }

    private static String declVisitKey(TopLevelDecl decl, String fallback) {
        return decl != null ? declName(decl) + "@" + System.identityHashCode(decl) : fallback;
    }

    private boolean containsUntrustedType(TypeExpr type) {
        return containsUntrustedType(type, new LinkedHashSet<>());
    }

    private boolean containsUntrustedType(TypeExpr type, Set<String> visiting) {
        if (type == null) return false;
        if (isUntrustedType(type)) return true;
        if (isValidatedValueType(type, visiting) || isValidationResultType(type, visiting)) return false;
        TypeExpr carrier = typedProgram.normalizer().unwrapToCarrier(type);
        if (carrier == null) return false;
        return switch (carrier) {
            case GenericTypeExpr g -> {
                if ("Untrusted".equals(g.name()) && typedProgram.resolveTypeTarget(g) == null) yield true;
                for (TypeExpr arg : g.typeArgs()) {
                    if (containsUntrustedType(arg, visiting)) yield true;
                }
                EnumDecl ed = resolveEnumDecl(g);
                if (ed != null) {
                    String key = declVisitKey(ed, g.name());
                    if (visiting.add(key)) {
                        try {
                            Map<String, TypeExpr> subst = buildEnumSubst(ed, g);
                            for (Variant v : ed.variants()) {
                                for (FieldDecl f : v.fields()) {
                                    TypeExpr ft = TypeNormalizer.substituteTypeParams(f.type(), subst);
                                    if (containsUntrustedType(ft, visiting)) yield true;
                                }
                            }
                        } finally {
                            visiting.remove(key);
                        }
                    }
                }
                yield false;
            }
            case TupleTypeExpr t -> {
                for (TypeExpr elem : t.elements()) {
                    if (containsUntrustedType(elem, visiting)) yield true;
                }
                yield false;
            }
            case SimpleTypeExpr s -> {
                RecordDecl rec = resolveRecordDecl(null, s);
                if (rec != null) {
                    String key = declVisitKey(rec, s.name());
                    if (visiting.add(key)) {
                        try {
                            for (Param p : rec.params()) {
                                if (containsUntrustedType(p.type(), visiting)) yield true;
                            }
                        } finally {
                            visiting.remove(key);
                        }
                    }
                }
                DataDecl data = resolveDataDecl(null, s);
                if (data != null) {
                    String key = declVisitKey(data, s.name());
                    if (visiting.add(key)) {
                        try {
                            for (FieldDecl f : data.fields()) {
                                if (containsUntrustedType(f.type(), visiting)) yield true;
                            }
                        } finally {
                            visiting.remove(key);
                        }
                    }
                }
                EnumDecl ed = resolveEnumDecl(s);
                if (ed != null) {
                    String key = declVisitKey(ed, s.name());
                    if (visiting.add(key)) {
                        try {
                            for (Variant v : ed.variants()) {
                                for (FieldDecl f : v.fields()) {
                                    if (containsUntrustedType(f.type(), visiting)) yield true;
                                }
                            }
                        } finally {
                            visiting.remove(key);
                        }
                    }
                }
                yield false;
            }
            case CapabilityTypeExpr c -> containsUntrustedType(c.inner(), visiting);
            case RefinedTypeExpr r -> containsUntrustedType(r.baseType(), visiting);
            case RangeTypeExpr r -> containsUntrustedType(r.baseType(), visiting);
            case UnitTypeExpr _, CaptureSetTypeExpr _, FunctionTypeExpr _ -> false;
        };
    }

    private static boolean isCollectionContainerName(String name) {
        return "List".equals(name) || "Seq".equals(name) || "Array".equals(name)
            || "MutableList".equals(name) || "Set".equals(name) || "Map".equals(name);
    }

    private ValueTree<LeafTaint> treeFromType(TypeExpr type, boolean parentUntrusted) {
        return treeFromType(type, parentUntrusted, new LinkedHashSet<>());
    }

    private ValueTree<LeafTaint> treeFromType(TypeExpr type, boolean parentUntrusted, Set<String> visiting) {
        if (parentUntrusted || isUntrustedType(type)) {
            return ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
        }
        if (isValidatedValueType(type)) {
            return ValueTree.ofLeaf(LeafTaint.VALIDATED_SUCCESS);
        }
        if (isValidationResultType(type)) {
            return ValueTree.ofLeaf(LeafTaint.VALIDATED_RESULT_CLEAN);
        }
        TypeExpr carrier = typedProgram.normalizer().unwrapToCarrier(type);
        if (carrier instanceof TupleTypeExpr tt && !tt.elements().isEmpty()) {
            List<ValueTree<LeafTaint>> elems = new ArrayList<>(tt.elements().size());
            for (var elem : tt.elements()) {
                elems.add(treeFromType(elem, false, visiting));
            }
            ValueTree<LeafTaint> tup = ValueTree.ofTuple(elems);
            return tup != null ? tup : ValueTree.ofLeaf(LeafTaint.CLEAN);
        }
        if (carrier instanceof GenericTypeExpr g) {
            if ("Validated".equals(g.name()) && typedProgram.resolveTypeTarget(g) == null && containsUntrustedType(type)) {
                return ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
            }
            if (isCollectionContainerName(g.name())) {
                for (TypeExpr arg : g.typeArgs()) {
                    if (containsUntrustedType(arg)) {
                        return ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                    }
                }
            } else if ("Pair".equals(g.name()) && g.typeArgs().size() == 2) {
                ValueTree<LeafTaint> tup = ValueTree.ofTuple(List.of(
                    treeFromType(g.typeArgs().get(0), false, visiting),
                    treeFromType(g.typeArgs().get(1), false, visiting)
                ));
                return tup != null ? tup : ValueTree.ofLeaf(LeafTaint.CLEAN);
            } else if ("Option".equals(g.name()) && !g.typeArgs().isEmpty()
                && containsUntrustedType(g.typeArgs().get(0))) {
                Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
                fields.put(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN));
                fields.put("Some.value", treeFromType(g.typeArgs().get(0), false, visiting));
                ValueTree<LeafTaint> out = ValueTree.ofFields(fields);
                return out != null ? out : ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
            } else if ("Result".equals(g.name()) && !g.typeArgs().isEmpty()) {
                boolean anyUntrusted = false;
                for (TypeExpr arg : g.typeArgs()) {
                    if (containsUntrustedType(arg)) {
                        anyUntrusted = true;
                        break;
                    }
                }
                if (anyUntrusted) {
                    Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
                    fields.put(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN));
                    fields.put("Ok.value", treeFromType(g.typeArgs().get(0), false, visiting));
                    if (g.typeArgs().size() >= 2) {
                        fields.put("Err.error", treeFromType(g.typeArgs().get(1), false, visiting));
                    }
                    ValueTree<LeafTaint> out = ValueTree.ofFields(fields);
                    return out != null ? out : ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                }
            } else if (containsUntrustedType(type)) {
                EnumDecl ed = resolveEnumDecl(g);
                if (ed != null) {
                    String key = declVisitKey(ed, g.name());
                    if (visiting.add(key)) {
                        try {
                            Map<String, TypeExpr> subst = buildEnumSubst(ed, g);
                            Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
                            fields.put(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN));
                            for (Variant v : ed.variants()) {
                                for (FieldDecl f : v.fields()) {
                                    TypeExpr ft = typedProgram.resolveAlias(TypeNormalizer.substituteTypeParams(f.type(), subst));
                                    fields.put(v.name() + "." + f.name(), treeFromType(ft, false, visiting));
                                }
                            }
                            ValueTree<LeafTaint> out = ValueTree.ofFields(fields);
                            return out != null ? out : ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                        } finally {
                            visiting.remove(key);
                        }
                    }
                }
            }
        }
        if (carrier instanceof SimpleTypeExpr s && containsUntrustedType(type)) {
            RecordDecl rec = resolveRecordDecl(null, s);
            if (rec != null && !rec.params().isEmpty()) {
                String key = declVisitKey(rec, s.name());
                if (visiting.add(key)) {
                    try {
                        Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
                        for (Param p : rec.params()) {
                            fields.put(p.name(), treeFromType(typedProgram.resolveAlias(p.type()), false, visiting));
                        }
                        ValueTree<LeafTaint> out = ValueTree.ofFields(fields);
                        return out != null ? out : ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                    } finally {
                        visiting.remove(key);
                    }
                }
            }
            DataDecl data = resolveDataDecl(null, s);
            if (data != null && !data.fields().isEmpty()) {
                String key = declVisitKey(data, s.name());
                if (visiting.add(key)) {
                    try {
                        Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
                        for (FieldDecl f : data.fields()) {
                            fields.put(f.name(), treeFromType(typedProgram.resolveAlias(f.type()), false, visiting));
                        }
                        ValueTree<LeafTaint> out = ValueTree.ofFields(fields);
                        return out != null ? out : ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                    } finally {
                        visiting.remove(key);
                    }
                }
            }
            EnumDecl ed = resolveEnumDecl(s);
            if (ed != null) {
                String key = declVisitKey(ed, s.name());
                if (visiting.add(key)) {
                    try {
                        Map<String, ValueTree<LeafTaint>> fields = new LinkedHashMap<>();
                        fields.put(TAG_FIELD, ValueTree.ofLeaf(LeafTaint.CLEAN));
                        for (Variant v : ed.variants()) {
                            for (FieldDecl f : v.fields()) {
                                fields.put(v.name() + "." + f.name(), treeFromType(typedProgram.resolveAlias(f.type()), false, visiting));
                            }
                        }
                        ValueTree<LeafTaint> out = ValueTree.ofFields(fields);
                        return out != null ? out : ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                    } finally {
                        visiting.remove(key);
                    }
                }
            }
        }
        return ValueTree.ofLeaf(LeafTaint.CLEAN);
    }

    private ValueTree<LeafTaint> applyTypeTaint(ValueTree<LeafTaint> tree, TypeExpr type) {
        if (type == null) {
            return tree != null ? tree : ValueTree.ofLeaf(LeafTaint.CLEAN);
        }
        if (isUntrustedType(type)) {
            return ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
        }
        TypeExpr carrier = typedProgram.normalizer().unwrapToCarrier(type);
        if (carrier instanceof TupleTypeExpr tt
            && tree instanceof ValueTree.Tuple<LeafTaint> tup
            && tt.elements().size() == tup.elements().size()) {
            List<ValueTree<LeafTaint>> elems = new ArrayList<>(tt.elements().size());
            for (int i = 0; i < tt.elements().size(); i++) {
                elems.add(applyTypeTaint(tup.elements().get(i), tt.elements().get(i)));
            }
            ValueTree<LeafTaint> out = ValueTree.ofTuple(elems);
            return out != null ? out : ValueTree.ofLeaf(LeafTaint.CLEAN);
        }
        if (carrier instanceof GenericTypeExpr g) {
            if ("Validated".equals(g.name()) && typedProgram.resolveTypeTarget(g) == null && containsUntrustedType(type)) {
                return ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
            }
            if (isCollectionContainerName(g.name())) {
                for (TypeExpr arg : g.typeArgs()) {
                    if (containsUntrustedType(arg)) {
                        return ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
                    }
                }
            }
            if (g.name().equals("Pair")
                && tree instanceof ValueTree.Tuple<LeafTaint> tup
                && g.typeArgs().size() == tup.elements().size()) {
                List<ValueTree<LeafTaint>> elems = new ArrayList<>(g.typeArgs().size());
                for (int i = 0; i < g.typeArgs().size(); i++) {
                    elems.add(applyTypeTaint(tup.elements().get(i), g.typeArgs().get(i)));
                }
                ValueTree<LeafTaint> out = ValueTree.ofTuple(elems);
                return out != null ? out : ValueTree.ofLeaf(LeafTaint.CLEAN);
            }
            if (tree instanceof ValueTree.Fields<LeafTaint> fields) {
                if (g.name().equals("Option") && !g.typeArgs().isEmpty() && fields.field("Some.value") != null) {
                    Map<String, ValueTree<LeafTaint>> updated = new LinkedHashMap<>(fields.fields());
                    updated.put("Some.value", applyTypeTaint(fields.field("Some.value"), g.typeArgs().get(0)));
                    ValueTree<LeafTaint> out = ValueTree.ofFields(updated);
                    return out != null ? out : ValueTree.ofLeaf(LeafTaint.CLEAN);
                }
                if (g.name().equals("Result")
                    && (fields.field("Ok.value") != null || fields.field("Err.error") != null)) {
                    Map<String, ValueTree<LeafTaint>> updated = new LinkedHashMap<>(fields.fields());
                    if (!g.typeArgs().isEmpty() && fields.field("Ok.value") != null) {
                        updated.put("Ok.value", applyTypeTaint(fields.field("Ok.value"), g.typeArgs().get(0)));
                    }
                    if (g.typeArgs().size() >= 2 && fields.field("Err.error") != null) {
                        updated.put("Err.error", applyTypeTaint(fields.field("Err.error"), g.typeArgs().get(1)));
                    }
                    ValueTree<LeafTaint> out = ValueTree.ofFields(updated);
                    return out != null ? out : ValueTree.ofLeaf(LeafTaint.CLEAN);
                }
            } else if ((g.name().equals("Option") || g.name().equals("Result"))
                && !isValidationResultType(type)
                && !(tree instanceof ValueTree.Leaf<LeafTaint> lf && lf.value().untrusted())) {
                for (TypeExpr arg : g.typeArgs()) {
                    if (containsUntrustedType(arg)) {
                        return treeFromType(type, false);
                    }
                }
            }
        }
        if (tree instanceof ValueTree.Fields<LeafTaint> fields) {
            RecordDecl rec = resolveRecordDecl(null, carrier);
            if (rec != null) {
                Map<String, ValueTree<LeafTaint>> updated = new LinkedHashMap<>(fields.fields());
                boolean changed = false;
                for (Param p : rec.params()) {
                    ValueTree<LeafTaint> fv = updated.get(p.name());
                    if (fv != null) {
                        updated.put(p.name(), applyTypeTaint(fv, typedProgram.resolveAlias(p.type())));
                        changed = true;
                    }
                }
                if (changed) {
                    ValueTree<LeafTaint> out = ValueTree.ofFields(updated);
                    return out != null ? out : ValueTree.ofLeaf(LeafTaint.CLEAN);
                }
            }
            DataDecl data = resolveDataDecl(null, carrier);
            if (data != null) {
                Map<String, ValueTree<LeafTaint>> updated = new LinkedHashMap<>(fields.fields());
                boolean changed = false;
                for (FieldDecl fd : data.fields()) {
                    ValueTree<LeafTaint> fv = updated.get(fd.name());
                    if (fv != null) {
                        updated.put(fd.name(), applyTypeTaint(fv, typedProgram.resolveAlias(fd.type())));
                        changed = true;
                    }
                }
                if (changed) {
                    ValueTree<LeafTaint> out = ValueTree.ofFields(updated);
                    return out != null ? out : ValueTree.ofLeaf(LeafTaint.CLEAN);
                }
            }
            EnumDecl ed = resolveEnumDecl(carrier);
            if (ed != null) {
                Map<String, TypeExpr> subst = buildEnumSubst(ed, carrier);
                Map<String, ValueTree<LeafTaint>> updated = new LinkedHashMap<>(fields.fields());
                boolean changed = false;
                for (Variant v : ed.variants()) {
                    for (FieldDecl fd : v.fields()) {
                        String key = v.name() + "." + fd.name();
                        ValueTree<LeafTaint> fv = updated.get(key);
                        if (fv != null) {
                            TypeExpr ft = typedProgram.resolveAlias(TypeNormalizer.substituteTypeParams(fd.type(), subst));
                            updated.put(key, applyTypeTaint(fv, ft));
                            changed = true;
                        }
                    }
                }
                if (changed) {
                    ValueTree<LeafTaint> out = ValueTree.ofFields(updated);
                    return out != null ? out : ValueTree.ofLeaf(LeafTaint.CLEAN);
                }
            }
        } else if (tree instanceof ValueTree.Leaf<LeafTaint> lf && !lf.value().untrusted()
            && (carrier instanceof SimpleTypeExpr || (carrier instanceof GenericTypeExpr g && resolveEnumDecl(g) != null))
            && containsUntrustedType(type)) {
            return treeFromType(type, false);
        }
        return tree != null ? tree : treeFromType(type, false);
    }

    private ValueTree<LeafTaint> refineTreeWithType(ValueTree<LeafTaint> tree, TypeExpr type) {
        if (isUntrustedType(type)) {
            return ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
        }
        if (tree == null) {
            return treeFromType(type, false);
        }
        if (tree instanceof ValueTree.Leaf<LeafTaint> lf) {
            if (lf.value().untrusted() || lf.value().validatedResult() || lf.value().validatedSuccess()) {
                return tree;
            }
            return treeFromType(type, false);
        }
        return applyTypeTaint(tree, type);
    }

    private static boolean treeAnyUntrusted(ValueTree<LeafTaint> tree) {
        return tree != null && tree.anyLeaf(LeafTaint::untrusted);
    }

    private static boolean isValidationResultTree(ValueTree<LeafTaint> tree) {
        return tree instanceof ValueTree.Leaf<LeafTaint> lf && lf.value().validatedResult();
    }

    private static boolean isValidatedSuccessTree(ValueTree<LeafTaint> tree) {
        return tree instanceof ValueTree.Leaf<LeafTaint> lf && lf.value().validatedSuccess();
    }

    private static ValueTree<LeafTaint> taintTree(ValueTree<LeafTaint> tree) {
        if (tree == null) return ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
        ValueTree<LeafTaint> mapped = tree.mapLeaves(l -> LeafTaint.UNTRUSTED);
        return mapped != null ? mapped : ValueTree.ofLeaf(LeafTaint.UNTRUSTED);
    }

    private static ValueTree<LeafTaint> clearValidatedOnTree(ValueTree<LeafTaint> tree) {
        if (tree == null) return ValueTree.ofLeaf(LeafTaint.CLEAN);
        ValueTree<LeafTaint> mapped = tree.mapLeaves(l -> l.untrusted() ? LeafTaint.UNTRUSTED : LeafTaint.CLEAN);
        return mapped != null ? mapped : ValueTree.ofLeaf(LeafTaint.CLEAN);
    }

    private static LeafTaint summarizeTree(ValueTree<LeafTaint> tree) {
        if (tree == null) return LeafTaint.CLEAN;
        if (tree instanceof ValueTree.Leaf<LeafTaint> lf) return lf.value();
        return tree.anyLeaf(LeafTaint::untrusted) ? LeafTaint.UNTRUSTED : LeafTaint.CLEAN;
    }

    private static ValueTree<LeafTaint> joinWithClean(ValueTree<LeafTaint> tree) {
        if (tree == null) return ValueTree.ofLeaf(LeafTaint.CLEAN);
        ValueTree<LeafTaint> mapped = tree.mapLeaves(l -> LeafTaint.join(LeafTaint.CLEAN, l));
        return mapped != null ? mapped : ValueTree.ofLeaf(LeafTaint.CLEAN);
    }

    private static ValueTree<LeafTaint> joinTrees(ValueTree<LeafTaint> a, ValueTree<LeafTaint> b) {
        if (a == null && b == null) return ValueTree.ofLeaf(LeafTaint.CLEAN);
        if (a == null) return joinWithClean(b);
        if (b == null) return joinWithClean(a);
        if (a instanceof ValueTree.Leaf<LeafTaint> la && b instanceof ValueTree.Leaf<LeafTaint> lb) {
            return ValueTree.ofLeaf(LeafTaint.join(la.value(), lb.value()));
        }
        if (a instanceof ValueTree.Tuple<LeafTaint> ta
            && b instanceof ValueTree.Tuple<LeafTaint> tb
            && ta.elements().size() == tb.elements().size()) {
            List<ValueTree<LeafTaint>> joined = new ArrayList<>(ta.elements().size());
            for (int i = 0; i < ta.elements().size(); i++) {
                joined.add(joinTrees(ta.elements().get(i), tb.elements().get(i)));
            }
            ValueTree<LeafTaint> tup = ValueTree.ofTuple(joined);
            return tup != null ? tup : ValueTree.ofLeaf(LeafTaint.CLEAN);
        }
        if (a instanceof ValueTree.Fields<LeafTaint> fa && b instanceof ValueTree.Fields<LeafTaint> fb) {
            Set<String> keys = new LinkedHashSet<>(fa.fields().keySet());
            keys.addAll(fb.fields().keySet());
            Map<String, ValueTree<LeafTaint>> joined = new LinkedHashMap<>();
            for (String k : keys) {
                joined.put(k, joinTrees(fa.field(k), fb.field(k)));
            }
            ValueTree<LeafTaint> fields = ValueTree.ofFields(joined);
            return fields != null ? fields : ValueTree.ofLeaf(LeafTaint.CLEAN);
        }
        return ValueTree.ofLeaf(LeafTaint.join(summarizeTree(a), summarizeTree(b)));
    }

    private static Expr unwrapParen(Expr expr) {
        Expr cur = expr;
        while (cur instanceof ParenExpr p) {
            cur = p.inner();
        }
        return cur;
    }

    private static Integer parseTupleIndex(String fieldName) {
        if (fieldName == null || fieldName.isEmpty()) return null;
        for (int i = 0; i < fieldName.length(); i++) {
            char ch = fieldName.charAt(i);
            if (ch < '0' || ch > '9') return null;
        }
        try {
            return Integer.parseInt(fieldName);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
