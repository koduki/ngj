package yame.typechecker;

import yame.ast.*;
import yame.diagnostic.*;
import yame.HoleContext.Binding;
import yame.HoleContext.RelevantSymbol;
import yame.ir.TypedIR;
import yame.typechecker.protocol.ProtocolChecker;

import java.nio.file.Path;
import java.util.*;

/**
 * Type checking pass: verifies type consistency, collects hole contexts,
 * and orchestrates Phase 2-4 refinement, capability, protocol, IFC, and proof checkers.
 */
public final class TypeChecker {
    public record CheckOptions(
        String profile,
        String verifyMode,
        String smtBackend,
        Set<String> trustedAllowlist,
        Set<String> privilegedEffects,
        List<Path> classpathEntries
    ) {
        public CheckOptions {
            classpathEntries = classpathEntries != null ? List.copyOf(classpathEntries) : List.of();
        }

        public CheckOptions(
            String profile,
            String verifyMode,
            String smtBackend,
            Set<String> trustedAllowlist,
            Set<String> privilegedEffects
        ) {
            this(profile, verifyMode, smtBackend, trustedAllowlist, privilegedEffects, List.of());
        }

        public static CheckOptions defaults() {
            return new CheckOptions("standard", "tier1", "jvm", Set.of(), IfcPcChecker.DEFAULT_PRIVILEGED_EFFECTS, List.of());
        }
    }

    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private final Map<String, TypeInfo> builtinTypeEnv = new HashMap<>();
    private final Map<String, TypeInfo> typeEnv = new HashMap<>();
    private final Map<String, FnDecl> fnEnv = new HashMap<>();
    private final Map<String, RecordDecl> recordEnv = new LinkedHashMap<>();
    private final Map<String, DataDecl> dataEnv = new LinkedHashMap<>();
    private final Map<String, EnumDecl> enumEnv = new LinkedHashMap<>();
    private final Map<String, TypeAliasDecl> aliasEnv = new LinkedHashMap<>();
    private final Map<String, ProtocolDecl> protocolEnv = new LinkedHashMap<>();
    private final Map<String, SpecFnDecl> specFnEnv = new LinkedHashMap<>();
    private final Map<String, LemmaDecl> lemmaEnv = new LinkedHashMap<>();

    // Cross-module qualified maps and AST target resolution maps
    private final Map<String, FnDecl> qualifiedFnEnv = new LinkedHashMap<>();
    private final Map<String, RecordDecl> qualifiedRecordEnv = new LinkedHashMap<>();
    private final Map<String, DataDecl> qualifiedDataEnv = new LinkedHashMap<>();
    private final Map<String, EnumDecl> qualifiedEnumEnv = new LinkedHashMap<>();
    private final Map<String, TypeAliasDecl> qualifiedAliasEnv = new LinkedHashMap<>();
    private final Map<String, ProtocolDecl> qualifiedProtocolEnv = new LinkedHashMap<>();
    private final Map<String, SpecFnDecl> qualifiedSpecFnEnv = new LinkedHashMap<>();
    private final Map<String, LemmaDecl> qualifiedLemmaEnv = new LinkedHashMap<>();
    private final Map<String, TopLevelDecl> qualifiedAllDecls = new LinkedHashMap<>();
    private final Map<String, List<TopLevelDecl>> packageDecls = new LinkedHashMap<>();
    private final IdentityHashMap<TopLevelDecl, String> declModules = new IdentityHashMap<>();
    private final IdentityHashMap<ProtocolDecl, CompilationUnit> protocolUnits = new IdentityHashMap<>();
    private final IdentityHashMap<CallExpr, FnDecl> callTargets = new IdentityHashMap<>();
    private final IdentityHashMap<CallExpr, TopLevelDecl> callConstructorTargets = new IdentityHashMap<>();
    private final IdentityHashMap<ConstructorExpr, TopLevelDecl> constructorTargets = new IdentityHashMap<>();
    private final IdentityHashMap<ConstructorPattern, TopLevelDecl> patternTargets = new IdentityHashMap<>();
    private final IdentityHashMap<TypeExpr, TopLevelDecl> typeTargets = new IdentityHashMap<>();
    private final IdentityHashMap<FnDecl, JavaInteropResolver.ResolvedJavaAdapter> javaAdapters = new IdentityHashMap<>();

    private final Set<String> boundarySchemaTypes = new LinkedHashSet<>();
    private final IdentityHashMap<Expr, TypeExpr> exprTypes = new IdentityHashMap<>();
    private final Deque<Map<String, TypeExpr>> scopes = new ArrayDeque<>();
    private final Deque<Set<String>> mutableVars = new ArrayDeque<>();
    private TypeExpr currentReturnType;
    private List<TypeExpr> currentTaskReturnTypes;
    private TypeExpr currentExpectedType;
    private List<String> currentEffects;
    private TypedIR typedIR = TypedIR.empty();

    private static String qualify(String modulePath, String name) {
        return (modulePath == null || modulePath.isEmpty()) ? name : modulePath + "." + name;
    }

    public List<Diagnostic> getDiagnostics() {
        return diagnostics;
    }

    public TypedIR getTypedIR() {
        return typedIR;
    }

    public void check(CompilationUnit unit) {
        checkAll(List.of(unit), CheckOptions.defaults());
    }

    public void checkAll(List<CompilationUnit> units) {
        checkAll(units, CheckOptions.defaults());
    }

    public void checkAll(List<CompilationUnit> units, CheckOptions options) {
        CheckOptions opts = options != null ? options : CheckOptions.defaults();
        diagnostics.clear();
        builtinTypeEnv.clear();
        typeEnv.clear();
        fnEnv.clear();
        recordEnv.clear();
        dataEnv.clear();
        enumEnv.clear();
        aliasEnv.clear();
        protocolEnv.clear();
        specFnEnv.clear();
        lemmaEnv.clear();
        qualifiedFnEnv.clear();
        qualifiedRecordEnv.clear();
        qualifiedDataEnv.clear();
        qualifiedEnumEnv.clear();
        qualifiedAliasEnv.clear();
        qualifiedProtocolEnv.clear();
        qualifiedSpecFnEnv.clear();
        qualifiedLemmaEnv.clear();
        qualifiedAllDecls.clear();
        packageDecls.clear();
        declModules.clear();
        protocolUnits.clear();
        callTargets.clear();
        callConstructorTargets.clear();
        constructorTargets.clear();
        patternTargets.clear();
        typeTargets.clear();
        javaAdapters.clear();
        boundarySchemaTypes.clear();
        exprTypes.clear();
        stdlibFunctions.clear();

        // Register built-in types
        registerBuiltins();
        builtinTypeEnv.putAll(typeEnv);

        // First pass: register type and function declarations across all units by qualified name
        for (var unit : units) {
            String mod = unit.modulePath() != null ? unit.modulePath() : "";
            for (var decl : unit.declarations()) {
                if (decl instanceof ProtocolDecl proto) {
                    protocolUnits.put(proto, unit);
                }
                registerDeclWithModule(mod, decl);
            }
        }

        // Pass 1.5: resolve all declaration signature type targets across all units before checking bodies
        for (var unit : units) {
            setupUnitScope(unit);
            for (var decl : unit.declarations()) {
                resolveDeclSignatureTypeTargets(decl);
            }
        }

        // Second pass: set up per-unit scope, verify @java_adapter, and type check bodies
        for (var unit : units) {
            setupUnitScope(unit);
            TypeNormalizer unitNormalizer = new TypeNormalizer(
                aliasEnv, recordEnv, dataEnv, enumEnv,
                typeTargets, declModules,
                qualifiedAliasEnv, qualifiedRecordEnv, qualifiedDataEnv, qualifiedEnumEnv,
                true
            );
            for (var decl : unit.declarations()) {
                if (decl instanceof FnDecl fn) {
                    JavaInteropResolver.ResolvedJavaAdapter adapter = JavaInteropResolver.verifyAndResolve(
                        fn, opts.classpathEntries(), unitNormalizer, diagnostics
                    );
                    if (adapter != null) {
                        javaAdapters.put(fn, adapter);
                    }
                }
                checkDecl(decl);
            }
        }

        // Restore full declaration maps for TypedProgram backward compatibility (without overwriting collisions)
        restoreFullDecls(units);

        // Build shared front-end TypedProgram (single TypeNormalizer + resolved Expr -> TypeExpr map)
        TypeNormalizer typeNormalizer = new TypeNormalizer(
            aliasEnv, recordEnv, dataEnv, enumEnv,
            typeTargets, declModules,
            qualifiedAliasEnv, qualifiedRecordEnv, qualifiedDataEnv, qualifiedEnumEnv,
            true
        );
        TypedProgram typedProgram = new TypedProgram(
            typeNormalizer,
            exprTypes,
            fnEnv,
            recordEnv,
            dataEnv,
            enumEnv,
            protocolEnv,
            specFnEnv,
            aliasEnv,
            declModules,
            callTargets,
            callConstructorTargets,
            constructorTargets,
            patternTargets,
            typeTargets,
            javaAdapters,
            qualifiedFnEnv,
            qualifiedRecordEnv,
            qualifiedDataEnv,
            qualifiedEnumEnv,
            qualifiedAliasEnv,
            qualifiedProtocolEnv,
            qualifiedSpecFnEnv
        );

        // Phase 2-4 specialized checkers consuming shared TypedProgram
        var refinementChecker = new RefinementChecker();
        refinementChecker.checkAll(units, typedProgram);
        diagnostics.addAll(refinementChecker.getDiagnostics());

        var capabilityChecker = new CapabilityChecker(opts.profile(), opts.trustedAllowlist());
        capabilityChecker.checkAll(units, typedProgram);
        diagnostics.addAll(capabilityChecker.getDiagnostics());

        var protocolChecker = new ProtocolChecker();
        protocolChecker.checkAll(units, typedProgram);
        diagnostics.addAll(protocolChecker.getDiagnostics());

        var ifcChecker = new IfcPcChecker(opts.privilegedEffects());
        ifcChecker.checkAll(units, typedProgram);
        diagnostics.addAll(ifcChecker.getDiagnostics());

        var proofChecker = new ProofChecker(opts.profile(), opts.verifyMode(), opts.smtBackend());
        proofChecker.checkAll(units, typedProgram);
        diagnostics.addAll(proofChecker.getDiagnostics());

        this.typedIR = new TypedIR(
            aliasEnv,
            protocolEnv,
            protocolChecker.getAutomata(),
            specFnEnv,
            lemmaEnv,
            boundarySchemaTypes,
            typedProgram
        );
    }

    private void registerBuiltins() {
        // VALUE-03: All numeric types are value types with structural equality
        typeEnv.put("Int", new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
        typeEnv.put("Long", new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
        typeEnv.put("Bool", new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
        typeEnv.put("Byte", new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
        typeEnv.put("Float", new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
        typeEnv.put("Double", new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
        typeEnv.put("String", new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
        typeEnv.put("Unit", new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));

        // STDLIB-02/03: Option and Result are ordinary enums (value types)
        var optionVariants = List.of(
            new VariantInfo("Some", List.of(new FieldInfo("value", null))),
            new VariantInfo("None", List.of())
        );
        typeEnv.put("Option", new TypeInfo(TypeInfo.Kind.GENERIC_ENUM, optionVariants));

        var resultVariants = List.of(
            new VariantInfo("Ok", List.of(new FieldInfo("value", null))),
            new VariantInfo("Err", List.of(new FieldInfo("error", null)))
        );
        typeEnv.put("Result", new TypeInfo(TypeInfo.Kind.GENERIC_ENUM, resultVariants));

        // STDLIB-04: List and Map are value type generic collections
        typeEnv.put("List", new TypeInfo(TypeInfo.Kind.GENERIC_VALUE, List.of("T")));
        typeEnv.put("Map", new TypeInfo(TypeInfo.Kind.GENERIC_VALUE, List.of("K", "V")));
        typeEnv.put("Untrusted", new TypeInfo(TypeInfo.Kind.GENERIC_VALUE, List.of("T")));
        typeEnv.put("Validated", new TypeInfo(TypeInfo.Kind.GENERIC_VALUE, List.of("T")));

        // Phase 2-4 built-in types, capabilities, effects, and errors
        for (String name : List.of(
            "Secret", "Arena", "OwnedBytes", "Bytes",
            "Slice", "Task", "MutableList", "Budget", "Pair",
            "DbRead", "DbWrite", "FsRead", "FsWrite", "Net", "PaymentWrite", "Declassify",
            "RefinementError", "TaskError", "ScopeError", "MathInt"
        )) {
            typeEnv.put(name, new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
        }

        // Built-in AdapterError immutable value record (errorType: String, message: String)
        var adapterErrorFields = List.of(
            new FieldInfo("errorType", new SimpleTypeExpr("String", null)),
            new FieldInfo("message", new SimpleTypeExpr("String", null))
        );
        typeEnv.put("AdapterError", new TypeInfo(TypeInfo.Kind.DATA, adapterErrorFields));

        // Built-in ValidationError immutable value record (code: String, message: String)
        var validationErrorFields = List.of(
            new FieldInfo("code", new SimpleTypeExpr("String", null)),
            new FieldInfo("message", new SimpleTypeExpr("String", null))
        );
        typeEnv.put("ValidationError", new TypeInfo(TypeInfo.Kind.DATA, validationErrorFields));

        // Standard error types
        var overflowVariants = List.of(
            new VariantInfo("IntOverflow", List.of()),
            new VariantInfo("LongOverflow", List.of())
        );
        typeEnv.put("OverflowError", new TypeInfo(TypeInfo.Kind.ENUM, overflowVariants));

        var rangeVariants = List.of(
            new VariantInfo("OutOfRange", List.of(new FieldInfo("message", new SimpleTypeExpr("String", null))))
        );
        typeEnv.put("RangeError", new TypeInfo(TypeInfo.Kind.ENUM, rangeVariants));

        var indexVariants = List.of(
            new VariantInfo("IndexOutOfBounds", List.of(
                new FieldInfo("index", new SimpleTypeExpr("Int", null)),
                new FieldInfo("length", new SimpleTypeExpr("Int", null))
            ))
        );
        typeEnv.put("IndexError", new TypeInfo(TypeInfo.Kind.ENUM, indexVariants));

        // Register standard library functions
        registerStdlibFunctions();
    }

    private void registerStdlibFunctions() {
        stdlibFunctions.put("checkedAdd", new StdlibFn(
            List.of("Int", "Int"),
            new GenericTypeExpr("Result", List.of(
                new SimpleTypeExpr("Int", null),
                new SimpleTypeExpr("OverflowError", null)
            ), null)
        ));
        stdlibFunctions.put("checkedSub", new StdlibFn(
            List.of("Int", "Int"),
            new GenericTypeExpr("Result", List.of(
                new SimpleTypeExpr("Int", null),
                new SimpleTypeExpr("OverflowError", null)
            ), null)
        ));
        stdlibFunctions.put("checkedMul", new StdlibFn(
            List.of("Int", "Int"),
            new GenericTypeExpr("Result", List.of(
                new SimpleTypeExpr("Int", null),
                new SimpleTypeExpr("OverflowError", null)
            ), null)
        ));
    }

    private final Map<String, StdlibFn> stdlibFunctions = new HashMap<>();

    public record StdlibFn(List<String> paramTypes, TypeExpr returnType) {}

    private void registerDeclWithModule(String mod, TopLevelDecl decl) {
        declModules.put(decl, mod);
        packageDecls.computeIfAbsent(mod, _ -> new ArrayList<>()).add(decl);
        switch (decl) {
            case DataDecl data -> {
                String qName = qualify(mod, data.name());
                qualifiedDataEnv.put(qName, data);
                qualifiedAllDecls.put(qName, data);
                dataEnv.put(data.name(), data);
                var fields = data.fields().stream()
                    .map(f -> new FieldInfo(f.name(), f.type()))
                    .toList();
                typeEnv.put(data.name(), new TypeInfo(TypeInfo.Kind.DATA, fields));
            }
            case RecordDecl record -> {
                String qName = qualify(mod, record.name());
                qualifiedRecordEnv.put(qName, record);
                qualifiedAllDecls.put(qName, record);
                recordEnv.put(record.name(), record);
                var fields = record.params().stream()
                    .map(p -> new FieldInfo(p.name(), p.type()))
                    .toList();
                typeEnv.put(record.name(), new TypeInfo(TypeInfo.Kind.DATA, fields));
                if (record.annotations().stream().anyMatch(a -> a.name().equals("boundary_schema"))) {
                    boundarySchemaTypes.add(record.name());
                }
            }
            case EnumDecl enumDecl -> {
                String qName = qualify(mod, enumDecl.name());
                qualifiedEnumEnv.put(qName, enumDecl);
                qualifiedAllDecls.put(qName, enumDecl);
                enumEnv.put(enumDecl.name(), enumDecl);
                var variants = enumDecl.variants().stream()
                    .map(v -> new VariantInfo(v.name(), v.fields().stream()
                        .map(f -> new FieldInfo(f.name(), f.type()))
                        .toList()))
                    .toList();
                typeEnv.put(enumDecl.name(), new TypeInfo(TypeInfo.Kind.ENUM, variants));
                if (enumDecl.annotations().stream().anyMatch(a -> a.name().equals("boundary_schema"))) {
                    boundarySchemaTypes.add(enumDecl.name());
                }
            }
            case FnDecl fn -> {
                String qName = qualify(mod, fn.name());
                qualifiedFnEnv.put(qName, fn);
                qualifiedAllDecls.put(qName, fn);
                fnEnv.put(fn.name(), fn);
            }
            case TypeAliasDecl alias -> {
                String qName = qualify(mod, alias.name());
                qualifiedAliasEnv.put(qName, alias);
                qualifiedAllDecls.put(qName, alias);
                aliasEnv.put(alias.name(), alias);
                typeEnv.put(alias.name(), new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
            }
            case ProtocolDecl protocol -> {
                String qName = qualify(mod, protocol.name());
                qualifiedProtocolEnv.put(qName, protocol);
                qualifiedAllDecls.put(qName, protocol);
                protocolEnv.put(protocol.name(), protocol);
                typeEnv.put(protocol.name(), new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
                if (protocol.initialState() != null && !protocol.initialState().isEmpty()) {
                    typeEnv.putIfAbsent(protocol.initialState(), new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
                }
                for (var st : protocol.states()) {
                    typeEnv.putIfAbsent(st, new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
                }
                for (var fst : protocol.finalStates()) {
                    typeEnv.putIfAbsent(fst, new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
                }
            }
            case SpecFnDecl specFn -> {
                String qName = qualify(mod, specFn.name());
                qualifiedSpecFnEnv.put(qName, specFn);
                qualifiedAllDecls.put(qName, specFn);
                specFnEnv.put(specFn.name(), specFn);
            }
            case LemmaDecl lemma -> {
                String qName = qualify(mod, lemma.name());
                qualifiedLemmaEnv.put(qName, lemma);
                qualifiedAllDecls.put(qName, lemma);
                lemmaEnv.put(lemma.name(), lemma);
            }
        }
    }

    private void setupUnitScope(CompilationUnit unit) {
        String mod = unit.modulePath() != null ? unit.modulePath() : "";
        typeEnv.clear();
        typeEnv.putAll(builtinTypeEnv);
        fnEnv.clear();
        recordEnv.clear();
        dataEnv.clear();
        enumEnv.clear();
        aliasEnv.clear();
        protocolEnv.clear();
        specFnEnv.clear();
        lemmaEnv.clear();

        for (TopLevelDecl decl : packageDecls.getOrDefault(mod, List.of())) {
            bindDeclInUnitScope(decl, null, mod, true);
        }

        for (ImportDecl imp : unit.imports()) {
            String impMod = imp.modulePath() != null ? imp.modulePath() : "";
            for (String importedName : imp.names()) {
                String qName = qualify(impMod, importedName);
                TopLevelDecl target = qualifiedAllDecls.get(qName);
                if (target != null) {
                    if (isDeclPublic(target) || Objects.equals(impMod, mod)) {
                        TopLevelDecl existing = switch (target) {
                            case FnDecl _ -> fnEnv.get(importedName);
                            case SpecFnDecl _ -> specFnEnv.get(importedName);
                            case LemmaDecl _ -> lemmaEnv.get(importedName);
                            case DataDecl _, RecordDecl _, EnumDecl _, TypeAliasDecl _, ProtocolDecl _ ->
                                resolveDeclByTypePath(importedName);
                        };
                        if (existing != null && existing != target) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-NAME-001",
                                "Imported symbol '" + importedName + "' from '" + impMod
                                    + "' collides with existing declaration in unit scope",
                                imp.span()
                            ));
                        } else {
                            bindDeclInUnitScope(target, importedName, impMod, true);
                        }
                        bindDeclInUnitScope(target, qName, impMod, true);
                    } else {
                        diagnostics.add(Diagnostic.error(
                            "YAME-NAME-001",
                            "Cannot access non-public symbol '" + qName + "' from package '" + mod + "'",
                            imp.span()
                        ));
                    }
                }
            }
        }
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

    private void bindDeclInUnitScope(TopLevelDecl decl, String bindKey, String declMod, boolean overwrite) {
        switch (decl) {
            case DataDecl data -> {
                String key = bindKey != null ? bindKey : data.name();
                var fields = data.fields().stream().map(f -> new FieldInfo(f.name(), f.type())).toList();
                var info = new TypeInfo(TypeInfo.Kind.DATA, fields);
                if (overwrite) {
                    dataEnv.put(key, data);
                    typeEnv.put(key, info);
                } else {
                    dataEnv.putIfAbsent(key, data);
                    typeEnv.putIfAbsent(key, info);
                }
            }
            case RecordDecl record -> {
                String key = bindKey != null ? bindKey : record.name();
                var fields = record.params().stream().map(p -> new FieldInfo(p.name(), p.type())).toList();
                var info = new TypeInfo(TypeInfo.Kind.DATA, fields);
                if (overwrite) {
                    recordEnv.put(key, record);
                    typeEnv.put(key, info);
                } else {
                    recordEnv.putIfAbsent(key, record);
                    typeEnv.putIfAbsent(key, info);
                }
            }
            case EnumDecl enumDecl -> {
                String key = bindKey != null ? bindKey : enumDecl.name();
                var variants = enumDecl.variants().stream()
                    .map(v -> new VariantInfo(v.name(), v.fields().stream()
                        .map(f -> new FieldInfo(f.name(), f.type()))
                        .toList()))
                    .toList();
                var info = new TypeInfo(TypeInfo.Kind.ENUM, variants);
                if (overwrite) {
                    enumEnv.put(key, enumDecl);
                    typeEnv.put(key, info);
                } else {
                    enumEnv.putIfAbsent(key, enumDecl);
                    typeEnv.putIfAbsent(key, info);
                }
            }
            case FnDecl fn -> {
                String key = bindKey != null ? bindKey : fn.name();
                if (overwrite) fnEnv.put(key, fn);
                else fnEnv.putIfAbsent(key, fn);
            }
            case TypeAliasDecl alias -> {
                String key = bindKey != null ? bindKey : alias.name();
                var info = new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of());
                if (overwrite) {
                    aliasEnv.put(key, alias);
                    typeEnv.put(key, info);
                } else {
                    aliasEnv.putIfAbsent(key, alias);
                    typeEnv.putIfAbsent(key, info);
                }
            }
            case ProtocolDecl protocol -> {
                String key = bindKey != null ? bindKey : protocol.name();
                var info = new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of());
                if (overwrite) {
                    protocolEnv.put(key, protocol);
                    typeEnv.put(key, info);
                } else {
                    protocolEnv.putIfAbsent(key, protocol);
                    typeEnv.putIfAbsent(key, info);
                }
                if (protocol.initialState() != null && !protocol.initialState().isEmpty()) {
                    typeEnv.putIfAbsent(protocol.initialState(), new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
                }
                for (var st : protocol.states()) {
                    typeEnv.putIfAbsent(st, new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
                }
                for (var fst : protocol.finalStates()) {
                    typeEnv.putIfAbsent(fst, new TypeInfo(TypeInfo.Kind.VALUE_TYPE, List.of()));
                }
            }
            case SpecFnDecl specFn -> {
                String key = bindKey != null ? bindKey : specFn.name();
                if (overwrite) specFnEnv.put(key, specFn);
                else specFnEnv.putIfAbsent(key, specFn);
            }
            case LemmaDecl lemma -> {
                String key = bindKey != null ? bindKey : lemma.name();
                if (overwrite) lemmaEnv.put(key, lemma);
                else lemmaEnv.putIfAbsent(key, lemma);
            }
        }
    }

    private void restoreFullDecls(List<CompilationUnit> units) {
        typeEnv.clear();
        typeEnv.putAll(builtinTypeEnv);
        fnEnv.clear();
        recordEnv.clear();
        dataEnv.clear();
        enumEnv.clear();
        aliasEnv.clear();
        protocolEnv.clear();
        specFnEnv.clear();
        lemmaEnv.clear();
        for (var unit : units) {
            String mod = unit.modulePath() != null ? unit.modulePath() : "";
            for (var decl : unit.declarations()) {
                bindDeclInUnitScope(decl, null, mod, false);
            }
        }
    }

    private void resolveDeclSignatureTypeTargets(TopLevelDecl decl) {
        switch (decl) {
            case FnDecl fn -> {
                for (var param : fn.params()) {
                    resolveTypeTargetsInType(param.type(), Set.of());
                }
                resolveTypeTargetsInType(fn.returnType(), Set.of());
            }
            case DataDecl data -> {
                for (var field : data.fields()) {
                    resolveTypeTargetsInType(field.type(), Set.of());
                }
            }
            case RecordDecl record -> {
                for (var param : record.params()) {
                    resolveTypeTargetsInType(param.type(), Set.of());
                }
            }
            case EnumDecl enumDecl -> {
                Set<String> inScopeTypeParams = enumDecl.typeParams() != null
                    ? Set.copyOf(enumDecl.typeParams())
                    : Set.of();
                for (var variant : enumDecl.variants()) {
                    for (var field : variant.fields()) {
                        resolveTypeTargetsInType(field.type(), inScopeTypeParams);
                    }
                }
            }
            case TypeAliasDecl alias -> resolveTypeTargetsInType(
                alias.targetType(),
                alias.typeParams() != null ? Set.copyOf(alias.typeParams()) : Set.of()
            );
            case ProtocolDecl _ -> {}
            case SpecFnDecl spec -> {
                for (var param : spec.params()) {
                    resolveTypeTargetsInType(param.type(), Set.of());
                }
                resolveTypeTargetsInType(spec.returnType(), Set.of());
            }
            case LemmaDecl _ -> {}
        }
    }

    private void resolveTypeTargetsInType(TypeExpr type, Set<String> inScopeTypeParams) {
        if (type == null) return;
        switch (type) {
            case SimpleTypeExpr simple -> {
                if (typeEnv.containsKey(simple.name()) && !inScopeTypeParams.contains(simple.name())) {
                    TopLevelDecl decl = resolveDeclByTypePath(simple.name());
                    if (decl != null) {
                        typeTargets.put(simple, decl);
                    }
                }
            }
            case GenericTypeExpr generic -> {
                TopLevelDecl decl = null;
                if (typeEnv.containsKey(generic.name()) && !inScopeTypeParams.contains(generic.name())) {
                    decl = resolveDeclByTypePath(generic.name());
                    if (decl != null) {
                        typeTargets.put(generic, decl);
                    }
                }
                if (!generic.name().equals("Budget") && !(decl instanceof ProtocolDecl)) {
                    for (var arg : generic.typeArgs()) {
                        resolveTypeTargetsInType(arg, inScopeTypeParams);
                    }
                }
            }
            case UnitTypeExpr _ -> {}
            case CapabilityTypeExpr cap -> resolveTypeTargetsInType(cap.inner(), inScopeTypeParams);
            case CaptureSetTypeExpr _ -> {}
            case RefinedTypeExpr ref -> resolveTypeTargetsInType(ref.baseType(), inScopeTypeParams);
            case RangeTypeExpr range -> resolveTypeTargetsInType(range.baseType(), inScopeTypeParams);
            case FunctionTypeExpr fnType -> {
                for (var p : fnType.paramTypes()) resolveTypeTargetsInType(p, inScopeTypeParams);
                resolveTypeTargetsInType(fnType.returnType(), inScopeTypeParams);
            }
            case TupleTypeExpr tuple -> {
                for (var elem : tuple.elements()) resolveTypeTargetsInType(elem, inScopeTypeParams);
            }
        }
    }

    private void checkDecl(TopLevelDecl decl) {
        switch (decl) {
            case FnDecl fn -> checkFn(fn);
            case DataDecl data -> checkData(data);
            case RecordDecl record -> checkRecord(record);
            case EnumDecl enumDecl -> checkEnum(enumDecl);
            case TypeAliasDecl alias -> checkTypeExists(alias.targetType(),
                alias.typeParams() != null ? Set.copyOf(alias.typeParams()) : Set.of());
            case ProtocolDecl _ -> {}
            case SpecFnDecl _ -> {}
            case LemmaDecl _ -> {}
        }
    }

    private void checkRecord(RecordDecl record) {
        pushScope();
        for (var param : record.params()) {
            checkTypeExists(param.type());
            addLocal(param.name(), param.type(), false);
        }
        popScope();
    }

    private void checkFn(FnDecl fn) {
        pushScope();
        currentReturnType = fn.returnType();
        currentExpectedType = fn.returnType();
        currentEffects = fn.effects();

        // Add parameters to scope (left-to-right for dependent bounds)
        for (var param : fn.params()) {
            checkTypeExists(param.type());
            addLocal(param.name(), param.type());
        }
        checkTypeExists(fn.returnType());

        // Check body (null for extern fn)
        if (fn.body() != null) {
            var bodyType = checkBlock(fn.body());
            boolean isUnitReturn = getTypeName(fn.returnType()).equals("Unit");

            if (!isUnitReturn) {
                if (fn.body().tailExpr() instanceof HoleExpr) {
                    // Typed hole at function body level is incomplete, not a missing return error
                } else if (fn.body().tailExpr() != null) {
                    if (!exprAlwaysReturns(fn.body().tailExpr())) {
                        if (bodyType != null && !isAssignable(fn.returnType(), bodyType)) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-001",
                                "Return type mismatch",
                                fn.body().span(),
                                new ExpectedActual(fn.returnType().toString()),
                                new ExpectedActual(bodyType.toString())
                            ));
                        }
                        diagnostics.add(Diagnostic.error(
                            "YAME-RETURN-001",
                            "Missing 'return' statement: function returning " + fn.returnType() + " must use 'return <expr>;'",
                            fn.body().tailExpr().span()
                        ));
                    }
                } else if (!blockAlwaysReturns(fn.body())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-RETURN-001",
                        "Missing 'return' statement on all control flow paths for function returning " + fn.returnType(),
                        fn.body().span()
                    ));
                }
            } else if (fn.body().tailExpr() != null && !(fn.body().tailExpr() instanceof HoleExpr)) {
                if (bodyType != null && !isAssignable(fn.returnType(), bodyType)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-001",
                        "Return type mismatch",
                        fn.body().span(),
                        new ExpectedActual(fn.returnType().toString()),
                        new ExpectedActual(bodyType.toString())
                    ));
                }
            }
        }

        popScope();
        currentReturnType = null;
        currentExpectedType = null;
        currentEffects = null;
    }
    
    private boolean blockAlwaysReturns(BlockExpr block) {
        for (var stmt : block.statements()) {
            if (stmtAlwaysReturns(stmt)) {
                return true;
            }
        }
        if (block.tailExpr() != null) {
            return exprAlwaysReturns(block.tailExpr());
        }
        return false;
    }
    
    private boolean stmtAlwaysReturns(Statement stmt) {
        return switch (stmt) {
            case ReturnStmt _ -> true;
            case ExprStmt exprStmt -> exprAlwaysReturns(exprStmt.expr());
            default -> false;
        };
    }
    
    private boolean exprAlwaysReturns(Expr expr) {
        return switch (expr) {
            case HoleExpr _ -> true;
            case BlockExpr block -> blockAlwaysReturns(block);
            case IfExpr ifExpr -> ifExpr.elseBranch() != null
                && blockAlwaysReturns(ifExpr.thenBranch())
                && exprAlwaysReturns(ifExpr.elseBranch());
            case MatchExpr matchExpr -> !matchExpr.arms().isEmpty()
                && matchExpr.arms().stream().allMatch(arm -> exprAlwaysReturns(arm.body()));
            case ParenExpr paren -> exprAlwaysReturns(paren.inner());
            default -> false;
        };
    }
    
    private TypeExpr checkExprWithExpected(Expr expr, TypeExpr expected) {
        var prev = currentExpectedType;
        currentExpectedType = expected;
        try {
            return checkExpr(expr);
        } finally {
            currentExpectedType = prev;
        }
    }
    
    private void checkData(DataDecl data) {
        for (var field : data.fields()) {
            checkTypeExists(field.type());
        }
    }
    
    private void checkEnum(EnumDecl enumDecl) {
        Set<String> inScopeTypeParams = enumDecl.typeParams() != null
            ? Set.copyOf(enumDecl.typeParams())
            : Set.of();
        for (var variant : enumDecl.variants()) {
            for (var field : variant.fields()) {
                checkTypeExists(field.type(), inScopeTypeParams);
            }
        }
    }
    
    private TypeExpr checkBlock(BlockExpr block) {
        pushScope();
        var savedExpected = currentExpectedType;
        
        for (var stmt : block.statements()) {
            currentExpectedType = null;
            checkStmt(stmt);
        }
        
        currentExpectedType = savedExpected;
        TypeExpr result = null;
        if (block.tailExpr() != null) {
            result = checkExpr(block.tailExpr());
        } else if (!blockAlwaysReturns(block)) {
            result = new UnitTypeExpr(block.span());
        }
        
        popScope();
        return result;
    }
    
    private void checkStmt(Statement stmt) {
        switch (stmt) {
            case ValStmt val -> {
                var initType = checkExprWithExpected(val.initializer(), val.explicitType());
                
                TypeExpr varType;
                if (val.explicitType() != null) {
                    checkTypeExists(val.explicitType());
                    varType = val.explicitType();
                    
                    if (initType != null && !isAssignable(varType, initType)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-002",
                            "Type mismatch in val binding",
                            val.span(),
                            new ExpectedActual(varType.toString()),
                            new ExpectedActual(initType.toString())
                        ));
                    }
                } else {
                    varType = initType;
                    
                    if (varType == null && !(val.initializer() instanceof HoleExpr)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-003",
                            "Cannot infer type for val binding. Please add explicit type annotation.",
                            val.span()
                        ));
                    }
                }
                
                addLocal(val.name(), varType, false);
            }
            case VarStmt var -> {
                var initType = checkExprWithExpected(var.initializer(), var.explicitType());
                
                TypeExpr varType;
                if (var.explicitType() != null) {
                    checkTypeExists(var.explicitType());
                    varType = var.explicitType();
                    
                    if (initType != null && !isAssignable(varType, initType)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-002",
                            "Type mismatch in var binding",
                            var.span(),
                            new ExpectedActual(varType.toString()),
                            new ExpectedActual(initType.toString())
                        ));
                    }
                } else {
                    varType = initType;
                    
                    if (varType == null && !(var.initializer() instanceof HoleExpr)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-003",
                            "Cannot infer type for var binding. Please add explicit type annotation.",
                            var.span()
                        ));
                    }
                }
                
                addLocal(var.name(), varType, true);
            }
            case AssignStmt assign -> {
                var targetType = lookupLocal(assign.name());
                var valueType = checkExprWithExpected(assign.value(), targetType);
                
                if (targetType == null) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-015",
                        "Unknown variable: " + assign.name(),
                        assign.span()
                    ));
                } else if (!isMutable(assign.name())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-016",
                        "Cannot reassign immutable binding '" + assign.name() + "'. Use 'var' for mutable bindings.",
                        assign.span()
                    ));
                } else if (valueType != null && !isAssignable(targetType, valueType)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-002",
                        "Type mismatch in assignment",
                        assign.span(),
                        new ExpectedActual(targetType.toString()),
                        new ExpectedActual(valueType.toString())
                    ));
                }
            }
            case LetStmt let -> {
                var initType = checkExprWithExpected(let.initializer(), let.explicitType());
                
                TypeExpr varType;
                if (let.explicitType() != null) {
                    checkTypeExists(let.explicitType());
                    varType = let.explicitType();
                    
                    if (initType != null && !isAssignable(varType, initType)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-002",
                            "Type mismatch in let binding",
                            let.span(),
                            new ExpectedActual(varType.toString()),
                            new ExpectedActual(initType.toString())
                        ));
                    }
                } else {
                    varType = initType;
                    
                    if (varType == null && !(let.initializer() instanceof HoleExpr)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-003",
                            "Cannot infer type for let binding. Please add explicit type annotation.",
                            let.span()
                        ));
                    }
                }
                
                addLocal(let.name(), varType, false);
            }
            case ExprStmt exprStmt -> {
                var exprType = checkExpr(exprStmt.expr());
                if (exprType != null && !getTypeName(exprType).equals("Unit")) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-017",
                        "Expression statement must have Unit type. Did you forget to use the value?",
                        exprStmt.span(),
                        new ExpectedActual("Unit"),
                        new ExpectedActual(exprType.toString())
                    ));
                }
            }
            case ReturnStmt ret -> {
                if (ret.value() != null) {
                    var valueType = checkExprWithExpected(ret.value(), currentReturnType);
                    if (currentTaskReturnTypes != null && valueType != null) {
                        currentTaskReturnTypes.add(valueType);
                    }
                    if (currentReturnType != null && valueType != null && 
                        !isAssignable(currentReturnType, valueType)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-001",
                            "Return type mismatch",
                            ret.span(),
                            new ExpectedActual(currentReturnType.toString()),
                            new ExpectedActual(valueType.toString())
                        ));
                    }
                } else {
                    if (currentTaskReturnTypes != null) {
                        currentTaskReturnTypes.add(new UnitTypeExpr(ret.span()));
                    }
                    if (currentReturnType != null && !getTypeName(currentReturnType).equals("Unit")) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-001",
                            "Return type mismatch: bare 'return;' is only valid in Unit functions",
                            ret.span(),
                            new ExpectedActual(currentReturnType.toString()),
                            new ExpectedActual("Unit")
                        ));
                    }
                }
            }
            case TupleDestructureStmt destruct -> {
                var initType = TypeNormalizer.ofAliases(aliasEnv).unwrapToCarrier(checkExpr(destruct.initializer()));
                for (int i = 0; i < destruct.names().size(); i++) {
                    TypeExpr elemType = i < destruct.explicitTypes().size() ? destruct.explicitTypes().get(i) : null;
                    if (elemType == null && initType instanceof TupleTypeExpr tup && i < tup.elements().size()) {
                        elemType = tup.elements().get(i);
                    }
                    if (elemType != null) {
                        checkTypeExists(elemType);
                    }
                    addLocal(destruct.names().get(i), elemType, false);
                }
            }
            case InvariantStmt inv -> checkExpr(inv.condition());
            case ProofStmt proof -> checkBlock(proof.body());
            case AssumeStmt assume -> checkExpr(assume.condition());
        }
    }
    
    private TypeExpr checkExpr(Expr expr) {
        if (expr == null) return null;
        TypeExpr resolved = checkExprInternal(expr);
        if (resolved != null) {
            exprTypes.put(expr, resolved);
        }
        return resolved;
    }

    private TypeExpr checkExprInternal(Expr expr) {
        return switch (expr) {
            case LiteralExpr lit -> switch (lit.kind()) {
                case INT -> new SimpleTypeExpr("Int", lit.span());
                case LONG -> new SimpleTypeExpr("Long", lit.span());
                case FLOAT -> new SimpleTypeExpr("Float", lit.span());
                case DOUBLE -> new SimpleTypeExpr("Double", lit.span());
                case BOOL -> new SimpleTypeExpr("Bool", lit.span());
                case STRING -> new SimpleTypeExpr("String", lit.span());
                case UNIT -> new UnitTypeExpr(lit.span());
            };
            
            case IdentExpr ident -> lookupLocal(ident.name());
            
            case HoleExpr hole -> {
                // Record hole context for context retrieval
                hole.setExpectedType(currentExpectedType != null ? currentExpectedType : currentReturnType);
                hole.setAllowedEffects(currentEffects != null ? currentEffects : List.of());

                // Add bindings from current scope with capability_mode
                for (var scope : scopes) {
                    for (var entry : scope.entrySet()) {
                        if (entry.getValue() != null) {
                            String capMode = capabilityModeOf(entry.getKey(), entry.getValue());
                            hole.addBinding(new Binding(entry.getKey(), entry.getValue(), capMode));
                        }
                    }
                }

                if (hole.isProofHole()) {
                    for (var spec : specFnEnv.values()) {
                        hole.addRelevantSymbol(new RelevantSymbol(
                            spec.name(), "spec fn " + spec.name() + "(...)", "spec", "sha256:spec"));
                    }
                    for (var lemma : lemmaEnv.values()) {
                        hole.addRelevantSymbol(new RelevantSymbol(
                            lemma.name(), "lemma " + lemma.name() + "(...)", "lemma", "sha256:lemma"));
                    }
                } else {
                    diagnostics.add(Diagnostic.incomplete(
                        "YAME-HOLE-001",
                        "Unresolved hole: ?" + hole.name(),
                        hole.span()
                    ));
                }

                yield null; // Type unknown
            }
            
            case BinaryExpr binary -> checkBinaryExpr(binary);
            
            case UnaryExpr unary -> checkUnaryExpr(unary);
            
            case CallExpr call -> {
                // Check for built-in Result/Option/List constructors
                if (call.callee() instanceof IdentExpr ident) {
                    var name = ident.name();
                    
                    // STDLIB-03: Result constructors
                    if (name.equals("Ok") || name.equals("Err")) {
                        if (call.args().size() != 1) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                name + " requires exactly one argument",
                                call.span()
                            ));
                        } else {
                            var argType = checkExpr(call.args().get(0));
                            if (name.equals("Ok") && argType != null) {
                                yield new GenericTypeExpr("Result", 
                                    List.of(argType, new SimpleTypeExpr("_", call.span())),
                                    call.span());
                            } else if (name.equals("Err") && argType != null) {
                                yield new GenericTypeExpr("Result",
                                    List.of(new SimpleTypeExpr("_", call.span()), argType),
                                    call.span());
                            }
                        }
                        yield new GenericTypeExpr("Result", List.of(), call.span());
                    } 
                    
                    // STDLIB-02: Option constructors
                    else if (name.equals("Some")) {
                        if (call.args().size() != 1) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                "Some requires exactly one argument",
                                call.span()
                            ));
                        } else {
                            var argType = checkExpr(call.args().get(0));
                            if (argType != null) {
                                yield new GenericTypeExpr("Option", List.of(argType), call.span());
                            }
                        }
                        yield new GenericTypeExpr("Option", List.of(), call.span());
                    } else if (name.equals("None")) {
                        // STDLIB-02: None() with no payload
                        if (!call.args().isEmpty()) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                "None takes no arguments",
                                call.span()
                            ));
                        }
                        yield new GenericTypeExpr("Option", 
                            List.of(new SimpleTypeExpr("_", call.span())), call.span());
                    } 
                    
                    // STDLIB-04: List constructors
                    else if (name.equals("Nil")) {
                        if (!call.args().isEmpty()) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                "Nil takes no arguments (use listOf for non-empty lists)",
                                call.span()
                            ));
                        }
                        yield new GenericTypeExpr("List",
                            List.of(new SimpleTypeExpr("_", call.span())), call.span());
                    } else if (name.equals("listOf")) {
                        if (call.args().isEmpty()) {
                            yield new GenericTypeExpr("List",
                                List.of(new SimpleTypeExpr("_", call.span())), call.span());
                        } else {
                            TypeExpr elemType = null;
                            for (var arg : call.args()) {
                                var argType = checkExpr(arg);
                                if (elemType == null) {
                                    elemType = argType;
                                } else if (argType != null && !isAssignable(elemType, argType)) {
                                    diagnostics.add(Diagnostic.error(
                                        "YAME-TYPE-023",
                                        "listOf requires all elements to have the same type",
                                        arg.span(),
                                        new ExpectedActual(elemType.toString()),
                                        new ExpectedActual(argType.toString())
                                    ));
                                }
                            }
                            if (elemType != null) {
                                yield new GenericTypeExpr("List", List.of(elemType), call.span());
                            }
                            yield new GenericTypeExpr("List", List.of(), call.span());
                        }
                    } else if (name.equals("Cons")) {
                        // STDLIB-04: Cons(head, tail) -> List<T>
                        if (call.args().size() != 2) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                "Cons requires exactly two arguments (head, tail)",
                                call.span()
                            ));
                            yield new GenericTypeExpr("List", List.of(), call.span());
                        }
                        var headType = checkExpr(call.args().get(0));
                        var tailType = checkExpr(call.args().get(1));
                        var normalizedTail = tailType != null
                            ? TypeNormalizer.ofAliases(aliasEnv).unwrapToCarrier(tailType)
                            : null;
                        if (normalizedTail instanceof GenericTypeExpr tailGeneric) {
                            if (!tailGeneric.name().equals("List")) {
                                diagnostics.add(Diagnostic.error(
                                    "YAME-TYPE-024",
                                    "Second argument to Cons must be a List",
                                    call.args().get(1).span()
                                ));
                            }
                        } else if (normalizedTail != null
                            && !getTypeName(normalizedTail).equals("_")
                            && !getTypeName(normalizedTail).equals("List")) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-024",
                                "Second argument to Cons must be a List",
                                call.args().get(1).span()
                            ));
                        }
                        if (headType != null) {
                            yield new GenericTypeExpr("List", List.of(headType), call.span());
                        }
                        yield new GenericTypeExpr("List", List.of(), call.span());
                    }
                    
                    // STDLIB-07: Checked arithmetic operations
                    else if (stdlibFunctions.containsKey(name)) {
                        var fn = stdlibFunctions.get(name);
                        if (call.args().size() != fn.paramTypes().size()) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                name + " requires " + fn.paramTypes().size() + " arguments",
                                call.span()
                            ));
                        } else {
                            for (int i = 0; i < call.args().size(); i++) {
                                var argType = checkExpr(call.args().get(i));
                                var expectedType = fn.paramTypes().get(i);
                                if (argType != null && !getTypeName(argType).equals(expectedType)) {
                                    diagnostics.add(Diagnostic.error(
                                        "YAME-TYPE-002",
                                        "Type mismatch in argument " + (i + 1),
                                        call.args().get(i).span(),
                                        new ExpectedActual(expectedType),
                                        new ExpectedActual(argType.toString())
                                    ));
                                }
                            }
                        }
                        yield fn.returnType();
                    }
                    
                    // STDLIB-05: Ensure no null-returning functions
                    // Standard library functions that return Option instead of null
                    else if (name.equals("head")) {
                        // STDLIB-08: head returns Option<T>
                        if (call.args().size() != 1) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                "head requires exactly one argument (a List)",
                                call.span()
                            ));
                        } else {
                            var listType = checkExpr(call.args().get(0));
                            var normalizedList = listType != null
                                ? TypeNormalizer.ofAliases(aliasEnv).unwrapToCarrier(listType)
                                : null;
                            if (normalizedList instanceof GenericTypeExpr listGeneric && 
                                listGeneric.name().equals("List") && !listGeneric.typeArgs().isEmpty()) {
                                yield new GenericTypeExpr("Option", 
                                    List.of(listGeneric.typeArgs().get(0)), call.span());
                            }
                        }
                        yield new GenericTypeExpr("Option", 
                            List.of(new SimpleTypeExpr("_", call.span())), call.span());
                    } else if (name.equals("get")) {
                        // STDLIB-08: get returns Option<T>
                        if (call.args().size() != 2) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                "get requires two arguments (list, index)",
                                call.span()
                            ));
                        } else {
                            var listType = checkExpr(call.args().get(0));
                            var indexType = checkExpr(call.args().get(1));
                            if (indexType != null && !getTypeName(indexType).equals("Int")) {
                                diagnostics.add(Diagnostic.error(
                                    "YAME-TYPE-002",
                                    "Index must be Int",
                                    call.args().get(1).span(),
                                    new ExpectedActual("Int"),
                                    new ExpectedActual(indexType.toString())
                                ));
                            }
                            var normalizedList = listType != null
                                ? TypeNormalizer.ofAliases(aliasEnv).unwrapToCarrier(listType)
                                : null;
                            if (normalizedList instanceof GenericTypeExpr listGeneric && 
                                listGeneric.name().equals("List") && !listGeneric.typeArgs().isEmpty()) {
                                yield new GenericTypeExpr("Option", 
                                    List.of(listGeneric.typeArgs().get(0)), call.span());
                            }
                        }
                        yield new GenericTypeExpr("Option", 
                            List.of(new SimpleTypeExpr("_", call.span())), call.span());
                    } else if (name.equals("getOrElse")) {
                        // Option.getOrElse(opt, default) -> T
                        if (call.args().size() != 2) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                "getOrElse requires two arguments (option, default)",
                                call.span()
                            ));
                        } else {
                            var optType = checkExpr(call.args().get(0));
                            var defaultType = checkExpr(call.args().get(1));
                            var normalizedOpt = optType != null
                                ? TypeNormalizer.ofAliases(aliasEnv).unwrapToCarrier(optType)
                                : null;
                            if (normalizedOpt instanceof GenericTypeExpr optGeneric && 
                                optGeneric.name().equals("Option") && !optGeneric.typeArgs().isEmpty()) {
                                var innerType = optGeneric.typeArgs().get(0);
                                if (defaultType != null && !isAssignable(innerType, defaultType)) {
                                    diagnostics.add(Diagnostic.error(
                                        "YAME-TYPE-002",
                                        "Default value type must match Option inner type",
                                        call.args().get(1).span(),
                                        new ExpectedActual(innerType.toString()),
                                        new ExpectedActual(defaultType.toString())
                                    ));
                                }
                                yield innerType;
                            }
                        }
                        yield null;
                    } else if (name.equals("isSome") || name.equals("isNone") || 
                               name.equals("isOk") || name.equals("isErr") || 
                               name.equals("isEmpty")) {
                        // Boolean predicates
                        if (call.args().size() != 1) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                name + " requires exactly one argument",
                                call.span()
                            ));
                        } else {
                            checkExpr(call.args().get(0));
                        }
                        yield new SimpleTypeExpr("Bool", call.span());
                    } else if (name.equals("length")) {
                        // List.length -> Int
                        if (call.args().size() != 1) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                "length requires exactly one argument (a List)",
                                call.span()
                            ));
                        } else {
                            checkExpr(call.args().get(0));
                        }
                        yield new SimpleTypeExpr("Int", call.span());
                    } else if (name.equals("toOption")) {
                        // Result.toOption -> Option<T>
                        if (call.args().size() != 1) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                "toOption requires exactly one argument (a Result)",
                                call.span()
                            ));
                        } else {
                            var resType = checkExpr(call.args().get(0));
                            var normalizedRes = resType != null
                                ? TypeNormalizer.ofAliases(aliasEnv).unwrapToCarrier(resType)
                                : null;
                            if (normalizedRes instanceof GenericTypeExpr resGeneric && 
                                resGeneric.name().equals("Result") && !resGeneric.typeArgs().isEmpty()) {
                                yield new GenericTypeExpr("Option", 
                                    List.of(resGeneric.typeArgs().get(0)), call.span());
                            }
                        }
                        yield new GenericTypeExpr("Option", 
                            List.of(new SimpleTypeExpr("_", call.span())), call.span());
                    } else if (name.equals("toResult")) {
                        // Option.toResult(opt, err) -> Result<T, E>
                        if (call.args().size() != 2) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                "toResult requires two arguments (option, error)",
                                call.span()
                            ));
                        } else {
                            var optType = checkExpr(call.args().get(0));
                            var errType = checkExpr(call.args().get(1));
                            var normalizedOpt = optType != null
                                ? TypeNormalizer.ofAliases(aliasEnv).unwrapToCarrier(optType)
                                : null;
                            if (normalizedOpt instanceof GenericTypeExpr optGeneric && 
                                optGeneric.name().equals("Option") && !optGeneric.typeArgs().isEmpty()) {
                                if (errType != null) {
                                    yield new GenericTypeExpr("Result", 
                                        List.of(optGeneric.typeArgs().get(0), errType), call.span());
                                }
                            }
                        }
                        yield new GenericTypeExpr("Result", List.of(), call.span());
                    } else if (name.equals("refine")) {
                        for (var arg : call.args()) checkExpr(arg);
                        TypeExpr target = !call.typeArgs().isEmpty()
                            ? call.typeArgs().get(0)
                            : new SimpleTypeExpr("_", call.span());
                        if (!call.typeArgs().isEmpty()) {
                            checkTypeExists(target);
                        }
                        yield new GenericTypeExpr("Result",
                            List.of(target, new SimpleTypeExpr("RefinementError", call.span())),
                            call.span());
                    } else if (name.equals("validate") && lookupLocal(name) == null && !fnEnv.containsKey(name)) {
                        var argType = !call.args().isEmpty() ? checkExpr(call.args().get(0)) : null;
                        var normalizedArg = argType != null
                            ? TypeNormalizer.ofAliases(aliasEnv).unwrapToCarrier(argType)
                            : null;
                        TypeExpr inner = normalizedArg instanceof GenericTypeExpr g && g.name().equals("Untrusted") && !g.typeArgs().isEmpty()
                            ? g.typeArgs().get(0)
                            : new SimpleTypeExpr("_", call.span());
                        yield new GenericTypeExpr("Result",
                            List.of(new GenericTypeExpr("Validated", List.of(inner), call.span()),
                                new SimpleTypeExpr("ValidationError", call.span())),
                            call.span());
                    } else if ((name.equals("Untrusted") || name.equals("Validated"))
                        && lookupLocal(name) == null && !fnEnv.containsKey(name) && resolveDeclByTypePath(name) == null) {
                        if (call.args().size() != 1) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                name + " requires exactly 1 argument, got " + call.args().size(),
                                call.span()
                            ));
                            for (var arg : call.args()) {
                                checkExpr(arg);
                            }
                            yield new GenericTypeExpr(name,
                                List.of(new SimpleTypeExpr("_", call.span())),
                                call.span());
                        }
                        TypeExpr expectedInner = null;
                        if (currentExpectedType != null) {
                            TypeExpr expCarrier = currentNormalizer().unwrapToCarrier(currentExpectedType);
                            if (expCarrier instanceof GenericTypeExpr eg && eg.name().equals(name) && !eg.typeArgs().isEmpty()) {
                                expectedInner = eg.typeArgs().get(0);
                            }
                        }
                        var argType = checkExprWithExpected(call.args().get(0), expectedInner);
                        yield new GenericTypeExpr(name,
                            List.of(argType != null ? argType : new SimpleTypeExpr("_", call.span())),
                            call.span());
                    } else if (name.equals("declassify")) {
                        var argType = !call.args().isEmpty() ? checkExpr(call.args().get(0)) : null;
                        var normalizedArg = argType != null
                            ? TypeNormalizer.ofAliases(aliasEnv).unwrapToCarrier(argType)
                            : null;
                        if (normalizedArg instanceof GenericTypeExpr g && g.name().equals("Secret") && !g.typeArgs().isEmpty()) {
                            yield g.typeArgs().get(0);
                        }
                        yield argType;
                    } else if (fnEnv.containsKey(name)) {
                        var fn = fnEnv.get(name);
                        callTargets.put(call, fn);
                        if (call.args().size() != fn.params().size()) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                name + " requires " + fn.params().size() + " arguments",
                                call.span()
                            ));
                        } else {
                            for (int i = 0; i < call.args().size(); i++) {
                                var expectedParamType = fn.params().get(i).type();
                                var argType = checkExprWithExpected(call.args().get(i), expectedParamType);
                                if (argType != null && !isAssignable(expectedParamType, argType)) {
                                    diagnostics.add(Diagnostic.error(
                                        "YAME-TYPE-002",
                                        "Type mismatch in argument " + (i + 1) + " of " + name,
                                        call.args().get(i).span(),
                                        new ExpectedActual(expectedParamType.toString()),
                                        new ExpectedActual(argType.toString())
                                    ));
                                }
                            }
                        }
                        yield fn.returnType();
                    } else if (typeEnv.containsKey(name) && typeEnv.get(name).kind() == TypeInfo.Kind.DATA) {
                        var fields = typeEnv.get(name).fields();
                        if (call.args().size() != fields.size()) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                name + " requires " + fields.size() + " arguments",
                                call.span()
                            ));
                            for (var arg : call.args()) {
                                checkExpr(arg);
                            }
                        } else {
                            for (int i = 0; i < call.args().size(); i++) {
                                var expectedFieldType = fields.get(i).type();
                                var argType = checkExprWithExpected(call.args().get(i), expectedFieldType);
                                if (argType != null && expectedFieldType != null && !isAssignable(expectedFieldType, argType)) {
                                    diagnostics.add(Diagnostic.error(
                                        "YAME-TYPE-002",
                                        "Type mismatch in field '" + fields.get(i).name() + "' of " + name,
                                        call.args().get(i).span(),
                                        new ExpectedActual(expectedFieldType.toString()),
                                        new ExpectedActual(argType.toString())
                                    ));
                                }
                            }
                        }
                        TopLevelDecl ctorTarget = resolveDeclByTypePath(name);
                        SimpleTypeExpr retType = new SimpleTypeExpr(name, call.span());
                        if (ctorTarget != null) {
                            callConstructorTargets.put(call, ctorTarget);
                            typeTargets.put(retType, ctorTarget);
                        }
                        yield retType;
                    } else {
                        // Check if name is an unqualified enum variant constructor
                        for (var entry : typeEnv.entrySet()) {
                            if (entry.getValue().kind() == TypeInfo.Kind.ENUM) {
                                for (var variant : entry.getValue().variants()) {
                                    if (variant.name().equals(name)) {
                                        yield checkEnumVariantCall(entry.getKey(), name, variant, call);
                                    }
                                }
                            }
                        }
                        if (lookupLocal(name) == null && typeEnv.containsKey(name) && typeEnv.get(name).kind() == TypeInfo.Kind.ENUM) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-004",
                                "Cannot construct enum type '" + name + "' directly; use one of its variants",
                                call.span()
                            ));
                            for (var arg : call.args()) {
                                checkExpr(arg);
                            }
                            yield null;
                        }
                    }
                } else if (call.callee() instanceof FieldAccessExpr access) {
                    String qPath = extractQualifiedPath(access);
                    if (qPath != null && fnEnv.containsKey(qPath)) {
                        var fn = fnEnv.get(qPath);
                        callTargets.put(call, fn);
                        if (call.args().size() != fn.params().size()) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                qPath + " requires " + fn.params().size() + " arguments",
                                call.span()
                            ));
                        } else {
                            for (int i = 0; i < call.args().size(); i++) {
                                var expectedParamType = fn.params().get(i).type();
                                var argType = checkExprWithExpected(call.args().get(i), expectedParamType);
                                if (argType != null && !isAssignable(expectedParamType, argType)) {
                                    diagnostics.add(Diagnostic.error(
                                        "YAME-TYPE-002",
                                        "Type mismatch in argument " + (i + 1) + " of " + qPath,
                                        call.args().get(i).span(),
                                        new ExpectedActual(expectedParamType.toString()),
                                        new ExpectedActual(argType.toString())
                                    ));
                                }
                            }
                        }
                        yield fn.returnType();
                    }
                    if (qPath != null && typeEnv.containsKey(qPath) && typeEnv.get(qPath).kind() == TypeInfo.Kind.DATA) {
                        var fields = typeEnv.get(qPath).fields();
                        if (call.args().size() != fields.size()) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-TYPE-014",
                                qPath + " requires " + fields.size() + " arguments",
                                call.span()
                            ));
                        } else {
                            for (int i = 0; i < call.args().size(); i++) {
                                var expectedFieldType = fields.get(i).type();
                                var argType = checkExprWithExpected(call.args().get(i), expectedFieldType);
                                if (argType != null && expectedFieldType != null && !isAssignable(expectedFieldType, argType)) {
                                    diagnostics.add(Diagnostic.error(
                                        "YAME-TYPE-002",
                                        "Type mismatch in field '" + fields.get(i).name() + "' of " + qPath,
                                        call.args().get(i).span(),
                                        new ExpectedActual(expectedFieldType.toString()),
                                        new ExpectedActual(argType.toString())
                                    ));
                                }
                            }
                        }
                        TopLevelDecl ctorTarget = resolveDeclByTypePath(qPath);
                        SimpleTypeExpr retType = new SimpleTypeExpr(qPath, call.span());
                        if (ctorTarget != null) {
                            callConstructorTargets.put(call, ctorTarget);
                            typeTargets.put(retType, ctorTarget);
                        }
                        yield retType;
                    }
                    String enumName = extractQualifiedPath(access.object());
                    if (enumName != null) {
                        var resolvedEnumName = getTypeName(new SimpleTypeExpr(enumName, access.span()));
                        var variantName = access.fieldName();
                        var typeInfo = typeEnv.get(resolvedEnumName);
                        if (typeInfo != null && typeInfo.kind() == TypeInfo.Kind.ENUM) {
                            for (var variant : typeInfo.variants()) {
                                if (variant.name().equals(variantName)) {
                                    yield checkEnumVariantCall(resolvedEnumName, enumName + "." + variantName, variant, call);
                                }
                            }
                        }
                    }
                }

                if (call.callee() instanceof FieldAccessExpr fa) {
                    yield checkMethodCallReturnType(fa, call);
                }
                var resolvedCallee = checkExpr(call.callee());
                List<TypeExpr> argTypes = new ArrayList<>(call.args().size());
                for (var arg : call.args()) {
                    argTypes.add(checkExpr(arg));
                }
                var normalizer = TypeNormalizer.ofAliases(aliasEnv);
                TypeExpr unwrappedCallee = resolvedCallee != null
                    ? normalizer.unwrapToCarrier(resolvedCallee)
                    : null;
                if (unwrappedCallee instanceof FunctionTypeExpr fnType) {
                    String calleeLabel = call.callee() instanceof IdentExpr id ? id.name() : call.callee().toString();
                    validateFunctionCallArgs(calleeLabel, fnType, call, argTypes);
                    yield normalizer.resolve(fnType.returnType());
                }
                yield null;
            }
            
            case FieldAccessExpr access -> {
                var objType = checkExpr(access.object());
                if (objType != null) {
                    var normalizer = currentNormalizer();
                    TypeExpr resolvedField = normalizer.resolveFieldType(objType, access.fieldName());
                    if (resolvedField != null) {
                        yield resolvedField;
                    }
                    TypeExpr carrier = normalizer.unwrapToCarrier(objType);
                    if (carrier instanceof TupleTypeExpr) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-025",
                            "Unknown field '" + access.fieldName() + "' on type " + carrier,
                            access.span()
                        ));
                        yield null;
                    }
                    TopLevelDecl resolvedTarget = resolveTypeTargetForCompare(carrier);
                    if (resolvedTarget instanceof RecordDecl || resolvedTarget instanceof DataDecl
                        || resolvedTarget instanceof EnumDecl || resolvedTarget instanceof ProtocolDecl) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-025",
                            "Unknown field '" + access.fieldName() + "' on type " + declName(resolvedTarget),
                            access.span()
                        ));
                        yield null;
                    }
                    if (carrier instanceof GenericTypeExpr g
                        && resolvedTarget == null
                        && (g.name().equals("Untrusted") || g.name().equals("Validated"))) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-025",
                            "Unknown field '" + access.fieldName() + "' on type " + g.name(),
                            access.span()
                        ));
                        yield null;
                    }
                    if (carrier instanceof SimpleTypeExpr s
                        && resolvedTarget == null
                        && (s.name().equals("ValidationError") || s.name().equals("AdapterError"))) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-025",
                            "Unknown field '" + access.fieldName() + "' on type " + s.name(),
                            access.span()
                        ));
                        yield null;
                    }
                    var typeName = getTypeName(objType);
                    var typeInfo = resolvedTarget == null && builtinTypeEnv.containsKey(typeName)
                        ? builtinTypeEnv.get(typeName)
                        : typeEnv.get(typeName);
                    if (resolvedTarget == null && typeInfo != null
                        && (typeInfo.kind() == TypeInfo.Kind.DATA || typeInfo.kind() == TypeInfo.Kind.ENUM)) {
                        if (typeInfo.kind() == TypeInfo.Kind.DATA) {
                            for (var field : typeInfo.fields()) {
                                if (field.name().equals(access.fieldName())) {
                                    yield normalizer.resolve(field.type());
                                }
                            }
                        }
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-025",
                            "Unknown field '" + access.fieldName() + "' on type " + typeName,
                            access.span()
                        ));
                    }
                }
                yield null;
            }
            
            case ConstructorExpr ctor -> {
                var typeInfo = typeEnv.get(ctor.typePath());
                if (typeInfo == null) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-004",
                        "Unknown type: " + ctor.typePath(),
                        ctor.span()
                    ));
                    yield null;
                }
                TopLevelDecl targetDecl = resolveDeclByTypePath(ctor.typePath());
                if (targetDecl != null) {
                    constructorTargets.put(ctor, targetDecl);
                }
                
                for (var field : ctor.fields()) {
                    checkExpr(field.value());
                }
                
                SimpleTypeExpr retType = new SimpleTypeExpr(ctor.typePath(), ctor.span());
                if (targetDecl != null) {
                    typeTargets.put(retType, targetDecl);
                }
                yield retType;
            }
            
            case IfExpr ifExpr -> checkIfExpr(ifExpr);
            
            case MatchExpr matchExpr -> checkMatchExpr(matchExpr);
            
            case BlockExpr block -> checkBlock(block);
            
            case PropagateExpr prop -> checkPropagateExpr(prop);
            
            case ParenExpr paren -> checkExpr(paren.inner());
            
            case ForExpr forExpr -> checkForExpr(forExpr);
            
            case WhileExpr whileExpr -> checkWhileExpr(whileExpr);
            
            case LambdaExpr lambda -> checkLambdaExpr(lambda);

            case ScopeExpr scope -> {
                var bodyType = checkBlock(scope.body());
                var normalizedBody = bodyType != null
                    ? TypeNormalizer.ofAliases(aliasEnv).unwrapToCarrier(bodyType)
                    : null;
                if (normalizedBody instanceof GenericTypeExpr g && g.name().equals("Result")
                    && g.typeArgs().size() >= 2 && getTypeName(g.typeArgs().get(1)).equals("ScopeError")) {
                    yield bodyType;
                }
                yield new GenericTypeExpr("Result",
                    List.of(bodyType != null ? bodyType : new UnitTypeExpr(scope.span()),
                        new SimpleTypeExpr("ScopeError", scope.span())),
                    scope.span());
            }

            case ForkExpr fork -> {
                var savedReturn = currentReturnType;
                var savedTaskReturns = currentTaskReturnTypes;
                var forkReturns = new ArrayList<TypeExpr>();
                currentReturnType = null;
                currentTaskReturnTypes = forkReturns;
                TypeExpr bodyType;
                try {
                    bodyType = checkBlock(fork.body());
                } finally {
                    currentReturnType = savedReturn;
                    currentTaskReturnTypes = savedTaskReturns;
                }
                TypeExpr payloadType = bodyType;
                if ((payloadType == null || (getTypeName(payloadType).equals("Unit") && fork.body().tailExpr() == null))
                    && !forkReturns.isEmpty()) {
                    payloadType = forkReturns.get(0);
                }
                yield new GenericTypeExpr("Task",
                    List.of(payloadType != null ? payloadType : new UnitTypeExpr(fork.span())),
                    fork.span());
            }

            case ConsumeExpr consume -> checkExpr(consume.target());

            case TupleExpr tuple -> {
                List<TypeExpr> elemTypes = new ArrayList<>();
                for (var elem : tuple.elements()) {
                    var t = checkExpr(elem);
                    elemTypes.add(t != null ? t : new SimpleTypeExpr("_", elem.span()));
                }
                yield new TupleTypeExpr(elemTypes, tuple.span());
            }
        };
    }
    
    private TypeExpr checkForExpr(ForExpr forExpr) {
        var iterableType = checkExpr(forExpr.iterable());
        var normalizedIterable = iterableType != null
            ? TypeNormalizer.ofAliases(aliasEnv).unwrapToCarrier(iterableType)
            : null;
        
        TypeExpr elementType = null;
        if (normalizedIterable instanceof GenericTypeExpr generic && generic.name().equals("List")) {
            if (!generic.typeArgs().isEmpty()) {
                elementType = generic.typeArgs().get(0);
            }
        } else if (iterableType != null) {
            diagnostics.add(Diagnostic.error(
                "YAME-TYPE-022",
                "for loop requires List type, got: " + iterableType,
                forExpr.iterable().span()
            ));
        }
        
        // Collect outer var names before entering for body scope
        var outerVars = collectOuterMutableVars();
        
        pushScope();
        
        addLocal(forExpr.varName(), elementType, false);
        
        // Check for outer var capture and ? propagation in body
        checkForBodyRestrictions(forExpr.body(), outerVars, forExpr.span());
        
        var bodyType = checkBlock(forExpr.body());
        
        popScope();
        
        if (forExpr.hasYield()) {
            if (bodyType != null) {
                return new GenericTypeExpr("List", List.of(bodyType), forExpr.span());
            }
            return new GenericTypeExpr("List", List.of(), forExpr.span());
        } else {
            if (bodyType != null && !getTypeName(bodyType).equals("Unit")) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-018",
                    "for without yield must have Unit body type",
                    forExpr.body().span(),
                    new ExpectedActual("Unit"),
                    new ExpectedActual(bodyType.toString())
                ));
            }
            return new UnitTypeExpr(forExpr.span());
        }
    }
    
    private Set<String> collectOuterMutableVars() {
        var result = new HashSet<String>();
        for (var mutSet : mutableVars) {
            result.addAll(mutSet);
        }
        return result;
    }
    
    private void checkForBodyRestrictions(BlockExpr body, Set<String> outerVars, SourceSpan forSpan) {
        // Check for outer var capture (assignment to outer var)
        checkForOuterVarCapture(body, outerVars);
        
        // Check for ? propagation in for body
        checkForPropagate(body, forSpan);
    }
    
    private void checkForOuterVarCapture(BlockExpr body, Set<String> outerVars) {
        for (var stmt : body.statements()) {
            if (stmt instanceof AssignStmt assign) {
                if (outerVars.contains(assign.name())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-CAPTURE-001",
                        "Cannot capture and modify outer 'var' '" + assign.name() + "' inside for body. For bodies may only capture read-only 'val' bindings.",
                        assign.span()
                    ));
                }
            }
            checkStmtForOuterVarCapture(stmt, outerVars);
        }
        if (body.tailExpr() != null) {
            checkExprForOuterVarCapture(body.tailExpr(), outerVars);
        }
    }
    
    private void checkStmtForOuterVarCapture(Statement stmt, Set<String> outerVars) {
        switch (stmt) {
            case ExprStmt exprStmt -> checkExprForOuterVarCapture(exprStmt.expr(), outerVars);
            case ValStmt val -> checkExprForOuterVarCapture(val.initializer(), outerVars);
            case VarStmt var -> checkExprForOuterVarCapture(var.initializer(), outerVars);
            case AssignStmt assign -> checkExprForOuterVarCapture(assign.value(), outerVars);
            case LetStmt let -> checkExprForOuterVarCapture(let.initializer(), outerVars);
            case ReturnStmt ret -> { if (ret.value() != null) checkExprForOuterVarCapture(ret.value(), outerVars); }
            case TupleDestructureStmt td -> checkExprForOuterVarCapture(td.initializer(), outerVars);
            case InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
        }
    }
    
    private void checkExprForOuterVarCapture(Expr expr, Set<String> outerVars) {
        switch (expr) {
            case BlockExpr block -> checkForOuterVarCapture(block, outerVars);
            case IfExpr ifExpr -> {
                checkExprForOuterVarCapture(ifExpr.condition(), outerVars);
                checkForOuterVarCapture(ifExpr.thenBranch(), outerVars);
                if (ifExpr.elseBranch() != null) {
                    checkExprForOuterVarCapture(ifExpr.elseBranch(), outerVars);
                }
            }
            case MatchExpr matchExpr -> {
                checkExprForOuterVarCapture(matchExpr.scrutinee(), outerVars);
                for (var arm : matchExpr.arms()) {
                    checkExprForOuterVarCapture(arm.body(), outerVars);
                }
            }
            case WhileExpr whileExpr -> {
                checkExprForOuterVarCapture(whileExpr.condition(), outerVars);
                checkForOuterVarCapture(whileExpr.body(), outerVars);
            }
            case ForExpr forExpr -> {
                checkExprForOuterVarCapture(forExpr.iterable(), outerVars);
                checkForOuterVarCapture(forExpr.body(), outerVars);
            }
            case LambdaExpr lambda -> checkForOuterVarCapture(lambda.body(), outerVars);
            case ScopeExpr scope -> checkForOuterVarCapture(scope.body(), outerVars);
            case ForkExpr fork -> checkForOuterVarCapture(fork.body(), outerVars);
            case BinaryExpr binary -> {
                checkExprForOuterVarCapture(binary.left(), outerVars);
                checkExprForOuterVarCapture(binary.right(), outerVars);
            }
            case UnaryExpr unary -> checkExprForOuterVarCapture(unary.operand(), outerVars);
            case CallExpr call -> {
                checkExprForOuterVarCapture(call.callee(), outerVars);
                for (var arg : call.args()) {
                    checkExprForOuterVarCapture(arg, outerVars);
                }
            }
            case PropagateExpr prop -> checkExprForOuterVarCapture(prop.inner(), outerVars);
            case ParenExpr paren -> checkExprForOuterVarCapture(paren.inner(), outerVars);
            case ConsumeExpr consume -> checkExprForOuterVarCapture(consume.target(), outerVars);
            case FieldAccessExpr access -> checkExprForOuterVarCapture(access.object(), outerVars);
            case ConstructorExpr ctor -> {
                for (var field : ctor.fields()) {
                    checkExprForOuterVarCapture(field.value(), outerVars);
                }
            }
            case TupleExpr tuple -> {
                for (var elem : tuple.elements()) {
                    checkExprForOuterVarCapture(elem, outerVars);
                }
            }
            case LiteralExpr _, IdentExpr _, HoleExpr _ -> {}
        }
    }
    
    private void checkForPropagate(BlockExpr body, SourceSpan forSpan) {
        for (var stmt : body.statements()) {
            checkStmtForPropagate(stmt, forSpan);
        }
        if (body.tailExpr() != null) {
            checkExprForPropagate(body.tailExpr(), forSpan);
        }
    }
    
    private void checkStmtForPropagate(Statement stmt, SourceSpan forSpan) {
        switch (stmt) {
            case ExprStmt exprStmt -> checkExprForPropagate(exprStmt.expr(), forSpan);
            case ValStmt val -> checkExprForPropagate(val.initializer(), forSpan);
            case VarStmt var -> checkExprForPropagate(var.initializer(), forSpan);
            case AssignStmt assign -> checkExprForPropagate(assign.value(), forSpan);
            case LetStmt let -> checkExprForPropagate(let.initializer(), forSpan);
            case ReturnStmt ret -> {
                diagnostics.add(Diagnostic.error(
                    "YAME-PROP-002",
                    "return statement is not allowed inside for body. For bodies are callback boundaries.",
                    ret.span()
                ));
                if (ret.value() != null) checkExprForPropagate(ret.value(), forSpan);
            }
            case TupleDestructureStmt td -> checkExprForPropagate(td.initializer(), forSpan);
            case InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
        }
    }
    
    private void checkExprForPropagate(Expr expr, SourceSpan forSpan) {
        switch (expr) {
            case PropagateExpr prop -> {
                diagnostics.add(Diagnostic.error(
                    "YAME-PROP-002",
                    "? operator is not allowed inside for body. Use explicit match or move the propagation outside the for loop.",
                    prop.span()
                ));
                checkExprForPropagate(prop.inner(), forSpan);
            }
            case LambdaExpr _ -> {} // Lambda is a separate propagation boundary, don't recurse
            case BlockExpr block -> checkForPropagate(block, forSpan);
            case IfExpr ifExpr -> {
                checkExprForPropagate(ifExpr.condition(), forSpan);
                checkForPropagate(ifExpr.thenBranch(), forSpan);
                if (ifExpr.elseBranch() != null) {
                    checkExprForPropagate(ifExpr.elseBranch(), forSpan);
                }
            }
            case MatchExpr matchExpr -> {
                checkExprForPropagate(matchExpr.scrutinee(), forSpan);
                for (var arm : matchExpr.arms()) {
                    checkExprForPropagate(arm.body(), forSpan);
                }
            }
            case WhileExpr whileExpr -> {
                checkExprForPropagate(whileExpr.condition(), forSpan);
                checkForPropagate(whileExpr.body(), forSpan);
            }
            case BinaryExpr binary -> {
                checkExprForPropagate(binary.left(), forSpan);
                checkExprForPropagate(binary.right(), forSpan);
            }
            case UnaryExpr unary -> checkExprForPropagate(unary.operand(), forSpan);
            case CallExpr call -> {
                checkExprForPropagate(call.callee(), forSpan);
                for (var arg : call.args()) {
                    checkExprForPropagate(arg, forSpan);
                }
            }
            case ParenExpr paren -> checkExprForPropagate(paren.inner(), forSpan);
            case ConsumeExpr consume -> checkExprForPropagate(consume.target(), forSpan);
            case FieldAccessExpr access -> checkExprForPropagate(access.object(), forSpan);
            case ConstructorExpr ctor -> {
                for (var field : ctor.fields()) {
                    checkExprForPropagate(field.value(), forSpan);
                }
            }
            case TupleExpr tuple -> {
                for (var elem : tuple.elements()) {
                    checkExprForPropagate(elem, forSpan);
                }
            }
            case ScopeExpr scope -> checkForPropagate(scope.body(), forSpan);
            case ForkExpr _ -> {} // Fork executes in child task boundary
            case ForExpr nested -> {
                checkExprForPropagate(nested.iterable(), forSpan);
                checkForPropagate(nested.body(), forSpan);
            }
            case LiteralExpr _, IdentExpr _, HoleExpr _ -> {}
        }
    }
    
    private TypeExpr checkWhileExpr(WhileExpr whileExpr) {
        var condType = checkExpr(whileExpr.condition());
        if (condType != null && !getTypeName(condType).equals("Bool")) {
            diagnostics.add(Diagnostic.error(
                "YAME-TYPE-010",
                "While condition must be Bool",
                whileExpr.condition().span()
            ));
        }
        
        var bodyType = checkBlock(whileExpr.body());
        if (bodyType != null && !getTypeName(bodyType).equals("Unit")) {
            diagnostics.add(Diagnostic.error(
                "YAME-TYPE-019",
                "while body must have Unit type",
                whileExpr.body().span(),
                new ExpectedActual("Unit"),
                new ExpectedActual(bodyType.toString())
            ));
        }
        
        return new UnitTypeExpr(whileExpr.span());
    }
    
    private TypeExpr checkLambdaExpr(LambdaExpr lambda) {
        pushScope();
        var savedReturn = currentReturnType;
        var savedTaskReturns = currentTaskReturnTypes;
        var lambdaReturns = new ArrayList<TypeExpr>();
        currentReturnType = null;
        currentTaskReturnTypes = lambdaReturns;

        for (var param : lambda.params()) {
            checkTypeExists(param.type());
            addLocal(param.name(), param.type(), false);
        }

        TypeExpr bodyType;
        try {
            bodyType = checkBlock(lambda.body());
        } finally {
            currentReturnType = savedReturn;
            currentTaskReturnTypes = savedTaskReturns;
        }

        popScope();

        if (!lambdaReturns.isEmpty()) {
            boolean hasBodyValue = bodyType != null
                && (lambda.body().tailExpr() != null || !getTypeName(bodyType).equals("Unit"));
            TypeExpr expected = hasBodyValue ? bodyType : lambdaReturns.get(0);
            for (TypeExpr rt : lambdaReturns) {
                if (expected != null && rt != null && !isAssignable(expected, rt) && !isAssignable(rt, expected)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-001",
                        "Return type mismatch in lambda",
                        lambda.span(),
                        new ExpectedActual(expected.toString()),
                        new ExpectedActual(rt.toString())
                    ));
                }
            }
            return expected;
        }
        return bodyType;
    }
    
    private TypeExpr checkBinaryExpr(BinaryExpr binary) {
        var leftType = checkExpr(binary.left());
        var rightType = checkExpr(binary.right());
        
        return switch (binary.op()) {
            case ADD -> {
                if (leftType != null && rightType != null) {
                    var leftName = getTypeName(leftType);
                    var rightName = getTypeName(rightType);
                    if (!leftName.equals(rightName)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-005",
                            "Binary operation requires same types",
                            binary.span(),
                            new ExpectedActual(leftName),
                            new ExpectedActual(rightName)
                        ));
                    }
                    if (!leftName.equals("Int") && !leftName.equals("Long")
                        && !leftName.equals("Float") && !leftName.equals("Double")
                        && !leftName.equals("String")) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-006",
                            "Addition requires Int, Long, Float, Double, or String",
                            binary.span()
                        ));
                    }
                }
                yield leftType;
            }

            case SUB, MUL, DIV, MOD -> {
                if (leftType != null && rightType != null) {
                    var leftName = getTypeName(leftType);
                    var rightName = getTypeName(rightType);
                    
                    if (!leftName.equals(rightName)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-005",
                            "Binary operation requires same types",
                            binary.span(),
                            new ExpectedActual(leftName),
                            new ExpectedActual(rightName)
                        ));
                    }
                    
                    if (!leftName.equals("Int") && !leftName.equals("Long")
                        && !leftName.equals("Float") && !leftName.equals("Double")) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-006",
                            "Arithmetic operation requires Int, Long, Float, or Double",
                            binary.span()
                        ));
                    }
                }
                yield leftType;
            }
            
            case EQ, NE -> {
                if (leftType != null && rightType != null
                    && !isAssignable(leftType, rightType) && !isAssignable(rightType, leftType)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-005",
                        "Comparison requires same types",
                        binary.span(),
                        new ExpectedActual(leftType.toString()),
                        new ExpectedActual(rightType.toString())
                    ));
                }
                yield new SimpleTypeExpr("Bool", binary.span());
            }

            case LT, LE, GT, GE -> {
                if (leftType != null && rightType != null) {
                    var leftName = getTypeName(leftType);
                    var rightName = getTypeName(rightType);
                    if (!leftName.equals(rightName) && !leftName.equals("_") && !rightName.equals("_")) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-005",
                            "Comparison requires same types",
                            binary.span(),
                            new ExpectedActual(leftName),
                            new ExpectedActual(rightName)
                        ));
                    }
                    if (!leftName.equals("Int") && !leftName.equals("Long")
                        && !leftName.equals("Float") && !leftName.equals("Double")
                        && !leftName.equals("_")) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-006",
                            "Ordering comparison requires Int, Long, Float, or Double",
                            binary.span()
                        ));
                    }
                }
                yield new SimpleTypeExpr("Bool", binary.span());
            }
            
            case AND, OR -> {
                if (leftType != null && !getTypeName(leftType).equals("Bool")) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-007",
                        "Logical operation requires Bool",
                        binary.left().span()
                    ));
                }
                if (rightType != null && !getTypeName(rightType).equals("Bool")) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-007",
                        "Logical operation requires Bool",
                        binary.right().span()
                    ));
                }
                yield new SimpleTypeExpr("Bool", binary.span());
            }
        };
    }
    
    private TypeExpr checkUnaryExpr(UnaryExpr unary) {
        var operandType = checkExpr(unary.operand());
        
        return switch (unary.op()) {
            case NEG -> {
                if (operandType != null) {
                    var name = getTypeName(operandType);
                    if (!name.equals("Int") && !name.equals("Long")
                        && !name.equals("Float") && !name.equals("Double")) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-008",
                            "Negation requires Int, Long, Float, or Double",
                            unary.span()
                        ));
                    }
                }
                yield operandType;
            }
            case NOT -> {
                if (operandType != null && !getTypeName(operandType).equals("Bool")) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-009",
                        "Logical not requires Bool",
                        unary.span()
                    ));
                }
                yield new SimpleTypeExpr("Bool", unary.span());
            }
        };
    }
    
    private TypeExpr checkIfExpr(IfExpr ifExpr) {
        var savedExpected = currentExpectedType;
        var condType = checkExprWithExpected(ifExpr.condition(), new SimpleTypeExpr("Bool", ifExpr.condition().span()));
        var normalizedCond = condType != null
            ? currentNormalizer().unwrapToCarrier(condType)
            : null;
        if (normalizedCond instanceof GenericTypeExpr g && typeTargets.get(g) == null
            && g.name().equals("Validated") && !g.typeArgs().isEmpty()) {
            condType = g.typeArgs().get(0);
        }
        if (condType != null && !getTypeName(condType).equals("Bool")) {
            diagnostics.add(Diagnostic.error(
                "YAME-TYPE-010",
                "If condition must be Bool",
                ifExpr.condition().span()
            ));
        }
        
        currentExpectedType = savedExpected;
        var thenType = checkBlock(ifExpr.thenBranch());
        
        TypeExpr elseType = null;
        if (ifExpr.elseBranch() != null) {
            currentExpectedType = savedExpected;
            elseType = checkExpr(ifExpr.elseBranch());
            
            if (thenType != null && elseType != null && !isAssignable(thenType, elseType)) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-011",
                    "If branches must have same type",
                    ifExpr.span(),
                    new ExpectedActual(thenType.toString()),
                    new ExpectedActual(elseType.toString())
                ));
            }
            return thenType != null ? thenType : elseType;
        } else {
            if (thenType != null && !getTypeName(thenType).equals("Unit")) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-021",
                    "If without else must have Unit then-branch type, or add an else branch",
                    ifExpr.thenBranch().span(),
                    new ExpectedActual("Unit"),
                    new ExpectedActual(thenType.toString())
                ));
            }
            return new UnitTypeExpr(ifExpr.span());
        }
    }
    
    private TypeExpr checkMatchExpr(MatchExpr matchExpr) {
        var savedExpected = currentExpectedType;
        var scrutineeType = checkExprWithExpected(matchExpr.scrutinee(), null);
        
        // Check exhaustiveness for enum types
        if (scrutineeType != null) {
            TypeExpr scrutineeCarrier = currentNormalizer().unwrapToCarrier(scrutineeType);
            TopLevelDecl resolvedDecl = resolveTypeTargetForCompare(scrutineeCarrier);
            var typeName = getTypeName(scrutineeType);
            TypeInfo typeInfo;
            if (resolvedDecl instanceof EnumDecl resolvedEnum) {
                var variants = resolvedEnum.variants().stream()
                    .map(v -> new VariantInfo(v.name(), v.fields().stream()
                        .map(f -> new FieldInfo(f.name(), f.type()))
                        .toList()))
                    .toList();
                typeInfo = new TypeInfo(TypeInfo.Kind.ENUM, variants);
            } else if (resolvedDecl != null) {
                typeInfo = null;
            } else {
                typeInfo = builtinTypeEnv.containsKey(typeName)
                    ? builtinTypeEnv.get(typeName)
                    : typeEnv.get(typeName);
            }

            if (typeInfo != null && typeInfo.kind() == TypeInfo.Kind.ENUM) {
                checkMatchExhaustiveness(matchExpr, typeInfo, typeName);
            }
        }
        
        TypeExpr resultType = null;
        for (var arm : matchExpr.arms()) {
            pushScope();
            bindPatternVars(arm.pattern(), scrutineeType);
            currentExpectedType = savedExpected;
            var armType = checkExpr(arm.body());
            popScope();
            
            if (resultType == null) {
                resultType = armType;
            } else if (armType != null && !isAssignable(resultType, armType)) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-012",
                    "Match arms must have same type",
                    arm.span(),
                    new ExpectedActual(resultType.toString()),
                    new ExpectedActual(armType.toString())
                ));
            }
        }
        
        return resultType;
    }
    
    /**
     * ENUM-02: Exhaustiveness checking with stable JSON diagnostics naming each missing variant.
     * This is critical for the AI fix loop - the diagnostic must clearly identify
     * which variants are missing so the AI can add the appropriate match arms.
     */
    private void checkMatchExhaustiveness(MatchExpr matchExpr, TypeInfo typeInfo, String typeName) {
        var variants = typeInfo.variants();
        var coveredVariants = new HashSet<String>();
        boolean hasWildcard = false;
        
        for (var arm : matchExpr.arms()) {
            switch (arm.pattern()) {
                case WildcardPattern _ -> hasWildcard = true;
                case ConstructorPattern ctor -> {
                    var path = ctor.typePath();
                    var shortName = path.contains(".") ? path.substring(path.lastIndexOf('.') + 1) : path;
                    coveredVariants.add(shortName);
                }
                case BindingPattern _ -> hasWildcard = true;
                default -> {}
            }
        }
        
        if (!hasWildcard) {
            var variantNames = variants.stream().map(VariantInfo::name).toList();
            var missing = variantNames.stream()
                .filter(v -> !coveredVariants.contains(v))
                .toList();
            
            if (!missing.isEmpty()) {
                // Use specialized exhaustiveness error with structured missing variant info
                diagnostics.add(Diagnostic.exhaustivenessError(
                    "YAME-MATCH-001",
                    "Non-exhaustive match on " + typeName + ". Missing variants: " + String.join(", ", missing),
                    matchExpr.span(),
                    typeName,
                    missing
                ));
            }
        }
    }
    
    private TypeExpr checkPropagateExpr(PropagateExpr prop) {
        var innerType = checkExpr(prop.inner());
        var normalizer = TypeNormalizer.ofAliases(aliasEnv);
        var normalizedInner = innerType != null ? normalizer.unwrapToCarrier(innerType) : null;
        var normalizedReturn = currentReturnType != null ? normalizer.unwrapToCarrier(currentReturnType) : null;

        if (normalizedInner != null) {
            var typeName = getTypeName(normalizedInner);
            if (typeName.equals("Option")) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-020",
                    "? operator is not supported on Option in v0.3. Use match or convert to Result explicitly.",
                    prop.span()
                ));
            } else if (!typeName.equals("Result")) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-013",
                    "? operator requires Result type",
                    prop.span()
                ));
            }

            if (normalizedInner instanceof GenericTypeExpr generic &&
                normalizedReturn instanceof GenericTypeExpr returnGeneric) {

                if (generic.name().equals("Result") && returnGeneric.name().equals("Result")) {
                    if (generic.typeArgs().size() >= 2 && returnGeneric.typeArgs().size() >= 2) {
                        var innerErr = generic.typeArgs().get(1);
                        var returnErr = returnGeneric.typeArgs().get(1);

                        if (!isAssignable(returnErr, innerErr)) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-PROP-001",
                                "Cannot propagate error: different error types require explicit match",
                                prop.span(),
                                new ExpectedActual(returnErr.toString()),
                                new ExpectedActual(innerErr.toString())
                            ));
                        }
                    }
                }
            }
        }

        if (normalizedInner instanceof GenericTypeExpr generic && !generic.typeArgs().isEmpty()) {
            return generic.typeArgs().get(0);
        }

        return null;
    }
    
    private void bindPatternVars(Pattern pattern, TypeExpr scrutineeType) {
        switch (pattern) {
            case WildcardPattern _ -> {}
            case LiteralPattern _ -> {}
            case BindingPattern binding -> addLocal(binding.name(), scrutineeType);
            case ConstructorPattern ctor -> {
                var normalizer = currentNormalizer();
                var carrier = scrutineeType != null ? normalizer.unwrapToCarrier(scrutineeType) : null;
                var path = ctor.typePath();
                int lastDot = path.lastIndexOf('.');
                var shortName = lastDot >= 0 ? path.substring(lastDot + 1) : path;
                var qualifier = lastDot >= 0 ? path.substring(0, lastDot) : null;
                var typeName = carrier != null ? getTypeName(carrier) : "";
                List<TypeExpr> typeArgs = carrier instanceof GenericTypeExpr gen ? gen.typeArgs() : List.of();
                List<FieldInfo> resolvedFields = new ArrayList<>();
                boolean builtinScrutinee = carrier != null
                    && typeTargets.get(carrier) == null
                    && !typeName.isEmpty()
                    && builtinTypeEnv.containsKey(typeName);

                // 1. User-defined EnumDecl with generic type-parameter substitution
                EnumDecl enumDecl = carrier != null && typeTargets.get(carrier) instanceof EnumDecl targetEnum
                    ? targetEnum
                    : (!builtinScrutinee && !typeName.isEmpty() ? enumEnv.get(typeName) : null);
                if (enumDecl == null && !builtinScrutinee && qualifier != null) {
                    var resolvedQual = getTypeName(new SimpleTypeExpr(qualifier, ctor.span()));
                    enumDecl = enumEnv.get(resolvedQual);
                }
                if (enumDecl == null && carrier == null) {
                    outerEnumSearch:
                    for (var ed : enumEnv.values()) {
                        for (var v : ed.variants()) {
                            if (v.name().equals(shortName)) {
                                enumDecl = ed;
                                break outerEnumSearch;
                            }
                        }
                    }
                }
                boolean matchedEnum = false;
                if (enumDecl != null) {
                    Map<String, TypeExpr> subst = new LinkedHashMap<>();
                    for (int j = 0; j < Math.min(enumDecl.typeParams().size(), typeArgs.size()); j++) {
                        subst.put(enumDecl.typeParams().get(j), typeArgs.get(j));
                    }
                    for (var variant : enumDecl.variants()) {
                        if (variant.name().equals(shortName)) {
                            matchedEnum = true;
                            patternTargets.put(ctor, enumDecl);
                            for (var f : variant.fields()) {
                                TypeExpr ft = normalizer.resolve(TypeNormalizer.substituteTypeParams(f.type(), subst));
                                resolvedFields.add(new FieldInfo(f.name(), ft));
                            }
                            break;
                        }
                    }
                }

                // 2. User-defined RecordDecl
                boolean matchedRecord = false;
                if (!matchedEnum && resolvedFields.isEmpty() && !builtinScrutinee) {
                    RecordDecl rec = carrier != null && typeTargets.get(carrier) instanceof RecordDecl targetRec
                        ? targetRec
                        : (!typeName.isEmpty() ? recordEnv.get(typeName) : recordEnv.get(path));
                    if (rec == null && qualifier == null) {
                        rec = recordEnv.get(shortName);
                        if (rec == null) {
                            rec = recordEnv.get(getTypeName(new SimpleTypeExpr(shortName, ctor.span())));
                        }
                    }
                    if (rec != null) {
                        matchedRecord = true;
                        patternTargets.put(ctor, rec);
                        for (var p : rec.params()) {
                            resolvedFields.add(new FieldInfo(p.name(), normalizer.resolve(p.type())));
                        }
                    }
                }

                // 3. User-defined DataDecl
                if (!matchedEnum && !matchedRecord && resolvedFields.isEmpty() && !builtinScrutinee) {
                    DataDecl data = carrier != null && typeTargets.get(carrier) instanceof DataDecl targetData
                        ? targetData
                        : (!typeName.isEmpty() ? dataEnv.get(typeName) : dataEnv.get(path));
                    if (data == null && qualifier == null) {
                        data = dataEnv.get(shortName);
                        if (data == null) {
                            data = dataEnv.get(getTypeName(new SimpleTypeExpr(shortName, ctor.span())));
                        }
                    }
                    if (data != null) {
                        patternTargets.put(ctor, data);
                        for (var f : data.fields()) {
                            resolvedFields.add(new FieldInfo(f.name(), normalizer.resolve(f.type())));
                        }
                    }
                }

                // 4. Built-in generic enums & wrappers (Option<T>, Result<T, E>, Validated<T>, Untrusted<T>)
                if (resolvedFields.isEmpty() && carrier instanceof GenericTypeExpr gen && typeTargets.get(gen) == null) {
                    if (gen.name().equals("Option") && shortName.equals("Some") && !gen.typeArgs().isEmpty()) {
                        Map<String, TypeExpr> subst = Map.of("T", gen.typeArgs().get(0));
                        resolvedFields.add(new FieldInfo("value",
                            normalizer.resolve(TypeNormalizer.substituteTypeParams(new SimpleTypeExpr("T", gen.span()), subst))));
                    } else if (gen.name().equals("Result")) {
                        if (shortName.equals("Ok") && gen.typeArgs().size() >= 1) {
                            Map<String, TypeExpr> subst = Map.of("T", gen.typeArgs().get(0));
                            resolvedFields.add(new FieldInfo("value",
                                normalizer.resolve(TypeNormalizer.substituteTypeParams(new SimpleTypeExpr("T", gen.span()), subst))));
                        } else if (shortName.equals("Err") && gen.typeArgs().size() >= 2) {
                            Map<String, TypeExpr> subst = Map.of("E", gen.typeArgs().get(1));
                            resolvedFields.add(new FieldInfo("error",
                                normalizer.resolve(TypeNormalizer.substituteTypeParams(new SimpleTypeExpr("E", gen.span()), subst))));
                        }
                    } else if (gen.name().equals("Validated") && shortName.equals("Validated") && !gen.typeArgs().isEmpty()) {
                        resolvedFields.add(new FieldInfo("value", normalizer.resolve(gen.typeArgs().get(0))));
                    } else if (gen.name().equals("Untrusted") && shortName.equals("Untrusted") && !gen.typeArgs().isEmpty()) {
                        resolvedFields.add(new FieldInfo("raw", normalizer.resolve(gen.typeArgs().get(0))));
                    }
                }

                // 5. Built-in non-generic enums/data registered in typeEnv (e.g., RangeError, IndexError, ValidationError)
                String builtinLookupName = !typeName.isEmpty() ? typeName : shortName;
                if (resolvedFields.isEmpty() && !builtinLookupName.isEmpty()) {
                    var typeInfo = builtinScrutinee && builtinTypeEnv.containsKey(builtinLookupName)
                        ? builtinTypeEnv.get(builtinLookupName)
                        : typeEnv.get(builtinLookupName);
                    if (typeInfo != null && typeInfo.kind() == TypeInfo.Kind.ENUM) {
                        for (var variant : typeInfo.variants()) {
                            if (variant.name().equals(shortName)) {
                                for (var fi : variant.fields()) {
                                    resolvedFields.add(new FieldInfo(fi.name(), normalizer.resolve(fi.type())));
                                }
                                break;
                            }
                        }
                    } else if (typeInfo != null && typeInfo.kind() == TypeInfo.Kind.DATA && shortName.equals(builtinLookupName)) {
                        for (var fi : typeInfo.fields()) {
                            resolvedFields.add(new FieldInfo(fi.name(), normalizer.resolve(fi.type())));
                        }
                    }
                }

                Map<String, TypeExpr> fieldByName = new LinkedHashMap<>();
                for (var fi : resolvedFields) {
                    fieldByName.put(fi.name(), fi.type());
                }

                for (int i = 0; i < ctor.fields().size(); i++) {
                    var field = ctor.fields().get(i);
                    TypeExpr fieldType = null;
                    if (field.name() != null && fieldByName.containsKey(field.name())) {
                        fieldType = fieldByName.get(field.name());
                    } else if (i < resolvedFields.size()) {
                        fieldType = resolvedFields.get(i).type();
                    }
                    if (field.pattern() != null) {
                        bindPatternVars(field.pattern(), fieldType);
                    } else if (field.name() != null) {
                        addLocal(field.name(), fieldType);
                    }
                }
            }
        }
    }

    private TypeExpr checkEnumVariantCall(String enumName, String variantLabel, VariantInfo variant, CallExpr call) {
        var fields = variant.fields();
        EnumDecl enumDecl = enumEnv.get(enumName);
        if (enumDecl != null) {
            callConstructorTargets.put(call, enumDecl);
        }
        Set<String> typeParamSet = enumDecl != null && enumDecl.isGeneric()
            ? new LinkedHashSet<>(enumDecl.typeParams())
            : Set.of();
        Map<String, TypeExpr> inferredTypeParams = new LinkedHashMap<>();

        if (call.args().size() != fields.size()) {
            diagnostics.add(Diagnostic.error(
                "YAME-TYPE-014",
                variantLabel + " requires " + fields.size() + " arguments",
                call.span()
            ));
            for (var arg : call.args()) {
                checkExpr(arg);
            }
        } else {
            for (int i = 0; i < call.args().size(); i++) {
                var rawFieldType = fields.get(i).type();
                var substitutedExpected = !inferredTypeParams.isEmpty()
                    ? TypeNormalizer.substituteTypeParams(rawFieldType, inferredTypeParams)
                    : rawFieldType;
                var expectedForHint = typeParamSet.isEmpty()
                    ? substitutedExpected
                    : replaceUnboundTypeParamsWithWildcard(substitutedExpected, typeParamSet, inferredTypeParams);
                var argType = checkExprWithExpected(call.args().get(i), expectedForHint);
                if (argType != null && rawFieldType != null && !typeParamSet.isEmpty()) {
                    inferTypeParamBindings(rawFieldType, argType, typeParamSet, inferredTypeParams);
                    substitutedExpected = TypeNormalizer.substituteTypeParams(rawFieldType, inferredTypeParams);
                    expectedForHint = replaceUnboundTypeParamsWithWildcard(substitutedExpected, typeParamSet, inferredTypeParams);
                }
                if (argType != null && expectedForHint != null && !isAssignable(expectedForHint, argType)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-002",
                        "Type mismatch in field '" + fields.get(i).name() + "' of " + variantLabel,
                        call.args().get(i).span(),
                        new ExpectedActual(expectedForHint.toString()),
                        new ExpectedActual(argType.toString())
                    ));
                }
            }
        }
        if (enumDecl != null && enumDecl.isGeneric()) {
            List<TypeExpr> typeArgs = new ArrayList<>(enumDecl.typeParams().size());
            for (String tp : enumDecl.typeParams()) {
                typeArgs.add(inferredTypeParams.getOrDefault(tp, new SimpleTypeExpr("_", call.span())));
            }
            GenericTypeExpr retType = new GenericTypeExpr(enumName, typeArgs, call.span());
            typeTargets.put(retType, enumDecl);
            return retType;
        }
        SimpleTypeExpr retType = new SimpleTypeExpr(enumName, call.span());
        if (enumDecl != null) {
            typeTargets.put(retType, enumDecl);
        }
        return retType;
    }

    private TypeExpr replaceUnboundTypeParamsWithWildcard(
        TypeExpr type,
        Set<String> typeParamSet,
        Map<String, TypeExpr> bound
    ) {
        if (type == null || typeParamSet.isEmpty()) return type;
        Map<String, TypeExpr> subst = new LinkedHashMap<>();
        for (String tp : typeParamSet) {
            if (!bound.containsKey(tp)) {
                subst.put(tp, new SimpleTypeExpr("_", type.span()));
            }
        }
        return subst.isEmpty() ? type : TypeNormalizer.substituteTypeParams(type, subst);
    }

    private void inferTypeParamBindings(
        TypeExpr formal,
        TypeExpr actual,
        Set<String> typeParamSet,
        Map<String, TypeExpr> bindings
    ) {
        if (formal == null || actual == null) return;
        var normalizer = TypeNormalizer.ofAliases(aliasEnv);
        TypeExpr normFormal = normalizer.unwrapToCarrier(formal);
        TypeExpr normActual = normalizer.unwrapToCarrier(actual);
        if (normFormal == null || normActual == null) return;
        if (normFormal instanceof SimpleTypeExpr sf && typeParamSet.contains(sf.name())) {
            bindings.putIfAbsent(sf.name(), actual);
        } else if (normFormal instanceof GenericTypeExpr gf && normActual instanceof GenericTypeExpr ga
            && gf.name().equals(ga.name())) {
            for (int i = 0; i < Math.min(gf.typeArgs().size(), ga.typeArgs().size()); i++) {
                inferTypeParamBindings(gf.typeArgs().get(i), ga.typeArgs().get(i), typeParamSet, bindings);
            }
        } else if (normFormal instanceof TupleTypeExpr tf && normActual instanceof TupleTypeExpr ta) {
            for (int i = 0; i < Math.min(tf.elements().size(), ta.elements().size()); i++) {
                inferTypeParamBindings(tf.elements().get(i), ta.elements().get(i), typeParamSet, bindings);
            }
        }
    }
    
    private void checkTypeExists(TypeExpr type) {
        checkTypeExists(type, Set.of());
    }

    private void checkTypeExists(TypeExpr type, Set<String> inScopeTypeParams) {
        if (type == null) return;
        switch (type) {
            case SimpleTypeExpr simple -> {
                if (!typeEnv.containsKey(simple.name()) && !inScopeTypeParams.contains(simple.name())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-004",
                        "Unknown type: " + simple.name(),
                        simple.span()
                    ));
                } else {
                    TopLevelDecl decl = resolveDeclByTypePath(simple.name());
                    if (decl != null) {
                        typeTargets.put(simple, decl);
                    } else if (!inScopeTypeParams.contains(simple.name())
                        && (simple.name().equals("Untrusted") || simple.name().equals("Validated"))) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-014",
                            simple.name() + " requires exactly 1 type argument <T>, got 0",
                            simple.span()
                        ));
                    }
                }
            }
            case GenericTypeExpr generic -> {
                TopLevelDecl decl = null;
                if (!typeEnv.containsKey(generic.name()) && !inScopeTypeParams.contains(generic.name())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-004",
                        "Unknown type: " + generic.name(),
                        generic.span()
                    ));
                } else {
                    decl = resolveDeclByTypePath(generic.name());
                    if (decl != null) {
                        typeTargets.put(generic, decl);
                    }
                }
                if (decl instanceof ProtocolDecl proto) {
                    if (generic.typeArgs().size() != 1) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-014",
                            "Protocol '" + proto.name() + "' requires exactly 1 state type argument, got " + generic.typeArgs().size(),
                            generic.span()
                        ));
                    } else if (generic.typeArgs().get(0) instanceof SimpleTypeExpr st
                        && !"_".equals(st.name())
                        && !inScopeTypeParams.contains(st.name())
                        && !protocolHasState(proto, st.name())) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-004",
                            "Unknown state '" + st.name() + "' for protocol '" + proto.name() + "'",
                            st.span() != null ? st.span() : generic.span()
                        ));
                    }
                } else if (!generic.name().equals("Budget")) {
                    if (generic.name().equals("Map") && generic.typeArgs().size() != 2) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-014",
                            "Map requires exactly 2 type arguments <K, V>, got " + generic.typeArgs().size(),
                            generic.span()
                        ));
                    } else if (decl == null && !inScopeTypeParams.contains(generic.name())
                        && (generic.name().equals("Untrusted") || generic.name().equals("Validated"))
                        && generic.typeArgs().size() != 1) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-014",
                            generic.name() + " requires exactly 1 type argument <T>, got " + generic.typeArgs().size(),
                            generic.span()
                        ));
                    }
                    for (var arg : generic.typeArgs()) {
                        checkTypeExists(arg, inScopeTypeParams);
                    }
                }
            }
            case UnitTypeExpr _ -> {}
            case CapabilityTypeExpr cap -> checkTypeExists(cap.inner(), inScopeTypeParams);
            case CaptureSetTypeExpr _ -> {}
            case RefinedTypeExpr ref -> checkTypeExists(ref.baseType(), inScopeTypeParams);
            case RangeTypeExpr range -> checkTypeExists(range.baseType(), inScopeTypeParams);
            case FunctionTypeExpr fnType -> {
                for (var p : fnType.paramTypes()) checkTypeExists(p, inScopeTypeParams);
                checkTypeExists(fnType.returnType(), inScopeTypeParams);
            }
            case TupleTypeExpr tuple -> {
                for (var elem : tuple.elements()) checkTypeExists(elem, inScopeTypeParams);
            }
        }
    }

    private TypeExpr checkMethodCallReturnType(FieldAccessExpr fa, CallExpr call) {
        String method = fa.fieldName();
        TypeExpr objType = checkExpr(fa.object());
        List<TypeExpr> argTypes = new ArrayList<>(call.args().size());
        for (var arg : call.args()) {
            argTypes.add(checkExpr(arg));
        }
        var normalizer = currentNormalizer();
        TypeExpr resolvedObjType = objType != null ? normalizer.unwrapToCarrier(objType) : null;
        String objTypeName = resolvedObjType != null ? getTypeName(resolvedObjType) : "";
        String qObjPath = extractQualifiedPath(fa.object());
        String rootIdent = qObjPath != null
            ? (qObjPath.contains(".") ? qObjPath.substring(0, qObjPath.indexOf('.')) : qObjPath)
            : null;
        String staticTarget = qObjPath != null && (rootIdent == null || lookupLocal(rootIdent) == null) ? qObjPath : "";

        if (staticTarget.equals("Arena")) {
            if (method.equals("new")) return new SimpleTypeExpr("Arena", call.span());
            if (method.equals("close")) return new UnitTypeExpr(call.span());
        }
        if (staticTarget.equals("Budget")) {
            if (method.equals("split")) {
                TypeExpr firstArgType = !argTypes.isEmpty() && argTypes.get(0) != null
                    ? normalizer.unwrapToCarrier(argTypes.get(0)) : null;
                TypeExpr bType = firstArgType != null ? firstArgType : new SimpleTypeExpr("Budget", call.span());
                return new GenericTypeExpr("Pair", List.of(bType, bType), call.span());
            }
            if (method.equals("spend")) {
                TypeExpr firstArgType = !argTypes.isEmpty() && argTypes.get(0) != null
                    ? normalizer.unwrapToCarrier(argTypes.get(0)) : null;
                return firstArgType != null ? firstArgType : new SimpleTypeExpr("Budget", call.span());
            }
            if (method.equals("mint")) {
                TypeExpr kind = !call.typeArgs().isEmpty() ? call.typeArgs().get(0) : new SimpleTypeExpr("_", call.span());
                return new GenericTypeExpr("Budget", List.of(kind), call.span());
            }
        }
        if (staticTarget.equals("Secret") && method.equals("map") && argTypes.size() >= 2) {
            TypeExpr fnType = argTypes.get(1);
            return new GenericTypeExpr("Secret",
                List.of(fnType != null ? fnType : new SimpleTypeExpr("_", call.span())),
                call.span());
        }
        if (staticTarget.equals("Secret") && method.equals("expose") && !argTypes.isEmpty()) {
            TypeExpr secType = argTypes.get(0) != null ? normalizer.unwrapToCarrier(argTypes.get(0)) : null;
            if (secType instanceof GenericTypeExpr g && !g.typeArgs().isEmpty()) {
                return g.typeArgs().get(0);
            }
        }
        if ((staticTarget.equals("Untrusted") || staticTarget.equals("Validated"))
            && resolveDeclByTypePath(staticTarget) == null) {
            if (method.equals("of")) {
                if (call.args().size() != 1) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        staticTarget + ".of requires exactly 1 argument, got " + call.args().size(),
                        call.span()
                    ));
                    return new GenericTypeExpr(staticTarget,
                        List.of(new SimpleTypeExpr("_", call.span())),
                        call.span());
                }
                TypeExpr argType = argTypes.get(0);
                return new GenericTypeExpr(staticTarget,
                    List.of(argType != null ? argType : new SimpleTypeExpr("_", call.span())),
                    call.span());
            }
            diagnostics.add(Diagnostic.error(
                "YAME-TYPE-025",
                "Unknown static method '" + method + "' on " + staticTarget,
                call.span()
            ));
            return null;
        }
        if (staticTarget.equals("List")) {
            return checkListStaticMethod(method, call, argTypes, normalizer);
        }
        if (staticTarget.equals("String")) {
            return checkStringStaticMethod(method, call, argTypes);
        }
        if (staticTarget.equals("Map")) {
            return checkMapStaticMethod(method, call, argTypes, normalizer);
        }
        if (!staticTarget.isEmpty()) {
            TopLevelDecl staticDecl = resolveDeclByTypePath(staticTarget);
            if (staticDecl instanceof TypeAliasDecl ta) {
                TypeExpr target = normalizer.unwrapToCarrier(ta.targetType());
                staticDecl = target != null ? resolveTypeTargetForCompare(target) : null;
                if (staticDecl == null && target != null) {
                    staticDecl = resolveDeclByTypePath(getTypeName(target));
                }
            }
            if (hasJsonCodecOrBoundarySchema(staticDecl) && method.equals("fromJson")) {
                checkFixedArgMethod("YAME-TYPE-002", staticTarget + ".fromJson", call, argTypes,
                    List.of(new SimpleTypeExpr("String", call.span())));
                SimpleTypeExpr okType = new SimpleTypeExpr(staticTarget, call.span());
                typeTargets.put(okType, staticDecl);
                return new GenericTypeExpr("Result",
                    List.of(okType, new SimpleTypeExpr("String", call.span())),
                    call.span());
            }
            if (staticDecl instanceof RecordDecl rec
                && rec.annotations().stream().anyMatch(a -> "boundary_schema".equals(a.name()))
                && (method.equals("decodeJson") || method.equals("decodeBinary"))) {
                SimpleTypeExpr okType = new SimpleTypeExpr(staticTarget, call.span());
                typeTargets.put(okType, rec);
                return new GenericTypeExpr("Result",
                    List.of(okType, new SimpleTypeExpr("String", call.span())),
                    call.span());
            }
            if (staticDecl instanceof RecordDecl || staticDecl instanceof EnumDecl) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-025",
                    method.equals("fromJson")
                        ? "Type '" + staticTarget + "' does not have @derive(JsonCodec) or @boundary_schema for .fromJson()"
                        : "Unknown static method '" + method + "' on type " + staticTarget,
                    call.span()
                ));
                return null;
            }
        }
        ProtocolDecl staticProto = null;
        if (!staticTarget.isEmpty()) {
            staticProto = protocolEnv.get(staticTarget);
            if (staticProto == null) {
                staticProto = qualifiedProtocolEnv.get(staticTarget);
            }
            if (staticProto == null) {
                TopLevelDecl resolvedStatic = resolveDeclByTypePath(staticTarget);
                if (resolvedStatic instanceof TypeAliasDecl ta) {
                    TypeExpr target = normalizer.unwrapToCarrier(ta.targetType());
                    resolvedStatic = target != null ? resolveTypeTargetForCompare(target) : null;
                    if (resolvedStatic == null && target != null) {
                        resolvedStatic = resolveDeclByTypePath(getTypeName(target));
                    }
                }
                if (resolvedStatic instanceof ProtocolDecl p) {
                    staticProto = p;
                }
            }
        }
        if (staticProto != null) {
            List<ProtocolDecl.Transition> candidates = collectProtocolTransitions(staticProto, method);
            boolean isFactory = method.equals("start") || method.equals("init")
                || method.equals("open") || method.equals("new");
            if (isFactory && (call.args().isEmpty() || candidates.isEmpty())) {
                if (!call.args().isEmpty()) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        "Protocol factory '" + staticTarget + "." + method + "' takes 0 arguments, got " + call.args().size(),
                        call.span()
                    ));
                    return null;
                }
                if (staticProto.initialState() != null && !staticProto.initialState().isEmpty()) {
                    GenericTypeExpr retType = new GenericTypeExpr(staticTarget,
                        List.of(new SimpleTypeExpr(staticProto.initialState(), call.span())),
                        call.span());
                    typeTargets.put(retType, staticProto);
                    return retType;
                }
                SimpleTypeExpr retType = new SimpleTypeExpr(staticTarget, call.span());
                typeTargets.put(retType, staticProto);
                return retType;
            }
            if (candidates.isEmpty()) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-025",
                    "Unknown static method '" + method + "' on protocol '" + staticProto.name() + "'",
                    call.span()
                ));
                return null;
            }
            if (call.args().size() != 1) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-014",
                    "Protocol transition '" + staticTarget + "." + method + "' requires exactly 1 argument, got " + call.args().size(),
                    call.span()
                ));
                return null;
            }
            TypeExpr rawArg0 = argTypes.get(0);
            TypeExpr unwrappedArg0 = rawArg0 != null ? normalizer.unwrapToCarrier(rawArg0) : null;
            if (unwrappedArg0 != null) {
                String argTypeName = getTypeName(unwrappedArg0);
                if (!argTypeName.equals("_")) {
                    TopLevelDecl argTarget = resolveTypeTargetForCompare(unwrappedArg0);
                    if (argTarget == null) {
                        argTarget = resolveDeclByTypePath(argTypeName);
                    }
                    boolean matchesProto = argTarget instanceof ProtocolDecl argProto
                        && sameQualifiedDecl(staticProto, argProto);
                    if (!matchesProto) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-002",
                            "Protocol transition '" + staticTarget + "." + method + "' expects protocol '"
                                + staticProto.name() + "', got " + unwrappedArg0,
                            call.args().get(0).span() != null ? call.args().get(0).span() : call.span()
                        ));
                        return null;
                    }
                }
            }
            String knownFromState = extractProtocolState(unwrappedArg0);
            return resolveProtocolTransitionReturnType(staticTarget, staticProto, candidates, knownFromState, call.span());
        }
        ProtocolDecl instProto = null;
        if (resolvedObjType != null) {
            TopLevelDecl objTarget = resolveTypeTargetForCompare(resolvedObjType);
            if (objTarget instanceof ProtocolDecl p) {
                instProto = p;
            } else if (objTarget == null && !objTypeName.isEmpty()) {
                instProto = protocolEnv.get(objTypeName);
                if (instProto == null && objTypeName.contains(".")) {
                    instProto = qualifiedProtocolEnv.get(objTypeName);
                }
            }
        }
        if (instProto != null) {
            List<ProtocolDecl.Transition> candidates = collectProtocolTransitions(instProto, method);
            if (method.equals("state") && candidates.isEmpty()) {
                if (!call.args().isEmpty()) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        "Protocol method '" + instProto.name() + ".state' takes 0 arguments, got " + call.args().size(),
                        call.span()
                    ));
                    return null;
                }
                return new SimpleTypeExpr("String", call.span());
            }
            if (candidates.isEmpty()) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-025",
                    "Unknown method '" + method + "' on protocol '" + instProto.name() + "'",
                    call.span()
                ));
                return null;
            }
            if (!call.args().isEmpty()) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-014",
                    "Protocol transition '" + instProto.name() + "." + method + "' takes 0 arguments, got " + call.args().size(),
                    call.span()
                ));
                return null;
            }
            String knownFromState = extractProtocolState(resolvedObjType);
            return resolveProtocolTransitionReturnType(instProto.name(), instProto, candidates, knownFromState, call.span());
        }
        if (objType != null && resolvedObjType instanceof TupleTypeExpr) {
            TypeExpr tupField = new TypeNormalizer(aliasEnv, recordEnv, dataEnv, enumEnv)
                .resolveFieldType(objType, method);
            if (tupField != null) {
                exprTypes.put(fa, tupField);
                TypeExpr unwrappedField = normalizer.unwrapToCarrier(tupField);
                if (unwrappedField instanceof FunctionTypeExpr fnType) {
                    validateFunctionCallArgs("Tuple." + method, fnType, call, argTypes);
                    return normalizer.resolve(fnType.returnType());
                }
                return null;
            }
        }
        if (objType != null && objTypeName.equals("ValidationError")
            && resolveTypeTargetForCompare(resolvedObjType) == null) {
            if (method.equals("code") || method.equals("message")) {
                checkFixedArgMethod("YAME-TYPE-014", "ValidationError." + method, call, argTypes, List.of());
                return new SimpleTypeExpr("String", call.span());
            }
            diagnostics.add(Diagnostic.error(
                "YAME-TYPE-025",
                "Unknown method '" + method + "' on type ValidationError",
                fa.span()
            ));
            return null;
        }
        if (objType != null && objTypeName.equals("Untrusted")
            && resolveTypeTargetForCompare(resolvedObjType) == null) {
            if (method.equals("raw")) {
                checkFixedArgMethod("YAME-TYPE-014", "Untrusted.raw", call, argTypes, List.of());
                if (resolvedObjType instanceof GenericTypeExpr g && !g.typeArgs().isEmpty()) {
                    return normalizer.resolve(g.typeArgs().get(0));
                }
                return new SimpleTypeExpr("_", call.span());
            }
            diagnostics.add(Diagnostic.error(
                "YAME-TYPE-025",
                "Unknown method '" + method + "' on type Untrusted",
                fa.span()
            ));
            return null;
        }
        if (objType != null && objTypeName.equals("Validated")
            && resolveTypeTargetForCompare(resolvedObjType) == null) {
            if (method.equals("value") || method.equals("get")) {
                checkFixedArgMethod("YAME-TYPE-014", "Validated." + method, call, argTypes, List.of());
                if (resolvedObjType instanceof GenericTypeExpr g && !g.typeArgs().isEmpty()) {
                    return normalizer.resolve(g.typeArgs().get(0));
                }
                return new SimpleTypeExpr("_", call.span());
            }
            diagnostics.add(Diagnostic.error(
                "YAME-TYPE-025",
                "Unknown method '" + method + "' on type Validated",
                fa.span()
            ));
            return null;
        }
        TopLevelDecl resolvedObjTarget = resolveTypeTargetForCompare(resolvedObjType);
        if (objType != null && !objTypeName.isEmpty()) {
            if (resolvedObjTarget instanceof RecordDecl rec) {
                for (var p : rec.params()) {
                    if (p.name().equals(method)) {
                        TypeExpr resolvedField = normalizer.resolve(p.type());
                        exprTypes.put(fa, resolvedField != null ? resolvedField : p.type());
                        TypeExpr unwrappedField = normalizer.unwrapToCarrier(p.type());
                        if (unwrappedField instanceof FunctionTypeExpr fnType) {
                            validateFunctionCallArgs(rec.name() + "." + method, fnType, call, argTypes);
                            return normalizer.resolve(fnType.returnType());
                        }
                        return null;
                    }
                }
            } else if (resolvedObjTarget instanceof DataDecl data) {
                for (var field : data.fields()) {
                    if (field.name().equals(method)) {
                        TypeExpr resolvedField = normalizer.resolve(field.type());
                        exprTypes.put(fa, resolvedField != null ? resolvedField : field.type());
                        TypeExpr unwrappedField = normalizer.unwrapToCarrier(field.type());
                        if (unwrappedField instanceof FunctionTypeExpr fnType) {
                            validateFunctionCallArgs(data.name() + "." + method, fnType, call, argTypes);
                            return normalizer.resolve(fnType.returnType());
                        }
                        return null;
                    }
                }
            } else if (resolvedObjTarget == null) {
                var typeInfo = typeEnv.get(objTypeName);
                if (typeInfo != null && typeInfo.kind() == TypeInfo.Kind.DATA) {
                    for (var field : typeInfo.fields()) {
                        if (field.name().equals(method)) {
                            TypeExpr resolvedField = normalizer.resolve(field.type());
                            exprTypes.put(fa, resolvedField != null ? resolvedField : field.type());
                            TypeExpr unwrappedField = normalizer.unwrapToCarrier(field.type());
                            if (unwrappedField instanceof FunctionTypeExpr fnType) {
                                validateFunctionCallArgs(objTypeName + "." + method, fnType, call, argTypes);
                                return normalizer.resolve(fnType.returnType());
                            }
                            return null;
                        }
                    }
                }
            }
        }
        if (objTypeName.equals("String")) {
            return checkStringInstanceMethod(method, fa, call, argTypes);
        }
        if (objTypeName.equals("Map")) {
            return checkMapInstanceMethod(method, fa, call, resolvedObjType, argTypes);
        }
        if (objTypeName.equals("List")) {
            return checkListInstanceMethod(method, fa, call, resolvedObjType, argTypes);
        }
        if (objTypeName.equals("Int") || objTypeName.equals("Long")) {
            return switch (method) {
                case "toInt" -> { checkFixedArgMethod("YAME-TYPE-014", objTypeName + ".toInt", call, argTypes, List.of()); yield new SimpleTypeExpr("Int", call.span()); }
                case "toLong" -> { checkFixedArgMethod("YAME-TYPE-014", objTypeName + ".toLong", call, argTypes, List.of()); yield new SimpleTypeExpr("Long", call.span()); }
                case "toFloat" -> { checkFixedArgMethod("YAME-TYPE-014", objTypeName + ".toFloat", call, argTypes, List.of()); yield new SimpleTypeExpr("Float", call.span()); }
                case "toDouble" -> { checkFixedArgMethod("YAME-TYPE-014", objTypeName + ".toDouble", call, argTypes, List.of()); yield new SimpleTypeExpr("Double", call.span()); }
                case "toString" -> { checkFixedArgMethod("YAME-TYPE-014", objTypeName + ".toString", call, argTypes, List.of()); yield new SimpleTypeExpr("String", call.span()); }
                default -> {
                    diagnostics.add(Diagnostic.error("YAME-TYPE-025", "Unknown method '" + method + "' on type " + objTypeName, fa.span()));
                    yield null;
                }
            };
        }
        if (objTypeName.equals("Float") || objTypeName.equals("Double")) {
            return switch (method) {
                case "toInt" -> { checkFixedArgMethod("YAME-TYPE-014", objTypeName + ".toInt", call, argTypes, List.of()); yield new SimpleTypeExpr("Int", call.span()); }
                case "toLong" -> { checkFixedArgMethod("YAME-TYPE-014", objTypeName + ".toLong", call, argTypes, List.of()); yield new SimpleTypeExpr("Long", call.span()); }
                case "toFloat" -> { checkFixedArgMethod("YAME-TYPE-014", objTypeName + ".toFloat", call, argTypes, List.of()); yield new SimpleTypeExpr("Float", call.span()); }
                case "toDouble" -> { checkFixedArgMethod("YAME-TYPE-014", objTypeName + ".toDouble", call, argTypes, List.of()); yield new SimpleTypeExpr("Double", call.span()); }
                case "isNaN" -> { checkFixedArgMethod("YAME-TYPE-014", objTypeName + ".isNaN", call, argTypes, List.of()); yield new SimpleTypeExpr("Bool", call.span()); }
                case "isInfinite" -> { checkFixedArgMethod("YAME-TYPE-014", objTypeName + ".isInfinite", call, argTypes, List.of()); yield new SimpleTypeExpr("Bool", call.span()); }
                case "toString" -> { checkFixedArgMethod("YAME-TYPE-014", objTypeName + ".toString", call, argTypes, List.of()); yield new SimpleTypeExpr("String", call.span()); }
                default -> {
                    diagnostics.add(Diagnostic.error("YAME-TYPE-025", "Unknown method '" + method + "' on type " + objTypeName, fa.span()));
                    yield null;
                }
            };
        }
        if (objTypeName.equals("Bool")) {
            if (method.equals("toString")) {
                checkFixedArgMethod("YAME-TYPE-014", "Bool.toString", call, argTypes, List.of());
                return new SimpleTypeExpr("String", call.span());
            }
            diagnostics.add(Diagnostic.error("YAME-TYPE-025", "Unknown method '" + method + "' on type Bool", fa.span()));
            return null;
        }
        if (objTypeName.equals("Secret")) {
            diagnostics.add(Diagnostic.error("YAME-TYPE-025", "Method '" + method + "' is not allowed on Secret<T>", fa.span()));
            return null;
        }
        if (objType != null && !objTypeName.isEmpty()) {
            TopLevelDecl targetDecl = resolvedObjTarget != null ? resolvedObjTarget : resolveDeclByTypePath(objTypeName);
            if (hasJsonCodecOrBoundarySchema(targetDecl) && method.equals("toJson")) {
                checkFixedArgMethod("YAME-TYPE-014", objTypeName + ".toJson", call, argTypes, List.of());
                return new SimpleTypeExpr("String", call.span());
            }
        }
        if (method.equals("len") || method.equals("remaining") || method.equals("toLong")) {
            return new SimpleTypeExpr("Long", call.span());
        }
        if (method.equals("toInt")) {
            return new SimpleTypeExpr("Int", call.span());
        }
        if (method.equals("asBytes") || method.equals("slice") || method.equals("sliceExact")) {
            if (fa.object() instanceof IdentExpr id) {
                return new GenericTypeExpr("Bytes",
                    List.of(new CaptureSetTypeExpr(List.of(id.name()), call.span())),
                    call.span());
            }
            return new SimpleTypeExpr("Bytes", call.span());
        }
        if (method.equals("join") && resolvedObjType instanceof GenericTypeExpr g && g.name().equals("Task")
            && !g.typeArgs().isEmpty()) {
            return new GenericTypeExpr("Result",
                List.of(g.typeArgs().get(0), new SimpleTypeExpr("TaskError", call.span())),
                call.span());
        }
        if (method.equals("spend") && objTypeName.equals("Budget")) {
            return resolvedObjType;
        }
        if (method.equals("split") && objTypeName.equals("Budget")) {
            return new GenericTypeExpr("Pair", List.of(resolvedObjType, resolvedObjType), call.span());
        }
        if (objType != null && !objTypeName.isEmpty()) {
            if (resolvedObjTarget instanceof RecordDecl || resolvedObjTarget instanceof DataDecl || resolvedObjTarget instanceof EnumDecl) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-025",
                    "Unknown method '" + method + "' on type " + declName(resolvedObjTarget),
                    fa.span()
                ));
                return null;
            }
            var typeInfo = typeEnv.get(objTypeName);
            if (typeInfo != null && (typeInfo.kind() == TypeInfo.Kind.DATA || typeInfo.kind() == TypeInfo.Kind.ENUM)) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-025",
                    "Unknown field '" + method + "' on type " + objTypeName,
                    fa.span()
                ));
            }
        }
        return null;
    }

    private static boolean hasJsonCodecOrBoundarySchema(TopLevelDecl decl) {
        List<Annotation> anns = switch (decl) {
            case RecordDecl r -> r.annotations();
            case EnumDecl e -> e.annotations();
            case null, default -> List.of();
        };
        return anns.stream().anyMatch(a ->
            "boundary_schema".equals(a.name())
                || ("derive".equals(a.name()) && a.args().size() == 1 && "JsonCodec".equals(a.args().get(0)))
        );
    }

    private void checkFixedArgMethod(
        String typeErrorCode,
        String label,
        CallExpr call,
        List<TypeExpr> argTypes,
        List<TypeExpr> expectedTypes
    ) {
        if (call.args().size() != expectedTypes.size()) {
            diagnostics.add(Diagnostic.error(
                "YAME-TYPE-014",
                label + " requires " + expectedTypes.size() + " argument(s), got " + call.args().size(),
                call.span()
            ));
            return;
        }
        for (int i = 0; i < expectedTypes.size(); i++) {
            TypeExpr expected = expectedTypes.get(i);
            TypeExpr actual = i < argTypes.size() ? argTypes.get(i) : null;
            if (actual != null && expected != null && !isAssignable(expected, actual)) {
                diagnostics.add(Diagnostic.error(
                    typeErrorCode,
                    "Type mismatch in argument " + (i + 1) + " of " + label,
                    call.args().get(i).span(),
                    new ExpectedActual(expected.toString()),
                    new ExpectedActual(actual.toString())
                ));
            }
        }
    }

    private TypeExpr checkStringStaticMethod(String method, CallExpr call, List<TypeExpr> argTypes) {
        TypeExpr strType = new SimpleTypeExpr("String", call.span());
        return switch (method) {
            case "join" -> {
                checkFixedArgMethod("YAME-TYPE-014", "String.join", call, argTypes,
                    List.of(strType, new GenericTypeExpr("List", List.of(strType), call.span())));
                yield strType;
            }
            case "parseInt" -> {
                checkFixedArgMethod("YAME-TYPE-014", "String.parseInt", call, argTypes, List.of(strType));
                yield new GenericTypeExpr("Option", List.of(new SimpleTypeExpr("Int", call.span())), call.span());
            }
            case "parseLong" -> {
                checkFixedArgMethod("YAME-TYPE-014", "String.parseLong", call, argTypes, List.of(strType));
                yield new GenericTypeExpr("Option", List.of(new SimpleTypeExpr("Long", call.span())), call.span());
            }
            case "parseDouble" -> {
                checkFixedArgMethod("YAME-TYPE-014", "String.parseDouble", call, argTypes, List.of(strType));
                yield new GenericTypeExpr("Option", List.of(new SimpleTypeExpr("Double", call.span())), call.span());
            }
            default -> {
                diagnostics.add(Diagnostic.error("YAME-TYPE-025", "Unknown static method '" + method + "' on String", call.span()));
                yield null;
            }
        };
    }

    private TypeExpr checkStringInstanceMethod(String method, FieldAccessExpr fa, CallExpr call, List<TypeExpr> argTypes) {
        TypeExpr strType = new SimpleTypeExpr("String", call.span());
        TypeExpr intType = new SimpleTypeExpr("Int", call.span());
        return switch (method) {
            case "length" -> { checkFixedArgMethod("YAME-TYPE-014", "String.length", call, argTypes, List.of()); yield intType; }
            case "isEmpty" -> { checkFixedArgMethod("YAME-TYPE-014", "String.isEmpty", call, argTypes, List.of()); yield new SimpleTypeExpr("Bool", call.span()); }
            case "contains" -> { checkFixedArgMethod("YAME-TYPE-014", "String.contains", call, argTypes, List.of(strType)); yield new SimpleTypeExpr("Bool", call.span()); }
            case "startsWith" -> { checkFixedArgMethod("YAME-TYPE-014", "String.startsWith", call, argTypes, List.of(strType)); yield new SimpleTypeExpr("Bool", call.span()); }
            case "endsWith" -> { checkFixedArgMethod("YAME-TYPE-014", "String.endsWith", call, argTypes, List.of(strType)); yield new SimpleTypeExpr("Bool", call.span()); }
            case "trim" -> { checkFixedArgMethod("YAME-TYPE-014", "String.trim", call, argTypes, List.of()); yield strType; }
            case "toUpperCase" -> { checkFixedArgMethod("YAME-TYPE-014", "String.toUpperCase", call, argTypes, List.of()); yield strType; }
            case "toLowerCase" -> { checkFixedArgMethod("YAME-TYPE-014", "String.toLowerCase", call, argTypes, List.of()); yield strType; }
            case "replace" -> { checkFixedArgMethod("YAME-TYPE-014", "String.replace", call, argTypes, List.of(strType, strType)); yield strType; }
            case "split" -> { checkFixedArgMethod("YAME-TYPE-014", "String.split", call, argTypes, List.of(strType)); yield new GenericTypeExpr("List", List.of(strType), call.span()); }
            case "substring" -> { checkFixedArgMethod("YAME-TYPE-014", "String.substring", call, argTypes, List.of(intType, intType)); yield new GenericTypeExpr("Option", List.of(strType), call.span()); }
            case "indexOf" -> { checkFixedArgMethod("YAME-TYPE-014", "String.indexOf", call, argTypes, List.of(strType)); yield new GenericTypeExpr("Option", List.of(intType), call.span()); }
            case "toString" -> { checkFixedArgMethod("YAME-TYPE-014", "String.toString", call, argTypes, List.of()); yield strType; }
            default -> {
                diagnostics.add(Diagnostic.error("YAME-TYPE-025", "Unknown method '" + method + "' on type String", fa.span()));
                yield null;
            }
        };
    }

    private TypeExpr checkMapStaticMethod(String method, CallExpr call, List<TypeExpr> argTypes, TypeNormalizer normalizer) {
        if (method.equals("empty")) {
            if (!call.args().isEmpty()) {
                diagnostics.add(Diagnostic.error("YAME-TYPE-014", "Map.empty takes no arguments", call.span()));
            }
            if (call.typeArgs().size() == 2) {
                checkTypeExists(call.typeArgs().get(0));
                checkTypeExists(call.typeArgs().get(1));
                return new GenericTypeExpr("Map", List.of(call.typeArgs().get(0), call.typeArgs().get(1)), call.span());
            }
            if (!call.typeArgs().isEmpty()) {
                diagnostics.add(Diagnostic.error("YAME-TYPE-014", "Map.empty requires 0 or 2 type arguments", call.span()));
            }
            if (currentExpectedType != null) {
                TypeExpr exp = normalizer.unwrapToCarrier(currentExpectedType);
                if (exp instanceof GenericTypeExpr g && g.name().equals("Map") && g.typeArgs().size() == 2) {
                    return new GenericTypeExpr("Map", List.of(g.typeArgs().get(0), g.typeArgs().get(1)), call.span());
                }
            }
            return new GenericTypeExpr("Map",
                List.of(new SimpleTypeExpr("_", call.span()), new SimpleTypeExpr("_", call.span())),
                call.span());
        }
        if (method.equals("of")) {
            if (call.args().size() % 2 != 0) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-014",
                    "Map.of requires an even number of arguments (key, value pairs)",
                    call.span()
                ));
                return new GenericTypeExpr("Map",
                    List.of(new SimpleTypeExpr("_", call.span()), new SimpleTypeExpr("_", call.span())),
                    call.span());
            }
            if (call.args().isEmpty()) {
                return new GenericTypeExpr("Map",
                    List.of(new SimpleTypeExpr("_", call.span()), new SimpleTypeExpr("_", call.span())),
                    call.span());
            }
            TypeExpr keyType = argTypes.get(0);
            TypeExpr valType = argTypes.get(1);
            for (int i = 2; i < argTypes.size(); i += 2) {
                TypeExpr k = argTypes.get(i);
                TypeExpr v = argTypes.get(i + 1);
                if (keyType != null && k != null && !isAssignable(keyType, k)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        "Map.of requires all keys to have the same type",
                        call.args().get(i).span(),
                        new ExpectedActual(keyType.toString()),
                        new ExpectedActual(k.toString())
                    ));
                }
                if (valType != null && v != null && !isAssignable(valType, v)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        "Map.of requires all values to have the same type",
                        call.args().get(i + 1).span(),
                        new ExpectedActual(valType.toString()),
                        new ExpectedActual(v.toString())
                    ));
                }
            }
            return new GenericTypeExpr("Map",
                List.of(keyType != null ? keyType : new SimpleTypeExpr("_", call.span()),
                    valType != null ? valType : new SimpleTypeExpr("_", call.span())),
                call.span());
        }
        diagnostics.add(Diagnostic.error("YAME-TYPE-025", "Unknown static method '" + method + "' on Map", call.span()));
        return null;
    }

    private TypeExpr checkMapInstanceMethod(
        String method,
        FieldAccessExpr fa,
        CallExpr call,
        TypeExpr resolvedObjType,
        List<TypeExpr> argTypes
    ) {
        TypeExpr keyType = resolvedObjType instanceof GenericTypeExpr g && g.typeArgs().size() >= 1
            ? g.typeArgs().get(0) : new SimpleTypeExpr("_", call.span());
        TypeExpr valType = resolvedObjType instanceof GenericTypeExpr g && g.typeArgs().size() >= 2
            ? g.typeArgs().get(1) : new SimpleTypeExpr("_", call.span());
        GenericTypeExpr mapType = new GenericTypeExpr("Map", List.of(keyType, valType), call.span());
        return switch (method) {
            case "get" -> {
                checkFixedArgMethod("YAME-TYPE-014", "Map.get", call, argTypes, List.of(keyType));
                yield new GenericTypeExpr("Option", List.of(valType), call.span());
            }
            case "put" -> {
                checkFixedArgMethod("YAME-TYPE-014", "Map.put", call, argTypes, List.of(keyType, valType));
                TypeExpr refinedKey = (keyType instanceof SimpleTypeExpr s && s.name().equals("_"))
                    && !argTypes.isEmpty() && argTypes.get(0) != null
                    ? argTypes.get(0) : keyType;
                TypeExpr refinedVal = (valType instanceof SimpleTypeExpr s && s.name().equals("_"))
                    && argTypes.size() >= 2 && argTypes.get(1) != null
                    ? argTypes.get(1) : valType;
                yield new GenericTypeExpr("Map", List.of(refinedKey, refinedVal), call.span());
            }
            case "remove" -> {
                checkFixedArgMethod("YAME-TYPE-014", "Map.remove", call, argTypes, List.of(keyType));
                yield mapType;
            }
            case "containsKey" -> {
                checkFixedArgMethod("YAME-TYPE-014", "Map.containsKey", call, argTypes, List.of(keyType));
                yield new SimpleTypeExpr("Bool", call.span());
            }
            case "keys" -> {
                checkFixedArgMethod("YAME-TYPE-014", "Map.keys", call, argTypes, List.of());
                yield new GenericTypeExpr("List", List.of(keyType), call.span());
            }
            case "values" -> {
                checkFixedArgMethod("YAME-TYPE-014", "Map.values", call, argTypes, List.of());
                yield new GenericTypeExpr("List", List.of(valType), call.span());
            }
            case "size" -> {
                checkFixedArgMethod("YAME-TYPE-014", "Map.size", call, argTypes, List.of());
                yield new SimpleTypeExpr("Int", call.span());
            }
            case "isEmpty" -> {
                checkFixedArgMethod("YAME-TYPE-014", "Map.isEmpty", call, argTypes, List.of());
                yield new SimpleTypeExpr("Bool", call.span());
            }
            default -> {
                diagnostics.add(Diagnostic.error("YAME-TYPE-025", "Unknown method '" + method + "' on type Map", fa.span()));
                yield null;
            }
        };
    }

    private TypeExpr checkListStaticMethod(
        String method,
        CallExpr call,
        List<TypeExpr> argTypes,
        TypeNormalizer normalizer
    ) {
        return switch (method) {
            case "map" -> {
                if (call.args().size() != 2) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        "List.map requires 2 argument(s), got " + call.args().size(),
                        call.span()
                    ));
                    yield new GenericTypeExpr("List", List.of(new SimpleTypeExpr("_", call.span())), call.span());
                }
                TypeExpr elemType = extractListElementType("List.map", call.args().get(0), argTypes.get(0), 1, call.span(), normalizer);
                TypeExpr mappedElem = checkListMapFunction(
                    call.args().get(1), argTypes.get(1), elemType, call.span(), normalizer);
                yield new GenericTypeExpr("List",
                    List.of(mappedElem != null ? mappedElem : new SimpleTypeExpr("_", call.span())),
                    call.span());
            }
            case "filter" -> {
                if (call.args().size() != 2) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        "List.filter requires 2 argument(s), got " + call.args().size(),
                        call.span()
                    ));
                    yield new GenericTypeExpr("List", List.of(new SimpleTypeExpr("_", call.span())), call.span());
                }
                TypeExpr elemType = extractListElementType("List.filter", call.args().get(0), argTypes.get(0), 1, call.span(), normalizer);
                TypeExpr refinedElem = checkListFilterPredicate(
                    "List.filter", call.args().get(1), argTypes.get(1), elemType, call.span(), normalizer);
                yield new GenericTypeExpr("List", List.of(refinedElem), call.span());
            }
            case "append" -> {
                if (call.args().size() != 2) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        "List.append requires 2 argument(s), got " + call.args().size(),
                        call.span()
                    ));
                    yield new GenericTypeExpr("List", List.of(new SimpleTypeExpr("_", call.span())), call.span());
                }
                TypeExpr elemType = extractListElementType("List.append", call.args().get(0), argTypes.get(0), 1, call.span(), normalizer);
                TypeExpr itemType = argTypes.get(1);
                if (itemType != null && !isAssignable(elemType, itemType)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        "Type mismatch in argument 2 of List.append",
                        call.args().get(1).span(),
                        new ExpectedActual(elemType.toString()),
                        new ExpectedActual(itemType.toString())
                    ));
                }
                TypeExpr refinedElem = isWildcardType(elemType) && itemType != null ? itemType : elemType;
                yield new GenericTypeExpr("List", List.of(refinedElem), call.span());
            }
            case "concat" -> {
                if (call.args().size() != 2) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        "List.concat requires 2 argument(s), got " + call.args().size(),
                        call.span()
                    ));
                    yield new GenericTypeExpr("List", List.of(new SimpleTypeExpr("_", call.span())), call.span());
                }
                TypeExpr elemA = extractListElementType("List.concat", call.args().get(0), argTypes.get(0), 1, call.span(), normalizer);
                TypeExpr elemB = extractListElementType("List.concat", call.args().get(1), argTypes.get(1), 2, call.span(), normalizer);
                if (!isAssignable(elemA, elemB)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        "Type mismatch in argument 2 of List.concat",
                        call.args().get(1).span(),
                        new ExpectedActual("List<" + elemA + ">"),
                        new ExpectedActual(argTypes.get(1) != null ? argTypes.get(1).toString() : "List<" + elemB + ">")
                    ));
                }
                TypeExpr refinedElem = isWildcardType(elemA) && !isWildcardType(elemB) ? elemB : elemA;
                yield new GenericTypeExpr("List", List.of(refinedElem), call.span());
            }
            case "reverse" -> {
                if (call.args().size() != 1) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        "List.reverse requires 1 argument(s), got " + call.args().size(),
                        call.span()
                    ));
                    yield new GenericTypeExpr("List", List.of(new SimpleTypeExpr("_", call.span())), call.span());
                }
                TypeExpr elemType = extractListElementType("List.reverse", call.args().get(0), argTypes.get(0), 1, call.span(), normalizer);
                yield new GenericTypeExpr("List", List.of(elemType), call.span());
            }
            default -> {
                diagnostics.add(Diagnostic.error("YAME-TYPE-025", "Unknown static method '" + method + "' on List", call.span()));
                yield null;
            }
        };
    }

    private TypeExpr checkListMapFunction(
        Expr fnArg,
        TypeExpr fnType,
        TypeExpr elemType,
        SourceSpan fallbackSpan,
        TypeNormalizer normalizer
    ) {
        Expr unwrappedFn = fnArg;
        while (unwrappedFn instanceof ParenExpr p) unwrappedFn = p.inner();
        if (unwrappedFn instanceof HoleExpr) {
            return new SimpleTypeExpr("_", fallbackSpan);
        }
        if (unwrappedFn instanceof LambdaExpr lambda) {
            if (lambda.params().size() != 1) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-014",
                    "List.map mapper must take 1 parameter, got " + lambda.params().size(),
                    fnArg.span()
                ));
                return fnType != null ? fnType : new SimpleTypeExpr("_", fallbackSpan);
            }
            TypeExpr paramType = lambda.params().get(0).type();
            if (paramType != null && !isWildcardType(elemType) && !isAssignable(paramType, elemType)) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-014",
                    "List.map mapper parameter type mismatch",
                    fnArg.span(),
                    new ExpectedActual("(" + elemType + ") -> _"),
                    new ExpectedActual("(" + paramType + ") -> " + (fnType != null ? fnType : "_"))
                ));
            }
            return fnType != null ? fnType : new SimpleTypeExpr("_", fallbackSpan);
        }
        if (fnType != null && "_".equals(getTypeName(fnType))) {
            return new SimpleTypeExpr("_", fallbackSpan);
        }
        if (fnType != null) {
            TypeExpr carrier = normalizer.unwrapToCarrier(fnType);
            if (carrier instanceof FunctionTypeExpr ft) {
                if (ft.paramTypes().size() != 1) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        "List.map mapper must take 1 parameter, got " + ft.paramTypes().size(),
                        fnArg.span()
                    ));
                    return ft.returnType() != null ? ft.returnType() : new SimpleTypeExpr("_", fallbackSpan);
                }
                TypeExpr paramType = ft.paramTypes().get(0);
                if (paramType != null && !isWildcardType(elemType) && !isAssignable(paramType, elemType)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        "List.map mapper parameter type mismatch",
                        fnArg.span(),
                        new ExpectedActual("(" + elemType + ") -> _"),
                        new ExpectedActual(fnType.toString())
                    ));
                }
                return ft.returnType() != null ? ft.returnType() : new SimpleTypeExpr("_", fallbackSpan);
            }
        }
        String actualDesc = fnType != null
            ? fnType.toString()
            : (unwrappedFn instanceof IdentExpr id ? id.name() : "unknown");
        diagnostics.add(Diagnostic.error(
            "YAME-TYPE-014",
            "List.map mapper must be a function (" + elemType + ") -> U",
            fnArg.span(),
            new ExpectedActual("(" + elemType + ") -> _"),
            new ExpectedActual(actualDesc)
        ));
        return new SimpleTypeExpr("_", fallbackSpan);
    }

    private TypeExpr extractListElementType(
        String label,
        Expr argExpr,
        TypeExpr argType,
        int argIndex,
        SourceSpan fallbackSpan,
        TypeNormalizer normalizer
    ) {
        if (argType == null) {
            return new SimpleTypeExpr("_", fallbackSpan);
        }
        TypeExpr carrier = normalizer.unwrapToCarrier(argType);
        if (carrier instanceof GenericTypeExpr g && "List".equals(g.name())) {
            return !g.typeArgs().isEmpty() ? g.typeArgs().get(0) : new SimpleTypeExpr("_", fallbackSpan);
        }
        String carrierName = getTypeName(carrier);
        if ("_".equals(carrierName) || "List".equals(carrierName)) {
            return new SimpleTypeExpr("_", fallbackSpan);
        }
        diagnostics.add(Diagnostic.error(
            "YAME-TYPE-014",
            "Type mismatch in argument " + argIndex + " of " + label,
            argExpr.span(),
            new ExpectedActual("List<_>"),
            new ExpectedActual(argType.toString())
        ));
        return new SimpleTypeExpr("_", fallbackSpan);
    }

    private TypeExpr checkListFilterPredicate(
        String label,
        Expr predArg,
        TypeExpr predType,
        TypeExpr elemType,
        SourceSpan fallbackSpan,
        TypeNormalizer normalizer
    ) {
        Expr unwrappedPred = predArg;
        while (unwrappedPred instanceof ParenExpr p) unwrappedPred = p.inner();
        if (unwrappedPred instanceof HoleExpr) {
            return elemType;
        }
        TypeExpr boolType = new SimpleTypeExpr("Bool", fallbackSpan);
        if (unwrappedPred instanceof LambdaExpr lambda) {
            if (lambda.params().size() != 1) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-014",
                    label + " predicate must take 1 parameter, got " + lambda.params().size(),
                    predArg.span()
                ));
                return elemType;
            }
            TypeExpr paramType = lambda.params().get(0).type();
            TypeExpr refinedElem = elemType;
            if (paramType != null) {
                if (isWildcardType(elemType)) {
                    refinedElem = paramType;
                } else if (!isAssignable(paramType, elemType)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        label + " predicate parameter type mismatch",
                        predArg.span(),
                        new ExpectedActual("(" + elemType + ") -> Bool"),
                        new ExpectedActual("(" + paramType + ") -> " + (predType != null ? predType : "_"))
                    ));
                }
            }
            if (predType == null) {
                boolean hasHoleInLambda = lambda.body() != null
                    && lambda.body().tailExpr() instanceof HoleExpr;
                if (!hasHoleInLambda) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        label + " predicate must return Bool",
                        predArg.span(),
                        new ExpectedActual("Bool"),
                        new ExpectedActual("unknown")
                    ));
                }
            } else if (!isAssignable(boolType, predType)) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-014",
                    label + " predicate must return Bool",
                    predArg.span(),
                    new ExpectedActual("Bool"),
                    new ExpectedActual(predType.toString())
                ));
            }
            return refinedElem;
        }
        if (predType != null && "_".equals(getTypeName(predType))) {
            return elemType;
        }
        if (predType != null) {
            TypeExpr carrier = normalizer.unwrapToCarrier(predType);
            if (carrier instanceof FunctionTypeExpr fnType) {
                if (fnType.paramTypes().size() != 1) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        label + " predicate must take 1 parameter, got " + fnType.paramTypes().size(),
                        predArg.span()
                    ));
                    return elemType;
                }
                TypeExpr paramType = fnType.paramTypes().get(0);
                TypeExpr refinedElem = elemType;
                if (paramType != null) {
                    if (isWildcardType(elemType)) {
                        refinedElem = paramType;
                    } else if (!isAssignable(paramType, elemType)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-014",
                            label + " predicate parameter type mismatch",
                            predArg.span(),
                            new ExpectedActual("(" + elemType + ") -> Bool"),
                            new ExpectedActual(predType.toString())
                        ));
                    }
                }
                if (fnType.returnType() != null && !isAssignable(boolType, fnType.returnType())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        label + " predicate must return Bool",
                        predArg.span(),
                        new ExpectedActual("Bool"),
                        new ExpectedActual(fnType.returnType().toString())
                    ));
                }
                return refinedElem;
            }
        }
        String actualDesc = predType != null
            ? predType.toString()
            : (unwrappedPred instanceof IdentExpr id ? id.name() : "unknown");
        diagnostics.add(Diagnostic.error(
            "YAME-TYPE-014",
            label + " predicate must be a function (" + elemType + ") -> Bool",
            predArg.span(),
            new ExpectedActual("(" + elemType + ") -> Bool"),
            new ExpectedActual(actualDesc)
        ));
        return elemType;
    }

    private boolean isWildcardType(TypeExpr type) {
        return type == null || "_".equals(getTypeName(type));
    }

    private TypeExpr checkListInstanceMethod(
        String method,
        FieldAccessExpr fa,
        CallExpr call,
        TypeExpr resolvedObjType,
        List<TypeExpr> argTypes
    ) {
        TypeExpr elemType = resolvedObjType instanceof GenericTypeExpr g && !g.typeArgs().isEmpty()
            ? g.typeArgs().get(0) : new SimpleTypeExpr("_", call.span());
        var normalizer = currentNormalizer();
        return switch (method) {
            case "length" -> {
                checkFixedArgMethod("YAME-TYPE-014", "List.length", call, argTypes, List.of());
                yield new SimpleTypeExpr("Int", call.span());
            }
            case "isEmpty" -> {
                checkFixedArgMethod("YAME-TYPE-014", "List.isEmpty", call, argTypes, List.of());
                yield new SimpleTypeExpr("Bool", call.span());
            }
            case "get" -> {
                checkFixedArgMethod("YAME-TYPE-014", "List.get", call, argTypes, List.of(new SimpleTypeExpr("Int", call.span())));
                yield new GenericTypeExpr("Option", List.of(elemType), call.span());
            }
            case "head" -> {
                checkFixedArgMethod("YAME-TYPE-014", "List.head", call, argTypes, List.of());
                yield new GenericTypeExpr("Option", List.of(elemType), call.span());
            }
            case "contains" -> {
                checkFixedArgMethod("YAME-TYPE-014", "List.contains", call, argTypes, List.of(elemType));
                yield new SimpleTypeExpr("Bool", call.span());
            }
            case "append" -> {
                checkFixedArgMethod("YAME-TYPE-014", "List.append", call, argTypes, List.of(elemType));
                TypeExpr refinedElem = isWildcardType(elemType)
                    && !argTypes.isEmpty() && argTypes.get(0) != null
                    ? argTypes.get(0) : elemType;
                yield new GenericTypeExpr("List", List.of(refinedElem), call.span());
            }
            case "concat" -> {
                checkFixedArgMethod("YAME-TYPE-014", "List.concat", call, argTypes,
                    List.of(new GenericTypeExpr("List", List.of(elemType), call.span())));
                TypeExpr refinedElem = elemType;
                if (isWildcardType(elemType) && !argTypes.isEmpty() && argTypes.get(0) != null) {
                    TypeExpr otherCarrier = normalizer.unwrapToCarrier(argTypes.get(0));
                    if (otherCarrier instanceof GenericTypeExpr og && "List".equals(og.name()) && !og.typeArgs().isEmpty()) {
                        refinedElem = og.typeArgs().get(0);
                    }
                }
                yield new GenericTypeExpr("List", List.of(refinedElem), call.span());
            }
            case "reverse" -> {
                checkFixedArgMethod("YAME-TYPE-014", "List.reverse", call, argTypes, List.of());
                yield new GenericTypeExpr("List", List.of(elemType), call.span());
            }
            case "filter" -> {
                if (call.args().size() != 1) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-014",
                        "List.filter requires 1 argument(s), got " + call.args().size(),
                        call.span()
                    ));
                    yield new GenericTypeExpr("List", List.of(elemType), call.span());
                }
                TypeExpr refinedElem = checkListFilterPredicate(
                    "List.filter", call.args().get(0), argTypes.get(0), elemType, call.span(), normalizer);
                yield new GenericTypeExpr("List", List.of(refinedElem), call.span());
            }
            default -> {
                diagnostics.add(Diagnostic.error("YAME-TYPE-025", "Unknown method '" + method + "' on type List", fa.span()));
                yield null;
            }
        };
    }

    private void validateFunctionCallArgs(
        String calleeLabel,
        FunctionTypeExpr fnType,
        CallExpr call,
        List<TypeExpr> argTypes
    ) {
        if (call.args().size() != fnType.paramTypes().size()) {
            diagnostics.add(Diagnostic.error(
                "YAME-TYPE-014",
                calleeLabel + " requires " + fnType.paramTypes().size() + " arguments",
                call.span()
            ));
            return;
        }
        var normalizer = TypeNormalizer.ofAliases(aliasEnv);
        for (int i = 0; i < call.args().size(); i++) {
            var expectedParamType = fnType.paramTypes().get(i);
            var argExpr = call.args().get(i);
            var argType = i < argTypes.size() ? argTypes.get(i) : null;
            if (argExpr instanceof LambdaExpr lambda && expectedParamType != null
                && normalizer.unwrapToCarrier(expectedParamType) instanceof FunctionTypeExpr expectedFn) {
                if (lambda.params().size() != expectedFn.paramTypes().size()
                    || (argType != null && expectedFn.returnType() != null && !isAssignable(expectedFn.returnType(), argType))) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-TYPE-002",
                        "Type mismatch in argument " + (i + 1) + " of " + calleeLabel,
                        argExpr.span(),
                        new ExpectedActual(expectedParamType.toString()),
                        new ExpectedActual(argType != null ? argType.toString() : "Function")
                    ));
                }
                continue;
            }
            if (argType != null && expectedParamType != null && !isAssignable(expectedParamType, argType)) {
                diagnostics.add(Diagnostic.error(
                    "YAME-TYPE-002",
                    "Type mismatch in argument " + (i + 1) + " of " + calleeLabel,
                    argExpr.span(),
                    new ExpectedActual(expectedParamType.toString()),
                    new ExpectedActual(argType.toString())
                ));
            }
        }
    }

    private TypeNormalizer currentNormalizer() {
        return new TypeNormalizer(
            aliasEnv, recordEnv, dataEnv, enumEnv,
            typeTargets, declModules,
            qualifiedAliasEnv, qualifiedRecordEnv, qualifiedDataEnv, qualifiedEnumEnv,
            true
        );
    }

    private TypeExpr unwrapAndExpand(TypeExpr type, Set<String> visiting) {
        if (type == null) return null;
        return currentNormalizer().unwrapToCarrier(type);
    }

    private TopLevelDecl resolveTypeTargetForCompare(TypeExpr type) {
        if (type == null) return null;
        return typeTargets.get(type);
    }

    private boolean sameQualifiedDecl(TopLevelDecl a, TopLevelDecl b) {
        if (a == b) return true;
        String modA = declModules.getOrDefault(a, "");
        String modB = declModules.getOrDefault(b, "");
        return qualify(modA, declName(a)).equals(qualify(modB, declName(b)));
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

    private boolean isAssignable(TypeExpr target, TypeExpr source) {
        if (target == null || source == null) return true;

        var expTarget = unwrapAndExpand(target, new HashSet<>());
        var expSource = unwrapAndExpand(source, new HashSet<>());

        var targetName = getTypeName(expTarget);
        var sourceName = getTypeName(expSource);

        // Wildcard type `_` matches anything
        if (targetName.equals("_") || sourceName.equals("_")) {
            return true;
        }

        if (expTarget instanceof TupleTypeExpr t1 && expSource instanceof TupleTypeExpr t2) {
            if (t1.elements().size() != t2.elements().size()) return false;
            for (int i = 0; i < t1.elements().size(); i++) {
                if (!isAssignable(t1.elements().get(i), t2.elements().get(i))) return false;
            }
            return true;
        }

        if (expTarget instanceof FunctionTypeExpr targetFn && expSource instanceof FunctionTypeExpr sourceFn) {
            if (targetFn.paramTypes().size() != sourceFn.paramTypes().size()) {
                return false;
            }
            for (int i = 0; i < targetFn.paramTypes().size(); i++) {
                if (!isAssignable(sourceFn.paramTypes().get(i), targetFn.paramTypes().get(i))) {
                    return false;
                }
            }
            if (!isAssignable(targetFn.returnType(), sourceFn.returnType())) {
                return false;
            }
            Set<String> allowedEffects = new HashSet<>(targetFn.effects());
            for (String eff : sourceFn.effects()) {
                if (!allowedEffects.contains(eff)) {
                    return false;
                }
            }
            return true;
        }

        TopLevelDecl targetDecl = resolveTypeTargetForCompare(expTarget);
        TopLevelDecl sourceDecl = resolveTypeTargetForCompare(expSource);
        if (targetDecl != null && sourceDecl != null) {
            if (!sameQualifiedDecl(targetDecl, sourceDecl)) {
                return false;
            }
            if (targetDecl instanceof ProtocolDecl
                && expTarget instanceof GenericTypeExpr targetGen
                && expSource instanceof SimpleTypeExpr) {
                if (targetGen.typeArgs().size() != 1) {
                    return false;
                }
                TypeExpr targetState = targetGen.typeArgs().get(0);
                if (!(targetState instanceof SimpleTypeExpr st && "_".equals(st.name()))) {
                    return false;
                }
            }
            if (expTarget instanceof GenericTypeExpr targetGen && expSource instanceof GenericTypeExpr sourceGen) {
                if (targetGen.typeArgs().size() != sourceGen.typeArgs().size()) return false;
                for (int i = 0; i < targetGen.typeArgs().size(); i++) {
                    if (!isAssignable(targetGen.typeArgs().get(i), sourceGen.typeArgs().get(i))) {
                        return false;
                    }
                }
            }
            return true;
        }
        if (targetDecl != null || sourceDecl != null) {
            return false;
        }

        if (targetName.equals(sourceName)) {
            if (targetName.equals("Bytes") && (expTarget instanceof SimpleTypeExpr || expSource instanceof SimpleTypeExpr)) {
                return true;
            }
            if (expTarget instanceof GenericTypeExpr targetGen && expSource instanceof GenericTypeExpr sourceGen) {
                if (targetGen.typeArgs().size() != sourceGen.typeArgs().size()) return false;
                for (int i = 0; i < targetGen.typeArgs().size(); i++) {
                    if (!isAssignable(targetGen.typeArgs().get(i), sourceGen.typeArgs().get(i))) {
                        return false;
                    }
                }
            }
            return true;
        }

        return false;
    }

    private String getTypeName(TypeExpr type) {
        if (type == null) return "";
        TypeExpr carrier = currentNormalizer().unwrapToCarrier(type);
        if (carrier == null) return "";
        return switch (carrier) {
            case SimpleTypeExpr simple -> simple.name();
            case GenericTypeExpr generic -> generic.name();
            case UnitTypeExpr _ -> "Unit";
            case CaptureSetTypeExpr _ -> "caps";
            case FunctionTypeExpr _ -> "Function";
            case TupleTypeExpr _ -> "Tuple";
            case CapabilityTypeExpr _, RefinedTypeExpr _, RangeTypeExpr _ -> "";
        };
    }

    private String capabilityModeOf(String name, TypeExpr type) {
        if (type instanceof CapabilityTypeExpr cap) {
            return cap.mode() == CapabilityTypeExpr.CapabilityMode.READ ? "read" : "update";
        }
        if (isMutable(name)) {
            return "update";
        }
        return "owned";
    }
    
    private void pushScope() {
        scopes.push(new HashMap<>());
        mutableVars.push(new HashSet<>());
    }
    
    private void popScope() {
        scopes.pop();
        mutableVars.pop();
    }
    
    private void addLocal(String name, TypeExpr type) {
        addLocal(name, type, false);
    }
    
    private void addLocal(String name, TypeExpr type, boolean isMutable) {
        if (!scopes.isEmpty()) {
            scopes.peek().put(name, type);
            if (isMutable && !mutableVars.isEmpty()) {
                mutableVars.peek().add(name);
            }
        }
    }
    
    private boolean isMutable(String name) {
        for (var mutSet : mutableVars) {
            if (mutSet.contains(name)) {
                return true;
            }
        }
        return false;
    }
    
    private TopLevelDecl resolveDeclByTypePath(String typePath) {
        if (typePath == null || typePath.isEmpty()) return null;
        RecordDecl r = recordEnv.get(typePath);
        if (r != null) return r;
        DataDecl d = dataEnv.get(typePath);
        if (d != null) return d;
        EnumDecl e = enumEnv.get(typePath);
        if (e != null) return e;
        TypeAliasDecl ta = aliasEnv.get(typePath);
        if (ta != null) return ta;
        ProtocolDecl p = protocolEnv.get(typePath);
        if (p != null) return p;
        if (typePath.contains(".")) {
            p = qualifiedProtocolEnv.get(typePath);
            if (p != null) return p;
        }
        int lastDot = typePath.lastIndexOf('.');
        if (lastDot > 0) {
            String qual = typePath.substring(0, lastDot);
            EnumDecl qe = enumEnv.get(qual);
            if (qe != null) return qe;
        }
        return null;
    }

    private ProtocolDecl resolveParentProtocol(ProtocolDecl proto) {
        if (proto == null || proto.parentProtocol() == null || proto.parentProtocol().isEmpty()) {
            return null;
        }
        String parentName = proto.parentProtocol();
        ProtocolDecl q = qualifiedProtocolEnv.get(parentName);
        if (q != null) return q;
        String mod = declModules.getOrDefault(proto, "");
        if (!parentName.contains(".")) {
            ProtocolDecl sameMod = qualifiedProtocolEnv.get(qualify(mod, parentName));
            if (sameMod != null) return sameMod;
            CompilationUnit unit = protocolUnits.get(proto);
            if (unit != null) {
                for (ImportDecl imp : unit.imports()) {
                    if (imp.isWildcard() || imp.names().contains(parentName)) {
                        ProtocolDecl impProto = qualifiedProtocolEnv.get(qualify(imp.modulePath(), parentName));
                        if (impProto != null) return impProto;
                    }
                }
            }
        }
        return protocolEnv.get(parentName);
    }

    private List<ProtocolDecl.Transition> collectProtocolTransitions(ProtocolDecl proto, String method) {
        if (proto == null || method == null) return List.of();
        Set<String> allowedStates = new LinkedHashSet<>(proto.states());
        Set<String> finalStates = new LinkedHashSet<>(proto.finalStates());
        List<ProtocolDecl.Transition> result = new ArrayList<>();
        Set<String> seenPairs = new HashSet<>();
        for (var t : proto.transitions()) {
            if (t.name().equals(method) && seenPairs.add(t.fromState() + "\0" + t.name())) {
                result.add(t);
            }
        }
        Set<ProtocolDecl> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        visited.add(proto);
        ProtocolDecl cur = resolveParentProtocol(proto);
        while (cur != null && visited.add(cur)) {
            for (var t : cur.transitions()) {
                if (t.name().equals(method)
                    && allowedStates.contains(t.fromState())
                    && allowedStates.contains(t.toState())
                    && !finalStates.contains(t.fromState())
                    && seenPairs.add(t.fromState() + "\0" + t.name())) {
                    result.add(t);
                }
            }
            cur = resolveParentProtocol(cur);
        }
        return result;
    }

    private boolean protocolHasState(ProtocolDecl proto, String stateName) {
        if (proto == null || stateName == null) return false;
        return stateName.equals(proto.initialState())
            || proto.states().contains(stateName)
            || proto.finalStates().contains(stateName);
    }

    private static String extractProtocolState(TypeExpr unwrappedType) {
        if (unwrappedType instanceof GenericTypeExpr g && !g.typeArgs().isEmpty()
            && g.typeArgs().get(0) instanceof SimpleTypeExpr st
            && !"_".equals(st.name())) {
            return st.name();
        }
        return null;
    }

    private TypeExpr resolveProtocolTransitionReturnType(
        String typeLabel,
        ProtocolDecl proto,
        List<ProtocolDecl.Transition> candidates,
        String knownFromState,
        SourceSpan span
    ) {
        if (knownFromState != null) {
            for (var t : candidates) {
                if (t.fromState().equals(knownFromState)) {
                    GenericTypeExpr retType = new GenericTypeExpr(typeLabel,
                        List.of(new SimpleTypeExpr(t.toState(), span)),
                        span);
                    typeTargets.put(retType, proto);
                    return retType;
                }
            }
            SimpleTypeExpr retType = new SimpleTypeExpr(typeLabel, span);
            typeTargets.put(retType, proto);
            return retType;
        }
        String agreedToState = null;
        boolean allAgree = !candidates.isEmpty();
        for (var t : candidates) {
            if (agreedToState == null) {
                agreedToState = t.toState();
            } else if (!agreedToState.equals(t.toState())) {
                allAgree = false;
                break;
            }
        }
        if (allAgree && agreedToState != null) {
            GenericTypeExpr retType = new GenericTypeExpr(typeLabel,
                List.of(new SimpleTypeExpr(agreedToState, span)),
                span);
            typeTargets.put(retType, proto);
            return retType;
        }
        SimpleTypeExpr retType = new SimpleTypeExpr(typeLabel, span);
        typeTargets.put(retType, proto);
        return retType;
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

    private TypeExpr lookupLocal(String name) {
        for (var scope : scopes) {
            if (scope.containsKey(name)) {
                return scope.get(name);
            }
        }
        return null;
    }
    
    public record TypeInfo(Kind kind, Object data) {
        public enum Kind { 
            PRIMITIVE,       // Legacy (unused)
            VALUE_TYPE,      // Built-in value types: Int, Long, Bool, etc.
            GENERIC,         // Legacy generic (unused)
            GENERIC_VALUE,   // Generic value type: List<T>
            GENERIC_ENUM,    // Generic enum: Option<T>, Result<T,E>
            DATA,            // User-defined data/record (value type)
            ENUM             // User-defined enum (value type)
        }
        
        @SuppressWarnings("unchecked")
        public List<FieldInfo> fields() {
            return kind == Kind.DATA ? (List<FieldInfo>) data : List.of();
        }
        
        @SuppressWarnings("unchecked")
        public List<VariantInfo> variants() {
            return kind == Kind.ENUM ? (List<VariantInfo>) data : List.of();
        }
    }
    
    public record FieldInfo(String name, TypeExpr type) {}
    public record VariantInfo(String name, List<FieldInfo> fields) {}
}
