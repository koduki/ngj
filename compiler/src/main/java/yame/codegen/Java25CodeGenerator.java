package yame.codegen;

import yame.ast.*;
import yame.typechecker.JavaInteropResolver;
import yame.typechecker.TypeNormalizer;
import yame.typechecker.TypedProgram;

import java.lang.classfile.*;
import java.lang.classfile.attribute.*;
import java.lang.classfile.instruction.*;
import java.lang.constant.*;
import java.lang.invoke.*;
import java.nio.file.*;
import java.util.*;

import static java.lang.classfile.ClassFile.*;

/**
 * Code generator targeting JDK 28 EA with JEP 401 Value Objects (Preview)
 * or standard JDK 25+ (--target=java25 / --target=valhalla-compat).
 * 
 * Valhalla Foundation:
 * - Value types: data/record/enum are emitted as value classes (no ACC_IDENTITY flag)
 * - Identity types: only explicit identity class declarations have ACC_IDENTITY
 * - Sealed hierarchies: enum is emitted as sealed value interface + value class variants
 * 
 * Class-file format for value classes (JEP 401):
 * - Identity classes have ACC_IDENTITY flag (0x0020, formerly ACC_SUPER)
 * - Value classes do NOT have ACC_IDENTITY flag
 * - Value classes are implicitly final
 * - Value classes require preview version flag
 * 
 * VALUE-01: data/record/enum output as value classes
 */
public final class Java25CodeGenerator {
    
    // JDK 28 class file version (major version 72 for JDK 28)
    // Use runtime version for tests (YAME_RUNTIME_CLASS_VERSION env var or current JDK)
    private static final int CLASS_FILE_VERSION = getTargetClassVersion();
    private static final int JAVA25_CLASS_FILE_VERSION = 69;
    
    // ACC_IDENTITY flag (0x0020) - formerly ACC_SUPER, now marks identity classes
    // Value classes do NOT have this flag
    private static final int ACC_IDENTITY = 0x0020;
    
    // Preview minor version flag for JEP 401 Value Objects
    private static final int PREVIEW_MINOR_VERSION = 65535;

    private static final ClassDesc CD_UNTRUSTED_VALUE = ClassDesc.of("yame.runtime.UntrustedValue");
    private static final ClassDesc CD_VALIDATED_VALUE = ClassDesc.of("yame.runtime.ValidatedValue");
    private static final ClassDesc CD_VALIDATION_ERROR = ClassDesc.of("yame.runtime.ValidationError");
    private static final ClassDesc CD_ADAPTER_ERROR = ClassDesc.of("yame.runtime.AdapterError");
    private static final ClassDesc CD_PROTOCOL_TOKEN = ClassDesc.of("yame.runtime.ProtocolToken");
    private static final String BUILTIN_VALIDATION_ERROR_TYPE = "yame.runtime.ValidationError";
    
    private static int getTargetClassVersion() {
        String env = System.getenv("YAME_RUNTIME_CLASS_VERSION");
        if (env != null && !env.isEmpty()) {
            try {
                return Integer.parseInt(env);
            } catch (NumberFormatException ignored) {
            }
        }
        // Default to JDK 28 (class file version 72) for production
        // For tests, set YAME_RUNTIME_CLASS_VERSION to current JDK
        return 72;
    }
    
    private String currentModule = "";
    private CompilationUnit currentUnit = null;
    private String target = "valhalla";
    private Path outputDir = Path.of("build/classes");
    private TypedProgram typedProgram = TypedProgram.empty();
    private boolean typedProgramProvided = false;
    private boolean unitsRegistered = false;
    private final IdentityHashMap<TopLevelDecl, String> declModules = new IdentityHashMap<>();
    private final Map<String, RecordDecl> records = new HashMap<>();
    private final Map<String, DataDecl> datas = new HashMap<>();
    private final Map<String, EnumDecl> enums = new HashMap<>();
    private final Map<String, FnDecl> functions = new HashMap<>();
    private final Map<String, TypeAliasDecl> typeAliases = new HashMap<>();
    private final Map<String, ProtocolDecl> protocols = new HashMap<>();
    private final Map<String, RecordDecl> qualifiedRecords = new LinkedHashMap<>();
    private final Map<String, DataDecl> qualifiedDatas = new LinkedHashMap<>();
    private final Map<String, EnumDecl> qualifiedEnums = new LinkedHashMap<>();
    private final Map<String, FnDecl> qualifiedFunctions = new LinkedHashMap<>();
    private final Map<String, TypeAliasDecl> qualifiedTypeAliases = new LinkedHashMap<>();
    private final Map<String, ProtocolDecl> qualifiedProtocols = new LinkedHashMap<>();
    private final IdentityHashMap<ProtocolDecl, CompilationUnit> protocolUnits = new IdentityHashMap<>();
    private TypeNormalizer typeNormalizer = TypeNormalizer.ofAliases(Map.of());
    private final List<PendingLambda> pendingLambdas = new ArrayList<>();
    private final List<PendingFork> pendingForks = new ArrayList<>();
    private int lambdaCounter = 0;
    private int forkCounter = 0;

    private record PendingLambda(
        String methodName,
        MethodTypeDesc methodType,
        LambdaExpr lambda,
        List<CapturedVar> captures
    ) {}

    private record PendingFork(
        String methodName,
        MethodTypeDesc methodType,
        ForkExpr fork,
        List<CapturedVar> captures
    ) {}

    private record CapturedVar(
        String name,
        String typeName,
        int outerSlot,
        String taskInnerType,
        String resultOkType,
        String fnReturnType,
        String wrappedInnerType,
        TypeExpr localTypeExpr
    ) {}

    private static final class UncheckedCodeGenException extends RuntimeException {
        private final CodeGenException checked;

        private UncheckedCodeGenException(CodeGenException checked) {
            super(checked.getMessage(), checked);
            this.checked = checked;
        }
    }

    public void setTarget(String target) {
        this.target = (target == null || target.isBlank()) ? "valhalla" : target;
    }

    public void setTypedProgram(TypedProgram typedProgram) {
        this.typedProgram = typedProgram != null ? typedProgram : TypedProgram.empty();
        this.typedProgramProvided = typedProgram != null;
    }

    private boolean isLegacyUntypedMode() {
        return !typedProgramProvided;
    }

    public void registerUnits(List<CompilationUnit> units) {
        unitsRegistered = true;
        declModules.clear();
        records.clear();
        datas.clear();
        enums.clear();
        functions.clear();
        typeAliases.clear();
        protocols.clear();
        qualifiedRecords.clear();
        qualifiedDatas.clear();
        qualifiedEnums.clear();
        qualifiedFunctions.clear();
        qualifiedTypeAliases.clear();
        qualifiedProtocols.clear();
        protocolUnits.clear();
        if (units != null) {
            for (CompilationUnit unit : units) {
                registerUnitDecls(unit);
            }
        }
        typeNormalizer = buildTypeNormalizer(null);
    }

    private TypeNormalizer buildTypeNormalizer(CompilationUnit scopedUnit) {
        Map<String, TypeAliasDecl> scopedAliases = new LinkedHashMap<>(typedProgram.typeAliases());
        scopedAliases.putAll(typeAliases);
        Map<String, RecordDecl> scopedRecords = new LinkedHashMap<>(typedProgram.recordDecls());
        scopedRecords.putAll(records);
        Map<String, DataDecl> scopedDatas = new LinkedHashMap<>(typedProgram.dataDecls());
        scopedDatas.putAll(datas);
        Map<String, EnumDecl> scopedEnums = new LinkedHashMap<>(typedProgram.enumDecls());
        scopedEnums.putAll(enums);

        IdentityHashMap<TopLevelDecl, String> mergedDeclModules = typedProgram.declModules();
        mergedDeclModules.putAll(declModules);

        Map<String, TypeAliasDecl> mergedQAliases = new LinkedHashMap<>(typedProgram.qualifiedTypeAliases());
        mergedQAliases.putAll(qualifiedTypeAliases);
        Map<String, RecordDecl> mergedQRecords = new LinkedHashMap<>(typedProgram.qualifiedRecordDecls());
        mergedQRecords.putAll(qualifiedRecords);
        Map<String, DataDecl> mergedQDatas = new LinkedHashMap<>(typedProgram.qualifiedDataDecls());
        mergedQDatas.putAll(qualifiedDatas);
        Map<String, EnumDecl> mergedQEnums = new LinkedHashMap<>(typedProgram.qualifiedEnumDecls());
        mergedQEnums.putAll(qualifiedEnums);

        if (scopedUnit != null) {
            for (ImportDecl imp : scopedUnit.imports()) {
                String impMod = imp.modulePath() != null ? imp.modulePath() : "";
                for (String name : imp.names()) {
                    String qName = qualify(impMod, name);
                    TypeAliasDecl ta = mergedQAliases.get(qName);
                    if (ta != null) scopedAliases.put(name, ta);
                    RecordDecl r = mergedQRecords.get(qName);
                    if (r != null) scopedRecords.put(name, r);
                    DataDecl d = mergedQDatas.get(qName);
                    if (d != null) scopedDatas.put(name, d);
                    EnumDecl e = mergedQEnums.get(qName);
                    if (e != null) scopedEnums.put(name, e);
                }
            }
            String unitMod = scopedUnit.modulePath() != null ? scopedUnit.modulePath() : "";
            if (!unitMod.isEmpty()) {
                String prefix = unitMod + ".";
                for (var entry : mergedQAliases.entrySet()) {
                    if (entry.getKey().startsWith(prefix)) {
                        scopedAliases.put(entry.getValue().name(), entry.getValue());
                    }
                }
                for (var entry : mergedQRecords.entrySet()) {
                    if (entry.getKey().startsWith(prefix)) {
                        scopedRecords.put(entry.getValue().name(), entry.getValue());
                    }
                }
                for (var entry : mergedQDatas.entrySet()) {
                    if (entry.getKey().startsWith(prefix)) {
                        scopedDatas.put(entry.getValue().name(), entry.getValue());
                    }
                }
                for (var entry : mergedQEnums.entrySet()) {
                    if (entry.getKey().startsWith(prefix)) {
                        scopedEnums.put(entry.getValue().name(), entry.getValue());
                    }
                }
            }
            for (TopLevelDecl decl : scopedUnit.declarations()) {
                switch (decl) {
                    case TypeAliasDecl ta -> scopedAliases.put(ta.name(), ta);
                    case RecordDecl r -> scopedRecords.put(r.name(), r);
                    case DataDecl d -> scopedDatas.put(d.name(), d);
                    case EnumDecl e -> scopedEnums.put(e.name(), e);
                    case FnDecl _, ProtocolDecl _, SpecFnDecl _, LemmaDecl _ -> {}
                }
            }
        }

        return new TypeNormalizer(
            scopedAliases,
            scopedRecords,
            scopedDatas,
            scopedEnums,
            typedProgram.typeTargets(),
            mergedDeclModules,
            mergedQAliases,
            mergedQRecords,
            mergedQDatas,
            mergedQEnums,
            !isLegacyUntypedMode()
        );
    }

    private void registerUnitDecls(CompilationUnit unit) {
        String mod = unit.modulePath() != null ? unit.modulePath() : "";
        for (var decl : unit.declarations()) {
            declModules.put(decl, mod);
            switch (decl) {
                case RecordDecl r -> {
                    records.putIfAbsent(r.name(), r);
                    qualifiedRecords.put(qualify(mod, r.name()), r);
                }
                case DataDecl d -> {
                    datas.putIfAbsent(d.name(), d);
                    qualifiedDatas.put(qualify(mod, d.name()), d);
                }
                case EnumDecl e -> {
                    enums.putIfAbsent(e.name(), e);
                    qualifiedEnums.put(qualify(mod, e.name()), e);
                }
                case FnDecl f -> {
                    functions.putIfAbsent(f.name(), f);
                    qualifiedFunctions.put(qualify(mod, f.name()), f);
                }
                case TypeAliasDecl ta -> {
                    typeAliases.putIfAbsent(ta.name(), ta);
                    qualifiedTypeAliases.put(qualify(mod, ta.name()), ta);
                }
                case ProtocolDecl p -> {
                    protocols.putIfAbsent(p.name(), p);
                    qualifiedProtocols.put(qualify(mod, p.name()), p);
                    protocolUnits.put(p, unit);
                }
                case SpecFnDecl _, LemmaDecl _ -> {
                    // PROOF-01: Erased from runtime bytecode
                }
            }
        }
    }

    private static String qualify(String mod, String name) {
        return (mod == null || mod.isEmpty()) ? name : mod + "." + name;
    }

    private boolean isJava25Target() {
        return "java25".equals(target) || "valhalla-compat".equals(target);
    }

    private int targetMajorVersion() {
        return isJava25Target() ? JAVA25_CLASS_FILE_VERSION : CLASS_FILE_VERSION;
    }

    private int valueTypeMinorVersion() {
        return isJava25Target() ? 0 : PREVIEW_MINOR_VERSION;
    }

    private int identityFlag() {
        return isJava25Target() ? ACC_IDENTITY : 0;
    }

    private String internalNameForDecl(TopLevelDecl decl, String shortName) {
        String mod = typedProgram.moduleOf(decl);
        if (mod == null) {
            mod = declModules.get(decl);
        }
        if (mod == null) {
            mod = currentModule;
        }
        return (mod == null || mod.isEmpty()) ? shortName : mod.replace('.', '/') + "/" + shortName;
    }

    private ClassDesc classDescForDecl(TopLevelDecl decl, String shortName) {
        return ClassDesc.ofInternalName(internalNameForDecl(decl, shortName));
    }

    private ClassDesc fnClassDesc(FnDecl fn) {
        return ClassDesc.ofInternalName(internalNameForDecl(fn, fn.name() + "$Fn"));
    }

    private String qualifiedDeclName(TopLevelDecl decl) {
        if (decl == null) return null;
        String mod = typedProgram.moduleOf(decl);
        if (mod == null) {
            mod = declModules.get(decl);
        }
        String shortName = switch (decl) {
            case FnDecl fn -> fn.name();
            case RecordDecl r -> r.name();
            case DataDecl d -> d.name();
            case EnumDecl e -> e.name();
            case TypeAliasDecl ta -> ta.name();
            case ProtocolDecl p -> p.name();
            case SpecFnDecl sf -> sf.name();
            case LemmaDecl l -> l.name();
        };
        return qualify(mod, shortName);
    }

    private EnumDecl findEnumInCurrentModule(String shortName) {
        if (shortName == null) return null;
        String qCur = qualify(currentModule, shortName);
        EnumDecl e = qualifiedEnums.get(qCur);
        if (e != null) return e;
        return typedProgram.qualifiedEnumDecls().get(qCur);
    }

    private static String extractQualifiedPath(Expr expr) {
        if (expr instanceof IdentExpr id) {
            return id.name();
        }
        if (expr instanceof FieldAccessExpr fa) {
            String base = extractQualifiedPath(fa.object());
            return base != null ? base + "." + fa.fieldName() : null;
        }
        return null;
    }

    private RecordDecl findRecord(String name) {
        if (name == null) return null;
        if (name.contains(".")) {
            RecordDecl r = qualifiedRecords.get(name);
            if (r != null) return r;
            return typedProgram.qualifiedRecordDecls().get(name);
        }
        String qCur = qualify(currentModule, name);
        RecordDecl r = qualifiedRecords.get(qCur);
        if (r != null) return r;
        r = typedProgram.qualifiedRecordDecls().get(qCur);
        if (r != null) return r;
        r = qualifiedRecords.get(name);
        if (r != null) return r;
        r = typedProgram.qualifiedRecordDecls().get(name);
        if (r != null) return r;
        r = records.get(name);
        if (r != null) return r;
        return typedProgram.recordDecls().get(name);
    }

    private DataDecl findData(String name) {
        if (name == null) return null;
        if (name.contains(".")) {
            DataDecl d = qualifiedDatas.get(name);
            if (d != null) return d;
            return typedProgram.qualifiedDataDecls().get(name);
        }
        String qCur = qualify(currentModule, name);
        DataDecl d = qualifiedDatas.get(qCur);
        if (d != null) return d;
        d = typedProgram.qualifiedDataDecls().get(qCur);
        if (d != null) return d;
        d = qualifiedDatas.get(name);
        if (d != null) return d;
        d = typedProgram.qualifiedDataDecls().get(name);
        if (d != null) return d;
        d = datas.get(name);
        if (d != null) return d;
        return typedProgram.dataDecls().get(name);
    }

    private EnumDecl findEnum(String name) {
        if (name == null) return null;
        if (name.contains(".")) {
            EnumDecl e = qualifiedEnums.get(name);
            if (e != null) return e;
            return typedProgram.qualifiedEnumDecls().get(name);
        }
        String qCur = qualify(currentModule, name);
        EnumDecl e = qualifiedEnums.get(qCur);
        if (e != null) return e;
        e = typedProgram.qualifiedEnumDecls().get(qCur);
        if (e != null) return e;
        e = qualifiedEnums.get(name);
        if (e != null) return e;
        e = typedProgram.qualifiedEnumDecls().get(name);
        if (e != null) return e;
        e = enums.get(name);
        if (e != null) return e;
        return typedProgram.enumDecls().get(name);
    }

    private FnDecl findFunction(String name) {
        if (name == null) return null;
        if (name.contains(".")) {
            FnDecl f = qualifiedFunctions.get(name);
            if (f != null) return f;
            return typedProgram.qualifiedFnDecls().get(name);
        }
        String qCur = qualify(currentModule, name);
        FnDecl f = qualifiedFunctions.get(qCur);
        if (f != null) return f;
        f = typedProgram.qualifiedFnDecls().get(qCur);
        if (f != null) return f;
        f = qualifiedFunctions.get(name);
        if (f != null) return f;
        f = typedProgram.qualifiedFnDecls().get(name);
        if (f != null) return f;
        f = functions.get(name);
        if (f != null) return f;
        return typedProgram.fnDecls().get(name);
    }

    private ProtocolDecl findProtocol(String name) {
        return findProtocolInUnit(name, currentUnit);
    }

    private ProtocolDecl findProtocolInUnit(String name, CompilationUnit unit) {
        if (name == null || name.isEmpty()) return null;
        if (name.contains(".")) {
            ProtocolDecl p = qualifiedProtocols.get(name);
            if (p != null) return p;
            p = typedProgram.qualifiedProtocolDecls().get(name);
            if (p != null) return p;
            TypeAliasDecl qa = qualifiedTypeAliases.get(name);
            if (qa == null) qa = typedProgram.qualifiedTypeAliases().get(name);
            if (qa != null) return resolveProtocolFromAlias(qa);
            return null;
        }
        String unitMod = unit != null && unit.modulePath() != null ? unit.modulePath() : currentModule;
        if (unit != null) {
            for (TopLevelDecl decl : unit.declarations()) {
                if (decl instanceof ProtocolDecl p && p.name().equals(name)) {
                    return p;
                }
                if (decl instanceof TypeAliasDecl ta && ta.name().equals(name)) {
                    return resolveProtocolFromAlias(ta);
                }
                if ((decl instanceof RecordDecl r && r.name().equals(name))
                    || (decl instanceof DataDecl d && d.name().equals(name))
                    || (decl instanceof EnumDecl e && e.name().equals(name))) {
                    return null;
                }
            }
            for (ImportDecl imp : unit.imports()) {
                String impMod = imp.modulePath() != null ? imp.modulePath() : "";
                if (imp.isWildcard() || imp.names().contains(name)) {
                    String qName = qualify(impMod, name);
                    ProtocolDecl p = qualifiedProtocols.get(qName);
                    if (p != null) return p;
                    p = typedProgram.qualifiedProtocolDecls().get(qName);
                    if (p != null) return p;
                    TypeAliasDecl impAlias = qualifiedTypeAliases.get(qName);
                    if (impAlias == null) impAlias = typedProgram.qualifiedTypeAliases().get(qName);
                    if (impAlias != null) return resolveProtocolFromAlias(impAlias);
                    if (typedProgram.qualifiedRecordDecls().containsKey(qName)
                        || typedProgram.qualifiedDataDecls().containsKey(qName)
                        || typedProgram.qualifiedEnumDecls().containsKey(qName)) {
                        return null;
                    }
                }
            }
        }
        String qCur = qualify(unitMod, name);
        ProtocolDecl p = qualifiedProtocols.get(qCur);
        if (p != null) return p;
        p = typedProgram.qualifiedProtocolDecls().get(qCur);
        if (p != null) return p;
        TypeAliasDecl curAlias = qualifiedTypeAliases.get(qCur);
        if (curAlias == null) curAlias = typedProgram.qualifiedTypeAliases().get(qCur);
        if (curAlias != null) return resolveProtocolFromAlias(curAlias);
        if (unit != null && findUserTypeInCurrentScope(name) != null) {
            return null;
        }
        p = qualifiedProtocols.get(name);
        if (p != null) return p;
        p = typedProgram.qualifiedProtocolDecls().get(name);
        if (p != null) return p;
        p = protocols.get(name);
        if (p != null) return p;
        p = typedProgram.protocolDecls().get(name);
        if (p != null) return p;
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
        ProtocolDecl p = qualifiedProtocols.get(targetName);
        if (p != null) return p;
        p = typedProgram.qualifiedProtocolDecls().get(targetName);
        if (p != null) return p;
        return protocols.get(targetName);
    }

    private static boolean isShadowedByLocal(CodeGenContext ctx, Expr expr) {
        if (ctx == null || expr == null) return false;
        Expr root = expr;
        while (root instanceof FieldAccessExpr fa) {
            root = fa.object();
        }
        return root instanceof IdentExpr id && ctx.locals.containsKey(id.name());
    }

    private ProtocolDecl resolveProtocolDeclForExpr(CodeGenContext ctx, Expr expr) {
        if (expr == null) return null;
        Expr cur = expr;
        while (cur instanceof ParenExpr p) cur = p.inner();
        if (cur instanceof ConsumeExpr c) {
            return resolveProtocolDeclForExpr(ctx, c.target());
        }
        TypeExpr typed = typedProgram.typeOf(cur);
        if (typed != null) {
            TopLevelDecl directTarget = typedProgram.resolveTypeTarget(typed);
            if (directTarget instanceof ProtocolDecl p) return p;
            if (directTarget != null && !(directTarget instanceof TypeAliasDecl)) return null;
            TypeExpr unwrapped = typeNormalizer.unwrapToCarrier(typed);
            TopLevelDecl unwrappedTarget = typedProgram.resolveTypeTarget(unwrapped);
            if (unwrappedTarget instanceof ProtocolDecl p) return p;
            if (unwrappedTarget != null) return null;
            if (unwrapped instanceof GenericTypeExpr g) {
                ProtocolDecl p = findProtocol(g.name());
                if (p != null) return p;
            } else if (unwrapped instanceof SimpleTypeExpr s) {
                ProtocolDecl p = findProtocol(s.name());
                if (p != null) return p;
            }
        }
        TypeExpr resolved = resolveExpressionTypeExpr(ctx, cur);
        if (resolved != null) {
            TopLevelDecl target = typedProgram.resolveTypeTarget(resolved);
            if (target instanceof ProtocolDecl p) return p;
            if (target != null && !(target instanceof TypeAliasDecl)) return null;
            TypeExpr unwrapped = typeNormalizer.unwrapToCarrier(resolved);
            TopLevelDecl unwrappedTarget = typedProgram.resolveTypeTarget(unwrapped);
            if (unwrappedTarget instanceof ProtocolDecl p) return p;
            if (unwrappedTarget != null) return null;
            if (unwrapped instanceof GenericTypeExpr g) {
                ProtocolDecl p = findProtocol(g.name());
                if (p != null) return p;
            } else if (unwrapped instanceof SimpleTypeExpr s) {
                ProtocolDecl p = findProtocol(s.name());
                if (p != null) return p;
            }
        }
        String inferred = inferTypeName(ctx, cur);
        if (inferred != null && !inferred.isEmpty() && !"Object".equals(inferred)
            && !"Unit".equals(inferred) && !"_".equals(inferred)) {
            return findProtocol(inferred);
        }
        return null;
    }

    private String resolveProtocolFromState(CodeGenContext ctx, Expr expr) {
        if (expr == null) return null;
        Expr cur = expr;
        while (true) {
            if (cur instanceof ParenExpr p) {
                cur = p.inner();
            } else if (cur instanceof ConsumeExpr c) {
                cur = c.target();
            } else {
                break;
            }
        }
        TypeExpr t = typedProgram.typeOf(cur);
        if (t != null) {
            String state = extractProtocolStateArg(t);
            if (state != null) return state;
        }
        TypeExpr resolved = resolveExpressionTypeExpr(ctx, cur);
        if (resolved != null) {
            return extractProtocolStateArg(resolved);
        }
        return null;
    }

    private String extractProtocolStateArg(TypeExpr type) {
        if (type == null) return null;
        TypeExpr unwrapped = typeNormalizer.unwrapToCarrier(type);
        if (unwrapped instanceof GenericTypeExpr g && g.typeArgs().size() == 1) {
            TypeExpr arg = g.typeArgs().get(0);
            if (arg instanceof SimpleTypeExpr s && !"_".equals(s.name())) {
                return s.name();
            }
        }
        return null;
    }

    private List<ProtocolDecl.Transition> collectProtocolTransitions(ProtocolDecl proto, String action) {
        if (proto == null || action == null) return List.of();
        Set<String> allowedStates = new LinkedHashSet<>(proto.states());
        Set<String> finalStates = new LinkedHashSet<>(proto.finalStates());
        List<ProtocolDecl.Transition> result = new ArrayList<>();
        Set<String> seenPairs = new HashSet<>();
        for (ProtocolDecl.Transition tr : proto.transitions()) {
            if (tr.name().equals(action) && seenPairs.add(tr.fromState() + "\0" + tr.name())) {
                result.add(tr);
            }
        }
        Set<ProtocolDecl> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        visited.add(proto);
        CompilationUnit curUnit = protocolUnits.get(proto);
        ProtocolDecl cur = (proto.parentProtocol() != null && !proto.parentProtocol().isEmpty())
            ? findProtocolInUnit(proto.parentProtocol(), curUnit != null ? curUnit : currentUnit)
            : null;
        while (cur != null && visited.add(cur)) {
            for (ProtocolDecl.Transition tr : cur.transitions()) {
                if (tr.name().equals(action)
                    && allowedStates.contains(tr.fromState())
                    && allowedStates.contains(tr.toState())
                    && !finalStates.contains(tr.fromState())
                    && seenPairs.add(tr.fromState() + "\0" + tr.name())) {
                    result.add(tr);
                }
            }
            if (cur.parentProtocol() == null || cur.parentProtocol().isEmpty()) {
                break;
            }
            CompilationUnit ownerUnit = protocolUnits.get(cur);
            cur = findProtocolInUnit(cur.parentProtocol(), ownerUnit != null ? ownerUnit : currentUnit);
        }
        return result;
    }

    private static String resolveTransitionToState(List<ProtocolDecl.Transition> candidates, String knownFromState) {
        if (knownFromState != null) {
            for (ProtocolDecl.Transition tr : candidates) {
                if (tr.fromState().equals(knownFromState)) {
                    return tr.toState();
                }
            }
        }
        if (candidates.size() == 1) {
            return candidates.get(0).toState();
        }
        return null;
    }

    private void emitProtocolStart(CodeGenContext ctx, ProtocolDecl proto) {
        ctx.code.ldc(proto.name());
        ctx.code.ldc(proto.initialState() != null ? proto.initialState() : "");
        ctx.code.invokestatic(
            CD_PROTOCOL_TOKEN,
            "start",
            MethodTypeDesc.of(CD_PROTOCOL_TOKEN, ConstantDescs.CD_String, ConstantDescs.CD_String)
        );
    }

    private void emitProtocolTransition(
        CodeGenContext ctx,
        ProtocolDecl proto,
        List<ProtocolDecl.Transition> candidates,
        String knownFromState
    ) {
        if (knownFromState != null) {
            for (ProtocolDecl.Transition tr : candidates) {
                if (tr.fromState().equals(knownFromState)) {
                    ctx.code.ldc(proto.name());
                    ctx.code.ldc(tr.fromState());
                    ctx.code.ldc(tr.toState());
                    ctx.code.invokevirtual(
                        CD_PROTOCOL_TOKEN,
                        "transition",
                        MethodTypeDesc.of(
                            CD_PROTOCOL_TOKEN,
                            ConstantDescs.CD_String,
                            ConstantDescs.CD_String,
                            ConstantDescs.CD_String
                        )
                    );
                    return;
                }
            }
        }
        if (candidates.size() == 1) {
            ProtocolDecl.Transition single = candidates.get(0);
            ctx.code.ldc(proto.name());
            ctx.code.ldc(single.fromState());
            ctx.code.ldc(single.toState());
            ctx.code.invokevirtual(
                CD_PROTOCOL_TOKEN,
                "transition",
                MethodTypeDesc.of(
                    CD_PROTOCOL_TOKEN,
                    ConstantDescs.CD_String,
                    ConstantDescs.CD_String,
                    ConstantDescs.CD_String
                )
            );
            return;
        }
        int tokenSlot = ctx.allocateLocal("$proto_tok$" + ctx.nextSlot, "Object");
        ctx.code.astore(tokenSlot);
        ctx.code.aload(tokenSlot);
        ctx.code.invokevirtual(
            CD_PROTOCOL_TOKEN,
            "state",
            MethodTypeDesc.of(ConstantDescs.CD_String)
        );
        int stateSlot = ctx.allocateLocal("$proto_state$" + ctx.nextSlot, "String");
        ctx.code.astore(stateSlot);
        Label endLabel = ctx.code.newLabel();
        for (int i = 0; i < candidates.size(); i++) {
            ProtocolDecl.Transition cand = candidates.get(i);
            boolean isLast = (i == candidates.size() - 1);
            if (!isLast) {
                Label nextLabel = ctx.code.newLabel();
                ctx.code.ldc(cand.fromState());
                ctx.code.aload(stateSlot);
                ctx.code.invokevirtual(
                    ConstantDescs.CD_String,
                    "equals",
                    MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object)
                );
                ctx.code.ifeq(nextLabel);
                ctx.code.aload(tokenSlot);
                ctx.code.ldc(proto.name());
                ctx.code.ldc(cand.fromState());
                ctx.code.ldc(cand.toState());
                ctx.code.invokevirtual(
                    CD_PROTOCOL_TOKEN,
                    "transition",
                    MethodTypeDesc.of(
                        CD_PROTOCOL_TOKEN,
                        ConstantDescs.CD_String,
                        ConstantDescs.CD_String,
                        ConstantDescs.CD_String
                    )
                );
                ctx.code.goto_(endLabel);
                ctx.code.labelBinding(nextLabel);
            } else {
                ctx.code.aload(tokenSlot);
                ctx.code.ldc(proto.name());
                ctx.code.ldc(cand.fromState());
                ctx.code.ldc(cand.toState());
                ctx.code.invokevirtual(
                    CD_PROTOCOL_TOKEN,
                    "transition",
                    MethodTypeDesc.of(
                        CD_PROTOCOL_TOKEN,
                        ConstantDescs.CD_String,
                        ConstantDescs.CD_String,
                        ConstantDescs.CD_String
                    )
                );
            }
        }
        ctx.code.labelBinding(endLabel);
    }

    private TopLevelDecl findUserTypeInCurrentScope(String shortName) {
        if (shortName == null) return null;
        if (currentUnit != null) {
            for (TopLevelDecl decl : currentUnit.declarations()) {
                if ((decl instanceof RecordDecl r && r.name().equals(shortName))
                    || (decl instanceof DataDecl d && d.name().equals(shortName))
                    || (decl instanceof EnumDecl e && e.name().equals(shortName))) {
                    return decl;
                }
            }
            for (ImportDecl imp : currentUnit.imports()) {
                String impMod = imp.modulePath() != null ? imp.modulePath() : "";
                for (String name : imp.names()) {
                    if (name.equals(shortName)) {
                        String qName = qualify(impMod, name);
                        RecordDecl r = qualifiedRecords.getOrDefault(qName, typedProgram.qualifiedRecordDecls().get(qName));
                        if (r != null) return r;
                        DataDecl d = qualifiedDatas.getOrDefault(qName, typedProgram.qualifiedDataDecls().get(qName));
                        if (d != null) return d;
                        EnumDecl e = qualifiedEnums.getOrDefault(qName, typedProgram.qualifiedEnumDecls().get(qName));
                        if (e != null) return e;
                    }
                }
            }
        }
        String qCur = qualify(currentModule, shortName);
        RecordDecl r = qualifiedRecords.getOrDefault(qCur, typedProgram.qualifiedRecordDecls().get(qCur));
        if (r != null) return r;
        DataDecl d = qualifiedDatas.getOrDefault(qCur, typedProgram.qualifiedDataDecls().get(qCur));
        if (d != null) return d;
        EnumDecl e = qualifiedEnums.getOrDefault(qCur, typedProgram.qualifiedEnumDecls().get(qCur));
        if (e != null) return e;
        return null;
    }

    private TopLevelDecl findDefaultPackageUserType(String shortName) {
        if (shortName == null || shortName.contains(".")) return null;
        RecordDecl r = qualifiedRecords.getOrDefault(shortName, typedProgram.qualifiedRecordDecls().get(shortName));
        if (r != null) return r;
        DataDecl d = qualifiedDatas.getOrDefault(shortName, typedProgram.qualifiedDataDecls().get(shortName));
        if (d != null) return d;
        return qualifiedEnums.getOrDefault(shortName, typedProgram.qualifiedEnumDecls().get(shortName));
    }

    private boolean isBuiltinValidationErrorShadowed() {
        return findUserTypeInCurrentScope("ValidationError") != null;
    }

    private boolean isBuiltinValidationErrorType(TypeExpr type) {
        if (type == null) {
            return false;
        }
        TopLevelDecl directTarget = typedProgram.resolveTypeTarget(type);
        if (directTarget instanceof RecordDecl || directTarget instanceof DataDecl || directTarget instanceof EnumDecl) {
            return false;
        }
        TypeExpr carrier = typeNormalizer.unwrapToCarrier(type);
        TopLevelDecl carrierTarget = typedProgram.resolveTypeTarget(carrier);
        if (carrierTarget instanceof RecordDecl || carrierTarget instanceof DataDecl || carrierTarget instanceof EnumDecl) {
            return false;
        }
        if (carrier instanceof SimpleTypeExpr s && "ValidationError".equals(s.name())) {
            return !isLegacyUntypedMode() || !isBuiltinValidationErrorShadowed();
        }
        return false;
    }

    private boolean isBuiltinValidationErrorObject(CodeGenContext ctx, Expr obj) {
        if (obj == null) {
            return false;
        }
        TypeExpr typedObj = typedProgram.typeOf(obj);
        if (typedObj != null) {
            return isBuiltinValidationErrorType(typedObj);
        }
        TypeExpr resolvedExpr = ctx != null ? resolveExpressionTypeExpr(ctx, obj) : null;
        if (resolvedExpr != null) {
            return isBuiltinValidationErrorType(resolvedExpr);
        }
        if (ctx != null) {
            String inferred = inferTypeName(ctx, obj);
            if (BUILTIN_VALIDATION_ERROR_TYPE.equals(inferred)) {
                return true;
            }
            if (!"ValidationError".equals(inferred)) {
                return false;
            }
        }
        return !isBuiltinValidationErrorShadowed();
    }

    private boolean isBuiltinWrapperType(TypeExpr type, String wrapperName) {
        if (type == null || wrapperName == null) {
            return false;
        }
        TopLevelDecl directTarget = typedProgram.resolveTypeTarget(type);
        if (directTarget instanceof RecordDecl || directTarget instanceof DataDecl || directTarget instanceof EnumDecl) {
            return false;
        }
        TypeExpr carrier = typeNormalizer.unwrapToCarrier(type);
        TopLevelDecl carrierTarget = typedProgram.resolveTypeTarget(carrier);
        if (carrierTarget instanceof RecordDecl || carrierTarget instanceof DataDecl || carrierTarget instanceof EnumDecl) {
            return false;
        }
        if (carrier instanceof GenericTypeExpr g && wrapperName.equals(g.name())) {
            return !isLegacyUntypedMode() || findUserTypeInCurrentScope(wrapperName) == null;
        }
        if (carrier instanceof SimpleTypeExpr s && wrapperName.equals(s.name())) {
            return !isLegacyUntypedMode() || findUserTypeInCurrentScope(wrapperName) == null;
        }
        return false;
    }

    private boolean isBuiltinWrapperObject(CodeGenContext ctx, Expr obj, String wrapperName) {
        if (obj == null) {
            return false;
        }
        TypeExpr typedObj = typedProgram.typeOf(obj);
        if (typedObj != null) {
            return isBuiltinWrapperType(typedObj, wrapperName);
        }
        TypeExpr resolvedExpr = ctx != null ? resolveExpressionTypeExpr(ctx, obj) : null;
        if (resolvedExpr != null) {
            return isBuiltinWrapperType(resolvedExpr, wrapperName);
        }
        return findUserTypeInCurrentScope(wrapperName) == null;
    }

    public List<Path> generate(CompilationUnit unit) throws CodeGenException {
        currentUnit = unit;
        currentModule = unit.modulePath() != null ? unit.modulePath() : "";
        if (!unitsRegistered) {
            declModules.clear();
            records.clear();
            datas.clear();
            enums.clear();
            functions.clear();
            typeAliases.clear();
            protocols.clear();
            qualifiedRecords.clear();
            qualifiedDatas.clear();
            qualifiedEnums.clear();
            qualifiedFunctions.clear();
            qualifiedTypeAliases.clear();
            qualifiedProtocols.clear();
            protocolUnits.clear();
            registerUnitDecls(unit);
        }
        typeNormalizer = buildTypeNormalizer(unit);
        var outputs = new ArrayList<Path>();
        
        try {
            var moduleDir = currentModule.isEmpty() ? outputDir : outputDir.resolve(currentModule.replace('.', '/'));
            Files.createDirectories(moduleDir);
            
            for (var decl : unit.declarations()) {
                var classFile = generateDecl(decl);
                if (classFile != null) {
                    var className = getDeclName(decl);
                    var outputPath = moduleDir.resolve(className + ".class");
                    Files.write(outputPath, classFile);
                    outputs.add(outputPath);
                }
                
                // Generate enum variant classes as nested value classes
                if (decl instanceof EnumDecl enumDecl) {
                    outputs.addAll(generateEnumVariants(enumDecl));
                }
                if (decl instanceof RecordDecl rec && rec.annotations().stream().anyMatch(a -> a.name().equals("boundary_schema"))) {
                    for (String tag : List.of("Ok", "Err")) {
                        var wrapperName = internalNameForDecl(rec, rec.name() + "$" + tag);
                        var wrapperDesc = ClassDesc.ofInternalName(wrapperName);
                        byte[] wrapperBytes = ClassFile.of().build(wrapperDesc, cb -> {
                            cb.withVersion(targetMajorVersion(), valueTypeMinorVersion());
                            cb.withFlags(ACC_PUBLIC | ACC_FINAL | identityFlag());
                            cb.withSuperclass(ConstantDescs.CD_Object);
                            cb.withField("value", ConstantDescs.CD_Object, ACC_PUBLIC | ACC_FINAL);
                            cb.withMethod(ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object),
                                ACC_PUBLIC, mb -> mb.withCode(code -> {
                                    code.aload(0);
                                    code.invokespecial(ConstantDescs.CD_Object, ConstantDescs.INIT_NAME,
                                        MethodTypeDesc.of(ConstantDescs.CD_void));
                                    code.aload(0);
                                    code.aload(1);
                                    code.putfield(wrapperDesc, "value", ConstantDescs.CD_Object);
                                    code.return_();
                                }));
                        });
                        var wrapperPath = moduleDir.resolve(rec.name() + "$" + tag + ".class");
                        Files.write(wrapperPath, wrapperBytes);
                        outputs.add(wrapperPath);
                    }
                }
            }
            
            return outputs;
        } catch (CodeGenException e) {
            throw e;
        } catch (UncheckedCodeGenException e) {
            throw e.checked;
        } catch (Exception e) {
            throw new CodeGenException("Code generation failed: " + e.getMessage(), e);
        }
    }
    
    public void setOutputDir(Path outputDir) {
        this.outputDir = outputDir;
    }
    
    private byte[] generateDecl(TopLevelDecl decl) throws CodeGenException {
        return switch (decl) {
            case FnDecl fn -> generateFunction(fn);
            case DataDecl data -> generateData(data);
            case RecordDecl record -> generateRecord(record);
            case EnumDecl enumDecl -> generateEnum(enumDecl);
            case TypeAliasDecl _, ProtocolDecl _, SpecFnDecl _, LemmaDecl _ -> null;
        };
    }
    
    private String getDeclName(TopLevelDecl decl) {
        return switch (decl) {
            case FnDecl fn -> fn.name() + "$Fn";
            case DataDecl data -> data.name();
            case RecordDecl record -> record.name();
            case EnumDecl enumDecl -> enumDecl.name();
            case TypeAliasDecl ta -> ta.name();
            case ProtocolDecl p -> p.name();
            case SpecFnDecl sf -> sf.name();
            case LemmaDecl l -> l.name();
        };
    }
    
    private byte[] generateFunction(FnDecl fn) throws CodeGenException {
        var classDesc = fnClassDesc(fn);
        pendingLambdas.clear();
        pendingForks.clear();
        lambdaCounter = 0;
        forkCounter = 0;
        
        try {
            return ClassFile.of().build(classDesc, classBuilder -> {
                classBuilder.withVersion(targetMajorVersion(), 0);
                classBuilder.withFlags(ACC_PUBLIC | ACC_FINAL | identityFlag());
                classBuilder.withSuperclass(ConstantDescs.CD_Object);
                
                var methodDesc = buildMethodDescriptor(fn);
                if (fn.isExtern()) {
                    generateExternFunction(classBuilder, fn, methodDesc);
                } else {
                    classBuilder.withMethod("invoke", methodDesc, ACC_PUBLIC | ACC_STATIC, mb -> {
                        mb.withCode(codeBuilder -> {
                            var ctx = new CodeGenContext(codeBuilder, fn, classDesc);
                            generateBlock(ctx, fn.body());
                            
                            if (!ctx.hasReturn) {
                                var retType = getTypeName(fn.returnType());
                                if (fn.body().tailExpr() != null) {
                                    String tailType = inferTypeName(ctx, fn.body().tailExpr());
                                    if ("Object".equals(retType)) {
                                        if ("Unit".equals(tailType)) {
                                            codeBuilder.aconst_null();
                                        } else {
                                            boxSlotIfPrimitive(codeBuilder, tailType);
                                        }
                                    } else if (isPrimitiveTypeName(retType) && ("Object".equals(tailType) || "_".equals(tailType))) {
                                        unboxIfNeeded(ctx, retType);
                                    }
                                }
                                switch (retType) {
                                    case "Unit" -> codeBuilder.return_();
                                    case "Int", "Bool" -> codeBuilder.ireturn();
                                    case "Long" -> codeBuilder.lreturn();
                                    case "Float" -> codeBuilder.freturn();
                                    case "Double" -> codeBuilder.dreturn();
                                    default -> {
                                        ClassDesc expectedRetDesc = typeToClassDesc(fn.returnType());
                                        if (!expectedRetDesc.isPrimitive() && !expectedRetDesc.equals(ConstantDescs.CD_Object)) {
                                            codeBuilder.checkcast(expectedRetDesc);
                                        }
                                        codeBuilder.areturn();
                                    }
                                }
                            }
                        });
                    });

                    // Emit any synthetic lambda and fork task methods collected during generation
                    int lambdaIdx = 0;
                    int forkIdx = 0;
                    while (lambdaIdx < pendingLambdas.size() || forkIdx < pendingForks.size()) {
                        while (lambdaIdx < pendingLambdas.size()) {
                            emitPendingLambda(classBuilder, classDesc, pendingLambdas.get(lambdaIdx++));
                        }
                        while (forkIdx < pendingForks.size()) {
                            emitPendingFork(classBuilder, classDesc, pendingForks.get(forkIdx++));
                        }
                    }
                }
                
                if (fn.params().isEmpty() && getTypeName(fn.returnType()).equals("Int")) {
                    var mainDesc = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String.arrayType());
                    classBuilder.withMethod("main", mainDesc, ACC_PUBLIC | ACC_STATIC, mb -> {
                        mb.withCode(codeBuilder -> {
                            codeBuilder.invokestatic(classDesc, "invoke", methodDesc);
                            codeBuilder.invokestatic(ClassDesc.of("java.lang.System"), "exit", 
                                MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int));
                            codeBuilder.return_();
                        });
                    });
                }
            });
        } catch (UncheckedCodeGenException e) {
            throw e.checked;
        }
    }

    private void generateExternFunction(ClassBuilder classBuilder, FnDecl fn, MethodTypeDesc methodDesc) {
        JavaInteropResolver.ResolvedJavaAdapter adapter = typedProgram.resolveJavaAdapter(fn);
        if (adapter == null) {
            throw new UncheckedCodeGenException(new CodeGenException(
                "Missing resolved @java_adapter for extern fn '" + fn.name() + "'"));
        }

        ClassDesc adapterOwner = ClassDesc.ofInternalName(adapter.ownerInternalName());
        MethodTypeDesc adapterMethodDesc = MethodTypeDesc.ofDescriptor(adapter.methodDescriptor());
        int[] paramSlots = new int[fn.params().size()];
        int slotCursor = 0;
        for (int i = 0; i < fn.params().size(); i++) {
            paramSlots[i] = slotCursor;
            String pTypeName = getTypeName(fn.params().get(i).type());
            slotCursor += ("Long".equals(pTypeName) || "Double".equals(pTypeName)) ? 2 : 1;
        }
        final int firstFreeSlot = slotCursor;

        classBuilder.withMethod("invoke", methodDesc, ACC_PUBLIC | ACC_STATIC, mb -> {
            mb.withCode(codeBuilder -> {
                TypeExpr retCarrier = typeNormalizer.unwrapToCarrier(fn.returnType());
                boolean isUserDefinedRetEnum = typedProgram.resolveTypeTarget(fn.returnType()) instanceof EnumDecl
                    || typedProgram.resolveTypeTarget(retCarrier) instanceof EnumDecl;
                String javaRetDesc = adapter.returnDescriptor();

                if (!isUserDefinedRetEnum && retCarrier instanceof GenericTypeExpr g && "Result".equals(g.name()) && !g.typeArgs().isEmpty()) {
                    TypeExpr innerCarrier = typeNormalizer.unwrapToCarrier(g.typeArgs().get(0));
                    boolean innerIsUserEnum = typedProgram.resolveTypeTarget(g.typeArgs().get(0)) instanceof EnumDecl
                        || typedProgram.resolveTypeTarget(innerCarrier) instanceof EnumDecl;
                    boolean innerIsOption = !innerIsUserEnum && innerCarrier instanceof GenericTypeExpr ig && "Option".equals(ig.name());
                    int rawSlot = firstFreeSlot;
                    int rawWidth = ("J".equals(javaRetDesc) || "D".equals(javaRetDesc)) ? 2 : ("V".equals(javaRetDesc) ? 0 : 1);
                    int exSlot = firstFreeSlot + rawWidth;

                    ClassDesc entryDesc = ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry");
                    ClassDesc adapterErrDesc = ClassDesc.of("yame.runtime.AdapterError");

                    codeBuilder.trying(
                        tryCode -> {
                            emitMarshaledExternArgs(tryCode, fn, adapter, paramSlots);
                            tryCode.invokestatic(adapterOwner, adapter.methodName(), adapterMethodDesc, adapter.isInterface());
                            switch (javaRetDesc) {
                                case "V" -> {}
                                case "I", "Z", "B" -> tryCode.istore(rawSlot);
                                case "J" -> tryCode.lstore(rawSlot);
                                case "F" -> tryCode.fstore(rawSlot);
                                case "D" -> tryCode.dstore(rawSlot);
                                default -> tryCode.astore(rawSlot);
                            }
                        },
                        catchBuilder -> catchBuilder.catching(ClassDesc.of("java.lang.Throwable"), catchCode -> {
                            catchCode.astore(exSlot);

                            var notError = catchCode.newLabel();
                            catchCode.aload(exSlot);
                            catchCode.instanceOf(ClassDesc.of("java.lang.Error"));
                            catchCode.ifeq(notError);
                            catchCode.aload(exSlot);
                            catchCode.checkcast(ClassDesc.of("java.lang.Error"));
                            catchCode.athrow();
                            catchCode.labelBinding(notError);

                            var notInterrupted = catchCode.newLabel();
                            catchCode.aload(exSlot);
                            catchCode.instanceOf(ClassDesc.of("java.lang.InterruptedException"));
                            catchCode.ifeq(notInterrupted);
                            catchCode.invokestatic(ClassDesc.of("java.lang.Thread"), "currentThread",
                                MethodTypeDesc.of(ClassDesc.of("java.lang.Thread")));
                            catchCode.invokevirtual(ClassDesc.of("java.lang.Thread"), "interrupt",
                                MethodTypeDesc.of(ConstantDescs.CD_void));
                            catchCode.aload(exSlot);
                            catchCode.checkcast(ClassDesc.of("java.lang.InterruptedException"));
                            catchCode.athrow();
                            catchCode.labelBinding(notInterrupted);

                            catchCode.new_(entryDesc);
                            catchCode.dup();
                            catchCode.ldc("Err");
                            catchCode.new_(adapterErrDesc);
                            catchCode.dup();
                            catchCode.aload(exSlot);
                            catchCode.invokevirtual(ConstantDescs.CD_Object, "getClass",
                                MethodTypeDesc.of(ClassDesc.of("java.lang.Class")));
                            catchCode.invokevirtual(ClassDesc.of("java.lang.Class"), "getName",
                                MethodTypeDesc.of(ConstantDescs.CD_String));
                            catchCode.aload(exSlot);
                            catchCode.invokevirtual(ClassDesc.of("java.lang.Throwable"), "getMessage",
                                MethodTypeDesc.of(ConstantDescs.CD_String));
                            catchCode.invokespecial(adapterErrDesc, ConstantDescs.INIT_NAME,
                                MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String, ConstantDescs.CD_String));
                            catchCode.invokespecial(entryDesc, ConstantDescs.INIT_NAME,
                                MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object));
                            catchCode.areturn();
                        })
                    );

                    // Outside try/catch: marshal normal return into Result.Ok(...)
                    // Non-null contract violations throw IllegalStateException here (not caught into Err).
                    int boxedValSlot = exSlot + 1;
                    switch (javaRetDesc) {
                        case "V" -> codeBuilder.aconst_null();
                        case "I" -> {
                            codeBuilder.iload(rawSlot);
                            codeBuilder.invokestatic(ClassDesc.of("java.lang.Integer"), "valueOf",
                                MethodTypeDesc.of(ClassDesc.of("java.lang.Integer"), ConstantDescs.CD_int));
                        }
                        case "Z" -> {
                            codeBuilder.iload(rawSlot);
                            codeBuilder.invokestatic(ClassDesc.of("java.lang.Boolean"), "valueOf",
                                MethodTypeDesc.of(ClassDesc.of("java.lang.Boolean"), ConstantDescs.CD_boolean));
                        }
                        case "B" -> {
                            codeBuilder.iload(rawSlot);
                            codeBuilder.invokestatic(ClassDesc.of("java.lang.Byte"), "valueOf",
                                MethodTypeDesc.of(ClassDesc.of("java.lang.Byte"), ConstantDescs.CD_byte));
                        }
                        case "J" -> {
                            codeBuilder.lload(rawSlot);
                            codeBuilder.invokestatic(ClassDesc.of("java.lang.Long"), "valueOf",
                                MethodTypeDesc.of(ClassDesc.of("java.lang.Long"), ConstantDescs.CD_long));
                        }
                        case "F" -> {
                            codeBuilder.fload(rawSlot);
                            codeBuilder.invokestatic(ClassDesc.of("java.lang.Float"), "valueOf",
                                MethodTypeDesc.of(ClassDesc.of("java.lang.Float"), ConstantDescs.CD_float));
                        }
                        case "D" -> {
                            codeBuilder.dload(rawSlot);
                            codeBuilder.invokestatic(ClassDesc.of("java.lang.Double"), "valueOf",
                                MethodTypeDesc.of(ClassDesc.of("java.lang.Double"), ConstantDescs.CD_double));
                        }
                        default -> {
                            codeBuilder.aload(rawSlot);
                            if (innerIsOption) {
                                codeBuilder.invokestatic(ClassDesc.of("java.util.Optional"), "ofNullable",
                                    MethodTypeDesc.of(ClassDesc.of("java.util.Optional"), ConstantDescs.CD_Object));
                            } else {
                                emitNonNullCheck(codeBuilder, fn.name());
                            }
                        }
                    }
                    codeBuilder.astore(boxedValSlot);
                    codeBuilder.new_(entryDesc);
                    codeBuilder.dup();
                    codeBuilder.ldc("Ok");
                    codeBuilder.aload(boxedValSlot);
                    codeBuilder.invokespecial(entryDesc, ConstantDescs.INIT_NAME,
                        MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object));
                    codeBuilder.areturn();
                } else if (!isUserDefinedRetEnum && retCarrier instanceof GenericTypeExpr g && "Option".equals(g.name())) {
                    emitMarshaledExternArgs(codeBuilder, fn, adapter, paramSlots);
                    codeBuilder.invokestatic(adapterOwner, adapter.methodName(), adapterMethodDesc, adapter.isInterface());
                    codeBuilder.invokestatic(ClassDesc.of("java.util.Optional"), "ofNullable",
                        MethodTypeDesc.of(ClassDesc.of("java.util.Optional"), ConstantDescs.CD_Object));
                    codeBuilder.areturn();
                } else {
                    emitMarshaledExternArgs(codeBuilder, fn, adapter, paramSlots);
                    codeBuilder.invokestatic(adapterOwner, adapter.methodName(), adapterMethodDesc, adapter.isInterface());
                    switch (javaRetDesc) {
                        case "V" -> codeBuilder.return_();
                        case "I", "Z", "B" -> codeBuilder.ireturn();
                        case "J" -> codeBuilder.lreturn();
                        case "F" -> codeBuilder.freturn();
                        case "D" -> codeBuilder.dreturn();
                        default -> {
                            emitNonNullCheck(codeBuilder, fn.name());
                            String yameRetName = getTypeName(fn.returnType());
                            switch (yameRetName) {
                                case "Int" -> {
                                    codeBuilder.checkcast(ClassDesc.of("java.lang.Integer"));
                                    codeBuilder.invokevirtual(ClassDesc.of("java.lang.Integer"), "intValue",
                                        MethodTypeDesc.of(ConstantDescs.CD_int));
                                    codeBuilder.ireturn();
                                }
                                case "Bool" -> {
                                    codeBuilder.checkcast(ClassDesc.of("java.lang.Boolean"));
                                    codeBuilder.invokevirtual(ClassDesc.of("java.lang.Boolean"), "booleanValue",
                                        MethodTypeDesc.of(ConstantDescs.CD_boolean));
                                    codeBuilder.ireturn();
                                }
                                case "Long" -> {
                                    codeBuilder.checkcast(ClassDesc.of("java.lang.Long"));
                                    codeBuilder.invokevirtual(ClassDesc.of("java.lang.Long"), "longValue",
                                        MethodTypeDesc.of(ConstantDescs.CD_long));
                                    codeBuilder.lreturn();
                                }
                                case "Float" -> {
                                    codeBuilder.checkcast(ClassDesc.of("java.lang.Float"));
                                    codeBuilder.invokevirtual(ClassDesc.of("java.lang.Float"), "floatValue",
                                        MethodTypeDesc.of(ConstantDescs.CD_float));
                                    codeBuilder.freturn();
                                }
                                case "Double" -> {
                                    codeBuilder.checkcast(ClassDesc.of("java.lang.Double"));
                                    codeBuilder.invokevirtual(ClassDesc.of("java.lang.Double"), "doubleValue",
                                        MethodTypeDesc.of(ConstantDescs.CD_double));
                                    codeBuilder.dreturn();
                                }
                                default -> codeBuilder.areturn();
                            }
                        }
                    }
                }
            });
        });
    }

    private void emitNonNullCheck(CodeBuilder code, String fnName) {
        var nonNull = code.newLabel();
        code.dup();
        code.ifnonnull(nonNull);
        code.pop();
        code.new_(ClassDesc.of("java.lang.IllegalStateException"));
        code.dup();
        code.ldc("Null returned from non-null @java_adapter: " + fnName);
        code.invokespecial(ClassDesc.of("java.lang.IllegalStateException"), ConstantDescs.INIT_NAME,
            MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String));
        code.athrow();
        code.labelBinding(nonNull);
    }

    private void emitMarshaledExternArgs(
        CodeBuilder code,
        FnDecl fn,
        JavaInteropResolver.ResolvedJavaAdapter adapter,
        int[] paramSlots
    ) {
        for (int i = 0; i < fn.params().size(); i++) {
            TypeExpr carrier = typeNormalizer.unwrapToCarrier(fn.params().get(i).type());
            String javaDesc = adapter.paramDescriptors().get(i);
            int slot = paramSlots[i];
            switch (carrier) {
                case SimpleTypeExpr s -> {
                    switch (s.name()) {
                        case "Int" -> {
                            code.iload(slot);
                            if ("Ljava/lang/Integer;".equals(javaDesc)) {
                                code.invokestatic(ClassDesc.of("java.lang.Integer"), "valueOf",
                                    MethodTypeDesc.of(ClassDesc.of("java.lang.Integer"), ConstantDescs.CD_int));
                            }
                        }
                        case "Long" -> {
                            code.lload(slot);
                            if ("Ljava/lang/Long;".equals(javaDesc)) {
                                code.invokestatic(ClassDesc.of("java.lang.Long"), "valueOf",
                                    MethodTypeDesc.of(ClassDesc.of("java.lang.Long"), ConstantDescs.CD_long));
                            }
                        }
                        case "Bool" -> {
                            code.iload(slot);
                            if ("Ljava/lang/Boolean;".equals(javaDesc)) {
                                code.invokestatic(ClassDesc.of("java.lang.Boolean"), "valueOf",
                                    MethodTypeDesc.of(ClassDesc.of("java.lang.Boolean"), ConstantDescs.CD_boolean));
                            }
                        }
                        case "Byte" -> {
                            code.iload(slot);
                            if ("Ljava/lang/Byte;".equals(javaDesc)) {
                                code.invokestatic(ClassDesc.of("java.lang.Byte"), "valueOf",
                                    MethodTypeDesc.of(ClassDesc.of("java.lang.Byte"), ConstantDescs.CD_byte));
                            }
                        }
                        case "Float" -> {
                            code.fload(slot);
                            if ("Ljava/lang/Float;".equals(javaDesc)) {
                                code.invokestatic(ClassDesc.of("java.lang.Float"), "valueOf",
                                    MethodTypeDesc.of(ClassDesc.of("java.lang.Float"), ConstantDescs.CD_float));
                            }
                        }
                        case "Double" -> {
                            code.dload(slot);
                            if ("Ljava/lang/Double;".equals(javaDesc)) {
                                code.invokestatic(ClassDesc.of("java.lang.Double"), "valueOf",
                                    MethodTypeDesc.of(ClassDesc.of("java.lang.Double"), ConstantDescs.CD_double));
                            }
                        }
                        default -> {
                            code.aload(slot);
                            if (!"Ljava/lang/String;".equals(javaDesc) && !"Ljava/lang/Object;".equals(javaDesc)) {
                                code.checkcast(ClassDesc.ofDescriptor(javaDesc));
                            }
                        }
                    }
                }
                case GenericTypeExpr g -> {
                    code.aload(slot);
                    boolean isUserEnum = typedProgram.resolveTypeTarget(fn.params().get(i).type()) instanceof EnumDecl
                        || typedProgram.resolveTypeTarget(carrier) instanceof EnumDecl;
                    if (!isUserEnum && "Option".equals(g.name())) {
                        code.aconst_null();
                        code.invokevirtual(ClassDesc.of("java.util.Optional"), "orElse",
                            MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object));
                    }
                    if (!"Ljava/lang/Object;".equals(javaDesc)) {
                        code.checkcast(ClassDesc.ofDescriptor(javaDesc));
                    }
                }
                case UnitTypeExpr _, CapabilityTypeExpr _, CaptureSetTypeExpr _,
                     RefinedTypeExpr _, RangeTypeExpr _, FunctionTypeExpr _, TupleTypeExpr _ -> {
                    code.aload(slot);
                    if (!"Ljava/lang/Object;".equals(javaDesc)) {
                        code.checkcast(ClassDesc.ofDescriptor(javaDesc));
                    }
                }
            }
        }
    }

    private void emitPendingLambda(ClassBuilder classBuilder, ClassDesc classDesc, PendingLambda pl) {
        classBuilder.withMethod(pl.methodName(), pl.methodType(), ACC_PRIVATE | ACC_STATIC, mb -> {
            mb.withCode(codeBuilder -> {
                var lCtx = new CodeGenContext(codeBuilder, null, classDesc);
                for (var cap : pl.captures()) {
                    lCtx.allocateLocal(cap.name(), cap.typeName());
                    if (cap.taskInnerType() != null) {
                        lCtx.taskInnerTypes.put(cap.name(), cap.taskInnerType());
                    }
                    if (cap.resultOkType() != null) {
                        lCtx.resultOkTypes.put(cap.name(), cap.resultOkType());
                    }
                    if (cap.fnReturnType() != null) {
                        lCtx.fnReturnTypes.put(cap.name(), cap.fnReturnType());
                    }
                    if (cap.wrappedInnerType() != null) {
                        lCtx.wrappedInnerTypes.put(cap.name(), cap.wrappedInnerType());
                    }
                    if (cap.localTypeExpr() != null) {
                        lCtx.localTypeExprs.put(cap.name(), cap.localTypeExpr());
                    }
                }
                List<Integer> rawParamSlots = new ArrayList<>();
                for (int pi = 0; pi < pl.lambda().params().size(); pi++) {
                    rawParamSlots.add(lCtx.allocateLocal("$rawParam$" + pi, "Object"));
                }
                for (int pi = 0; pi < pl.lambda().params().size(); pi++) {
                    var p = pl.lambda().params().get(pi);
                    String pType = p.type() != null ? getTypeName(p.type()) : "Object";
                    if (pType.equals("Int") || pType.equals("Bool") || pType.equals("Long")
                        || pType.equals("Float") || pType.equals("Double")) {
                        codeBuilder.aload(rawParamSlots.get(pi));
                        unboxIfNeeded(lCtx, pType);
                        int pSlot = lCtx.allocateLocal(p.name(), pType);
                        storeSlot(codeBuilder, pSlot, pType);
                    } else if (!pType.equals("Object") && !pType.equals("Unit")) {
                        codeBuilder.aload(rawParamSlots.get(pi));
                        unboxIfNeeded(lCtx, pType);
                        int pSlot = lCtx.allocateLocal(p.name(), pType);
                        codeBuilder.astore(pSlot);
                    } else {
                        lCtx.locals.put(p.name(), rawParamSlots.get(pi));
                        lCtx.localTypes.put(p.name(), pType);
                    }
                    if (p.type() != null) {
                        TypeExpr resolvedParam = typeNormalizer.unwrapToCarrier(p.type());
                        lCtx.localTypeExprs.put(p.name(), resolvedParam);
                        if (resolvedParam instanceof GenericTypeExpr gen && !gen.typeArgs().isEmpty()) {
                            if (gen.name().equals("Untrusted") || gen.name().equals("Validated")) {
                                lCtx.wrappedInnerTypes.put(p.name(), getTypeName(gen.typeArgs().get(0)));
                            }
                        } else if (resolvedParam instanceof FunctionTypeExpr fnType) {
                            lCtx.fnReturnTypes.put(p.name(), getTypeName(fnType.returnType()));
                        }
                    }
                }
                generateBlock(lCtx, pl.lambda().body());
                if (!lCtx.hasReturn) {
                    var retDesc = pl.methodType().returnType();
                    if (retDesc.equals(ConstantDescs.CD_void)) {
                        codeBuilder.return_();
                    } else if (retDesc.equals(ConstantDescs.CD_int) || retDesc.equals(ConstantDescs.CD_boolean)) {
                        codeBuilder.ireturn();
                    } else if (retDesc.equals(ConstantDescs.CD_long)) {
                        codeBuilder.lreturn();
                    } else if (retDesc.equals(ConstantDescs.CD_float)) {
                        codeBuilder.freturn();
                    } else if (retDesc.equals(ConstantDescs.CD_double)) {
                        codeBuilder.dreturn();
                    } else {
                        if (pl.lambda().body().tailExpr() == null
                            || inferTypeName(lCtx, pl.lambda().body().tailExpr()).equals("Unit")) {
                            codeBuilder.aconst_null();
                        } else {
                            boxIfPrimitive(lCtx, pl.lambda().body().tailExpr());
                        }
                        codeBuilder.areturn();
                    }
                }
            });
        });
    }

    private void emitPendingFork(ClassBuilder classBuilder, ClassDesc classDesc, PendingFork pf) {
        classBuilder.withMethod(pf.methodName(), pf.methodType(), ACC_PRIVATE | ACC_STATIC, mb -> {
            mb.withCode(codeBuilder -> {
                var fCtx = new CodeGenContext(codeBuilder, null, classDesc);
                for (var cap : pf.captures()) {
                    fCtx.allocateLocal(cap.name(), cap.typeName());
                    if (cap.taskInnerType() != null) {
                        fCtx.taskInnerTypes.put(cap.name(), cap.taskInnerType());
                    }
                    if (cap.resultOkType() != null) {
                        fCtx.resultOkTypes.put(cap.name(), cap.resultOkType());
                    }
                    if (cap.fnReturnType() != null) {
                        fCtx.fnReturnTypes.put(cap.name(), cap.fnReturnType());
                    }
                    if (cap.wrappedInnerType() != null) {
                        fCtx.wrappedInnerTypes.put(cap.name(), cap.wrappedInnerType());
                    }
                    if (cap.localTypeExpr() != null) {
                        fCtx.localTypeExprs.put(cap.name(), cap.localTypeExpr());
                    }
                }
                generateBlock(fCtx, pf.fork().body());
                if (!fCtx.hasReturn) {
                    if (pf.fork().body().tailExpr() == null
                        || inferTypeName(fCtx, pf.fork().body().tailExpr()).equals("Unit")) {
                        codeBuilder.aconst_null();
                    } else {
                        boxIfPrimitive(fCtx, pf.fork().body().tailExpr());
                    }
                    codeBuilder.areturn();
                }
            });
        });
    }
    
    private MethodTypeDesc buildMethodDescriptor(FnDecl fn) {
        var paramTypes = fn.params().stream()
            .map(p -> typeToClassDesc(p.type()))
            .toArray(ClassDesc[]::new);
        var returnType = typeToClassDesc(fn.returnType());
        return MethodTypeDesc.of(returnType, paramTypes);
    }
    
    private ClassDesc typeToClassDesc(TypeExpr type) {
        TopLevelDecl directTarget = typedProgram.resolveTypeTarget(type);
        if (directTarget instanceof RecordDecl r) {
            return classDescForDecl(r, r.name());
        } else if (directTarget instanceof DataDecl d) {
            return classDescForDecl(d, d.name());
        } else if (directTarget instanceof EnumDecl e) {
            return classDescForDecl(e, e.name());
        } else if (directTarget instanceof ProtocolDecl) {
            return CD_PROTOCOL_TOKEN;
        }

        TypeExpr resolved = typeNormalizer.unwrapToCarrier(type);
        TopLevelDecl resolvedTarget = typedProgram.resolveTypeTarget(resolved);
        if (resolvedTarget instanceof RecordDecl r) {
            return classDescForDecl(r, r.name());
        } else if (resolvedTarget instanceof DataDecl d) {
            return classDescForDecl(d, d.name());
        } else if (resolvedTarget instanceof EnumDecl e) {
            return classDescForDecl(e, e.name());
        } else if (resolvedTarget instanceof ProtocolDecl) {
            return CD_PROTOCOL_TOKEN;
        }

        return switch (resolved) {
            case SimpleTypeExpr simple -> switch (simple.name()) {
                case "Int" -> ConstantDescs.CD_int;
                case "Long" -> ConstantDescs.CD_long;
                case "Float" -> ConstantDescs.CD_float;
                case "Double" -> ConstantDescs.CD_double;
                case "Bool" -> ConstantDescs.CD_boolean;
                case "String" -> ConstantDescs.CD_String;
                case "Unit" -> ConstantDescs.CD_void;
                case "Secret" -> ClassDesc.of("yame.runtime.SecretValue");
                case "Budget" -> ClassDesc.of("yame.runtime.Budget");
                case "Untrusted" -> CD_UNTRUSTED_VALUE;
                case "Validated" -> CD_VALIDATED_VALUE;
                case "Pair" -> ClassDesc.of("yame.runtime.Pair");
                case "Task" -> ClassDesc.of("yame.runtime.ScopeRuntime$TaskHandle");
                case "AdapterError" -> CD_ADAPTER_ERROR;
                case "ValidationError" -> {
                    if (isLegacyUntypedMode()) {
                        TopLevelDecl shadowed = findUserTypeInCurrentScope("ValidationError");
                        if (shadowed instanceof RecordDecl r) yield classDescForDecl(r, r.name());
                        if (shadowed instanceof DataDecl d) yield classDescForDecl(d, d.name());
                        if (shadowed instanceof EnumDecl e) yield classDescForDecl(e, e.name());
                    }
                    yield CD_VALIDATION_ERROR;
                }
                case "_", "RefinementError", "OverflowError", "RangeError", "IndexError", "TaskError", "ScopeError", "Bytes", "Arena" -> ConstantDescs.CD_Object;
                default -> {
                    RecordDecl r = findRecord(simple.name());
                    if (r != null) yield classDescForDecl(r, r.name());
                    DataDecl d = findData(simple.name());
                    if (d != null) yield classDescForDecl(d, d.name());
                    EnumDecl e = findEnum(simple.name());
                    if (e != null) yield classDescForDecl(e, e.name());
                    ProtocolDecl p = findProtocol(simple.name());
                    if (p != null) yield CD_PROTOCOL_TOKEN;
                    String shortName = simple.name().contains(".")
                        ? simple.name().substring(simple.name().lastIndexOf('.') + 1)
                        : simple.name();
                    String prefix = currentModule.isEmpty() ? "" : currentModule.replace('.', '/') + "/";
                    yield ClassDesc.ofInternalName(prefix + shortName);
                }
            };
            case GenericTypeExpr generic -> switch (generic.name()) {
                case "Result" -> {
                    boolean legacyMode = typedProgram.qualifiedFnDecls().isEmpty()
                        && typedProgram.qualifiedEnumDecls().isEmpty();
                    EnumDecl curResult = legacyMode ? findEnumInCurrentModule("Result") : null;
                    yield curResult != null
                        ? classDescForDecl(curResult, "Result")
                        : ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry");
                }
                case "Option" -> {
                    boolean legacyMode = typedProgram.qualifiedFnDecls().isEmpty()
                        && typedProgram.qualifiedEnumDecls().isEmpty();
                    EnumDecl curOption = legacyMode ? findEnumInCurrentModule("Option") : null;
                    yield curOption != null
                        ? classDescForDecl(curOption, "Option")
                        : ClassDesc.of("java.util.Optional");
                }
                case "List" -> ClassDesc.of("java.util.List");
                case "Map" -> ClassDesc.of("java.util.Map");
                case "Secret" -> ClassDesc.of("yame.runtime.SecretValue");
                case "Budget" -> ClassDesc.of("yame.runtime.Budget");
                case "Untrusted" -> CD_UNTRUSTED_VALUE;
                case "Validated" -> CD_VALIDATED_VALUE;
                case "Pair" -> ClassDesc.of("yame.runtime.Pair");
                case "Task" -> ClassDesc.of("yame.runtime.ScopeRuntime$TaskHandle");
                default -> {
                    ProtocolDecl p = findProtocol(generic.name());
                    if (p != null) yield CD_PROTOCOL_TOKEN;
                    yield ConstantDescs.CD_Object;
                }
            };
            case UnitTypeExpr _ -> ConstantDescs.CD_void;
            case CapabilityTypeExpr cap -> typeToClassDesc(cap.inner());
            case CaptureSetTypeExpr _ -> ConstantDescs.CD_Object;
            case RefinedTypeExpr ref -> typeToClassDesc(ref.baseType());
            case RangeTypeExpr rng -> typeToClassDesc(rng.baseType());
            case FunctionTypeExpr fnType -> switch (fnType.paramTypes().size()) {
                case 0 -> ClassDesc.of("java.util.function.Supplier");
                case 1 -> ClassDesc.of("java.util.function.Function");
                case 2 -> ClassDesc.of("java.util.function.BiFunction");
                default -> ConstantDescs.CD_Object;
            };
            case TupleTypeExpr _ -> ClassDesc.of("java.util.List");
        };
    }
    
    private String inferTypeName(CodeGenContext ctx, Expr expr) {
        if (expr == null) return "Unit";
        return switch (expr) {
            case LiteralExpr lit -> switch (lit.kind()) {
                case INT -> "Int";
                case LONG -> "Long";
                case FLOAT -> "Float";
                case DOUBLE -> "Double";
                case BOOL -> "Bool";
                case STRING -> "String";
                case UNIT -> "Unit";
            };
            case IdentExpr ident -> ctx.getLocalType(ident.name());
            case BinaryExpr bin -> {
                TypeExpr typedBin = typedProgram.typeOf(bin);
                if (typedBin != null && !containsPlaceholder(typedBin)) {
                    yield getTypeName(typedBin);
                }
                yield switch (bin.op()) {
                    case ADD, SUB, MUL, DIV, MOD -> inferTypeName(ctx, bin.left());
                    case EQ, NE, LT, LE, GT, GE, AND, OR -> "Bool";
                };
            }
            case UnaryExpr un -> {
                TypeExpr typedUn = typedProgram.typeOf(un);
                if (typedUn != null && !containsPlaceholder(typedUn)) {
                    yield getTypeName(typedUn);
                }
                yield switch (un.op()) {
                    case NEG -> inferTypeName(ctx, un.operand());
                    case NOT -> "Bool";
                };
            }
            case ParenExpr paren -> inferTypeName(ctx, paren.inner());
            case IfExpr ifExpr -> {
                TypeExpr typedIf = typedProgram.typeOf(ifExpr);
                if (typedIf != null && !containsPlaceholder(typedIf)) {
                    yield getTypeName(typedIf);
                }
                if (ifExpr.elseBranch() == null) {
                    yield "Unit";
                }
                String fallback = null;
                if (!blockAlwaysReturns(ifExpr.thenBranch())) {
                    String thenType = inferTypeName(ctx, ifExpr.thenBranch());
                    if ("_".equals(thenType)) {
                        thenType = "Object";
                    }
                    if (!"Object".equals(thenType) && !"Unit".equals(thenType)) {
                        yield thenType;
                    }
                    fallback = thenType;
                }
                if (!exprAlwaysReturns(ifExpr.elseBranch())) {
                    String elseType = inferTypeName(ctx, ifExpr.elseBranch());
                    if ("_".equals(elseType)) {
                        elseType = "Object";
                    }
                    if (!"Object".equals(elseType) && !"Unit".equals(elseType)) {
                        yield elseType;
                    }
                    if (fallback == null || ("Unit".equals(fallback) && !"Unit".equals(elseType))) {
                        fallback = elseType;
                    }
                }
                yield fallback != null ? fallback : "Object";
            }
            case BlockExpr block -> {
                TypeExpr typedBlock = typedProgram.typeOf(block);
                if (typedBlock != null && !containsPlaceholder(typedBlock)) {
                    yield getTypeName(typedBlock);
                }
                yield block.tailExpr() != null ? inferTypeName(ctx, block.tailExpr()) : "Unit";
            }
            case ScopeExpr _ -> "Result";
            case ForkExpr _ -> "Task";
            case ConsumeExpr consume -> inferTypeName(ctx, consume.target());
            case TupleExpr _ -> "Tuple";
            case CallExpr call -> {
                FnDecl resolvedFn = typedProgram.resolveCallTarget(call);
                if (resolvedFn != null) {
                    yield !containsPlaceholder(resolvedFn.returnType())
                        ? getTypeName(resolvedFn.returnType())
                        : "Object";
                }
                TopLevelDecl ctorTarget = typedProgram.resolveCallConstructorTarget(call);
                if (ctorTarget != null) {
                    yield qualifiedDeclName(ctorTarget);
                }
                if (call.callee() instanceof IdentExpr ident) {
                    var name = ident.name();
                    yield switch (name) {
                        case "length" -> "Int";
                        case "isEmpty", "isSome", "isNone", "isOk", "isErr" -> "Bool";
                        case "Ok", "Err", "checkedAdd", "checkedSub", "checkedMul", "toResult", "refine" -> "Result";
                        case "Some", "None", "head", "get", "toOption" -> "Option";
                        case "Nil", "listOf", "Cons" -> "List";
                        case "Budget" -> "Budget";
                        case "getOrElse" -> call.args().size() >= 2 ? inferTypeName(ctx, call.args().get(1)) : "Object";
                        default -> {
                            FnDecl fn = findFunction(name);
                            if (fn != null) {
                                yield getTypeName(fn.returnType());
                            }
                            if (ctx.fnReturnTypes.containsKey(name)) {
                                yield ctx.fnReturnTypes.get(name);
                            }
                            if ("Untrusted".equals(name) && findUserTypeInCurrentScope("Untrusted") == null) {
                                yield "Untrusted";
                            }
                            if ("Validated".equals(name) && findUserTypeInCurrentScope("Validated") == null) {
                                yield "Validated";
                            }
                            if ("ValidationError".equals(name) && !isBuiltinValidationErrorShadowed()) {
                                yield BUILTIN_VALIDATION_ERROR_TYPE;
                            }
                            RecordDecl r = findRecord(name);
                            if (r != null) {
                                yield qualifiedDeclName(r);
                            }
                            DataDecl d = findData(name);
                            if (d != null) {
                                yield qualifiedDeclName(d);
                            }
                            for (var entry : enums.entrySet()) {
                                for (var v : entry.getValue().variants()) {
                                    if (v.name().equals(name)) {
                                        yield qualifiedDeclName(entry.getValue());
                                    }
                                }
                            }
                            TypeExpr typedCall = typedProgram.typeOf(call);
                            yield typedCall != null && !containsPlaceholder(typedCall) ? getTypeName(typedCall) : "Object";
                        }
                    };
                } else if (call.callee() instanceof FieldAccessExpr access) {
                    String targetPath = extractQualifiedPath(access.object());
                    if (targetPath != null) {
                        if (!isShadowedByLocal(ctx, access.object())) {
                            ProtocolDecl staticProto = findProtocol(targetPath);
                            if (staticProto != null) {
                                yield qualifiedDeclName(staticProto);
                            }
                        }
                        if (targetPath.equals("Result") && findEnumInCurrentModule("Result") == null
                            && (access.fieldName().equals("Ok") || access.fieldName().equals("Err"))) {
                            yield "Result";
                        }
                        if (targetPath.equals("Option") && findEnumInCurrentModule("Option") == null
                            && (access.fieldName().equals("Some") || access.fieldName().equals("None"))) {
                            yield "Option";
                        }
                        if (targetPath.equals("Budget") && access.fieldName().equals("split")) {
                            yield "Pair";
                        }
                        if (targetPath.equals("Budget") && access.fieldName().equals("spend")) {
                            yield "Budget";
                        }
                        if (targetPath.equals("Secret") && (access.fieldName().equals("map") || access.fieldName().equals("of"))) {
                            yield "Secret";
                        }
                        if (targetPath.equals("Untrusted") && access.fieldName().equals("of")
                            && findUserTypeInCurrentScope("Untrusted") == null) {
                            yield "Untrusted";
                        }
                        if (targetPath.equals("Validated") && access.fieldName().equals("of")
                            && findUserTypeInCurrentScope("Validated") == null) {
                            yield "Validated";
                        }
                        if (targetPath.equals("List") && !ctx.locals.containsKey("List")
                            && (access.fieldName().equals("map") || access.fieldName().equals("filter")
                                || access.fieldName().equals("append") || access.fieldName().equals("concat")
                                || access.fieldName().equals("reverse"))) {
                            yield "List";
                        }
                        if (targetPath.equals("String")) {
                            if (access.fieldName().equals("join")) yield "String";
                            if (access.fieldName().equals("parseInt") || access.fieldName().equals("parseLong")
                                || access.fieldName().equals("parseDouble")) yield "Option";
                        }
                        if (targetPath.equals("Map") && (access.fieldName().equals("empty") || access.fieldName().equals("of"))) {
                            yield "Map";
                        }
                        if (access.fieldName().equals("fromJson")) {
                            yield "Result";
                        }
                        EnumDecl e = findEnum(targetPath);
                        if (e != null) {
                            yield qualifiedDeclName(e);
                        }
                    }
                    ProtocolDecl instProto = resolveProtocolDeclForExpr(ctx, access.object());
                    if (instProto != null) {
                        String mName = access.fieldName();
                        List<ProtocolDecl.Transition> candidates = collectProtocolTransitions(instProto, mName);
                        if (mName.equals("state") && call.args().isEmpty() && candidates.isEmpty()) {
                            yield "String";
                        }
                        yield qualifiedDeclName(instProto);
                    }
                    String recvType = inferTypeName(ctx, access.object());
                    String mName = access.fieldName();
                    if (recvType.equals("Untrusted") && mName.equals("raw") && call.args().isEmpty()
                        && isBuiltinWrapperObject(ctx, access.object(), "Untrusted")) {
                        TypeExpr typedCall = typedProgram.typeOf(call);
                        if (typedCall != null && !containsPlaceholder(typedCall)) {
                            yield getTypeName(typedCall);
                        }
                        yield resolveWrappedInnerTypeName(ctx, access.object(), "Untrusted");
                    }
                    if (recvType.equals("Validated") && (mName.equals("value") || mName.equals("get"))
                        && call.args().isEmpty() && isBuiltinWrapperObject(ctx, access.object(), "Validated")) {
                        TypeExpr typedCall = typedProgram.typeOf(call);
                        if (typedCall != null && !containsPlaceholder(typedCall)) {
                            yield getTypeName(typedCall);
                        }
                        yield resolveWrappedInnerTypeName(ctx, access.object(), "Validated");
                    }
                    if ((BUILTIN_VALIDATION_ERROR_TYPE.equals(recvType) || "ValidationError".equals(recvType))
                        && (mName.equals("code") || mName.equals("message"))
                        && call.args().isEmpty() && isBuiltinValidationErrorObject(ctx, access.object())) {
                        yield "String";
                    }
                    if (recvType.equals("String")) {
                        switch (mName) {
                            case "length" -> { yield "Int"; }
                            case "isEmpty", "contains", "startsWith", "endsWith" -> { yield "Bool"; }
                            case "trim", "toUpperCase", "toLowerCase", "replace", "toString" -> { yield "String"; }
                            case "split" -> { yield "List"; }
                            case "substring", "indexOf" -> { yield "Option"; }
                            default -> {}
                        }
                    } else if (recvType.equals("Map")) {
                        switch (mName) {
                            case "get" -> { yield "Option"; }
                            case "put", "remove" -> { yield "Map"; }
                            case "containsKey", "isEmpty" -> { yield "Bool"; }
                            case "keys", "values" -> { yield "List"; }
                            case "size" -> { yield "Int"; }
                            default -> {}
                        }
                    } else if (recvType.equals("List") || recvType.equals("Tuple")) {
                        switch (mName) {
                            case "length" -> { yield "Int"; }
                            case "isEmpty", "contains" -> { yield "Bool"; }
                            case "get", "head" -> { yield "Option"; }
                            case "append", "concat", "reverse", "filter" -> {
                                if (recvType.equals("List")) yield "List";
                            }
                            default -> {}
                        }
                    } else if (recvType.equals("Int") || recvType.equals("Long")
                        || recvType.equals("Float") || recvType.equals("Double") || recvType.equals("Bool")) {
                        switch (mName) {
                            case "toInt" -> { yield "Int"; }
                            case "toLong" -> { yield "Long"; }
                            case "toFloat" -> { yield "Float"; }
                            case "toDouble" -> { yield "Double"; }
                            case "isNaN", "isInfinite" -> { yield "Bool"; }
                            case "toString" -> { yield "String"; }
                            default -> {}
                        }
                    }
                    if (mName.equals("split")) {
                        yield "Pair";
                    }
                    if (mName.equals("spend")) {
                        yield "Budget";
                    }
                    if (mName.equals("remaining")) {
                        yield "Long";
                    }
                    if (mName.equals("toJson")) {
                        yield "String";
                    }
                    if (mName.equals("fromJson")) {
                        yield "Result";
                    }
                    if (mName.equals("join")) {
                        yield "Result";
                    }
                }
                TypeExpr typedCall = typedProgram.typeOf(call);
                yield typedCall != null && !containsPlaceholder(typedCall) ? getTypeName(typedCall) : "Object";
            }
            case FieldAccessExpr access -> {
                TypeExpr typedAccess = typedProgram.typeOf(access);
                if (typedAccess != null && !containsPlaceholder(typedAccess)) {
                    yield getTypeName(typedAccess);
                }
                var objType = inferTypeName(ctx, access.object());
                if ("Untrusted".equals(objType) && "raw".equals(access.fieldName())
                    && isBuiltinWrapperObject(ctx, access.object(), "Untrusted")) {
                    yield resolveWrappedInnerTypeName(ctx, access.object(), "Untrusted");
                }
                if ("Validated".equals(objType) && "value".equals(access.fieldName())
                    && isBuiltinWrapperObject(ctx, access.object(), "Validated")) {
                    yield resolveWrappedInnerTypeName(ctx, access.object(), "Validated");
                }
                if ((BUILTIN_VALIDATION_ERROR_TYPE.equals(objType) || "ValidationError".equals(objType))
                    && ("code".equals(access.fieldName()) || "message".equals(access.fieldName()))
                    && isBuiltinValidationErrorObject(ctx, access.object())) {
                    yield "String";
                }
                if ("AdapterError".equals(objType)
                    && ("errorType".equals(access.fieldName()) || "message".equals(access.fieldName()))) {
                    yield "String";
                }
                TypeExpr typedObj = typedProgram.typeOf(access.object());
                TopLevelDecl objDecl = typedObj != null ? typedProgram.resolveTypeTarget(typedObj) : null;
                RecordDecl rec = objDecl instanceof RecordDecl r ? r : findRecord(objType);
                if (rec != null) {
                    for (var p : rec.params()) {
                        if (p.name().equals(access.fieldName())) {
                            yield getTypeName(p.type());
                        }
                    }
                } else {
                    DataDecl data = objDecl instanceof DataDecl d ? d : findData(objType);
                    if (data != null) {
                        for (var f : data.fields()) {
                            if (f.name().equals(access.fieldName())) {
                                yield getTypeName(f.type());
                            }
                        }
                    }
                }
                yield "Object";
            }
            case PropagateExpr prop -> {
                TypeExpr typedProp = typedProgram.typeOf(prop);
                if (typedProp != null && !containsPlaceholder(typedProp)) {
                    yield getTypeName(typedProp);
                }
                if (prop.inner() instanceof CallExpr call) {
                    FnDecl resolvedFn = typedProgram.resolveCallTarget(call);
                    if (resolvedFn != null && typeNormalizer.unwrapToCarrier(resolvedFn.returnType()) instanceof GenericTypeExpr gen
                        && !gen.typeArgs().isEmpty()) {
                        yield getTypeName(gen.typeArgs().get(0));
                    }
                    if (call.callee() instanceof IdentExpr ident) {
                        var name = ident.name();
                        if (name.equals("checkedAdd") || name.equals("checkedSub") || name.equals("checkedMul")) {
                            yield "Int";
                        }
                        FnDecl fn = findFunction(name);
                        if (fn != null && fn.returnType() instanceof GenericTypeExpr gen
                            && !gen.typeArgs().isEmpty()) {
                            yield getTypeName(gen.typeArgs().get(0));
                        }
                    }
                }
                yield inferWrappedInnerType(ctx, prop.inner(), "Ok");
            }
            case MatchExpr matchExpr -> {
                TypeExpr typedMatch = typedProgram.typeOf(matchExpr);
                if (typedMatch != null && !containsPlaceholder(typedMatch)) {
                    yield getTypeName(typedMatch);
                }
                String fallback = null;
                for (var arm : matchExpr.arms()) {
                    if (exprAlwaysReturns(arm.body())) {
                        continue;
                    }
                    String armType = inferTypeName(ctx, arm.body());
                    if ("_".equals(armType)) {
                        armType = "Object";
                    }
                    if (!"Object".equals(armType) && !"Unit".equals(armType)) {
                        yield armType;
                    }
                    if (fallback == null || ("Unit".equals(fallback) && !"Unit".equals(armType))) {
                        fallback = armType;
                    }
                }
                yield fallback != null ? fallback : "Object";
            }
            case ConstructorExpr c -> {
                TopLevelDecl target = typedProgram.resolveConstructorTarget(c);
                if (target != null) yield qualifiedDeclName(target);
                if ("ValidationError".equals(c.typePath()) && !isBuiltinValidationErrorShadowed()) {
                    yield BUILTIN_VALIDATION_ERROR_TYPE;
                }
                RecordDecl r = findRecord(c.typePath());
                if (r != null) yield qualifiedDeclName(r);
                DataDecl d = findData(c.typePath());
                if (d != null) yield qualifiedDeclName(d);
                yield "Object";
            }
            case LambdaExpr lambda -> switch (lambda.params().size()) {
                case 0 -> "Supplier";
                case 1 -> "Function";
                case 2 -> "BiFunction";
                default -> "Object";
            };
            case WhileExpr _ -> "Unit";
            case ForExpr forExpr -> {
                TypeExpr typedFor = typedProgram.typeOf(forExpr);
                if (typedFor != null && !containsPlaceholder(typedFor)) {
                    yield getTypeName(typedFor);
                }
                yield forExpr.hasYield() ? "List" : "Unit";
            }
            case HoleExpr _ -> "Object";
        };
    }

    private TypeExpr resolveExpressionTypeExpr(CodeGenContext ctx, Expr expr) {
        if (expr == null) return null;
        Expr cur = expr;
        while (cur instanceof ParenExpr p) cur = p.inner();
        TypeExpr typed = typedProgram.typeOf(cur);
        if (typed != null && !containsPlaceholder(typed)) {
            return typeNormalizer.unwrapToCarrier(typed);
        }
        return switch (cur) {
            case IdentExpr id -> {
                TypeExpr localType = ctx.localTypeExprs.get(id.name());
                if (localType != null && !containsPlaceholder(localType)) {
                    yield typeNormalizer.unwrapToCarrier(localType);
                }
                yield typed != null ? typeNormalizer.unwrapToCarrier(typed) : null;
            }
            case PropagateExpr prop -> {
                TypeExpr inner = inferWrappedInnerTypeExpr(ctx, prop.inner(), "Ok");
                yield inner != null ? typeNormalizer.unwrapToCarrier(inner)
                    : (typed != null ? typeNormalizer.unwrapToCarrier(typed) : null);
            }
            case CallExpr call -> {
                FnDecl resolvedFn = typedProgram.resolveCallTarget(call);
                if (resolvedFn != null && !containsPlaceholder(resolvedFn.returnType())) {
                    yield typeNormalizer.unwrapToCarrier(resolvedFn.returnType());
                }
                if (call.callee() instanceof IdentExpr id) {
                    String name = id.name();
                    if ((name.equals("Untrusted") || name.equals("Validated"))
                        && typedProgram.resolveCallConstructorTarget(call) == null
                        && findUserTypeInCurrentScope(name) == null
                        && call.args().size() == 1) {
                        TypeExpr argType = resolveExpressionTypeExpr(ctx, call.args().get(0));
                        if (argType == null) {
                            String argTypeName = inferTypeName(ctx, call.args().get(0));
                            if (argTypeName != null && !argTypeName.isEmpty() && !"Object".equals(argTypeName) && !"_".equals(argTypeName)) {
                                argType = new SimpleTypeExpr(argTypeName, call.span());
                            }
                        }
                        if (argType != null) {
                            yield new GenericTypeExpr(name, List.of(argType), call.span());
                        }
                    }
                    FnDecl fn = findFunction(name);
                    if (fn != null && !containsPlaceholder(fn.returnType())) {
                        yield typeNormalizer.unwrapToCarrier(fn.returnType());
                    }
                } else if (call.callee() instanceof FieldAccessExpr access) {
                    String targetPath = extractQualifiedPath(access.object());
                    ProtocolDecl staticProto = targetPath != null && !isShadowedByLocal(ctx, access.object())
                        ? findProtocol(targetPath)
                        : null;
                    if (staticProto != null) {
                        String mName = access.fieldName();
                        List<ProtocolDecl.Transition> candidates = collectProtocolTransitions(staticProto, mName);
                        boolean isFactoryName = mName.equals("start") || mName.equals("init")
                            || mName.equals("open") || mName.equals("new");
                        if (call.args().isEmpty() && (isFactoryName || candidates.isEmpty())) {
                            if (staticProto.initialState() != null && !staticProto.initialState().isEmpty()) {
                                yield new GenericTypeExpr(
                                    qualifiedDeclName(staticProto),
                                    List.of(new SimpleTypeExpr(staticProto.initialState(), call.span())),
                                    call.span()
                                );
                            }
                            yield new SimpleTypeExpr(qualifiedDeclName(staticProto), call.span());
                        }
                        if (call.args().size() == 1 && !candidates.isEmpty()) {
                            String knownFromState = resolveProtocolFromState(ctx, call.args().get(0));
                            String nextState = resolveTransitionToState(candidates, knownFromState);
                            if (nextState != null) {
                                yield new GenericTypeExpr(
                                    qualifiedDeclName(staticProto),
                                    List.of(new SimpleTypeExpr(nextState, call.span())),
                                    call.span()
                                );
                            }
                            yield new SimpleTypeExpr(qualifiedDeclName(staticProto), call.span());
                        }
                    }
                    ProtocolDecl instProto = resolveProtocolDeclForExpr(ctx, access.object());
                    if (instProto != null) {
                        String mName = access.fieldName();
                        List<ProtocolDecl.Transition> candidates = collectProtocolTransitions(instProto, mName);
                        if (mName.equals("state") && call.args().isEmpty() && candidates.isEmpty()) {
                            yield new SimpleTypeExpr("String", call.span());
                        }
                        if (!candidates.isEmpty()) {
                            String knownFromState = resolveProtocolFromState(ctx, access.object());
                            String nextState = resolveTransitionToState(candidates, knownFromState);
                            if (nextState != null) {
                                yield new GenericTypeExpr(
                                    qualifiedDeclName(instProto),
                                    List.of(new SimpleTypeExpr(nextState, call.span())),
                                    call.span()
                                );
                            }
                            yield new SimpleTypeExpr(qualifiedDeclName(instProto), call.span());
                        }
                    }
                    if (("Untrusted".equals(targetPath) || "Validated".equals(targetPath))
                        && "of".equals(access.fieldName())
                        && findUserTypeInCurrentScope(targetPath) == null
                        && call.args().size() == 1) {
                        TypeExpr argType = resolveExpressionTypeExpr(ctx, call.args().get(0));
                        if (argType == null) {
                            String argTypeName = inferTypeName(ctx, call.args().get(0));
                            if (argTypeName != null && !argTypeName.isEmpty() && !"Object".equals(argTypeName) && !"_".equals(argTypeName)) {
                                argType = new SimpleTypeExpr(argTypeName, call.span());
                            }
                        }
                        if (argType != null) {
                            yield new GenericTypeExpr(targetPath, List.of(argType), call.span());
                        }
                    }
                    String recvType = inferTypeName(ctx, access.object());
                    if ("Untrusted".equals(recvType) && "raw".equals(access.fieldName())
                        && call.args().isEmpty() && isBuiltinWrapperObject(ctx, access.object(), "Untrusted")) {
                        yield resolveWrappedInnerTypeExpr(ctx, access.object(), "Untrusted");
                    }
                    if ("Validated".equals(recvType)
                        && ("value".equals(access.fieldName()) || "get".equals(access.fieldName()))
                        && call.args().isEmpty() && isBuiltinWrapperObject(ctx, access.object(), "Validated")) {
                        yield resolveWrappedInnerTypeExpr(ctx, access.object(), "Validated");
                    }
                }
                yield typed != null ? typeNormalizer.unwrapToCarrier(typed) : null;
            }
            case FieldAccessExpr access -> {
                String objType = inferTypeName(ctx, access.object());
                if ("Untrusted".equals(objType) && "raw".equals(access.fieldName())
                    && isBuiltinWrapperObject(ctx, access.object(), "Untrusted")) {
                    yield resolveWrappedInnerTypeExpr(ctx, access.object(), "Untrusted");
                }
                if ("Validated".equals(objType) && "value".equals(access.fieldName())
                    && isBuiltinWrapperObject(ctx, access.object(), "Validated")) {
                    yield resolveWrappedInnerTypeExpr(ctx, access.object(), "Validated");
                }
                TypeExpr typedObj = typedProgram.typeOf(access.object());
                TopLevelDecl objDecl = typedObj != null ? typedProgram.resolveTypeTarget(typedObj) : null;
                RecordDecl rec = objDecl instanceof RecordDecl r ? r : findRecord(objType);
                if (rec != null) {
                    for (var p : rec.params()) {
                        if (p.name().equals(access.fieldName())) {
                            yield typeNormalizer.unwrapToCarrier(p.type());
                        }
                    }
                }
                DataDecl data = objDecl instanceof DataDecl d ? d : findData(objType);
                if (data != null) {
                    for (var f : data.fields()) {
                        if (f.name().equals(access.fieldName())) {
                            yield typeNormalizer.unwrapToCarrier(f.type());
                        }
                    }
                }
                yield typed != null ? typeNormalizer.unwrapToCarrier(typed) : null;
            }
            case BlockExpr block -> block.tailExpr() != null
                ? resolveExpressionTypeExpr(ctx, block.tailExpr())
                : (typed != null ? typeNormalizer.unwrapToCarrier(typed) : null);
            case IfExpr ifExpr -> {
                if (!blockAlwaysReturns(ifExpr.thenBranch())) {
                    TypeExpr t = resolveExpressionTypeExpr(ctx, ifExpr.thenBranch());
                    if (t != null && !containsPlaceholder(t)) yield t;
                }
                if (ifExpr.elseBranch() != null && !exprAlwaysReturns(ifExpr.elseBranch())) {
                    TypeExpr e = resolveExpressionTypeExpr(ctx, ifExpr.elseBranch());
                    if (e != null && !containsPlaceholder(e)) yield e;
                }
                yield typed != null ? typeNormalizer.unwrapToCarrier(typed) : null;
            }
            case MatchExpr matchExpr -> {
                for (var arm : matchExpr.arms()) {
                    if (!exprAlwaysReturns(arm.body())) {
                        TypeExpr armT = resolveExpressionTypeExpr(ctx, arm.body());
                        if (armT != null && !containsPlaceholder(armT)) {
                            yield armT;
                        }
                    }
                }
                yield typed != null ? typeNormalizer.unwrapToCarrier(typed) : null;
            }
            case ConsumeExpr consume -> resolveExpressionTypeExpr(ctx, consume.target());
            case ParenExpr paren -> resolveExpressionTypeExpr(ctx, paren.inner());
            case LiteralExpr _, BinaryExpr _, UnaryExpr _, ConstructorExpr _,
                 ForExpr _, WhileExpr _, LambdaExpr _, ScopeExpr _, ForkExpr _,
                 TupleExpr _, HoleExpr _ -> typed != null ? typeNormalizer.unwrapToCarrier(typed) : null;
        };
    }

    private TypeExpr resolveWrappedInnerTypeExpr(CodeGenContext ctx, Expr expr, String expectedWrapperName) {
        if (expr == null) return null;
        TypeExpr exprType = resolveExpressionTypeExpr(ctx, expr);
        if (exprType != null) {
            TypeExpr carrier = typeNormalizer.unwrapToCarrier(exprType);
            if (carrier instanceof GenericTypeExpr gen && expectedWrapperName.equals(gen.name()) && !gen.typeArgs().isEmpty()) {
                TypeExpr arg = typeNormalizer.resolve(gen.typeArgs().get(0));
                if (arg != null && !(arg instanceof SimpleTypeExpr s && "_".equals(s.name()))) {
                    return arg;
                }
            }
        }
        return null;
    }

    private String resolveWrappedInnerTypeName(CodeGenContext ctx, Expr expr, String expectedWrapperName) {
        TypeExpr inner = resolveWrappedInnerTypeExpr(ctx, expr, expectedWrapperName);
        if (inner != null) {
            return getTypeName(inner);
        }
        if (expr != null) {
            Expr cur = expr;
            while (cur instanceof ParenExpr p) cur = p.inner();
            if (cur instanceof IdentExpr id) {
                String known = ctx.wrappedInnerTypes.get(id.name());
                if (known != null && !known.isEmpty() && !"_".equals(known)) {
                    return known;
                }
            }
        }
        return "Object";
    }

    private TypeExpr extractGenericInnerTypeExpr(TypeExpr containerTypeExpr, String tag) {
        if (containerTypeExpr == null) return null;
        TypeExpr resolved = typeNormalizer.unwrapToCarrier(containerTypeExpr);
        if (resolved instanceof GenericTypeExpr gen) {
            int idx = "Err".equals(tag) ? 1 : 0;
            if (idx < gen.typeArgs().size()) {
                TypeExpr arg = typeNormalizer.resolve(gen.typeArgs().get(idx));
                if (arg != null && !(arg instanceof SimpleTypeExpr s && "_".equals(s.name()))) {
                    return arg;
                }
            }
        }
        return null;
    }

    private void castOrUnboxToType(CodeGenContext ctx, TypeExpr targetTypeExpr, String targetTypeName) {
        String effectiveName = targetTypeName;
        if ((effectiveName == null || effectiveName.isEmpty() || "_".equals(effectiveName)) && targetTypeExpr != null) {
            effectiveName = getTypeName(targetTypeExpr);
        }
        if (effectiveName == null || effectiveName.isEmpty() || "_".equals(effectiveName)
            || "Object".equals(effectiveName) || "Unit".equals(effectiveName)) {
            return;
        }
        if (isPrimitiveTypeName(effectiveName)) {
            unboxIfNeeded(ctx, effectiveName);
            return;
        }
        if (targetTypeExpr != null && !containsPlaceholder(targetTypeExpr)) {
            ClassDesc targetDesc = typeToClassDesc(targetTypeExpr);
            if (!targetDesc.isPrimitive() && !targetDesc.equals(ConstantDescs.CD_Object)) {
                ctx.code.checkcast(targetDesc);
                return;
            }
        }
        unboxIfNeeded(ctx, effectiveName);
    }

    private static boolean blockAlwaysReturns(BlockExpr block) {
        for (var stmt : block.statements()) {
            if (stmtAlwaysReturns(stmt)) {
                return true;
            }
        }
        return block.tailExpr() != null && exprAlwaysReturns(block.tailExpr());
    }

    private static boolean stmtAlwaysReturns(Statement stmt) {
        if (stmt instanceof ReturnStmt) {
            return true;
        }
        if (stmt instanceof ExprStmt exprStmt) {
            return exprAlwaysReturns(exprStmt.expr());
        }
        return false;
    }

    private static boolean exprAlwaysReturns(Expr expr) {
        if (expr instanceof ParenExpr paren) {
            return exprAlwaysReturns(paren.inner());
        }
        if (expr instanceof BlockExpr block) {
            return blockAlwaysReturns(block);
        }
        if (expr instanceof IfExpr ifExpr) {
            return ifExpr.elseBranch() != null
                && blockAlwaysReturns(ifExpr.thenBranch())
                && exprAlwaysReturns(ifExpr.elseBranch());
        }
        if (expr instanceof MatchExpr matchExpr) {
            return !matchExpr.arms().isEmpty()
                && matchExpr.arms().stream().allMatch(arm -> exprAlwaysReturns(arm.body()));
        }
        return false;
    }
    
    private void generateBlock(CodeGenContext ctx, BlockExpr block) {
        for (var stmt : block.statements()) {
            generateStmt(ctx, stmt);
            if (ctx.hasReturn) {
                return;
            }
        }
        
        if (block.tailExpr() != null) {
            generateExpr(ctx, block.tailExpr());
        }
    }
    
    private void recordBindingWrappedMetadata(CodeGenContext ctx, String name, TypeExpr explicitType, Expr initializer) {
        ctx.taskInnerTypes.remove(name);
        ctx.resultOkTypes.remove(name);
        ctx.fnReturnTypes.remove(name);
        ctx.wrappedInnerTypes.remove(name);
        ctx.localTypeExprs.remove(name);
        if (explicitType != null) {
            TypeExpr resolved = typeNormalizer.unwrapToCarrier(explicitType);
            ctx.localTypeExprs.put(name, resolved);
            if (resolved instanceof GenericTypeExpr gen && !gen.typeArgs().isEmpty()) {
                if (gen.name().equals("Task")) {
                    ctx.taskInnerTypes.put(name, getTypeName(gen.typeArgs().get(0)));
                    return;
                }
                if (gen.name().equals("Result") || gen.name().equals("Option")) {
                    ctx.resultOkTypes.put(name, getTypeName(gen.typeArgs().get(0)));
                    return;
                }
                if (gen.name().equals("Untrusted") || gen.name().equals("Validated")) {
                    ctx.wrappedInnerTypes.put(name, getTypeName(gen.typeArgs().get(0)));
                    return;
                }
            }
            if (resolved instanceof FunctionTypeExpr fnType) {
                ctx.fnReturnTypes.put(name, getTypeName(fnType.returnType()));
                return;
            }
        } else if (initializer != null) {
            TypeExpr inferred = resolveExpressionTypeExpr(ctx, initializer);
            if (inferred != null) {
                ctx.localTypeExprs.put(name, inferred);
                if (inferred instanceof GenericTypeExpr gen && !gen.typeArgs().isEmpty()) {
                    if (gen.name().equals("Task")) {
                        ctx.taskInnerTypes.put(name, getTypeName(gen.typeArgs().get(0)));
                    } else if (gen.name().equals("Result") || gen.name().equals("Option")) {
                        ctx.resultOkTypes.put(name, getTypeName(gen.typeArgs().get(0)));
                    } else if (gen.name().equals("Untrusted") || gen.name().equals("Validated")) {
                        ctx.wrappedInnerTypes.put(name, getTypeName(gen.typeArgs().get(0)));
                    }
                } else if (inferred instanceof FunctionTypeExpr fnType) {
                    ctx.fnReturnTypes.put(name, getTypeName(fnType.returnType()));
                }
            }
        }
        Expr unwrapped = initializer;
        while (unwrapped instanceof ParenExpr p) unwrapped = p.inner();
        if (unwrapped instanceof ForkExpr fork) {
            ctx.taskInnerTypes.put(name, inferBlockValueType(ctx, fork.body()));
        } else if (unwrapped instanceof ScopeExpr scope) {
            ctx.resultOkTypes.put(name, inferScopeOkType(ctx, scope));
        } else if (unwrapped instanceof LambdaExpr lam) {
            ctx.fnReturnTypes.put(name, inferLambdaReturnType(ctx, lam));
        } else if (unwrapped instanceof CallExpr call) {
            String inner = inferWrappedInnerType(ctx, call, "Ok");
            if (!inner.equals("Object")) {
                ctx.resultOkTypes.put(name, inner);
            }
            if (call.callee() instanceof IdentExpr id && functions.containsKey(id.name())
                && typeNormalizer.unwrapToCarrier(functions.get(id.name()).returnType()) instanceof FunctionTypeExpr fnType) {
                ctx.fnReturnTypes.put(name, getTypeName(fnType.returnType()));
            }
        } else if (unwrapped instanceof IdentExpr id) {
            if (ctx.taskInnerTypes.containsKey(id.name())) {
                ctx.taskInnerTypes.put(name, ctx.taskInnerTypes.get(id.name()));
            }
            if (ctx.resultOkTypes.containsKey(id.name())) {
                ctx.resultOkTypes.put(name, ctx.resultOkTypes.get(id.name()));
            }
            if (ctx.fnReturnTypes.containsKey(id.name())) {
                ctx.fnReturnTypes.put(name, ctx.fnReturnTypes.get(id.name()));
            }
            if (ctx.wrappedInnerTypes.containsKey(id.name())) {
                ctx.wrappedInnerTypes.put(name, ctx.wrappedInnerTypes.get(id.name()));
            }
        }
    }

    private static boolean containsPlaceholder(TypeExpr type) {
        if (type == null) {
            return true;
        }
        return switch (type) {
            case SimpleTypeExpr s -> "_".equals(s.name());
            case GenericTypeExpr g -> g.typeArgs().stream().anyMatch(Java25CodeGenerator::containsPlaceholder);
            case CapabilityTypeExpr c -> containsPlaceholder(c.inner());
            case RefinedTypeExpr r -> containsPlaceholder(r.baseType());
            case FunctionTypeExpr f -> f.paramTypes().stream().anyMatch(Java25CodeGenerator::containsPlaceholder)
                || containsPlaceholder(f.returnType());
            case TupleTypeExpr t -> t.elements().stream().anyMatch(Java25CodeGenerator::containsPlaceholder);
            case UnitTypeExpr _, CaptureSetTypeExpr _, RangeTypeExpr _ -> false;
        };
    }

    private void generateStmt(CodeGenContext ctx, Statement stmt) {
        switch (stmt) {
            case ValStmt val -> {
                generateExpr(ctx, val.initializer());
                if (ctx.hasReturn) {
                    return;
                }
                var type = val.explicitType();
                var typeName = type != null ? getTypeName(type) : inferTypeName(ctx, val.initializer());
                if ("_".equals(typeName)) {
                    typeName = "Object";
                }
                String initType = inferTypeName(ctx, val.initializer());
                if (isPrimitiveTypeName(typeName) && ("Object".equals(initType) || "_".equals(initType))) {
                    unboxIfNeeded(ctx, typeName);
                }
                int slot = ctx.allocateLocal(val.name(), typeName);
                recordBindingWrappedMetadata(ctx, val.name(), type, val.initializer());
                storeSlot(ctx.code, slot, typeName);
            }
            case VarStmt var -> {
                generateExpr(ctx, var.initializer());
                if (ctx.hasReturn) {
                    return;
                }
                var type = var.explicitType();
                var typeName = type != null ? getTypeName(type) : inferTypeName(ctx, var.initializer());
                if ("_".equals(typeName)) {
                    typeName = "Object";
                }
                String initType = inferTypeName(ctx, var.initializer());
                if (isPrimitiveTypeName(typeName) && ("Object".equals(initType) || "_".equals(initType))) {
                    unboxIfNeeded(ctx, typeName);
                }
                int slot = ctx.allocateLocal(var.name(), typeName);
                recordBindingWrappedMetadata(ctx, var.name(), type, var.initializer());
                storeSlot(ctx.code, slot, typeName);
            }
            case AssignStmt assign -> {
                generateExpr(ctx, assign.value());
                if (ctx.hasReturn) {
                    return;
                }
                Integer slot = ctx.getLocal(assign.name());
                if (slot != null) {
                    var typeName = ctx.getLocalType(assign.name());
                    TypeExpr prevLocalType = ctx.localTypeExprs.get(assign.name());
                    String prevResultOk = ctx.resultOkTypes.get(assign.name());
                    String prevFnReturn = ctx.fnReturnTypes.get(assign.name());
                    String prevTaskInner = ctx.taskInnerTypes.get(assign.name());
                    String prevWrappedInner = ctx.wrappedInnerTypes.get(assign.name());
                    recordBindingWrappedMetadata(ctx, assign.name(), null, assign.value());
                    TypeExpr rhsType = typedProgram.typeOf(assign.value());
                    if (prevLocalType != null && (rhsType == null || containsPlaceholder(rhsType)) && !containsPlaceholder(prevLocalType)) {
                        ctx.localTypeExprs.put(assign.name(), prevLocalType);
                    }
                    String newResultOk = ctx.resultOkTypes.get(assign.name());
                    if (prevResultOk != null && (newResultOk == null || "_".equals(newResultOk) || "Object".equals(newResultOk))) {
                        ctx.resultOkTypes.put(assign.name(), prevResultOk);
                    }
                    String newFnReturn = ctx.fnReturnTypes.get(assign.name());
                    if (prevFnReturn != null && (newFnReturn == null || "_".equals(newFnReturn) || "Object".equals(newFnReturn))) {
                        ctx.fnReturnTypes.put(assign.name(), prevFnReturn);
                    }
                    String newTaskInner = ctx.taskInnerTypes.get(assign.name());
                    if (prevTaskInner != null && (newTaskInner == null || "_".equals(newTaskInner) || "Object".equals(newTaskInner))) {
                        ctx.taskInnerTypes.put(assign.name(), prevTaskInner);
                    }
                    String newWrappedInner = ctx.wrappedInnerTypes.get(assign.name());
                    if (prevWrappedInner != null && (newWrappedInner == null || "_".equals(newWrappedInner) || "Object".equals(newWrappedInner))) {
                        ctx.wrappedInnerTypes.put(assign.name(), prevWrappedInner);
                    }
                    String valType = inferTypeName(ctx, assign.value());
                    if (isPrimitiveTypeName(typeName) && ("Object".equals(valType) || "_".equals(valType))) {
                        unboxIfNeeded(ctx, typeName);
                    }
                    storeSlot(ctx.code, slot, typeName);
                }
            }
            case LetStmt let -> {
                generateExpr(ctx, let.initializer());
                if (ctx.hasReturn) {
                    return;
                }
                var type = let.explicitType();
                var typeName = type != null ? getTypeName(type) : inferTypeName(ctx, let.initializer());
                if ("_".equals(typeName)) {
                    typeName = "Object";
                }
                String initType = inferTypeName(ctx, let.initializer());
                if (isPrimitiveTypeName(typeName) && ("Object".equals(initType) || "_".equals(initType))) {
                    unboxIfNeeded(ctx, typeName);
                }
                int slot = ctx.allocateLocal(let.name(), typeName);
                recordBindingWrappedMetadata(ctx, let.name(), type, let.initializer());
                storeSlot(ctx.code, slot, typeName);
            }
            case TupleDestructureStmt tds -> {
                generateExpr(ctx, tds.initializer());
                if (ctx.hasReturn) {
                    return;
                }
                var initType = inferTypeName(ctx, tds.initializer());
                boolean isPair = initType.equals("Pair") && tds.names().size() == 2;
                if (isPair) {
                    ctx.code.checkcast(ClassDesc.of("yame.runtime.Pair"));
                } else {
                    ctx.code.checkcast(ClassDesc.of("java.util.List"));
                }
                int tupleSlot = ctx.allocateLocal("$tuple$" + ctx.nextSlot, isPair ? "Pair" : "List");
                ctx.code.astore(tupleSlot);
                Expr unwrappedInit = tds.initializer();
                while (unwrappedInit instanceof ParenExpr p) unwrappedInit = p.inner();
                TupleExpr tupleLiteral = unwrappedInit instanceof TupleExpr te ? te : null;
                boolean isBudgetSplit = isPair && isBudgetSplitExpr(unwrappedInit);
                TypeExpr initTypeExpr = typedProgram.typeOf(tds.initializer());
                TypeExpr unwrappedInitType = initTypeExpr != null ? typeNormalizer.unwrapToCarrier(initTypeExpr) : null;
                List<TypeExpr> inferredElemTypes = switch (unwrappedInitType) {
                    case null -> null;
                    case TupleTypeExpr tupleType -> tupleType.elements();
                    case GenericTypeExpr gen when "Pair".equals(gen.name()) -> gen.typeArgs();
                    case SimpleTypeExpr _, GenericTypeExpr _, UnitTypeExpr _, CapabilityTypeExpr _,
                         CaptureSetTypeExpr _, RefinedTypeExpr _, RangeTypeExpr _, FunctionTypeExpr _ -> null;
                };
                for (int i = 0; i < tds.names().size(); i++) {
                    String varName = tds.names().get(i);
                    TypeExpr explicitType = i < tds.explicitTypes().size() ? tds.explicitTypes().get(i) : null;
                    TypeExpr inferredElemType = (inferredElemTypes != null && i < inferredElemTypes.size())
                        ? inferredElemTypes.get(i)
                        : null;
                    TypeExpr elemTypeExpr = explicitType != null ? explicitType : inferredElemType;
                    String varType;
                    if (explicitType != null) {
                        varType = getTypeName(explicitType);
                    } else if (isBudgetSplit) {
                        varType = "Budget";
                    } else if (tupleLiteral != null && i < tupleLiteral.elements().size()) {
                        varType = inferTypeName(ctx, tupleLiteral.elements().get(i));
                    } else if (inferredElemType != null) {
                        varType = getTypeName(typeNormalizer.unwrapToCarrier(inferredElemType));
                    } else {
                        varType = "Object";
                    }
                    if ("_".equals(varType)) {
                        varType = "Object";
                    }
                    ctx.code.aload(tupleSlot);
                    if (isPair) {
                        ctx.code.invokevirtual(
                            ClassDesc.of("yame.runtime.Pair"),
                            i == 0 ? "first" : "second",
                            MethodTypeDesc.of(ConstantDescs.CD_Object)
                        );
                    } else {
                        ctx.code.ldc(i);
                        ctx.code.invokeinterface(
                            ClassDesc.of("java.util.List"),
                            "get",
                            MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_int)
                        );
                    }
                    unboxIfNeeded(ctx, varType);
                    int slot = ctx.allocateLocal(varName, varType);
                    Expr elemInit = (tupleLiteral != null && i < tupleLiteral.elements().size())
                        ? tupleLiteral.elements().get(i)
                        : null;
                    recordBindingWrappedMetadata(ctx, varName, elemTypeExpr, elemInit);
                    storeSlot(ctx.code, slot, varType);
                }
            }
            case InvariantStmt _, ProofStmt _, AssumeStmt _ -> {
                // PROOF-01: Erased completely from runtime bytecode
            }
            case ExprStmt expr -> {
                generateExpr(ctx, expr.expr());
                if (!ctx.hasReturn && (expr.expr() instanceof ScopeExpr || expr.expr() instanceof ForkExpr)) {
                    ctx.code.pop();
                }
            }
            case ReturnStmt ret -> {
                var retType = ctx.fn != null ? getTypeName(ctx.fn.returnType()) : "Object";
                if (ret.value() != null) {
                    generateExpr(ctx, ret.value());
                    if (ctx.hasReturn) {
                        return;
                    }
                    String valType = inferTypeName(ctx, ret.value());
                    if (retType.equals("Object")) {
                        if (valType.equals("Unit")) {
                            ctx.code.aconst_null();
                        } else {
                            boxSlotIfPrimitive(ctx.code, valType);
                        }
                    } else if (isPrimitiveTypeName(retType) && ("Object".equals(valType) || "_".equals(valType))) {
                        unboxIfNeeded(ctx, retType);
                    }
                } else if (retType.equals("Object")) {
                    ctx.code.aconst_null();
                }
                if (!ctx.hasReturn) {
                    if (!ctx.scopeSlots.isEmpty()) {
                        if (retType.equals("Unit")) {
                            emitCancelAndCloseAllScopes(ctx);
                            ctx.code.return_();
                        } else {
                            int tmpRet = ctx.allocateLocal("$ret$" + ctx.nextSlot, retType);
                            storeSlot(ctx.code, tmpRet, retType);
                            emitCancelAndCloseAllScopes(ctx);
                            loadSlot(ctx.code, tmpRet, retType);
                            switch (retType) {
                                case "Int", "Bool" -> ctx.code.ireturn();
                                case "Long" -> ctx.code.lreturn();
                                case "Float" -> ctx.code.freturn();
                                case "Double" -> ctx.code.dreturn();
                                default -> {
                                    if (ctx.fn != null) {
                                        ClassDesc expectedRetDesc = typeToClassDesc(ctx.fn.returnType());
                                        if (!expectedRetDesc.isPrimitive() && !expectedRetDesc.equals(ConstantDescs.CD_Object)) {
                                            ctx.code.checkcast(expectedRetDesc);
                                        }
                                    }
                                    ctx.code.areturn();
                                }
                            }
                        }
                    } else {
                        switch (retType) {
                            case "Unit" -> ctx.code.return_();
                            case "Int", "Bool" -> ctx.code.ireturn();
                            case "Long" -> ctx.code.lreturn();
                            case "Float" -> ctx.code.freturn();
                            case "Double" -> ctx.code.dreturn();
                            default -> {
                                if (ctx.fn != null) {
                                    ClassDesc expectedRetDesc = typeToClassDesc(ctx.fn.returnType());
                                    if (!expectedRetDesc.isPrimitive() && !expectedRetDesc.equals(ConstantDescs.CD_Object)) {
                                        ctx.code.checkcast(expectedRetDesc);
                                    }
                                }
                                ctx.code.areturn();
                            }
                        }
                    }
                    ctx.hasReturn = true;
                }
            }
        }
    }
    
    private void generateExpr(CodeGenContext ctx, Expr expr) {
        switch (expr) {
            case LiteralExpr lit -> generateLiteral(ctx, lit);
            case IdentExpr ident -> generateIdent(ctx, ident);
            case BinaryExpr binary -> generateBinary(ctx, binary);
            case UnaryExpr unary -> generateUnary(ctx, unary);
            case IfExpr ifExpr -> generateIf(ctx, ifExpr);
            case BlockExpr block -> generateBlock(ctx, block);
            case CallExpr call -> generateCall(ctx, call);
            case ConstructorExpr ctor -> generateConstructor(ctx, ctor);
            case MatchExpr matchExpr -> generateMatch(ctx, matchExpr);
            case PropagateExpr prop -> generatePropagate(ctx, prop);
            case FieldAccessExpr access -> generateFieldAccess(ctx, access);
            case ParenExpr paren -> generateExpr(ctx, paren.inner());
            case ForExpr forExpr -> generateFor(ctx, forExpr);
            case WhileExpr whileExpr -> generateWhile(ctx, whileExpr);
            case LambdaExpr lambda -> generateLambda(ctx, lambda);
            case ScopeExpr scope -> generateScope(ctx, scope);
            case ForkExpr fork -> generateFork(ctx, fork);
            case ConsumeExpr consume -> generateExpr(ctx, consume.target());
            case TupleExpr tuple -> generateTuple(ctx, tuple);
            case HoleExpr hole -> throw new IllegalStateException("Hole in codegen: ?" + hole.name());
        }
    }

    private void generateTuple(CodeGenContext ctx, TupleExpr tuple) {
        if (tuple.elements().isEmpty()) {
            ctx.code.invokestatic(
                ClassDesc.of("java.util.List"),
                "of",
                MethodTypeDesc.of(ClassDesc.of("java.util.List")),
                true
            );
            return;
        }
        ctx.code.ldc(tuple.elements().size());
        ctx.code.anewarray(ConstantDescs.CD_Object);
        for (int i = 0; i < tuple.elements().size(); i++) {
            ctx.code.dup();
            ctx.code.ldc(i);
            generateExpr(ctx, tuple.elements().get(i));
            boxIfPrimitive(ctx, tuple.elements().get(i));
            ctx.code.aastore();
        }
        ctx.code.invokestatic(
            ClassDesc.of("java.util.List"),
            "of",
            MethodTypeDesc.of(ClassDesc.of("java.util.List"), ConstantDescs.CD_Object.arrayType()),
            true
        );
    }
    
    private void generateFor(CodeGenContext ctx, ForExpr forExpr) {
        TypeExpr elemTypeExpr = null;
        String elemTypeName = "Object";
        TypeExpr iterType = typedProgram.typeOf(forExpr.iterable());
        if (iterType != null) {
            TypeExpr resolvedIter = typeNormalizer.unwrapToCarrier(iterType);
            if (resolvedIter instanceof GenericTypeExpr g && "List".equals(g.name()) && !g.typeArgs().isEmpty()) {
                elemTypeExpr = typeNormalizer.resolve(g.typeArgs().get(0));
                elemTypeName = getTypeName(elemTypeExpr);
            }
        }
        if ("Object".equals(elemTypeName) && forExpr.iterable() instanceof CallExpr c) {
            if (c.callee() instanceof FieldAccessExpr fa && "split".equals(fa.fieldName())
                && "String".equals(inferTypeName(ctx, fa.object()))) {
                elemTypeName = "String";
            } else if (c.callee() instanceof IdentExpr id && "listOf".equals(id.name()) && !c.args().isEmpty()) {
                elemTypeName = inferTypeName(ctx, c.args().get(0));
            }
        }

        // Generate iterable expression (should be List)
        generateExpr(ctx, forExpr.iterable());
        
        // Store the list in a temp local
        int listSlot = ctx.allocateLocal("$list$" + ctx.nextSlot, "Object");
        ctx.code.astore(listSlot);
        
        // Get iterator: list.iterator()
        ctx.code.aload(listSlot);
        ctx.code.invokeinterface(
            ClassDesc.of("java.util.List"),
            "iterator",
            MethodTypeDesc.of(ClassDesc.of("java.util.Iterator"))
        );
        int iterSlot = ctx.allocateLocal("$iter$" + ctx.nextSlot, "Object");
        ctx.code.astore(iterSlot);
        
        // For yield: create result list
        int resultListSlot = -1;
        if (forExpr.hasYield()) {
            ctx.code.new_(ClassDesc.of("java.util.ArrayList"));
            ctx.code.dup();
            ctx.code.invokespecial(
                ClassDesc.of("java.util.ArrayList"),
                ConstantDescs.INIT_NAME,
                MethodTypeDesc.of(ConstantDescs.CD_void)
            );
            resultListSlot = ctx.allocateLocal("$result$" + ctx.nextSlot, "Object");
            ctx.code.astore(resultListSlot);
        }
        
        var loopStart = ctx.code.newLabel();
        var loopEnd = ctx.code.newLabel();
        
        ctx.code.labelBinding(loopStart);
        
        // Check hasNext()
        ctx.code.aload(iterSlot);
        ctx.code.invokeinterface(
            ClassDesc.of("java.util.Iterator"),
            "hasNext",
            MethodTypeDesc.of(ConstantDescs.CD_boolean)
        );
        ctx.code.ifeq(loopEnd);
        
        // Get next element
        ctx.code.aload(iterSlot);
        ctx.code.invokeinterface(
            ClassDesc.of("java.util.Iterator"),
            "next",
            MethodTypeDesc.of(ConstantDescs.CD_Object)
        );
        
        // Unbox/cast and store loop variable
        if (!"Object".equals(elemTypeName) && !"_".equals(elemTypeName)) {
            unboxIfNeeded(ctx, elemTypeName);
        } else {
            elemTypeName = "Object";
        }
        int elemSlot = ctx.allocateLocal(forExpr.varName(), elemTypeName);
        recordBindingWrappedMetadata(ctx, forExpr.varName(), elemTypeExpr, null);
        storeSlot(ctx.code, elemSlot, elemTypeName);
        
        // Generate body
        generateBlock(ctx, forExpr.body());
        
        if (forExpr.hasYield()) {
            if (forExpr.body().tailExpr() != null) {
                boxSlotIfPrimitive(ctx.code, inferTypeName(ctx, forExpr.body().tailExpr()));
            }
            // Add result to list
            ctx.code.aload(resultListSlot);
            ctx.code.swap();
            ctx.code.invokeinterface(
                ClassDesc.of("java.util.List"),
                "add",
                MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object)
            );
            ctx.code.pop(); // discard boolean result
        }
        
        ctx.code.goto_(loopStart);
        ctx.code.labelBinding(loopEnd);
        
        if (forExpr.hasYield()) {
            // Push result list as return value
            ctx.code.aload(resultListSlot);
        }
    }
    
    private void generateWhile(CodeGenContext ctx, WhileExpr whileExpr) {
        var loopStart = ctx.code.newLabel();
        var loopEnd = ctx.code.newLabel();
        
        ctx.code.labelBinding(loopStart);
        generateExpr(ctx, whileExpr.condition());
        ctx.code.ifeq(loopEnd);
        generateBlock(ctx, whileExpr.body());
        ctx.code.goto_(loopStart);
        ctx.code.labelBinding(loopEnd);
    }
    
    private void generateLambda(CodeGenContext ctx, LambdaExpr lambda) {
        if (ctx.ownerClass == null) {
            throw new IllegalStateException("Lambda outside function context");
        }
        int paramCount = lambda.params().size();
        ClassDesc targetInterface;
        String samName;
        MethodTypeDesc samType;
        switch (paramCount) {
            case 0 -> {
                targetInterface = ClassDesc.of("java.util.function.Supplier");
                samName = "get";
                samType = MethodTypeDesc.of(ConstantDescs.CD_Object);
            }
            case 1 -> {
                targetInterface = ClassDesc.of("java.util.function.Function");
                samName = "apply";
                samType = MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object);
            }
            case 2 -> {
                targetInterface = ClassDesc.of("java.util.function.BiFunction");
                samName = "apply";
                samType = MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object, ConstantDescs.CD_Object);
            }
            default -> throw new UncheckedCodeGenException(new CodeGenException(
                "Lambdas with more than 2 parameters are not supported in JVM codegen: " + paramCount
            ));
        }

        String methodName = "lambda$" + (lambdaCounter++);
        List<CapturedVar> captures = collectCaptures(ctx, lambda);
        List<ClassDesc> implParams = new ArrayList<>();
        List<ClassDesc> invokedArgs = new ArrayList<>();
        for (var cap : captures) {
            ClassDesc cd = typeNameToClassDesc(cap.typeName());
            implParams.add(cd);
            invokedArgs.add(cd);
            loadSlot(ctx.code, cap.outerSlot(), cap.typeName());
        }
        for (int i = 0; i < paramCount; i++) {
            implParams.add(ConstantDescs.CD_Object);
        }
        MethodTypeDesc implDesc = MethodTypeDesc.of(ConstantDescs.CD_Object, implParams);
        pendingLambdas.add(new PendingLambda(methodName, implDesc, lambda, captures));

        DirectMethodHandleDesc metafactory = MethodHandleDesc.ofMethod(
            DirectMethodHandleDesc.Kind.STATIC,
            ClassDesc.of("java.lang.invoke.LambdaMetafactory"),
            "metafactory",
            MethodTypeDesc.of(
                ClassDesc.of("java.lang.invoke.CallSite"),
                ClassDesc.of("java.lang.invoke.MethodHandles$Lookup"),
                ConstantDescs.CD_String,
                ClassDesc.of("java.lang.invoke.MethodType"),
                ClassDesc.of("java.lang.invoke.MethodType"),
                ClassDesc.of("java.lang.invoke.MethodHandle"),
                ClassDesc.of("java.lang.invoke.MethodType")
            )
        );
        DirectMethodHandleDesc implHandle = MethodHandleDesc.ofMethod(
            DirectMethodHandleDesc.Kind.STATIC,
            ctx.ownerClass,
            methodName,
            implDesc
        );
        DynamicCallSiteDesc callSite = DynamicCallSiteDesc.of(
            metafactory,
            samName,
            MethodTypeDesc.of(targetInterface, invokedArgs.toArray(ClassDesc[]::new)),
            samType,
            implHandle,
            samType
        );
        ctx.code.invokedynamic(callSite);
    }

    private void generateScope(CodeGenContext ctx, ScopeExpr scope) {
        ClassDesc scopeDesc = ClassDesc.of("yame.runtime.ScopeRuntime$Scope");
        ClassDesc runtimeDesc = ClassDesc.of("yame.runtime.ScopeRuntime");
        ClassDesc entryDesc = ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry");

        int scopeSlot = ctx.allocateLocal("$scope$" + ctx.nextSlot, "Scope");
        ctx.code.invokestatic(runtimeDesc, "openScope", MethodTypeDesc.of(scopeDesc));
        ctx.code.astore(scopeSlot);

        ctx.scopeSlots.add(scopeSlot);

        Label tryStart = ctx.code.newLabel();
        Label tryEnd = ctx.code.newLabel();
        Label catchHandler = ctx.code.newLabel();
        Label doneLabel = ctx.code.newLabel();

        ctx.code.exceptionCatch(tryStart, tryEnd, catchHandler, ClassDesc.of("java.lang.Throwable"));

        ctx.code.labelBinding(tryStart);
        boolean prevReturn = ctx.hasReturn;
        ctx.hasReturn = false;
        generateBlock(ctx, scope.body());
        boolean bodyAlwaysReturned = ctx.hasReturn;
        ctx.hasReturn = prevReturn;

        if (!bodyAlwaysReturned) {
            String tailType = scope.body().tailExpr() != null
                ? inferTypeName(ctx, scope.body().tailExpr())
                : "Unit";
            if (tailType.equals("Unit")) {
                ctx.code.aconst_null();
            } else {
                boxSlotIfPrimitive(ctx.code, tailType);
            }
            int bodyValSlot = ctx.allocateLocal("$scopeVal$" + ctx.nextSlot, "Object");
            ctx.code.astore(bodyValSlot);

            ctx.code.aload(scopeSlot);
            ctx.code.aload(bodyValSlot);
            ctx.code.ldc(isScopeResultExpr(scope.body().tailExpr()) ? 1 : 0);
            ctx.code.invokevirtual(
                scopeDesc,
                "complete",
                MethodTypeDesc.of(entryDesc, ConstantDescs.CD_Object, ConstantDescs.CD_boolean)
            );
            ctx.code.labelBinding(tryEnd);
            ctx.code.goto_(doneLabel);
        } else {
            ctx.code.labelBinding(tryEnd);
        }

        ctx.scopeSlots.remove(ctx.scopeSlots.size() - 1);

        ctx.code.labelBinding(catchHandler);
        int exSlot = ctx.allocateLocal("$scopeEx$" + ctx.nextSlot, "Object");
        ctx.code.astore(exSlot);
        ctx.code.aload(scopeSlot);
        ctx.code.invokevirtual(scopeDesc, "cancelAndClose", MethodTypeDesc.of(ConstantDescs.CD_void));
        ctx.code.aload(exSlot);
        ctx.code.athrow();

        if (!bodyAlwaysReturned) {
            ctx.code.labelBinding(doneLabel);
        } else {
            ctx.hasReturn = true;
        }
    }

    private void generateFork(CodeGenContext ctx, ForkExpr fork) {
        if (ctx.ownerClass == null) {
            throw new IllegalStateException("Fork outside function context");
        }
        String methodName = "fork$" + (forkCounter++);
        List<CapturedVar> captures = collectCaptures(ctx, fork.body(), Set.of());
        List<ClassDesc> implParams = new ArrayList<>();
        List<ClassDesc> invokedArgs = new ArrayList<>();
        for (var cap : captures) {
            ClassDesc cd = typeNameToClassDesc(cap.typeName());
            implParams.add(cd);
            invokedArgs.add(cd);
        }
        MethodTypeDesc implDesc = MethodTypeDesc.of(ConstantDescs.CD_Object, implParams);
        pendingForks.add(new PendingFork(methodName, implDesc, fork, captures));

        ClassDesc scopeDesc = ClassDesc.of("yame.runtime.ScopeRuntime$Scope");
        ClassDesc taskDesc = ClassDesc.of("yame.runtime.ScopeRuntime$TaskHandle");
        ClassDesc callableDesc = ClassDesc.of("java.util.concurrent.Callable");

        boolean hasActiveScope = !ctx.scopeSlots.isEmpty();
        if (hasActiveScope) {
            ctx.code.aload(ctx.scopeSlots.get(ctx.scopeSlots.size() - 1));
        }

        for (var cap : captures) {
            loadSlot(ctx.code, cap.outerSlot(), cap.typeName());
        }

        DirectMethodHandleDesc metafactory = MethodHandleDesc.ofMethod(
            DirectMethodHandleDesc.Kind.STATIC,
            ClassDesc.of("java.lang.invoke.LambdaMetafactory"),
            "metafactory",
            MethodTypeDesc.of(
                ClassDesc.of("java.lang.invoke.CallSite"),
                ClassDesc.of("java.lang.invoke.MethodHandles$Lookup"),
                ConstantDescs.CD_String,
                ClassDesc.of("java.lang.invoke.MethodType"),
                ClassDesc.of("java.lang.invoke.MethodType"),
                ClassDesc.of("java.lang.invoke.MethodHandle"),
                ClassDesc.of("java.lang.invoke.MethodType")
            )
        );
        DirectMethodHandleDesc implHandle = MethodHandleDesc.ofMethod(
            DirectMethodHandleDesc.Kind.STATIC,
            ctx.ownerClass,
            methodName,
            implDesc
        );
        MethodTypeDesc samType = MethodTypeDesc.of(ConstantDescs.CD_Object);
        DynamicCallSiteDesc callSite = DynamicCallSiteDesc.of(
            metafactory,
            "call",
            MethodTypeDesc.of(callableDesc, invokedArgs.toArray(ClassDesc[]::new)),
            samType,
            implHandle,
            samType
        );
        ctx.code.invokedynamic(callSite);

        if (hasActiveScope) {
            ctx.code.invokevirtual(scopeDesc, "fork", MethodTypeDesc.of(taskDesc, callableDesc));
        } else {
            ctx.code.invokestatic(
                ClassDesc.of("yame.runtime.ScopeRuntime"),
                "forkDetached",
                MethodTypeDesc.of(taskDesc, callableDesc)
            );
        }
    }

    private void emitCancelAndCloseAllScopes(CodeGenContext ctx) {
        ClassDesc scopeDesc = ClassDesc.of("yame.runtime.ScopeRuntime$Scope");
        for (int i = ctx.scopeSlots.size() - 1; i >= 0; i--) {
            ctx.code.aload(ctx.scopeSlots.get(i));
            ctx.code.invokevirtual(scopeDesc, "cancelAndClose", MethodTypeDesc.of(ConstantDescs.CD_void));
        }
    }

    private boolean isScopeResultExpr(Expr expr) {
        if (expr == null) return false;
        Expr cur = expr;
        while (cur instanceof ParenExpr p) cur = p.inner();
        if (cur instanceof ScopeExpr) return true;
        if (cur instanceof CallExpr call && call.callee() instanceof IdentExpr id && functions.containsKey(id.name())) {
            TypeExpr ret = typeNormalizer.unwrapToCarrier(functions.get(id.name()).returnType());
            return ret instanceof GenericTypeExpr g && g.name().equals("Result")
                && g.typeArgs().size() >= 2 && getTypeName(g.typeArgs().get(1)).equals("ScopeError");
        }
        return false;
    }

    private String inferScopeOkType(CodeGenContext ctx, ScopeExpr scope) {
        if (scope.body().tailExpr() == null) {
            return "Unit";
        }
        Expr tail = scope.body().tailExpr();
        while (tail instanceof ParenExpr p) tail = p.inner();
        if (tail instanceof ScopeExpr nested) {
            return inferScopeOkType(ctx, nested);
        }
        return inferBlockValueType(ctx, scope.body());
    }

    private String inferLambdaReturnType(CodeGenContext ctx, LambdaExpr lambda) {
        Map<String, String> savedLocalTypes = new HashMap<>(ctx.localTypes);
        Map<String, String> savedFnReturnTypes = new HashMap<>(ctx.fnReturnTypes);
        Map<String, String> savedWrappedInnerTypes = new HashMap<>(ctx.wrappedInnerTypes);
        Map<String, TypeExpr> savedLocalTypeExprs = new HashMap<>(ctx.localTypeExprs);
        try {
            for (var p : lambda.params()) {
                ctx.localTypes.put(p.name(), p.type() != null ? getTypeName(p.type()) : "Object");
                if (p.type() != null) {
                    TypeExpr resolved = typeNormalizer.unwrapToCarrier(p.type());
                    ctx.localTypeExprs.put(p.name(), resolved);
                    if (resolved instanceof GenericTypeExpr gen && !gen.typeArgs().isEmpty()
                        && (gen.name().equals("Untrusted") || gen.name().equals("Validated"))) {
                        ctx.wrappedInnerTypes.put(p.name(), getTypeName(gen.typeArgs().get(0)));
                    } else if (resolved instanceof FunctionTypeExpr fnType) {
                        ctx.fnReturnTypes.put(p.name(), getTypeName(fnType.returnType()));
                    }
                }
            }
            return inferBlockValueType(ctx, lambda.body());
        } finally {
            ctx.localTypes.clear();
            ctx.localTypes.putAll(savedLocalTypes);
            ctx.fnReturnTypes.clear();
            ctx.fnReturnTypes.putAll(savedFnReturnTypes);
            ctx.wrappedInnerTypes.clear();
            ctx.wrappedInnerTypes.putAll(savedWrappedInnerTypes);
            ctx.localTypeExprs.clear();
            ctx.localTypeExprs.putAll(savedLocalTypeExprs);
        }
    }

    private String inferBlockValueType(CodeGenContext ctx, BlockExpr block) {
        if (block == null) return "Unit";
        Map<String, String> savedLocalTypes = new HashMap<>(ctx.localTypes);
        Map<String, String> savedTaskTypes = new HashMap<>(ctx.taskInnerTypes);
        Map<String, String> savedResultTypes = new HashMap<>(ctx.resultOkTypes);
        Map<String, String> savedFnReturnTypes = new HashMap<>(ctx.fnReturnTypes);
        Map<String, String> savedWrappedInnerTypes = new HashMap<>(ctx.wrappedInnerTypes);
        Map<String, TypeExpr> savedLocalTypeExprs = new HashMap<>(ctx.localTypeExprs);
        try {
            String firstReturnType = null;
            for (var stmt : block.statements()) {
                switch (stmt) {
                    case ValStmt val -> {
                        String t = val.explicitType() != null ? getTypeName(val.explicitType()) : inferTypeName(ctx, val.initializer());
                        ctx.localTypes.put(val.name(), t);
                        recordBindingWrappedMetadata(ctx, val.name(), val.explicitType(), val.initializer());
                    }
                    case VarStmt varStmt -> {
                        String t = varStmt.explicitType() != null ? getTypeName(varStmt.explicitType()) : inferTypeName(ctx, varStmt.initializer());
                        ctx.localTypes.put(varStmt.name(), t);
                        recordBindingWrappedMetadata(ctx, varStmt.name(), varStmt.explicitType(), varStmt.initializer());
                    }
                    case LetStmt let -> {
                        String t = let.explicitType() != null ? getTypeName(let.explicitType()) : inferTypeName(ctx, let.initializer());
                        ctx.localTypes.put(let.name(), t);
                        recordBindingWrappedMetadata(ctx, let.name(), let.explicitType(), let.initializer());
                    }
                    case ReturnStmt ret -> {
                        if (firstReturnType == null) {
                            firstReturnType = ret.value() != null ? inferTypeName(ctx, ret.value()) : "Unit";
                        }
                    }
                    case AssignStmt _, ExprStmt _, TupleDestructureStmt _, InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
                }
            }
            if (block.tailExpr() != null) {
                return inferTypeName(ctx, block.tailExpr());
            }
            return firstReturnType != null ? firstReturnType : "Unit";
        } finally {
            ctx.localTypes.clear();
            ctx.localTypes.putAll(savedLocalTypes);
            ctx.taskInnerTypes.clear();
            ctx.taskInnerTypes.putAll(savedTaskTypes);
            ctx.resultOkTypes.clear();
            ctx.resultOkTypes.putAll(savedResultTypes);
            ctx.fnReturnTypes.clear();
            ctx.fnReturnTypes.putAll(savedFnReturnTypes);
            ctx.wrappedInnerTypes.clear();
            ctx.wrappedInnerTypes.putAll(savedWrappedInnerTypes);
            ctx.localTypeExprs.clear();
            ctx.localTypeExprs.putAll(savedLocalTypeExprs);
        }
    }

    private List<CapturedVar> collectCaptures(CodeGenContext ctx, LambdaExpr lambda) {
        Set<String> bound = new HashSet<>();
        for (var p : lambda.params()) {
            bound.add(p.name());
        }
        return collectCaptures(ctx, lambda.body(), bound);
    }

    private List<CapturedVar> collectCaptures(CodeGenContext ctx, BlockExpr body, Set<String> initialBound) {
        Set<String> bound = new HashSet<>(initialBound);
        Map<String, CapturedVar> found = new LinkedHashMap<>();
        collectIdentsInBlock(body, ctx, bound, found);
        return List.copyOf(found.values());
    }

    private void collectIdentsInBlock(BlockExpr block, CodeGenContext ctx, Set<String> bound, Map<String, CapturedVar> found) {
        if (block == null) return;
        Set<String> localBound = new HashSet<>(bound);
        for (var s : block.statements()) {
            switch (s) {
                case ValStmt v -> { collectIdentsInExpr(v.initializer(), ctx, localBound, found); localBound.add(v.name()); }
                case VarStmt v -> { collectIdentsInExpr(v.initializer(), ctx, localBound, found); localBound.add(v.name()); }
                case LetStmt l -> { collectIdentsInExpr(l.initializer(), ctx, localBound, found); localBound.add(l.name()); }
                case AssignStmt a -> collectIdentsInExpr(a.value(), ctx, localBound, found);
                case ExprStmt e -> collectIdentsInExpr(e.expr(), ctx, localBound, found);
                case ReturnStmt r -> collectIdentsInExpr(r.value(), ctx, localBound, found);
                case TupleDestructureStmt t -> { collectIdentsInExpr(t.initializer(), ctx, localBound, found); localBound.addAll(t.names()); }
                case InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
            }
        }
        collectIdentsInExpr(block.tailExpr(), ctx, localBound, found);
    }

    private void collectPatternBindings(Pattern pattern, Set<String> bound) {
        if (pattern == null) return;
        switch (pattern) {
            case BindingPattern bp -> bound.add(bp.name());
            case ConstructorPattern cp -> {
                for (var f : cp.fields()) {
                    if (f.pattern() != null) {
                        collectPatternBindings(f.pattern(), bound);
                    } else if (f.name() != null) {
                        bound.add(f.name());
                    }
                }
            }
            case WildcardPattern _, LiteralPattern _ -> {}
        }
    }

    private void collectIdentsInExpr(Expr expr, CodeGenContext ctx, Set<String> bound, Map<String, CapturedVar> found) {
        if (expr == null) return;
        switch (expr) {
            case IdentExpr id -> {
                if (!bound.contains(id.name()) && ctx.locals.containsKey(id.name()) && !found.containsKey(id.name())) {
                    found.put(id.name(), new CapturedVar(
                        id.name(),
                        ctx.getLocalType(id.name()),
                        ctx.locals.get(id.name()),
                        ctx.taskInnerTypes.get(id.name()),
                        ctx.resultOkTypes.get(id.name()),
                        ctx.fnReturnTypes.get(id.name()),
                        ctx.wrappedInnerTypes.get(id.name()),
                        ctx.localTypeExprs.get(id.name())
                    ));
                }
            }
            case BinaryExpr b -> { collectIdentsInExpr(b.left(), ctx, bound, found); collectIdentsInExpr(b.right(), ctx, bound, found); }
            case UnaryExpr u -> collectIdentsInExpr(u.operand(), ctx, bound, found);
            case ParenExpr p -> collectIdentsInExpr(p.inner(), ctx, bound, found);
            case CallExpr c -> {
                collectIdentsInExpr(c.callee(), ctx, bound, found);
                for (var a : c.args()) collectIdentsInExpr(a, ctx, bound, found);
            }
            case FieldAccessExpr f -> collectIdentsInExpr(f.object(), ctx, bound, found);
            case IfExpr i -> {
                collectIdentsInExpr(i.condition(), ctx, bound, found);
                collectIdentsInBlock(i.thenBranch(), ctx, bound, found);
                collectIdentsInExpr(i.elseBranch(), ctx, bound, found);
            }
            case MatchExpr m -> {
                collectIdentsInExpr(m.scrutinee(), ctx, bound, found);
                for (var arm : m.arms()) {
                    Set<String> armBound = new HashSet<>(bound);
                    collectPatternBindings(arm.pattern(), armBound);
                    collectIdentsInExpr(arm.body(), ctx, armBound, found);
                }
            }
            case WhileExpr w -> {
                collectIdentsInExpr(w.condition(), ctx, bound, found);
                collectIdentsInBlock(w.body(), ctx, bound, found);
            }
            case ForExpr f -> {
                collectIdentsInExpr(f.iterable(), ctx, bound, found);
                Set<String> loopBound = new HashSet<>(bound);
                loopBound.add(f.varName());
                collectIdentsInBlock(f.body(), ctx, loopBound, found);
            }
            case LambdaExpr l -> {
                Set<String> lambdaBound = new HashSet<>(bound);
                for (var p : l.params()) lambdaBound.add(p.name());
                collectIdentsInBlock(l.body(), ctx, lambdaBound, found);
            }
            case BlockExpr b -> collectIdentsInBlock(b, ctx, bound, found);
            case ScopeExpr s -> collectIdentsInBlock(s.body(), ctx, bound, found);
            case ForkExpr f -> collectIdentsInBlock(f.body(), ctx, bound, found);
            case PropagateExpr p -> collectIdentsInExpr(p.inner(), ctx, bound, found);
            case ConsumeExpr c -> collectIdentsInExpr(c.target(), ctx, bound, found);
            case TupleExpr t -> { for (var e : t.elements()) collectIdentsInExpr(e, ctx, bound, found); }
            case ConstructorExpr c -> { for (var f : c.fields()) collectIdentsInExpr(f.value(), ctx, bound, found); }
            case LiteralExpr _, HoleExpr _ -> {}
        }
    }

    private ClassDesc typeNameToClassDesc(String typeName) {
        return switch (typeName) {
            case "Int" -> ConstantDescs.CD_int;
            case "Long" -> ConstantDescs.CD_long;
            case "Float" -> ConstantDescs.CD_float;
            case "Double" -> ConstantDescs.CD_double;
            case "Bool" -> ConstantDescs.CD_boolean;
            case "String" -> ConstantDescs.CD_String;
            case "Secret" -> ClassDesc.of("yame.runtime.SecretValue");
            case "Budget" -> ClassDesc.of("yame.runtime.Budget");
            case "Untrusted" -> CD_UNTRUSTED_VALUE;
            case "Validated" -> CD_VALIDATED_VALUE;
            case "Pair" -> ClassDesc.of("yame.runtime.Pair");
            case "Task" -> ClassDesc.of("yame.runtime.ScopeRuntime$TaskHandle");
            case "AdapterError" -> CD_ADAPTER_ERROR;
            case BUILTIN_VALIDATION_ERROR_TYPE -> CD_VALIDATION_ERROR;
            case "ValidationError" -> {
                TopLevelDecl shadowed = isLegacyUntypedMode()
                    ? findUserTypeInCurrentScope("ValidationError")
                    : findDefaultPackageUserType("ValidationError");
                if (shadowed == null) {
                    shadowed = isLegacyUntypedMode()
                        ? findDefaultPackageUserType("ValidationError")
                        : findUserTypeInCurrentScope("ValidationError");
                }
                if (shadowed instanceof RecordDecl r) yield classDescForDecl(r, r.name());
                if (shadowed instanceof DataDecl d) yield classDescForDecl(d, d.name());
                if (shadowed instanceof EnumDecl e) yield classDescForDecl(e, e.name());
                yield CD_VALIDATION_ERROR;
            }
            case "List", "Tuple" -> ClassDesc.of("java.util.List");
            case "Map" -> ClassDesc.of("java.util.Map");
            case "Option" -> enums.containsKey("Option")
                ? classDescForDecl(enums.get("Option"), "Option")
                : ClassDesc.of("java.util.Optional");
            case "Result" -> enums.containsKey("Result")
                ? classDescForDecl(enums.get("Result"), "Result")
                : ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry");
            case "Supplier" -> ClassDesc.of("java.util.function.Supplier");
            case "Function" -> ClassDesc.of("java.util.function.Function");
            case "BiFunction" -> ClassDesc.of("java.util.function.BiFunction");
            default -> {
                RecordDecl r = findRecord(typeName);
                if (r != null) yield classDescForDecl(r, r.name());
                DataDecl d = findData(typeName);
                if (d != null) yield classDescForDecl(d, d.name());
                EnumDecl e = findEnum(typeName);
                if (e != null) yield classDescForDecl(e, e.name());
                ProtocolDecl p = findProtocol(typeName);
                if (p != null) yield CD_PROTOCOL_TOKEN;
                yield ConstantDescs.CD_Object;
            }
        };
    }
    
    private void generateLiteral(CodeGenContext ctx, LiteralExpr lit) {
        switch (lit.kind()) {
            case INT -> ctx.code.ldc((Integer) lit.value());
            case LONG -> ctx.code.ldc((Long) lit.value());
            case FLOAT -> ctx.code.ldc((Float) lit.value());
            case DOUBLE -> ctx.code.ldc((Double) lit.value());
            case BOOL -> ctx.code.ldc((Boolean) lit.value() ? 1 : 0);
            case STRING -> ctx.code.ldc((String) lit.value());
            case UNIT -> {}
        }
    }
    
    private void generateIdent(CodeGenContext ctx, IdentExpr ident) {
        Integer slot = ctx.getLocal(ident.name());
        if (slot != null) {
            var typeName = ctx.getLocalType(ident.name());
            loadSlot(ctx.code, slot, typeName);
        } else {
            ctx.code.aconst_null();
        }
    }
    
    private void generateBinary(CodeGenContext ctx, BinaryExpr binary) {
        if (binary.op() == BinaryExpr.BinaryOp.AND) {
            generateShortCircuitAnd(ctx, binary);
            return;
        }
        if (binary.op() == BinaryExpr.BinaryOp.OR) {
            generateShortCircuitOr(ctx, binary);
            return;
        }
        
        var leftType = inferTypeName(ctx, binary.left());
        var rightType = inferTypeName(ctx, binary.right());
        boolean isEqOrNe = binary.op() == BinaryExpr.BinaryOp.EQ || binary.op() == BinaryExpr.BinaryOp.NE;
        boolean leftIsObject = "Object".equals(leftType) || "_".equals(leftType);
        boolean rightIsObject = "Object".equals(rightType) || "_".equals(rightType);

        if (isEqOrNe && leftIsObject && isPrimitiveTypeName(rightType)) {
            generateExpr(ctx, binary.left());
            unboxIfNeeded(ctx, rightType);
            generateExpr(ctx, binary.right());
            leftType = rightType;
        } else if (isEqOrNe && isPrimitiveTypeName(leftType) && rightIsObject) {
            generateExpr(ctx, binary.left());
            generateExpr(ctx, binary.right());
            unboxIfNeeded(ctx, leftType);
        } else {
            generateExpr(ctx, binary.left());
            generateExpr(ctx, binary.right());
        }
        
        if (leftType.equals("String") && binary.op() == BinaryExpr.BinaryOp.ADD) {
            ctx.code.invokevirtual(
                ConstantDescs.CD_String,
                "concat",
                MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_String)
            );
            return;
        }

        if (leftType.equals("Float")) {
            switch (binary.op()) {
                case ADD -> ctx.code.fadd();
                case SUB -> ctx.code.fsub();
                case MUL -> ctx.code.fmul();
                case DIV -> ctx.code.fdiv();
                case MOD -> ctx.code.frem();
                case EQ -> { ctx.code.fcmpl(); generateComparison(ctx, Opcode.IFEQ); }
                case NE -> { ctx.code.fcmpl(); generateComparison(ctx, Opcode.IFNE); }
                case LT -> { ctx.code.fcmpg(); generateComparison(ctx, Opcode.IFLT); }
                case LE -> { ctx.code.fcmpg(); generateComparison(ctx, Opcode.IFLE); }
                case GT -> { ctx.code.fcmpl(); generateComparison(ctx, Opcode.IFGT); }
                case GE -> { ctx.code.fcmpl(); generateComparison(ctx, Opcode.IFGE); }
                default -> {}
            }
            return;
        }

        if (leftType.equals("Double")) {
            switch (binary.op()) {
                case ADD -> ctx.code.dadd();
                case SUB -> ctx.code.dsub();
                case MUL -> ctx.code.dmul();
                case DIV -> ctx.code.ddiv();
                case MOD -> ctx.code.drem();
                case EQ -> { ctx.code.dcmpl(); generateComparison(ctx, Opcode.IFEQ); }
                case NE -> { ctx.code.dcmpl(); generateComparison(ctx, Opcode.IFNE); }
                case LT -> { ctx.code.dcmpg(); generateComparison(ctx, Opcode.IFLT); }
                case LE -> { ctx.code.dcmpg(); generateComparison(ctx, Opcode.IFLE); }
                case GT -> { ctx.code.dcmpl(); generateComparison(ctx, Opcode.IFGT); }
                case GE -> { ctx.code.dcmpl(); generateComparison(ctx, Opcode.IFGE); }
                default -> {}
            }
            return;
        }

        if (leftType.equals("Long")) {
            switch (binary.op()) {
                case ADD -> ctx.code.invokestatic(ClassDesc.of("java.lang.Math"), "addExact",
                    MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_long, ConstantDescs.CD_long));
                case SUB -> ctx.code.invokestatic(ClassDesc.of("java.lang.Math"), "subtractExact",
                    MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_long, ConstantDescs.CD_long));
                case MUL -> ctx.code.invokestatic(ClassDesc.of("java.lang.Math"), "multiplyExact",
                    MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_long, ConstantDescs.CD_long));
                case DIV -> ctx.code.ldiv();
                case MOD -> ctx.code.lrem();
                case EQ -> { ctx.code.lcmp(); generateComparison(ctx, Opcode.IFEQ); }
                case NE -> { ctx.code.lcmp(); generateComparison(ctx, Opcode.IFNE); }
                case LT -> { ctx.code.lcmp(); generateComparison(ctx, Opcode.IFLT); }
                case LE -> { ctx.code.lcmp(); generateComparison(ctx, Opcode.IFLE); }
                case GT -> { ctx.code.lcmp(); generateComparison(ctx, Opcode.IFGT); }
                case GE -> { ctx.code.lcmp(); generateComparison(ctx, Opcode.IFGE); }
                default -> {}
            }
            return;
        }
        
        if (!leftType.equals("Int") && !leftType.equals("Bool")) {
            if (binary.op() == BinaryExpr.BinaryOp.EQ) {
                ctx.code.invokestatic(ClassDesc.of("java.util.Objects"), "equals",
                    MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object, ConstantDescs.CD_Object));
                return;
            } else if (binary.op() == BinaryExpr.BinaryOp.NE) {
                ctx.code.invokestatic(ClassDesc.of("java.util.Objects"), "equals",
                    MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object, ConstantDescs.CD_Object));
                ctx.code.ldc(1);
                ctx.code.ixor();
                return;
            }
        }
        
        switch (binary.op()) {
            case ADD -> ctx.code.invokestatic(ClassDesc.of("java.lang.Math"), "addExact", 
                MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_int, ConstantDescs.CD_int));
            case SUB -> ctx.code.invokestatic(ClassDesc.of("java.lang.Math"), "subtractExact",
                MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_int, ConstantDescs.CD_int));
            case MUL -> ctx.code.invokestatic(ClassDesc.of("java.lang.Math"), "multiplyExact",
                MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_int, ConstantDescs.CD_int));
            case DIV -> ctx.code.idiv();
            case MOD -> ctx.code.irem();
            case EQ -> generateComparison(ctx, Opcode.IF_ICMPEQ);
            case NE -> generateComparison(ctx, Opcode.IF_ICMPNE);
            case LT -> generateComparison(ctx, Opcode.IF_ICMPLT);
            case LE -> generateComparison(ctx, Opcode.IF_ICMPLE);
            case GT -> generateComparison(ctx, Opcode.IF_ICMPGT);
            case GE -> generateComparison(ctx, Opcode.IF_ICMPGE);
            default -> {}
        }
    }
    
    private void generateComparison(CodeGenContext ctx, Opcode opcode) {
        ctx.code.ifThenElse(opcode, 
            tb -> tb.ldc(1),
            fb -> fb.ldc(0));
    }
    
    private void generateShortCircuitAnd(CodeGenContext ctx, BinaryExpr binary) {
        var falseLabel = ctx.code.newLabel();
        var endLabel = ctx.code.newLabel();
        
        generateExpr(ctx, binary.left());
        ctx.code.ifeq(falseLabel);
        
        generateExpr(ctx, binary.right());
        ctx.code.goto_(endLabel);
        
        ctx.code.labelBinding(falseLabel);
        ctx.code.ldc(0);
        
        ctx.code.labelBinding(endLabel);
    }
    
    private void generateShortCircuitOr(CodeGenContext ctx, BinaryExpr binary) {
        var trueLabel = ctx.code.newLabel();
        var endLabel = ctx.code.newLabel();
        
        generateExpr(ctx, binary.left());
        ctx.code.ifne(trueLabel);
        
        generateExpr(ctx, binary.right());
        ctx.code.goto_(endLabel);
        
        ctx.code.labelBinding(trueLabel);
        ctx.code.ldc(1);
        
        ctx.code.labelBinding(endLabel);
    }
    
    private void generateUnary(CodeGenContext ctx, UnaryExpr unary) {
        var operandType = inferTypeName(ctx, unary.operand());
        generateExpr(ctx, unary.operand());
        
        switch (unary.op()) {
            case NEG -> {
                switch (operandType) {
                    case "Long" -> ctx.code.lneg();
                    case "Float" -> ctx.code.fneg();
                    case "Double" -> ctx.code.dneg();
                    default -> ctx.code.ineg();
                }
            }
            case NOT -> {
                ctx.code.ldc(1);
                ctx.code.ixor();
            }
        }
    }
    
    private boolean isValidatedBoolCondition(CodeGenContext ctx, Expr cond) {
        if (cond == null || !isBuiltinWrapperObject(ctx, cond, "Validated")) {
            return false;
        }
        TypeExpr condType = resolveExpressionTypeExpr(ctx, cond);
        if (condType != null) {
            TypeExpr carrier = typeNormalizer.unwrapToCarrier(condType);
            if (carrier instanceof GenericTypeExpr gen && "Validated".equals(gen.name()) && !gen.typeArgs().isEmpty()) {
                return "Bool".equals(getTypeName(gen.typeArgs().get(0)));
            }
        }
        if ("Validated".equals(inferTypeName(ctx, cond))) {
            String inner = resolveWrappedInnerTypeName(ctx, cond, "Validated");
            return "Bool".equals(inner) || "Object".equals(inner) || "_".equals(inner);
        }
        return false;
    }

    private void generateIf(CodeGenContext ctx, IfExpr ifExpr) {
        generateExpr(ctx, ifExpr.condition());
        if (isValidatedBoolCondition(ctx, ifExpr.condition())) {
            ctx.code.checkcast(CD_VALIDATED_VALUE);
            ctx.code.invokevirtual(CD_VALIDATED_VALUE, "value", MethodTypeDesc.of(ConstantDescs.CD_Object));
            ctx.code.checkcast(ClassDesc.of("java.lang.Boolean"));
            ctx.code.invokevirtual(
                ClassDesc.of("java.lang.Boolean"),
                "booleanValue",
                MethodTypeDesc.of(ConstantDescs.CD_boolean)
            );
        }
        var elseLabel = ctx.code.newLabel();
        var endLabel = ctx.code.newLabel();
        
        ctx.code.ifeq(elseLabel);
        
        String ifType = inferTypeName(ctx, ifExpr);
        if ("_".equals(ifType)) {
            ifType = "Object";
        }
        
        boolean prevReturn = ctx.hasReturn;
        ctx.hasReturn = false;
        generateBlock(ctx, ifExpr.thenBranch());
        boolean thenReturned = ctx.hasReturn;
        if (!thenReturned && ifExpr.elseBranch() != null) {
            String thenType = inferTypeName(ctx, ifExpr.thenBranch());
            if ("_".equals(thenType)) {
                thenType = "Object";
            }
            if ("Object".equals(ifType)) {
                boxSlotIfPrimitive(ctx.code, thenType);
            } else if (!"Unit".equals(ifType) && "Object".equals(thenType)) {
                unboxIfNeeded(ctx, ifType);
            }
        }
        
        if (ifExpr.elseBranch() != null) {
            if (!thenReturned) {
                ctx.code.goto_(endLabel);
            }
            ctx.code.labelBinding(elseLabel);
            ctx.hasReturn = false;
            generateExpr(ctx, ifExpr.elseBranch());
            boolean elseReturned = ctx.hasReturn;
            if (!elseReturned) {
                String elseType = inferTypeName(ctx, ifExpr.elseBranch());
                if ("_".equals(elseType)) {
                    elseType = "Object";
                }
                if ("Object".equals(ifType)) {
                    boxSlotIfPrimitive(ctx.code, elseType);
                } else if (!"Unit".equals(ifType) && "Object".equals(elseType)) {
                    unboxIfNeeded(ctx, ifType);
                }
            }
            if (!thenReturned || !elseReturned) {
                ctx.code.labelBinding(endLabel);
            }
            ctx.hasReturn = prevReturn || (thenReturned && elseReturned);
        } else {
            ctx.code.labelBinding(elseLabel);
            ctx.hasReturn = prevReturn;
        }
    }
    
    private String resolveLocalFnReturnType(CodeGenContext ctx, String methodName, CallExpr call) {
        String fnRet = ctx.fnReturnTypes.get(methodName);
        if (fnRet != null && !fnRet.isEmpty() && !"_".equals(fnRet) && !"Object".equals(fnRet)) {
            return fnRet;
        }
        TypeExpr localTypeExpr = ctx.localTypeExprs.get(methodName);
        if (localTypeExpr != null) {
            TypeExpr unwrapped = typeNormalizer.unwrapToCarrier(localTypeExpr);
            if (unwrapped instanceof FunctionTypeExpr fnType && !containsPlaceholder(fnType.returnType())) {
                String retName = getTypeName(fnType.returnType());
                if (!"_".equals(retName) && !"Object".equals(retName)) {
                    return retName;
                }
            }
        }
        TypeExpr callType = typedProgram.typeOf(call);
        if (callType != null && !containsPlaceholder(callType)) {
            String callTypeName = getTypeName(callType);
            if (!"_".equals(callTypeName)) {
                return callTypeName;
            }
        }
        return fnRet;
    }

    private void generateCall(CodeGenContext ctx, CallExpr call) {
        if (call.callee() instanceof IdentExpr ident) {
            var methodName = ident.name();
            
            switch (methodName) {
                // STDLIB-03: Result constructors - wrap in Optional-like structure
                case "Ok" -> {
                    ctx.code.new_(ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"));
                    ctx.code.dup();
                    ctx.code.ldc("Ok");
                    generateExpr(ctx, call.args().get(0));
                    boxIfPrimitive(ctx, call.args().get(0));
                    ctx.code.invokespecial(
                        ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
                        ConstantDescs.INIT_NAME,
                        MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object)
                    );
                    return;
                }
                case "Err" -> {
                    ctx.code.new_(ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"));
                    ctx.code.dup();
                    ctx.code.ldc("Err");
                    generateExpr(ctx, call.args().get(0));
                    boxIfPrimitive(ctx, call.args().get(0));
                    ctx.code.invokespecial(
                        ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
                        ConstantDescs.INIT_NAME,
                        MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object)
                    );
                    return;
                }
                
                // STDLIB-02: Option constructors using java.util.Optional
                case "Some" -> {
                    generateExpr(ctx, call.args().get(0));
                    boxIfPrimitive(ctx, call.args().get(0));
                    ctx.code.invokestatic(
                        ClassDesc.of("java.util.Optional"),
                        "of",
                        MethodTypeDesc.of(ClassDesc.of("java.util.Optional"), ConstantDescs.CD_Object)
                    );
                    return;
                }
                case "None" -> {
                    ctx.code.invokestatic(
                        ClassDesc.of("java.util.Optional"),
                        "empty",
                        MethodTypeDesc.of(ClassDesc.of("java.util.Optional"))
                    );
                    return;
                }
                
                // STDLIB-04: List constructors - immutable list (copy-on-use)
                case "Nil" -> {
                    ctx.code.invokestatic(
                        ClassDesc.of("java.util.List"),
                        "of",
                        MethodTypeDesc.of(ClassDesc.of("java.util.List")),
                        true
                    );
                    return;
                }
                case "listOf" -> {
                    if (call.args().isEmpty()) {
                        ctx.code.invokestatic(
                            ClassDesc.of("java.util.List"),
                            "of",
                            MethodTypeDesc.of(ClassDesc.of("java.util.List")),
                            true
                        );
                    } else {
                        ctx.code.ldc(call.args().size());
                        ctx.code.anewarray(ConstantDescs.CD_Object);
                        for (int i = 0; i < call.args().size(); i++) {
                            ctx.code.dup();
                            ctx.code.ldc(i);
                            generateExpr(ctx, call.args().get(i));
                            boxIfPrimitive(ctx, call.args().get(i));
                            ctx.code.aastore();
                        }
                        ctx.code.invokestatic(
                            ClassDesc.of("java.util.List"),
                            "of",
                            MethodTypeDesc.of(ClassDesc.of("java.util.List"), ConstantDescs.CD_Object.arrayType()),
                            true
                        );
                    }
                    return;
                }
                case "Cons" -> {
                    ctx.code.new_(ClassDesc.of("java.util.ArrayList"));
                    ctx.code.dup();
                    ctx.code.invokespecial(
                        ClassDesc.of("java.util.ArrayList"),
                        ConstantDescs.INIT_NAME,
                        MethodTypeDesc.of(ConstantDescs.CD_void)
                    );
                    ctx.code.dup();
                    generateExpr(ctx, call.args().get(0));
                    boxIfPrimitive(ctx, call.args().get(0));
                    ctx.code.invokeinterface(
                        ClassDesc.of("java.util.List"),
                        "add",
                        MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object)
                    );
                    ctx.code.pop();
                    ctx.code.dup();
                    generateExpr(ctx, call.args().get(1));
                    ctx.code.invokeinterface(
                        ClassDesc.of("java.util.List"),
                        "addAll",
                        MethodTypeDesc.of(ConstantDescs.CD_boolean, ClassDesc.of("java.util.Collection"))
                    );
                    ctx.code.pop();
                    return;
                }
                
                // STDLIB-07: Checked arithmetic returning Result
                case "checkedAdd" -> {
                    generateExpr(ctx, call.args().get(0));
                    generateExpr(ctx, call.args().get(1));
                    generateCheckedArithmetic(ctx, "addExact", "IntOverflow");
                    return;
                }
                case "checkedSub" -> {
                    generateExpr(ctx, call.args().get(0));
                    generateExpr(ctx, call.args().get(1));
                    generateCheckedArithmetic(ctx, "subtractExact", "IntOverflow");
                    return;
                }
                case "checkedMul" -> {
                    generateExpr(ctx, call.args().get(0));
                    generateExpr(ctx, call.args().get(1));
                    generateCheckedArithmetic(ctx, "multiplyExact", "IntOverflow");
                    return;
                }
                
                // STDLIB-08: List operations returning Option<T> (not null)
                case "head" -> {
                    emitListHead(ctx, call.args().get(0));
                    return;
                }
                case "get" -> {
                    emitListGet(ctx, call.args().get(0), call.args().get(1));
                    return;
                }
                case "length" -> {
                    generateExpr(ctx, call.args().get(0));
                    ctx.code.invokeinterface(
                        ClassDesc.of("java.util.List"),
                        "size",
                        MethodTypeDesc.of(ConstantDescs.CD_int)
                    );
                    return;
                }
                case "isEmpty" -> {
                    generateExpr(ctx, call.args().get(0));
                    ctx.code.invokeinterface(
                        ClassDesc.of("java.util.List"),
                        "isEmpty",
                        MethodTypeDesc.of(ConstantDescs.CD_boolean)
                    );
                    return;
                }
                
                // Option/Result predicates
                case "isSome" -> {
                    generateExpr(ctx, call.args().get(0));
                    ctx.code.invokevirtual(
                        ClassDesc.of("java.util.Optional"),
                        "isPresent",
                        MethodTypeDesc.of(ConstantDescs.CD_boolean)
                    );
                    return;
                }
                case "isNone" -> {
                    generateExpr(ctx, call.args().get(0));
                    ctx.code.invokevirtual(
                        ClassDesc.of("java.util.Optional"),
                        "isEmpty",
                        MethodTypeDesc.of(ConstantDescs.CD_boolean)
                    );
                    return;
                }
                case "isOk" -> {
                    generateExpr(ctx, call.args().get(0));
                    ctx.code.invokevirtual(
                        ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
                        "getKey",
                        MethodTypeDesc.of(ConstantDescs.CD_Object)
                    );
                    ctx.code.ldc("Ok");
                    ctx.code.invokevirtual(
                        ConstantDescs.CD_Object,
                        "equals",
                        MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object)
                    );
                    return;
                }
                case "isErr" -> {
                    generateExpr(ctx, call.args().get(0));
                    ctx.code.invokevirtual(
                        ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
                        "getKey",
                        MethodTypeDesc.of(ConstantDescs.CD_Object)
                    );
                    ctx.code.ldc("Err");
                    ctx.code.invokevirtual(
                        ConstantDescs.CD_Object,
                        "equals",
                        MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object)
                    );
                    return;
                }
                case "getOrElse" -> {
                    var defaultType = inferTypeName(ctx, call.args().get(1));
                    generateExpr(ctx, call.args().get(0));
                    generateExpr(ctx, call.args().get(1));
                    boxIfPrimitive(ctx, call.args().get(1));
                    ctx.code.invokevirtual(
                        ClassDesc.of("java.util.Optional"),
                        "orElse",
                        MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object)
                    );
                    unboxIfNeeded(ctx, defaultType);
                    return;
                }
                case "toOption" -> {
                    generateExpr(ctx, call.args().get(0));
                    var resSlot = ctx.allocateLocal("$res$" + ctx.nextSlot, "Object");
                    ctx.code.astore(resSlot);
                    ctx.code.aload(resSlot);
                    ctx.code.invokevirtual(
                        ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
                        "getKey",
                        MethodTypeDesc.of(ConstantDescs.CD_Object)
                    );
                    ctx.code.ldc("Ok");
                    ctx.code.invokevirtual(
                        ConstantDescs.CD_Object,
                        "equals",
                        MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object)
                    );
                    ctx.code.ifThenElse(Opcode.IFNE,
                        tb -> {
                            tb.aload(resSlot);
                            tb.invokevirtual(
                                ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
                                "getValue",
                                MethodTypeDesc.of(ConstantDescs.CD_Object)
                            );
                            tb.invokestatic(
                                ClassDesc.of("java.util.Optional"),
                                "of",
                                MethodTypeDesc.of(ClassDesc.of("java.util.Optional"), ConstantDescs.CD_Object)
                            );
                        },
                        fb -> fb.invokestatic(
                            ClassDesc.of("java.util.Optional"),
                            "empty",
                            MethodTypeDesc.of(ClassDesc.of("java.util.Optional"))
                        )
                    );
                    return;
                }
                case "toResult" -> {
                    generateExpr(ctx, call.args().get(0));
                    var optSlot = ctx.allocateLocal("$opt$" + ctx.nextSlot, "Object");
                    ctx.code.astore(optSlot);
                    generateExpr(ctx, call.args().get(1));
                    boxIfPrimitive(ctx, call.args().get(1));
                    var errSlot = ctx.allocateLocal("$err$" + ctx.nextSlot, "Object");
                    ctx.code.astore(errSlot);
                    ctx.code.aload(optSlot);
                    ctx.code.invokevirtual(
                        ClassDesc.of("java.util.Optional"),
                        "isPresent",
                        MethodTypeDesc.of(ConstantDescs.CD_boolean)
                    );
                    ctx.code.ifThenElse(Opcode.IFNE,
                        tb -> {
                            tb.new_(ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"));
                            tb.dup();
                            tb.ldc("Ok");
                            tb.aload(optSlot);
                            tb.invokevirtual(
                                ClassDesc.of("java.util.Optional"),
                                "get",
                                MethodTypeDesc.of(ConstantDescs.CD_Object)
                            );
                            tb.invokespecial(
                                ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
                                ConstantDescs.INIT_NAME,
                                MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object)
                            );
                        },
                        fb -> {
                            fb.new_(ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"));
                            fb.dup();
                            fb.ldc("Err");
                            fb.aload(errSlot);
                            fb.invokespecial(
                                ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
                                ConstantDescs.INIT_NAME,
                                MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object)
                            );
                        }
                    );
                    return;
                }
                case "refine" -> {
                    generateRefine(ctx, call);
                    return;
                }
                case "Budget" -> {
                    var budgetDesc = ClassDesc.of("yame.runtime.Budget");
                    ctx.code.new_(budgetDesc);
                    ctx.code.dup();
                    generateExpr(ctx, call.args().get(0));
                    generateExpr(ctx, call.args().get(1));
                    ctx.code.invokespecial(budgetDesc, ConstantDescs.INIT_NAME,
                        MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String, ConstantDescs.CD_long));
                    return;
                }
                case "Untrusted" -> {
                    if (typedProgram.resolveCallConstructorTarget(call) == null
                        && typedProgram.resolveCallTarget(call) == null
                        && findUserTypeInCurrentScope("Untrusted") == null
                        && call.args().size() == 1) {
                        generateExpr(ctx, call.args().get(0));
                        boxIfPrimitive(ctx, call.args().get(0));
                        ctx.code.invokestatic(
                            CD_UNTRUSTED_VALUE,
                            "of",
                            MethodTypeDesc.of(CD_UNTRUSTED_VALUE, ConstantDescs.CD_Object)
                        );
                        return;
                    }
                }
                case "Validated" -> {
                    if (typedProgram.resolveCallConstructorTarget(call) == null
                        && typedProgram.resolveCallTarget(call) == null
                        && findUserTypeInCurrentScope("Validated") == null
                        && call.args().size() == 1) {
                        generateExpr(ctx, call.args().get(0));
                        boxIfPrimitive(ctx, call.args().get(0));
                        ctx.code.invokestatic(
                            CD_VALIDATED_VALUE,
                            "of",
                            MethodTypeDesc.of(CD_VALIDATED_VALUE, ConstantDescs.CD_Object)
                        );
                        return;
                    }
                }
                case "ValidationError" -> {
                    if (typedProgram.resolveCallConstructorTarget(call) == null
                        && typedProgram.resolveCallTarget(call) == null
                        && !isBuiltinValidationErrorShadowed()
                        && call.args().size() == 2) {
                        ctx.code.new_(CD_VALIDATION_ERROR);
                        ctx.code.dup();
                        generateExpr(ctx, call.args().get(0));
                        generateExpr(ctx, call.args().get(1));
                        ctx.code.invokespecial(
                            CD_VALIDATION_ERROR,
                            ConstantDescs.INIT_NAME,
                            MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String, ConstantDescs.CD_String)
                        );
                        return;
                    }
                }
            }
            
            TopLevelDecl ctorTarget = typedProgram.resolveCallConstructorTarget(call);
            if (ctorTarget instanceof RecordDecl rec) {
                var classDesc = classDescForDecl(rec, rec.name());
                ctx.code.new_(classDesc);
                ctx.code.dup();
                for (var arg : call.args()) {
                    generateExpr(ctx, arg);
                }
                var paramDescs = rec.params().stream()
                    .map(p -> typeToClassDesc(p.type()))
                    .toArray(ClassDesc[]::new);
                ctx.code.invokespecial(classDesc, ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void, paramDescs));
                return;
            }
            if (ctorTarget instanceof DataDecl data) {
                var classDesc = classDescForDecl(data, data.name());
                ctx.code.new_(classDesc);
                ctx.code.dup();
                for (var arg : call.args()) {
                    generateExpr(ctx, arg);
                }
                var paramDescs = data.fields().stream()
                    .map(f -> typeToClassDesc(f.type()))
                    .toArray(ClassDesc[]::new);
                ctx.code.invokespecial(classDesc, ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void, paramDescs));
                return;
            }
            if (ctorTarget instanceof EnumDecl targetEnum) {
                for (var variant : targetEnum.variants()) {
                    if (variant.name().equals(methodName)) {
                        var variantClassDesc = ClassDesc.ofInternalName(
                            internalNameForDecl(targetEnum, targetEnum.name() + "$" + variant.name()));
                        ctx.code.new_(variantClassDesc);
                        ctx.code.dup();
                        for (var arg : call.args()) {
                            generateExpr(ctx, arg);
                        }
                        var paramDescs = variant.fields().stream()
                            .map(f -> typeToClassDesc(f.type()))
                            .toArray(ClassDesc[]::new);
                        ctx.code.invokespecial(variantClassDesc, ConstantDescs.INIT_NAME,
                            MethodTypeDesc.of(ConstantDescs.CD_void, paramDescs));
                        return;
                    }
                }
            }

            // Record constructor call
            RecordDecl rec = findRecord(methodName);
            if (rec != null) {
                var classDesc = classDescForDecl(rec, rec.name());
                ctx.code.new_(classDesc);
                ctx.code.dup();
                for (var arg : call.args()) {
                    generateExpr(ctx, arg);
                }
                var paramDescs = rec.params().stream()
                    .map(p -> typeToClassDesc(p.type()))
                    .toArray(ClassDesc[]::new);
                ctx.code.invokespecial(classDesc, ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void, paramDescs));
                return;
            }
            
            // Data constructor call
            DataDecl data = findData(methodName);
            if (data != null) {
                var classDesc = classDescForDecl(data, data.name());
                ctx.code.new_(classDesc);
                ctx.code.dup();
                for (var arg : call.args()) {
                    generateExpr(ctx, arg);
                }
                var paramDescs = data.fields().stream()
                    .map(f -> typeToClassDesc(f.type()))
                    .toArray(ClassDesc[]::new);
                ctx.code.invokespecial(classDesc, ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void, paramDescs));
                return;
            }
            
            // Unqualified enum variant constructor call
            for (var entry : enums.entrySet()) {
                for (var variant : entry.getValue().variants()) {
                    if (variant.name().equals(methodName)) {
                        var variantClassDesc = ClassDesc.ofInternalName(
                            internalNameForDecl(entry.getValue(), entry.getValue().name() + "$" + variant.name()));
                        ctx.code.new_(variantClassDesc);
                        ctx.code.dup();
                        for (var arg : call.args()) {
                            generateExpr(ctx, arg);
                        }
                        var paramDescs = variant.fields().stream()
                            .map(f -> typeToClassDesc(f.type()))
                            .toArray(ClassDesc[]::new);
                        ctx.code.invokespecial(variantClassDesc, ConstantDescs.INIT_NAME,
                            MethodTypeDesc.of(ConstantDescs.CD_void, paramDescs));
                        return;
                    }
                }
            }
            
            // Local/parameter functional value invocation (Supplier / Function / BiFunction)
            FnDecl resolvedFn = typedProgram.resolveCallTarget(call);
            if (resolvedFn == null && !functions.containsKey(methodName) && ctx.getLocal(methodName) != null) {
                String localType = ctx.getLocalType(methodName);
                int slot = ctx.getLocal(methodName);
                if (localType.equals("Supplier") && call.args().isEmpty()) {
                    ctx.code.aload(slot);
                    ctx.code.invokeinterface(
                        ClassDesc.of("java.util.function.Supplier"),
                        "get",
                        MethodTypeDesc.of(ConstantDescs.CD_Object)
                    );
                    String fnRet = resolveLocalFnReturnType(ctx, methodName, call);
                    if ("Unit".equals(fnRet)) {
                        ctx.code.pop();
                    } else if (fnRet != null && !fnRet.equals("Object")) {
                        unboxIfNeeded(ctx, fnRet);
                    }
                    return;
                }
                if (localType.equals("Function") && call.args().size() == 1) {
                    ctx.code.aload(slot);
                    generateExpr(ctx, call.args().get(0));
                    boxIfPrimitive(ctx, call.args().get(0));
                    ctx.code.invokeinterface(
                        ClassDesc.of("java.util.function.Function"),
                        "apply",
                        MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object)
                    );
                    String fnRet = resolveLocalFnReturnType(ctx, methodName, call);
                    if ("Unit".equals(fnRet)) {
                        ctx.code.pop();
                    } else if (fnRet != null && !fnRet.equals("Object")) {
                        unboxIfNeeded(ctx, fnRet);
                    }
                    return;
                }
                if (localType.equals("BiFunction") && call.args().size() == 2) {
                    ctx.code.aload(slot);
                    generateExpr(ctx, call.args().get(0));
                    boxIfPrimitive(ctx, call.args().get(0));
                    generateExpr(ctx, call.args().get(1));
                    boxIfPrimitive(ctx, call.args().get(1));
                    ctx.code.invokeinterface(
                        ClassDesc.of("java.util.function.BiFunction"),
                        "apply",
                        MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object, ConstantDescs.CD_Object)
                    );
                    String fnRet = resolveLocalFnReturnType(ctx, methodName, call);
                    if ("Unit".equals(fnRet)) {
                        ctx.code.pop();
                    } else if (fnRet != null && !fnRet.equals("Object")) {
                        unboxIfNeeded(ctx, fnRet);
                    }
                    return;
                }
            }

            // User-defined or extern function call
            for (var arg : call.args()) {
                generateExpr(ctx, arg);
            }
            FnDecl targetFn = resolvedFn != null ? resolvedFn : findFunction(methodName);
            if (targetFn != null) {
                ctx.code.invokestatic(fnClassDesc(targetFn), "invoke", buildMethodDescriptor(targetFn));
            } else {
                String prefix = currentModule.isEmpty() ? "" : currentModule.replace('.', '/') + "/";
                var classDesc = ClassDesc.ofInternalName(prefix + methodName + "$Fn");
                ctx.code.invokestatic(classDesc, "invoke", MethodTypeDesc.of(ConstantDescs.CD_Object));
            }
        } else if (call.callee() instanceof FieldAccessExpr access) {
            FnDecl resolvedFn = typedProgram.resolveCallTarget(call);
            if (resolvedFn != null) {
                for (var arg : call.args()) {
                    generateExpr(ctx, arg);
                }
                ctx.code.invokestatic(fnClassDesc(resolvedFn), "invoke", buildMethodDescriptor(resolvedFn));
                return;
            }
            TopLevelDecl ctorTarget = typedProgram.resolveCallConstructorTarget(call);
            if (ctorTarget instanceof EnumDecl targetEnum) {
                for (var variant : targetEnum.variants()) {
                    if (variant.name().equals(access.fieldName())) {
                        var variantClassDesc = ClassDesc.ofInternalName(
                            internalNameForDecl(targetEnum, targetEnum.name() + "$" + access.fieldName()));
                        ctx.code.new_(variantClassDesc);
                        ctx.code.dup();
                        for (var arg : call.args()) {
                            generateExpr(ctx, arg);
                        }
                        var paramDescs = variant.fields().stream()
                            .map(f -> typeToClassDesc(f.type()))
                            .toArray(ClassDesc[]::new);
                        ctx.code.invokespecial(variantClassDesc, ConstantDescs.INIT_NAME,
                            MethodTypeDesc.of(ConstantDescs.CD_void, paramDescs));
                        return;
                    }
                }
            } else if (ctorTarget instanceof RecordDecl rec) {
                var classDesc = classDescForDecl(rec, rec.name());
                ctx.code.new_(classDesc);
                ctx.code.dup();
                for (var arg : call.args()) {
                    generateExpr(ctx, arg);
                }
                var paramDescs = rec.params().stream()
                    .map(p -> typeToClassDesc(p.type()))
                    .toArray(ClassDesc[]::new);
                ctx.code.invokespecial(classDesc, ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void, paramDescs));
                return;
            } else if (ctorTarget instanceof DataDecl data) {
                var classDesc = classDescForDecl(data, data.name());
                ctx.code.new_(classDesc);
                ctx.code.dup();
                for (var arg : call.args()) {
                    generateExpr(ctx, arg);
                }
                var paramDescs = data.fields().stream()
                    .map(f -> typeToClassDesc(f.type()))
                    .toArray(ClassDesc[]::new);
                ctx.code.invokespecial(classDesc, ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void, paramDescs));
                return;
            }
            String targetName = extractQualifiedPath(access.object());
            if (targetName != null) {
                var memberName = access.fieldName();
                if (!isShadowedByLocal(ctx, access.object())) {
                    ProtocolDecl staticProto = findProtocol(targetName);
                    if (staticProto != null) {
                        List<ProtocolDecl.Transition> candidates = collectProtocolTransitions(staticProto, memberName);
                        boolean isFactoryName = memberName.equals("start") || memberName.equals("init")
                            || memberName.equals("open") || memberName.equals("new");
                        if (call.args().isEmpty() && (isFactoryName || candidates.isEmpty())) {
                            emitProtocolStart(ctx, staticProto);
                            return;
                        }
                        if (call.args().size() == 1 && !candidates.isEmpty()) {
                            Expr tokenArg = call.args().get(0);
                            generateExpr(ctx, tokenArg);
                            ctx.code.checkcast(CD_PROTOCOL_TOKEN);
                            String knownFromState = resolveProtocolFromState(ctx, tokenArg);
                            emitProtocolTransition(ctx, staticProto, candidates, knownFromState);
                            return;
                        }
                    }
                }
                if (targetName.equals("Result") && findEnumInCurrentModule("Result") == null
                    && memberName.equals("Ok") && call.args().size() == 1) {
                    ctx.code.new_(ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"));
                    ctx.code.dup();
                    ctx.code.ldc("Ok");
                    generateExpr(ctx, call.args().get(0));
                    boxIfPrimitive(ctx, call.args().get(0));
                    ctx.code.invokespecial(
                        ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
                        ConstantDescs.INIT_NAME,
                        MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object)
                    );
                    return;
                }
                if (targetName.equals("Result") && findEnumInCurrentModule("Result") == null
                    && memberName.equals("Err") && call.args().size() == 1) {
                    ctx.code.new_(ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"));
                    ctx.code.dup();
                    ctx.code.ldc("Err");
                    generateExpr(ctx, call.args().get(0));
                    boxIfPrimitive(ctx, call.args().get(0));
                    ctx.code.invokespecial(
                        ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
                        ConstantDescs.INIT_NAME,
                        MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object)
                    );
                    return;
                }
                if (targetName.equals("Option") && findEnumInCurrentModule("Option") == null
                    && memberName.equals("Some") && call.args().size() == 1) {
                    generateExpr(ctx, call.args().get(0));
                    boxIfPrimitive(ctx, call.args().get(0));
                    ctx.code.invokestatic(
                        ClassDesc.of("java.util.Optional"),
                        "of",
                        MethodTypeDesc.of(ClassDesc.of("java.util.Optional"), ConstantDescs.CD_Object)
                    );
                    return;
                }
                if (targetName.equals("Option") && findEnumInCurrentModule("Option") == null
                    && memberName.equals("None") && call.args().isEmpty()) {
                    ctx.code.invokestatic(
                        ClassDesc.of("java.util.Optional"),
                        "empty",
                        MethodTypeDesc.of(ClassDesc.of("java.util.Optional"))
                    );
                    return;
                }
                if (targetName.equals("Budget") && memberName.equals("split") && call.args().size() == 2) {
                    generateExpr(ctx, call.args().get(0));
                    generateExpr(ctx, call.args().get(1));
                    ctx.code.invokestatic(
                        ClassDesc.of("yame.runtime.Budget"),
                        "split",
                        MethodTypeDesc.of(ClassDesc.of("yame.runtime.Pair"), ClassDesc.of("yame.runtime.Budget"), ConstantDescs.CD_long)
                    );
                    return;
                }
                if (targetName.equals("Budget") && memberName.equals("spend") && call.args().size() == 2) {
                    generateExpr(ctx, call.args().get(0));
                    generateExpr(ctx, call.args().get(1));
                    ctx.code.invokevirtual(
                        ClassDesc.of("yame.runtime.Budget"),
                        "spend",
                        MethodTypeDesc.of(ClassDesc.of("yame.runtime.Budget"), ConstantDescs.CD_long)
                    );
                    return;
                }
                if (targetName.equals("Secret") && memberName.equals("of") && call.args().size() == 1) {
                    generateExpr(ctx, call.args().get(0));
                    boxIfPrimitive(ctx, call.args().get(0));
                    ctx.code.invokestatic(
                        ClassDesc.of("yame.runtime.SecretValue"),
                        "of",
                        MethodTypeDesc.of(ClassDesc.of("yame.runtime.SecretValue"), ConstantDescs.CD_Object)
                    );
                    return;
                }
                if (targetName.equals("Secret") && memberName.equals("map") && call.args().size() == 2) {
                    generateExpr(ctx, call.args().get(0));
                    generateExpr(ctx, call.args().get(1));
                    ctx.code.invokevirtual(
                        ClassDesc.of("yame.runtime.SecretValue"),
                        "map",
                        MethodTypeDesc.of(ClassDesc.of("yame.runtime.SecretValue"), ClassDesc.of("java.util.function.Function"))
                    );
                    return;
                }
                if (targetName.equals("Secret") && memberName.equals("expose") && call.args().size() == 1) {
                    generateExpr(ctx, call.args().get(0));
                    ctx.code.invokevirtual(
                        ClassDesc.of("yame.runtime.SecretValue"),
                        "expose",
                        MethodTypeDesc.of(ConstantDescs.CD_Object)
                    );
                    return;
                }
                if (targetName.equals("Untrusted") && memberName.equals("of") && call.args().size() == 1
                    && findUserTypeInCurrentScope("Untrusted") == null) {
                    generateExpr(ctx, call.args().get(0));
                    boxIfPrimitive(ctx, call.args().get(0));
                    ctx.code.invokestatic(
                        CD_UNTRUSTED_VALUE,
                        "of",
                        MethodTypeDesc.of(CD_UNTRUSTED_VALUE, ConstantDescs.CD_Object)
                    );
                    return;
                }
                if (targetName.equals("Validated") && memberName.equals("of") && call.args().size() == 1
                    && findUserTypeInCurrentScope("Validated") == null) {
                    generateExpr(ctx, call.args().get(0));
                    boxIfPrimitive(ctx, call.args().get(0));
                    ctx.code.invokestatic(
                        CD_VALIDATED_VALUE,
                        "of",
                        MethodTypeDesc.of(CD_VALIDATED_VALUE, ConstantDescs.CD_Object)
                    );
                    return;
                }
                if (targetName.equals("List") && !ctx.locals.containsKey("List")) {
                    ClassDesc listRt = ClassDesc.of("yame.runtime.ListRuntime");
                    ClassDesc listDesc = ClassDesc.of("java.util.List");
                    ClassDesc fnDesc = ClassDesc.of("java.util.function.Function");
                    if (memberName.equals("map") && call.args().size() == 2) {
                        generateExpr(ctx, call.args().get(0));
                        ctx.code.checkcast(listDesc);
                        ctx.code.invokeinterface(
                            ClassDesc.of("java.util.Collection"),
                            "stream",
                            MethodTypeDesc.of(ClassDesc.of("java.util.stream.Stream"))
                        );
                        generateExpr(ctx, call.args().get(1));
                        ctx.code.checkcast(fnDesc);
                        ctx.code.invokeinterface(
                            ClassDesc.of("java.util.stream.Stream"),
                            "map",
                            MethodTypeDesc.of(ClassDesc.of("java.util.stream.Stream"), fnDesc)
                        );
                        ctx.code.invokeinterface(
                            ClassDesc.of("java.util.stream.Stream"),
                            "toList",
                            MethodTypeDesc.of(listDesc)
                        );
                        return;
                    }
                    if (memberName.equals("filter") && call.args().size() == 2) {
                        generateExpr(ctx, call.args().get(0));
                        ctx.code.checkcast(listDesc);
                        generateExpr(ctx, call.args().get(1));
                        ctx.code.checkcast(fnDesc);
                        ctx.code.invokestatic(listRt, "filter",
                            MethodTypeDesc.of(listDesc, listDesc, fnDesc));
                        return;
                    }
                    if (memberName.equals("append") && call.args().size() == 2) {
                        generateExpr(ctx, call.args().get(0));
                        ctx.code.checkcast(listDesc);
                        generateExpr(ctx, call.args().get(1));
                        boxIfPrimitive(ctx, call.args().get(1));
                        ctx.code.invokestatic(listRt, "append",
                            MethodTypeDesc.of(listDesc, listDesc, ConstantDescs.CD_Object));
                        return;
                    }
                    if (memberName.equals("concat") && call.args().size() == 2) {
                        generateExpr(ctx, call.args().get(0));
                        ctx.code.checkcast(listDesc);
                        generateExpr(ctx, call.args().get(1));
                        ctx.code.checkcast(listDesc);
                        ctx.code.invokestatic(listRt, "concat",
                            MethodTypeDesc.of(listDesc, listDesc, listDesc));
                        return;
                    }
                    if (memberName.equals("reverse") && call.args().size() == 1) {
                        generateExpr(ctx, call.args().get(0));
                        ctx.code.checkcast(listDesc);
                        ctx.code.invokestatic(listRt, "reverse",
                            MethodTypeDesc.of(listDesc, listDesc));
                        return;
                    }
                }
                if (targetName.equals("String")) {
                    ClassDesc strRt = ClassDesc.of("yame.runtime.StringRuntime");
                    ClassDesc optDesc = ClassDesc.of("java.util.Optional");
                    if (memberName.equals("join") && call.args().size() == 2) {
                        generateExpr(ctx, call.args().get(0));
                        generateExpr(ctx, call.args().get(1));
                        ctx.code.invokestatic(strRt, "join",
                            MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_String, ClassDesc.of("java.util.List")));
                        return;
                    }
                    if ((memberName.equals("parseInt") || memberName.equals("parseLong") || memberName.equals("parseDouble"))
                        && call.args().size() == 1) {
                        generateExpr(ctx, call.args().get(0));
                        ctx.code.invokestatic(strRt, memberName,
                            MethodTypeDesc.of(optDesc, ConstantDescs.CD_String));
                        return;
                    }
                }
                if (targetName.equals("Map")) {
                    ClassDesc mapRt = ClassDesc.of("yame.runtime.MapRuntime");
                    ClassDesc mapDesc = ClassDesc.of("java.util.Map");
                    if (memberName.equals("empty") && call.args().isEmpty()) {
                        ctx.code.invokestatic(mapRt, "empty", MethodTypeDesc.of(mapDesc));
                        return;
                    }
                    if (memberName.equals("of")) {
                        int n = call.args().size();
                        if (n == 0) {
                            ctx.code.invokestatic(mapRt, "of", MethodTypeDesc.of(mapDesc));
                            return;
                        }
                        if (n <= 10 && n % 2 == 0) {
                            ClassDesc[] params = new ClassDesc[n];
                            Arrays.fill(params, ConstantDescs.CD_Object);
                            for (var arg : call.args()) {
                                generateExpr(ctx, arg);
                                boxIfPrimitive(ctx, arg);
                            }
                            ctx.code.invokestatic(mapRt, "of", MethodTypeDesc.of(mapDesc, params));
                            return;
                        }
                        if (n % 2 == 0) {
                            ctx.code.ldc(n);
                            ctx.code.anewarray(ConstantDescs.CD_Object);
                            for (int i = 0; i < n; i++) {
                                ctx.code.dup();
                                ctx.code.ldc(i);
                                generateExpr(ctx, call.args().get(i));
                                boxIfPrimitive(ctx, call.args().get(i));
                                ctx.code.aastore();
                            }
                            ctx.code.invokestatic(mapRt, "fromEntries",
                                MethodTypeDesc.of(mapDesc, ConstantDescs.CD_Object.arrayType()));
                            return;
                        }
                    }
                }
                RecordDecl targetRec = findRecord(targetName);
                if (targetRec != null && (memberName.equals("decodeJson") || memberName.equals("decodeBinary"))) {
                    var recDesc = classDescForDecl(targetRec, targetRec.name());
                    generateExpr(ctx, call.args().get(0));
                    ctx.code.invokestatic(
                        recDesc,
                        memberName,
                        MethodTypeDesc.of(
                            ConstantDescs.CD_Object,
                            memberName.equals("decodeJson") ? ConstantDescs.CD_String : ConstantDescs.CD_byte.arrayType()
                        )
                    );
                    return;
                }
                if (memberName.equals("fromJson") && call.args().size() == 1) {
                    TopLevelDecl jsonTarget = null;
                    TypeExpr callType = typedProgram.typeOf(call);
                    if (callType != null) {
                        TypeExpr unwrappedCallType = typeNormalizer.unwrapToCarrier(callType);
                        if (unwrappedCallType instanceof GenericTypeExpr gen && !gen.typeArgs().isEmpty()) {
                            TypeExpr okType = gen.typeArgs().get(0);
                            jsonTarget = resolveJsonCodecTarget(okType, getTypeName(okType));
                        }
                    }
                    if (jsonTarget == null) {
                        jsonTarget = targetRec != null ? targetRec : findData(targetName);
                        if (jsonTarget == null) jsonTarget = findEnum(targetName);
                    }
                    if (jsonTarget != null) {
                        String declName = switch (jsonTarget) {
                            case RecordDecl r -> r.name();
                            case DataDecl d -> d.name();
                            case EnumDecl e -> e.name();
                            case FnDecl _, TypeAliasDecl _, ProtocolDecl _, SpecFnDecl _, LemmaDecl _ ->
                                targetName.contains(".") ? targetName.substring(targetName.lastIndexOf('.') + 1) : targetName;
                        };
                        ClassDesc targetDesc = classDescForDecl(jsonTarget, declName);
                        boolean isIface = jsonTarget instanceof EnumDecl && isJava25Target();
                        generateExpr(ctx, call.args().get(0));
                        ctx.code.invokestatic(
                            targetDesc,
                            "fromJson",
                            MethodTypeDesc.of(ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"), ConstantDescs.CD_String),
                            isIface
                        );
                        return;
                    }
                }
                EnumDecl targetEnum = findEnum(targetName);
                if (targetEnum != null) {
                    for (var variant : targetEnum.variants()) {
                        if (variant.name().equals(memberName)) {
                            var variantClassDesc = ClassDesc.ofInternalName(
                                internalNameForDecl(targetEnum, targetEnum.name() + "$" + memberName));
                            ctx.code.new_(variantClassDesc);
                            ctx.code.dup();
                            for (var arg : call.args()) {
                                generateExpr(ctx, arg);
                            }
                            var paramDescs = variant.fields().stream()
                                .map(f -> typeToClassDesc(f.type()))
                                .toArray(ClassDesc[]::new);
                            ctx.code.invokespecial(variantClassDesc, ConstantDescs.INIT_NAME,
                                MethodTypeDesc.of(ConstantDescs.CD_void, paramDescs));
                            return;
                        }
                    }
                }
                // Built-in error enum variant (e.g., OverflowError.IntOverflow())
                if (memberName.equals("IntOverflow") || memberName.equals("OutOfRange") || memberName.equals("OutOfBounds")) {
                    ctx.code.ldc(memberName);
                    return;
                }
            }

            // Instance method calls (e.g. b.remaining(), b.spend(x), b.split(x), String/Map/List/numeric methods, obj.toJson())
            var memberName = access.fieldName();
            ProtocolDecl instProto = resolveProtocolDeclForExpr(ctx, access.object());
            if (instProto != null) {
                List<ProtocolDecl.Transition> candidates = collectProtocolTransitions(instProto, memberName);
                if (memberName.equals("state") && call.args().isEmpty() && candidates.isEmpty()) {
                    generateExpr(ctx, access.object());
                    ctx.code.checkcast(CD_PROTOCOL_TOKEN);
                    ctx.code.invokevirtual(
                        CD_PROTOCOL_TOKEN,
                        "state",
                        MethodTypeDesc.of(ConstantDescs.CD_String)
                    );
                    return;
                }
                if (!candidates.isEmpty()) {
                    generateExpr(ctx, access.object());
                    ctx.code.checkcast(CD_PROTOCOL_TOKEN);
                    String knownFromState = resolveProtocolFromState(ctx, access.object());
                    emitProtocolTransition(ctx, instProto, candidates, knownFromState);
                    return;
                }
            }
            var objType = inferTypeName(ctx, access.object());
            if ("Untrusted".equals(objType) && "raw".equals(memberName) && call.args().isEmpty()
                && isBuiltinWrapperObject(ctx, access.object(), "Untrusted")) {
                generateExpr(ctx, access.object());
                ctx.code.checkcast(CD_UNTRUSTED_VALUE);
                ctx.code.invokevirtual(CD_UNTRUSTED_VALUE, "raw", MethodTypeDesc.of(ConstantDescs.CD_Object));
                TypeExpr innerTypeExpr = resolveWrappedInnerTypeExpr(ctx, access.object(), "Untrusted");
                String innerTypeName = innerTypeExpr != null
                    ? getTypeName(innerTypeExpr)
                    : resolveWrappedInnerTypeName(ctx, access.object(), "Untrusted");
                castOrUnboxToType(ctx, innerTypeExpr, innerTypeName);
                return;
            }
            if ("Validated".equals(objType) && ("value".equals(memberName) || "get".equals(memberName))
                && call.args().isEmpty() && isBuiltinWrapperObject(ctx, access.object(), "Validated")) {
                generateExpr(ctx, access.object());
                ctx.code.checkcast(CD_VALIDATED_VALUE);
                ctx.code.invokevirtual(
                    CD_VALIDATED_VALUE,
                    "get".equals(memberName) ? "get" : "value",
                    MethodTypeDesc.of(ConstantDescs.CD_Object)
                );
                TypeExpr innerTypeExpr = resolveWrappedInnerTypeExpr(ctx, access.object(), "Validated");
                String innerTypeName = innerTypeExpr != null
                    ? getTypeName(innerTypeExpr)
                    : resolveWrappedInnerTypeName(ctx, access.object(), "Validated");
                castOrUnboxToType(ctx, innerTypeExpr, innerTypeName);
                return;
            }
            if ((BUILTIN_VALIDATION_ERROR_TYPE.equals(objType) || "ValidationError".equals(objType))
                && ("code".equals(memberName) || "message".equals(memberName))
                && call.args().isEmpty() && isBuiltinValidationErrorObject(ctx, access.object())) {
                generateExpr(ctx, access.object());
                ctx.code.checkcast(CD_VALIDATION_ERROR);
                ctx.code.invokevirtual(CD_VALIDATION_ERROR, memberName, MethodTypeDesc.of(ConstantDescs.CD_String));
                return;
            }
            if (objType.equals("String")) {
                ClassDesc strRt = ClassDesc.of("yame.runtime.StringRuntime");
                ClassDesc optDesc = ClassDesc.of("java.util.Optional");
                ClassDesc listDesc = ClassDesc.of("java.util.List");
                switch (memberName) {
                    case "length" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokestatic(strRt, "length", MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_String));
                        return;
                    }
                    case "isEmpty" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokestatic(strRt, "isEmpty", MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_String));
                        return;
                    }
                    case "contains", "startsWith", "endsWith" -> {
                        generateExpr(ctx, access.object());
                        generateExpr(ctx, call.args().get(0));
                        ctx.code.invokestatic(strRt, memberName,
                            MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_String, ConstantDescs.CD_String));
                        return;
                    }
                    case "trim", "toUpperCase", "toLowerCase" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokestatic(strRt, memberName,
                            MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_String));
                        return;
                    }
                    case "replace" -> {
                        generateExpr(ctx, access.object());
                        generateExpr(ctx, call.args().get(0));
                        generateExpr(ctx, call.args().get(1));
                        ctx.code.invokestatic(strRt, "replace",
                            MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_String, ConstantDescs.CD_String, ConstantDescs.CD_String));
                        return;
                    }
                    case "split" -> {
                        generateExpr(ctx, access.object());
                        generateExpr(ctx, call.args().get(0));
                        ctx.code.invokestatic(strRt, "split",
                            MethodTypeDesc.of(listDesc, ConstantDescs.CD_String, ConstantDescs.CD_String));
                        return;
                    }
                    case "substring" -> {
                        generateExpr(ctx, access.object());
                        generateExpr(ctx, call.args().get(0));
                        generateExpr(ctx, call.args().get(1));
                        ctx.code.invokestatic(strRt, "substring",
                            MethodTypeDesc.of(optDesc, ConstantDescs.CD_String, ConstantDescs.CD_int, ConstantDescs.CD_int));
                        return;
                    }
                    case "indexOf" -> {
                        generateExpr(ctx, access.object());
                        generateExpr(ctx, call.args().get(0));
                        ctx.code.invokestatic(strRt, "indexOf",
                            MethodTypeDesc.of(optDesc, ConstantDescs.CD_String, ConstantDescs.CD_String));
                        return;
                    }
                    case "toString" -> {
                        generateExpr(ctx, access.object());
                        return;
                    }
                    default -> {}
                }
            }
            if (objType.equals("Map")) {
                ClassDesc mapRt = ClassDesc.of("yame.runtime.MapRuntime");
                ClassDesc mapDesc = ClassDesc.of("java.util.Map");
                ClassDesc optDesc = ClassDesc.of("java.util.Optional");
                ClassDesc listDesc = ClassDesc.of("java.util.List");
                switch (memberName) {
                    case "get" -> {
                        generateExpr(ctx, access.object());
                        generateExpr(ctx, call.args().get(0));
                        boxIfPrimitive(ctx, call.args().get(0));
                        ctx.code.invokestatic(mapRt, "get",
                            MethodTypeDesc.of(optDesc, mapDesc, ConstantDescs.CD_Object));
                        return;
                    }
                    case "put" -> {
                        generateExpr(ctx, access.object());
                        generateExpr(ctx, call.args().get(0));
                        boxIfPrimitive(ctx, call.args().get(0));
                        generateExpr(ctx, call.args().get(1));
                        boxIfPrimitive(ctx, call.args().get(1));
                        ctx.code.invokestatic(mapRt, "put",
                            MethodTypeDesc.of(mapDesc, mapDesc, ConstantDescs.CD_Object, ConstantDescs.CD_Object));
                        return;
                    }
                    case "remove" -> {
                        generateExpr(ctx, access.object());
                        generateExpr(ctx, call.args().get(0));
                        boxIfPrimitive(ctx, call.args().get(0));
                        ctx.code.invokestatic(mapRt, "remove",
                            MethodTypeDesc.of(mapDesc, mapDesc, ConstantDescs.CD_Object));
                        return;
                    }
                    case "containsKey" -> {
                        generateExpr(ctx, access.object());
                        generateExpr(ctx, call.args().get(0));
                        boxIfPrimitive(ctx, call.args().get(0));
                        ctx.code.invokestatic(mapRt, "containsKey",
                            MethodTypeDesc.of(ConstantDescs.CD_boolean, mapDesc, ConstantDescs.CD_Object));
                        return;
                    }
                    case "keys", "values" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokestatic(mapRt, memberName, MethodTypeDesc.of(listDesc, mapDesc));
                        return;
                    }
                    case "size" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokestatic(mapRt, "size", MethodTypeDesc.of(ConstantDescs.CD_int, mapDesc));
                        return;
                    }
                    case "isEmpty" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokestatic(mapRt, "isEmpty", MethodTypeDesc.of(ConstantDescs.CD_boolean, mapDesc));
                        return;
                    }
                    default -> {}
                }
            }
            if (objType.equals("List") || objType.equals("Tuple")) {
                ClassDesc listRt = ClassDesc.of("yame.runtime.ListRuntime");
                ClassDesc listDesc = ClassDesc.of("java.util.List");
                ClassDesc fnDesc = ClassDesc.of("java.util.function.Function");
                switch (memberName) {
                    case "length" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokeinterface(listDesc, "size", MethodTypeDesc.of(ConstantDescs.CD_int));
                        return;
                    }
                    case "isEmpty" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokeinterface(listDesc, "isEmpty", MethodTypeDesc.of(ConstantDescs.CD_boolean));
                        return;
                    }
                    case "head" -> {
                        emitListHead(ctx, access.object());
                        return;
                    }
                    case "get" -> {
                        emitListGet(ctx, access.object(), call.args().get(0));
                        return;
                    }
                    case "contains" -> {
                        generateExpr(ctx, access.object());
                        generateExpr(ctx, call.args().get(0));
                        boxIfPrimitive(ctx, call.args().get(0));
                        ctx.code.invokeinterface(listDesc, "contains",
                            MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object));
                        return;
                    }
                    case "append" -> {
                        if (objType.equals("List")) {
                            generateExpr(ctx, access.object());
                            ctx.code.checkcast(listDesc);
                            generateExpr(ctx, call.args().get(0));
                            boxIfPrimitive(ctx, call.args().get(0));
                            ctx.code.invokestatic(listRt, "append",
                                MethodTypeDesc.of(listDesc, listDesc, ConstantDescs.CD_Object));
                            return;
                        }
                    }
                    case "concat" -> {
                        if (objType.equals("List")) {
                            generateExpr(ctx, access.object());
                            ctx.code.checkcast(listDesc);
                            generateExpr(ctx, call.args().get(0));
                            ctx.code.checkcast(listDesc);
                            ctx.code.invokestatic(listRt, "concat",
                                MethodTypeDesc.of(listDesc, listDesc, listDesc));
                            return;
                        }
                    }
                    case "reverse" -> {
                        if (objType.equals("List")) {
                            generateExpr(ctx, access.object());
                            ctx.code.checkcast(listDesc);
                            ctx.code.invokestatic(listRt, "reverse",
                                MethodTypeDesc.of(listDesc, listDesc));
                            return;
                        }
                    }
                    case "filter" -> {
                        if (objType.equals("List")) {
                            generateExpr(ctx, access.object());
                            ctx.code.checkcast(listDesc);
                            generateExpr(ctx, call.args().get(0));
                            ctx.code.checkcast(fnDesc);
                            ctx.code.invokestatic(listRt, "filter",
                                MethodTypeDesc.of(listDesc, listDesc, fnDesc));
                            return;
                        }
                    }
                    default -> {}
                }
            }
            if (objType.equals("Int")) {
                switch (memberName) {
                    case "toInt" -> { generateExpr(ctx, access.object()); return; }
                    case "toLong" -> { generateExpr(ctx, access.object()); ctx.code.i2l(); return; }
                    case "toFloat" -> { generateExpr(ctx, access.object()); ctx.code.i2f(); return; }
                    case "toDouble" -> { generateExpr(ctx, access.object()); ctx.code.i2d(); return; }
                    case "toString" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokestatic(ClassDesc.of("java.lang.Integer"), "toString",
                            MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_int));
                        return;
                    }
                    default -> {}
                }
            }
            if (objType.equals("Long")) {
                switch (memberName) {
                    case "toInt" -> { generateExpr(ctx, access.object()); ctx.code.l2i(); return; }
                    case "toLong" -> { generateExpr(ctx, access.object()); return; }
                    case "toFloat" -> { generateExpr(ctx, access.object()); ctx.code.l2f(); return; }
                    case "toDouble" -> { generateExpr(ctx, access.object()); ctx.code.l2d(); return; }
                    case "toString" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokestatic(ClassDesc.of("java.lang.Long"), "toString",
                            MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_long));
                        return;
                    }
                    default -> {}
                }
            }
            if (objType.equals("Float")) {
                switch (memberName) {
                    case "toInt" -> { generateExpr(ctx, access.object()); ctx.code.f2i(); return; }
                    case "toLong" -> { generateExpr(ctx, access.object()); ctx.code.f2l(); return; }
                    case "toFloat" -> { generateExpr(ctx, access.object()); return; }
                    case "toDouble" -> { generateExpr(ctx, access.object()); ctx.code.f2d(); return; }
                    case "isNaN" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokestatic(ClassDesc.of("java.lang.Float"), "isNaN",
                            MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_float));
                        return;
                    }
                    case "isInfinite" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokestatic(ClassDesc.of("java.lang.Float"), "isInfinite",
                            MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_float));
                        return;
                    }
                    case "toString" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokestatic(ClassDesc.of("java.lang.Float"), "toString",
                            MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_float));
                        return;
                    }
                    default -> {}
                }
            }
            if (objType.equals("Double")) {
                switch (memberName) {
                    case "toInt" -> { generateExpr(ctx, access.object()); ctx.code.d2i(); return; }
                    case "toLong" -> { generateExpr(ctx, access.object()); ctx.code.d2l(); return; }
                    case "toFloat" -> { generateExpr(ctx, access.object()); ctx.code.d2f(); return; }
                    case "toDouble" -> { generateExpr(ctx, access.object()); return; }
                    case "isNaN" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokestatic(ClassDesc.of("java.lang.Double"), "isNaN",
                            MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_double));
                        return;
                    }
                    case "isInfinite" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokestatic(ClassDesc.of("java.lang.Double"), "isInfinite",
                            MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_double));
                        return;
                    }
                    case "toString" -> {
                        generateExpr(ctx, access.object());
                        ctx.code.invokestatic(ClassDesc.of("java.lang.Double"), "toString",
                            MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_double));
                        return;
                    }
                    default -> {}
                }
            }
            if (objType.equals("Bool") && memberName.equals("toString")) {
                generateExpr(ctx, access.object());
                ctx.code.invokestatic(ClassDesc.of("java.lang.Boolean"), "toString",
                    MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_boolean));
                return;
            }
            if (memberName.equals("remaining")) {
                generateExpr(ctx, access.object());
                ctx.code.invokevirtual(
                    ClassDesc.of("yame.runtime.Budget"),
                    "remaining",
                    MethodTypeDesc.of(ConstantDescs.CD_long)
                );
                return;
            }
            if (memberName.equals("spend") && call.args().size() == 1) {
                generateExpr(ctx, access.object());
                generateExpr(ctx, call.args().get(0));
                ctx.code.invokevirtual(
                    ClassDesc.of("yame.runtime.Budget"),
                    "spend",
                    MethodTypeDesc.of(ClassDesc.of("yame.runtime.Budget"), ConstantDescs.CD_long)
                );
                return;
            }
            if (memberName.equals("split") && call.args().size() == 1) {
                generateExpr(ctx, access.object());
                generateExpr(ctx, call.args().get(0));
                ctx.code.invokevirtual(
                    ClassDesc.of("yame.runtime.Budget"),
                    "split",
                    MethodTypeDesc.of(ClassDesc.of("yame.runtime.Pair"), ConstantDescs.CD_long)
                );
                return;
            }
            TypeExpr typedObj = typedProgram.typeOf(access.object());
            TopLevelDecl objDecl = typedObj != null ? typedProgram.resolveTypeTarget(typedObj) : null;
            RecordDecl objRec = objDecl instanceof RecordDecl r ? r : findRecord(objType);
            DataDecl objData = objDecl instanceof DataDecl d ? d : findData(objType);
            EnumDecl objEnum = objDecl instanceof EnumDecl e ? e : findEnum(objType);
            if (memberName.equals("toJson")) {
                if (objRec != null) {
                    generateExpr(ctx, access.object());
                    ctx.code.invokevirtual(
                        classDescForDecl(objRec, objRec.name()),
                        "toJson",
                        MethodTypeDesc.of(ConstantDescs.CD_String)
                    );
                    return;
                }
                if (objData != null) {
                    generateExpr(ctx, access.object());
                    ctx.code.invokevirtual(
                        classDescForDecl(objData, objData.name()),
                        "toJson",
                        MethodTypeDesc.of(ConstantDescs.CD_String)
                    );
                    return;
                }
                if (objEnum != null) {
                    generateExpr(ctx, access.object());
                    ClassDesc enumDesc = classDescForDecl(objEnum, objEnum.name());
                    if (isJava25Target()) {
                        ctx.code.invokeinterface(enumDesc, "toJson", MethodTypeDesc.of(ConstantDescs.CD_String));
                    } else {
                        ctx.code.invokevirtual(enumDesc, "toJson", MethodTypeDesc.of(ConstantDescs.CD_String));
                    }
                    return;
                }
            }
            if (memberName.equals("encodeBinary") && objRec != null) {
                generateExpr(ctx, access.object());
                ctx.code.invokevirtual(
                    classDescForDecl(objRec, objRec.name()),
                    "encodeBinary",
                    MethodTypeDesc.of(ConstantDescs.CD_byte.arrayType())
                );
                return;
            }
            if (memberName.equals("join") && call.args().isEmpty()) {
                generateExpr(ctx, access.object());
                ctx.code.checkcast(ClassDesc.of("yame.runtime.ScopeRuntime$TaskHandle"));
                ctx.code.invokevirtual(
                    ClassDesc.of("yame.runtime.ScopeRuntime$TaskHandle"),
                    "join",
                    MethodTypeDesc.of(ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"))
                );
                return;
            }
            ctx.code.ldc(memberName);
        } else {
            for (var arg : call.args()) {
                generateExpr(ctx, arg);
            }
        }
    }
    
    private void emitListHead(CodeGenContext ctx, Expr listExpr) {
        generateExpr(ctx, listExpr);
        var listSlot = ctx.allocateLocal("$list$" + ctx.nextSlot, "Object");
        ctx.code.astore(listSlot);
        ctx.code.aload(listSlot);
        ctx.code.invokeinterface(
            ClassDesc.of("java.util.List"),
            "isEmpty",
            MethodTypeDesc.of(ConstantDescs.CD_boolean)
        );
        ctx.code.ifThenElse(Opcode.IFNE,
            tb -> tb.invokestatic(
                ClassDesc.of("java.util.Optional"),
                "empty",
                MethodTypeDesc.of(ClassDesc.of("java.util.Optional"))
            ),
            fb -> {
                fb.aload(listSlot);
                fb.ldc(0);
                fb.invokeinterface(
                    ClassDesc.of("java.util.List"),
                    "get",
                    MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_int)
                );
                fb.invokestatic(
                    ClassDesc.of("java.util.Optional"),
                    "of",
                    MethodTypeDesc.of(ClassDesc.of("java.util.Optional"), ConstantDescs.CD_Object)
                );
            }
        );
    }

    private void emitListGet(CodeGenContext ctx, Expr listExpr, Expr indexExpr) {
        generateExpr(ctx, listExpr);
        var listSlot = ctx.allocateLocal("$list$" + ctx.nextSlot, "Object");
        ctx.code.astore(listSlot);
        generateExpr(ctx, indexExpr);
        var indexSlot = ctx.allocateLocal("$idx$" + ctx.nextSlot, "Int");
        ctx.code.istore(indexSlot);

        ctx.code.iload(indexSlot);
        ctx.code.ldc(0);
        var outOfBounds = ctx.code.newLabel();
        var end = ctx.code.newLabel();

        ctx.code.if_icmplt(outOfBounds);
        ctx.code.iload(indexSlot);
        ctx.code.aload(listSlot);
        ctx.code.invokeinterface(
            ClassDesc.of("java.util.List"),
            "size",
            MethodTypeDesc.of(ConstantDescs.CD_int)
        );
        ctx.code.if_icmpge(outOfBounds);

        ctx.code.aload(listSlot);
        ctx.code.iload(indexSlot);
        ctx.code.invokeinterface(
            ClassDesc.of("java.util.List"),
            "get",
            MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_int)
        );
        ctx.code.invokestatic(
            ClassDesc.of("java.util.Optional"),
            "of",
            MethodTypeDesc.of(ClassDesc.of("java.util.Optional"), ConstantDescs.CD_Object)
        );
        ctx.code.goto_(end);

        ctx.code.labelBinding(outOfBounds);
        ctx.code.invokestatic(
            ClassDesc.of("java.util.Optional"),
            "empty",
            MethodTypeDesc.of(ClassDesc.of("java.util.Optional"))
        );

        ctx.code.labelBinding(end);
    }

    /**
     * STDLIB-07: Generate checked arithmetic that returns Result
     * On success: Ok(result), on overflow: Err(OverflowError.IntOverflow())
     */
    private void generateCheckedArithmetic(CodeGenContext ctx, String mathMethod, String errorVariant) {
        var aSlot = ctx.allocateLocal("$a$" + ctx.nextSlot, "Int");
        var bSlot = ctx.allocateLocal("$b$" + ctx.nextSlot, "Int");
        ctx.code.istore(bSlot);
        ctx.code.istore(aSlot);
        
        var tryStart = ctx.code.newLabel();
        var tryEnd = ctx.code.newLabel();
        var catchStart = ctx.code.newLabel();
        var end = ctx.code.newLabel();
        
        ctx.code.exceptionCatch(tryStart, tryEnd, catchStart, ClassDesc.of("java.lang.ArithmeticException"));
        
        ctx.code.labelBinding(tryStart);
        ctx.code.iload(aSlot);
        ctx.code.iload(bSlot);
        ctx.code.invokestatic(
            ClassDesc.of("java.lang.Math"),
            mathMethod,
            MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_int, ConstantDescs.CD_int)
        );
        ctx.code.invokestatic(
            ClassDesc.of("java.lang.Integer"),
            "valueOf",
            MethodTypeDesc.of(ClassDesc.of("java.lang.Integer"), ConstantDescs.CD_int)
        );
        ctx.code.labelBinding(tryEnd);
        
        var resultSlot = ctx.allocateLocal("$result$" + ctx.nextSlot, "Object");
        ctx.code.astore(resultSlot);
        ctx.code.new_(ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"));
        ctx.code.dup();
        ctx.code.ldc("Ok");
        ctx.code.aload(resultSlot);
        ctx.code.invokespecial(
            ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
            ConstantDescs.INIT_NAME,
            MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object)
        );
        ctx.code.goto_(end);
        
        ctx.code.labelBinding(catchStart);
        ctx.code.pop();
        ctx.code.new_(ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"));
        ctx.code.dup();
        ctx.code.ldc("Err");
        ctx.code.ldc(errorVariant);
        ctx.code.invokespecial(
            ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
            ConstantDescs.INIT_NAME,
            MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object)
        );
        
        ctx.code.labelBinding(end);
    }
    
    /**
     * Box primitive values for use in generic contexts.
     * STDLIB-01: Value types box transparently at Java boundaries.
     */
    private void boxIfPrimitive(CodeGenContext ctx, Expr expr) {
        boxSlotIfPrimitive(ctx.code, inferTypeName(ctx, expr));
    }
    
    private boolean isBudgetSplitExpr(Expr expr) {
        Expr cur = expr;
        while (cur instanceof ParenExpr p) cur = p.inner();
        if (cur instanceof CallExpr c && c.callee() instanceof FieldAccessExpr fa && fa.fieldName().equals("split")) {
            return true;
        }
        return false;
    }

    private void unboxIfNeeded(CodeGenContext ctx, String targetTypeName) {
        switch (targetTypeName) {
            case "Int" -> {
                ctx.code.checkcast(ClassDesc.of("java.lang.Integer"));
                ctx.code.invokevirtual(
                    ClassDesc.of("java.lang.Integer"),
                    "intValue",
                    MethodTypeDesc.of(ConstantDescs.CD_int)
                );
            }
            case "Long" -> {
                ctx.code.checkcast(ClassDesc.of("java.lang.Long"));
                ctx.code.invokevirtual(
                    ClassDesc.of("java.lang.Long"),
                    "longValue",
                    MethodTypeDesc.of(ConstantDescs.CD_long)
                );
            }
            case "Float" -> {
                ctx.code.checkcast(ClassDesc.of("java.lang.Float"));
                ctx.code.invokevirtual(
                    ClassDesc.of("java.lang.Float"),
                    "floatValue",
                    MethodTypeDesc.of(ConstantDescs.CD_float)
                );
            }
            case "Double" -> {
                ctx.code.checkcast(ClassDesc.of("java.lang.Double"));
                ctx.code.invokevirtual(
                    ClassDesc.of("java.lang.Double"),
                    "doubleValue",
                    MethodTypeDesc.of(ConstantDescs.CD_double)
                );
            }
            case "Bool" -> {
                ctx.code.checkcast(ClassDesc.of("java.lang.Boolean"));
                ctx.code.invokevirtual(
                    ClassDesc.of("java.lang.Boolean"),
                    "booleanValue",
                    MethodTypeDesc.of(ConstantDescs.CD_boolean)
                );
            }
            case "String" -> ctx.code.checkcast(ConstantDescs.CD_String);
            case "Budget" -> ctx.code.checkcast(ClassDesc.of("yame.runtime.Budget"));
            case "Secret" -> ctx.code.checkcast(ClassDesc.of("yame.runtime.SecretValue"));
            case "Untrusted" -> ctx.code.checkcast(CD_UNTRUSTED_VALUE);
            case "Validated" -> ctx.code.checkcast(CD_VALIDATED_VALUE);
            case "Pair" -> ctx.code.checkcast(ClassDesc.of("yame.runtime.Pair"));
            case "Task" -> ctx.code.checkcast(ClassDesc.of("yame.runtime.ScopeRuntime$TaskHandle"));
            case "AdapterError" -> ctx.code.checkcast(CD_ADAPTER_ERROR);
            case BUILTIN_VALIDATION_ERROR_TYPE -> ctx.code.checkcast(CD_VALIDATION_ERROR);
            case "ValidationError" -> {
                TopLevelDecl shadowed = isLegacyUntypedMode()
                    ? findUserTypeInCurrentScope("ValidationError")
                    : findDefaultPackageUserType("ValidationError");
                if (shadowed == null) {
                    shadowed = isLegacyUntypedMode()
                        ? findDefaultPackageUserType("ValidationError")
                        : findUserTypeInCurrentScope("ValidationError");
                }
                if (shadowed instanceof RecordDecl r) {
                    ctx.code.checkcast(classDescForDecl(r, r.name()));
                } else if (shadowed instanceof DataDecl d) {
                    ctx.code.checkcast(classDescForDecl(d, d.name()));
                } else if (shadowed instanceof EnumDecl e) {
                    ctx.code.checkcast(classDescForDecl(e, e.name()));
                } else {
                    ctx.code.checkcast(CD_VALIDATION_ERROR);
                }
            }
            case "List", "Tuple" -> ctx.code.checkcast(ClassDesc.of("java.util.List"));
            case "Map" -> ctx.code.checkcast(ClassDesc.of("java.util.Map"));
            case "Option" -> {
                EnumDecl curOption = findEnumInCurrentModule("Option");
                ctx.code.checkcast(curOption != null
                    ? classDescForDecl(curOption, "Option")
                    : ClassDesc.of("java.util.Optional"));
            }
            case "Result" -> {
                EnumDecl curResult = findEnumInCurrentModule("Result");
                ctx.code.checkcast(curResult != null
                    ? classDescForDecl(curResult, "Result")
                    : ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"));
            }
            case "Supplier" -> ctx.code.checkcast(ClassDesc.of("java.util.function.Supplier"));
            case "Function" -> ctx.code.checkcast(ClassDesc.of("java.util.function.Function"));
            case "BiFunction" -> ctx.code.checkcast(ClassDesc.of("java.util.function.BiFunction"));
            default -> {
                RecordDecl r = findRecord(targetTypeName);
                if (r != null) {
                    ctx.code.checkcast(classDescForDecl(r, r.name()));
                    break;
                }
                DataDecl d = findData(targetTypeName);
                if (d != null) {
                    ctx.code.checkcast(classDescForDecl(d, d.name()));
                    break;
                }
                EnumDecl e = findEnum(targetTypeName);
                if (e != null) {
                    ctx.code.checkcast(classDescForDecl(e, e.name()));
                    break;
                }
                ProtocolDecl p = findProtocol(targetTypeName);
                if (p != null) {
                    ctx.code.checkcast(CD_PROTOCOL_TOKEN);
                }
            }
        }
    }
    
    /**
     * NULL-02: Convert Java null to YAME Option.
     * Used at Java interop boundaries.
     */
    public static void generateNullToOption(CodeBuilder code) {
        code.dup();
        code.ifThenElse(Opcode.IFNULL,
            tb -> {
                tb.pop();
                tb.invokestatic(
                    ClassDesc.of("java.util.Optional"),
                    "empty",
                    MethodTypeDesc.of(ClassDesc.of("java.util.Optional"))
                );
            },
            fb -> fb.invokestatic(
                ClassDesc.of("java.util.Optional"),
                "of",
                MethodTypeDesc.of(ClassDesc.of("java.util.Optional"), ConstantDescs.CD_Object)
            )
        );
    }
    
    private void generateConstructor(CodeGenContext ctx, ConstructorExpr ctor) {
        TopLevelDecl target = typedProgram.resolveConstructorTarget(ctor);
        if (target == null && "ValidationError".equals(ctor.typePath()) && !isBuiltinValidationErrorShadowed()) {
            Expr codeExpr = null;
            Expr msgExpr = null;
            for (var field : ctor.fields()) {
                if ("code".equals(field.name())) codeExpr = field.value();
                else if ("message".equals(field.name())) msgExpr = field.value();
            }
            if (codeExpr == null && !ctor.fields().isEmpty()) codeExpr = ctor.fields().get(0).value();
            if (msgExpr == null && ctor.fields().size() >= 2) msgExpr = ctor.fields().get(1).value();
            if (codeExpr != null && msgExpr != null) {
                ctx.code.new_(CD_VALIDATION_ERROR);
                ctx.code.dup();
                generateExpr(ctx, codeExpr);
                generateExpr(ctx, msgExpr);
                ctx.code.invokespecial(
                    CD_VALIDATION_ERROR,
                    ConstantDescs.INIT_NAME,
                    MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String, ConstantDescs.CD_String)
                );
                return;
            }
        }
        if (target == null) {
            RecordDecl rec = findRecord(ctor.typePath());
            target = rec != null ? rec : findData(ctor.typePath());
        }

        ClassDesc classDesc;
        ClassDesc[] paramTypes;
        if (target instanceof RecordDecl rec) {
            classDesc = classDescForDecl(rec, rec.name());
            paramTypes = rec.params().stream().map(p -> typeToClassDesc(p.type())).toArray(ClassDesc[]::new);
        } else if (target instanceof DataDecl data) {
            classDesc = classDescForDecl(data, data.name());
            paramTypes = data.fields().stream().map(f -> typeToClassDesc(f.type())).toArray(ClassDesc[]::new);
        } else {
            String shortName = ctor.typePath().contains(".")
                ? ctor.typePath().substring(ctor.typePath().lastIndexOf('.') + 1)
                : ctor.typePath();
            String prefix = currentModule.isEmpty() ? "" : currentModule.replace('.', '/') + "/";
            classDesc = ClassDesc.ofInternalName(prefix + shortName);
            paramTypes = new ClassDesc[ctor.fields().size()];
            Arrays.fill(paramTypes, ConstantDescs.CD_Object);
        }

        ctx.code.new_(classDesc);
        ctx.code.dup();

        for (var field : ctor.fields()) {
            generateExpr(ctx, field.value());
        }

        var ctorDesc = MethodTypeDesc.of(ConstantDescs.CD_void, paramTypes);
        ctx.code.invokespecial(classDesc, ConstantDescs.INIT_NAME, ctorDesc);
    }
    
    private void generateRefine(CodeGenContext ctx, CallExpr call) {
        if (call.typeArgs().isEmpty() || call.args().size() != 1) {
            ctx.code.new_(ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"));
            ctx.code.dup();
            ctx.code.ldc("Err");
            ctx.code.ldc("PredicateFailed");
            ctx.code.invokespecial(
                ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
                ConstantDescs.INIT_NAME,
                MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object)
            );
            return;
        }
        TypeExpr targetType = typeNormalizer.resolve(call.typeArgs().get(0));
        String baseTypeName = getTypeName(targetType);
        generateExpr(ctx, call.args().get(0));
        int valSlot = ctx.allocateLocal("$ref$" + ctx.nextSlot, baseTypeName);
        storeSlot(ctx.code, valSlot, baseTypeName);

        var failLabel = ctx.code.newLabel();
        var endLabel = ctx.code.newLabel();
        emitTypeConstraintCheck(
            ctx.code, targetType, valSlot, baseTypeName, failLabel,
            ctx.locals, ctx.localTypes, ctx.nextSlot
        );

        // Ok(boxedVal)
        ctx.code.new_(ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"));
        ctx.code.dup();
        ctx.code.ldc("Ok");
        loadSlot(ctx.code, valSlot, baseTypeName);
        boxSlotIfPrimitive(ctx.code, baseTypeName);
        ctx.code.invokespecial(
            ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
            ConstantDescs.INIT_NAME,
            MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object)
        );
        ctx.code.goto_(endLabel);

        // Err("PredicateFailed")
        ctx.code.labelBinding(failLabel);
        ctx.code.new_(ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"));
        ctx.code.dup();
        ctx.code.ldc("Err");
        ctx.code.ldc("PredicateFailed");
        ctx.code.invokespecial(
            ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
            ConstantDescs.INIT_NAME,
            MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object)
        );
        ctx.code.labelBinding(endLabel);
    }

    private void generateMatch(CodeGenContext ctx, MatchExpr matchExpr) {
        var scrutType = inferTypeName(ctx, matchExpr.scrutinee());
        TypeExpr scrutTypeExpr = resolveExpressionTypeExpr(ctx, matchExpr.scrutinee());
        generateExpr(ctx, matchExpr.scrutinee());
        if (matchExpr.arms().isEmpty()) {
            if (scrutType.equals("Long") || scrutType.equals("Double")) ctx.code.pop2();
            else if (!scrutType.equals("Unit")) ctx.code.pop();
            return;
        }
        String matchType = inferTypeName(ctx, matchExpr);
        if ("_".equals(matchType)) {
            matchType = "Object";
        }
        int scrutSlot = ctx.allocateLocal("$match$" + ctx.nextSlot, scrutType);
        storeSlot(ctx.code, scrutSlot, scrutType);

        var endLabel = ctx.code.newLabel();
        boolean prevReturn = ctx.hasReturn;
        boolean allReturned = true;

        Map<String, Integer> savedLocals = new HashMap<>(ctx.locals);
        Map<String, String> savedLocalTypes = new HashMap<>(ctx.localTypes);
        Map<String, String> savedTaskTypes = new HashMap<>(ctx.taskInnerTypes);
        Map<String, String> savedResultTypes = new HashMap<>(ctx.resultOkTypes);
        Map<String, String> savedFnReturnTypes = new HashMap<>(ctx.fnReturnTypes);
        Map<String, String> savedWrappedTypes = new HashMap<>(ctx.wrappedInnerTypes);
        Map<String, TypeExpr> savedLocalTypeExprs = new HashMap<>(ctx.localTypeExprs);

        for (int i = 0; i < matchExpr.arms().size(); i++) {
            ctx.locals.clear();
            ctx.locals.putAll(savedLocals);
            ctx.localTypes.clear();
            ctx.localTypes.putAll(savedLocalTypes);
            ctx.taskInnerTypes.clear();
            ctx.taskInnerTypes.putAll(savedTaskTypes);
            ctx.resultOkTypes.clear();
            ctx.resultOkTypes.putAll(savedResultTypes);
            ctx.fnReturnTypes.clear();
            ctx.fnReturnTypes.putAll(savedFnReturnTypes);
            ctx.wrappedInnerTypes.clear();
            ctx.wrappedInnerTypes.putAll(savedWrappedTypes);
            ctx.localTypeExprs.clear();
            ctx.localTypeExprs.putAll(savedLocalTypeExprs);

            var arm = matchExpr.arms().get(i);
            var nextArmLabel = ctx.code.newLabel();
            emitPatternMatch(ctx, arm.pattern(), scrutSlot, scrutType, scrutTypeExpr, matchExpr.scrutinee(), nextArmLabel);

            ctx.hasReturn = false;
            generateExpr(ctx, arm.body());
            if (!ctx.hasReturn) {
                String armType = inferTypeName(ctx, arm.body());
                if ("_".equals(armType)) {
                    armType = "Object";
                }
                if ("Object".equals(matchType)) {
                    boxSlotIfPrimitive(ctx.code, armType);
                } else if (!"Unit".equals(matchType) && "Object".equals(armType)) {
                    unboxIfNeeded(ctx, matchType);
                }
                allReturned = false;
                ctx.code.goto_(endLabel);
            }
            ctx.code.labelBinding(nextArmLabel);
        }

        ctx.locals.clear();
        ctx.locals.putAll(savedLocals);
        ctx.localTypes.clear();
        ctx.localTypes.putAll(savedLocalTypes);
        ctx.taskInnerTypes.clear();
        ctx.taskInnerTypes.putAll(savedTaskTypes);
        ctx.resultOkTypes.clear();
        ctx.resultOkTypes.putAll(savedResultTypes);
        ctx.fnReturnTypes.clear();
        ctx.fnReturnTypes.putAll(savedFnReturnTypes);
        ctx.wrappedInnerTypes.clear();
        ctx.wrappedInnerTypes.putAll(savedWrappedTypes);
        ctx.localTypeExprs.clear();
        ctx.localTypeExprs.putAll(savedLocalTypeExprs);

        // Fallback if no arm matched at runtime
        ctx.code.new_(ClassDesc.of("java.lang.IllegalStateException"));
        ctx.code.dup();
        ctx.code.ldc("Non-exhaustive match at runtime");
        ctx.code.invokespecial(
            ClassDesc.of("java.lang.IllegalStateException"),
            ConstantDescs.INIT_NAME,
            MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String)
        );
        ctx.code.athrow();

        if (!allReturned) {
            ctx.code.labelBinding(endLabel);
        }
        ctx.hasReturn = prevReturn || allReturned;
    }

    private Pattern extractSubPattern(ConstructorPattern.PatternField pf) {
        if (pf == null) return null;
        if (pf.pattern() != null) {
            return pf.pattern();
        }
        if (pf.name() != null && !pf.name().isEmpty()) {
            return new BindingPattern(pf.name(), pf.span());
        }
        return null;
    }

    private void emitBoundOrNestedPattern(
        CodeGenContext ctx,
        Pattern fieldPat,
        String fieldType,
        TypeExpr fieldTypeExpr,
        Label failLabel
    ) {
        String effectiveType = (fieldType == null || fieldType.isEmpty() || "_".equals(fieldType)) ? "Object" : fieldType;
        if (fieldPat instanceof BindingPattern bp) {
            int slot = ctx.allocateLocal(bp.name(), effectiveType);
            recordBindingWrappedMetadata(ctx, bp.name(), fieldTypeExpr, null);
            storeSlot(ctx.code, slot, effectiveType);
        } else {
            int tmpSlot = ctx.allocateLocal("$pat$" + ctx.nextSlot, effectiveType);
            storeSlot(ctx.code, tmpSlot, effectiveType);
            emitPatternMatch(ctx, fieldPat, tmpSlot, effectiveType, fieldTypeExpr, null, failLabel);
        }
    }

    private void emitPatternMatch(
        CodeGenContext ctx,
        Pattern pattern,
        int scrutSlot,
        String scrutType,
        TypeExpr scrutTypeExpr,
        Expr scrutineeExpr,
        Label failLabel
    ) {
        switch (pattern) {
            case WildcardPattern _ -> {
                // Always matches
            }
            case BindingPattern bp -> {
                int slot = ctx.allocateLocal(bp.name(), scrutType);
                recordBindingWrappedMetadata(ctx, bp.name(), scrutTypeExpr, scrutineeExpr);
                loadSlot(ctx.code, scrutSlot, scrutType);
                storeSlot(ctx.code, slot, scrutType);
            }
            case LiteralPattern lp -> {
                boolean isBoxedObject = "Object".equals(scrutType) || "_".equals(scrutType);
                switch (lp.literal().kind()) {
                    case INT -> {
                        if (isBoxedObject) {
                            ctx.code.aload(scrutSlot);
                            ctx.code.instanceOf(ClassDesc.of("java.lang.Integer"));
                            ctx.code.ifeq(failLabel);
                            ctx.code.aload(scrutSlot);
                            unboxIfNeeded(ctx, "Int");
                        } else {
                            loadSlot(ctx.code, scrutSlot, scrutType);
                        }
                        ctx.code.ldc((Integer) lp.literal().value());
                        ctx.code.if_icmpne(failLabel);
                    }
                    case BOOL -> {
                        if (isBoxedObject) {
                            ctx.code.aload(scrutSlot);
                            ctx.code.instanceOf(ClassDesc.of("java.lang.Boolean"));
                            ctx.code.ifeq(failLabel);
                            ctx.code.aload(scrutSlot);
                            unboxIfNeeded(ctx, "Bool");
                        } else {
                            loadSlot(ctx.code, scrutSlot, scrutType);
                        }
                        ctx.code.ldc((Boolean) lp.literal().value() ? 1 : 0);
                        ctx.code.if_icmpne(failLabel);
                    }
                    case LONG -> {
                        if (isBoxedObject) {
                            ctx.code.aload(scrutSlot);
                            ctx.code.instanceOf(ClassDesc.of("java.lang.Long"));
                            ctx.code.ifeq(failLabel);
                            ctx.code.aload(scrutSlot);
                            unboxIfNeeded(ctx, "Long");
                        } else {
                            loadSlot(ctx.code, scrutSlot, scrutType);
                        }
                        ctx.code.ldc((Long) lp.literal().value());
                        ctx.code.lcmp();
                        ctx.code.ifne(failLabel);
                    }
                    case FLOAT -> {
                        if (isBoxedObject) {
                            ctx.code.aload(scrutSlot);
                            ctx.code.instanceOf(ClassDesc.of("java.lang.Float"));
                            ctx.code.ifeq(failLabel);
                            ctx.code.aload(scrutSlot);
                            unboxIfNeeded(ctx, "Float");
                        } else {
                            loadSlot(ctx.code, scrutSlot, scrutType);
                        }
                        ctx.code.ldc((Float) lp.literal().value());
                        ctx.code.fcmpl();
                        ctx.code.ifne(failLabel);
                    }
                    case DOUBLE -> {
                        if (isBoxedObject) {
                            ctx.code.aload(scrutSlot);
                            ctx.code.instanceOf(ClassDesc.of("java.lang.Double"));
                            ctx.code.ifeq(failLabel);
                            ctx.code.aload(scrutSlot);
                            unboxIfNeeded(ctx, "Double");
                        } else {
                            loadSlot(ctx.code, scrutSlot, scrutType);
                        }
                        ctx.code.ldc((Double) lp.literal().value());
                        ctx.code.dcmpl();
                        ctx.code.ifne(failLabel);
                    }
                    case STRING -> {
                        ctx.code.ldc((String) lp.literal().value());
                        loadSlot(ctx.code, scrutSlot, scrutType);
                        ctx.code.invokevirtual(
                            ConstantDescs.CD_String,
                            "equals",
                            MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object)
                        );
                        ctx.code.ifeq(failLabel);
                    }
                    case UNIT -> {}
                }
            }
            case ConstructorPattern cp -> {
                TopLevelDecl patTarget = typedProgram.resolvePatternTarget(cp);
                String rawTag = cp.typePath();
                String tag = rawTag;
                if (!(patTarget instanceof EnumDecl)) {
                    if (tag.equals("Result.Ok")) tag = "Ok";
                    else if (tag.equals("Result.Err")) tag = "Err";
                    else if (tag.equals("Option.Some")) tag = "Some";
                    else if (tag.equals("Option.None")) tag = "None";
                }

                if (!(patTarget instanceof EnumDecl) && (tag.equals("Ok") || tag.equals("Err"))) {
                    ClassDesc entryDesc = ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry");
                    ctx.code.aload(scrutSlot);
                    ctx.code.instanceOf(entryDesc);
                    ctx.code.ifeq(failLabel);
                    ctx.code.aload(scrutSlot);
                    ctx.code.checkcast(entryDesc);
                    ctx.code.invokevirtual(
                        entryDesc,
                        "getKey",
                        MethodTypeDesc.of(ConstantDescs.CD_Object)
                    );
                    ctx.code.ldc(tag);
                    ctx.code.invokevirtual(
                        ConstantDescs.CD_Object,
                        "equals",
                        MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object)
                    );
                    ctx.code.ifeq(failLabel);

                    if (!cp.fields().isEmpty()) {
                        Pattern fieldPat = extractSubPattern(cp.fields().get(0));
                        if (fieldPat != null && !(fieldPat instanceof WildcardPattern)) {
                            TypeExpr innerTypeExpr = extractGenericInnerTypeExpr(scrutTypeExpr, tag);
                            if (innerTypeExpr == null) {
                                innerTypeExpr = inferWrappedInnerTypeExpr(ctx, scrutineeExpr, tag);
                            }
                            String innerType = innerTypeExpr != null
                                ? getTypeName(innerTypeExpr)
                                : inferWrappedInnerType(ctx, scrutineeExpr, tag);
                            if ("_".equals(innerType)) {
                                innerType = "Object";
                            }
                            ctx.code.aload(scrutSlot);
                            ctx.code.checkcast(entryDesc);
                            ctx.code.invokevirtual(
                                entryDesc,
                                "getValue",
                                MethodTypeDesc.of(ConstantDescs.CD_Object)
                            );
                            castOrUnboxToType(ctx, innerTypeExpr, innerType);
                            emitBoundOrNestedPattern(ctx, fieldPat, innerType, innerTypeExpr, failLabel);
                        }
                    }
                } else if (!(patTarget instanceof EnumDecl) && (tag.equals("Some") || tag.equals("None"))) {
                    ClassDesc optDesc = ClassDesc.of("java.util.Optional");
                    ctx.code.aload(scrutSlot);
                    ctx.code.instanceOf(optDesc);
                    ctx.code.ifeq(failLabel);
                    ctx.code.aload(scrutSlot);
                    ctx.code.checkcast(optDesc);
                    ctx.code.invokevirtual(
                        optDesc,
                        tag.equals("Some") ? "isPresent" : "isEmpty",
                        MethodTypeDesc.of(ConstantDescs.CD_boolean)
                    );
                    ctx.code.ifeq(failLabel);
                    if (tag.equals("Some") && !cp.fields().isEmpty()) {
                        Pattern fieldPat = extractSubPattern(cp.fields().get(0));
                        if (fieldPat != null && !(fieldPat instanceof WildcardPattern)) {
                            TypeExpr innerTypeExpr = extractGenericInnerTypeExpr(scrutTypeExpr, "Some");
                            if (innerTypeExpr == null) {
                                innerTypeExpr = inferWrappedInnerTypeExpr(ctx, scrutineeExpr, "Some");
                            }
                            String innerType = innerTypeExpr != null
                                ? getTypeName(innerTypeExpr)
                                : inferWrappedInnerType(ctx, scrutineeExpr, "Some");
                            if ("_".equals(innerType)) {
                                innerType = "Object";
                            }
                            ctx.code.aload(scrutSlot);
                            ctx.code.checkcast(optDesc);
                            ctx.code.invokevirtual(
                                optDesc,
                                "get",
                                MethodTypeDesc.of(ConstantDescs.CD_Object)
                            );
                            castOrUnboxToType(ctx, innerTypeExpr, innerType);
                            emitBoundOrNestedPattern(ctx, fieldPat, innerType, innerTypeExpr, failLabel);
                        }
                    }
                } else if (patTarget == null && tag.equals("Validated")
                    && (scrutTypeExpr != null
                        ? isBuiltinWrapperType(scrutTypeExpr, "Validated")
                        : findUserTypeInCurrentScope("Validated") == null)) {
                    ctx.code.aload(scrutSlot);
                    ctx.code.instanceOf(CD_VALIDATED_VALUE);
                    ctx.code.ifeq(failLabel);
                    if (!cp.fields().isEmpty()) {
                        Pattern fieldPat = extractSubPattern(cp.fields().get(0));
                        if (fieldPat != null && !(fieldPat instanceof WildcardPattern)) {
                            TypeExpr innerTypeExpr = extractGenericInnerTypeExpr(scrutTypeExpr, "Validated");
                            if (innerTypeExpr == null && scrutineeExpr != null) {
                                innerTypeExpr = resolveWrappedInnerTypeExpr(ctx, scrutineeExpr, "Validated");
                            }
                            String innerType = innerTypeExpr != null
                                ? getTypeName(innerTypeExpr)
                                : (scrutineeExpr != null ? resolveWrappedInnerTypeName(ctx, scrutineeExpr, "Validated") : "Object");
                            if ("_".equals(innerType)) {
                                innerType = "Object";
                            }
                            ctx.code.aload(scrutSlot);
                            ctx.code.checkcast(CD_VALIDATED_VALUE);
                            ctx.code.invokevirtual(
                                CD_VALIDATED_VALUE,
                                "value",
                                MethodTypeDesc.of(ConstantDescs.CD_Object)
                            );
                            castOrUnboxToType(ctx, innerTypeExpr, innerType);
                            emitBoundOrNestedPattern(ctx, fieldPat, innerType, innerTypeExpr, failLabel);
                        }
                    }
                } else if (patTarget == null && tag.equals("Untrusted")
                    && (scrutTypeExpr != null
                        ? isBuiltinWrapperType(scrutTypeExpr, "Untrusted")
                        : findUserTypeInCurrentScope("Untrusted") == null)) {
                    ctx.code.aload(scrutSlot);
                    ctx.code.instanceOf(CD_UNTRUSTED_VALUE);
                    ctx.code.ifeq(failLabel);
                    if (!cp.fields().isEmpty()) {
                        Pattern fieldPat = extractSubPattern(cp.fields().get(0));
                        if (fieldPat != null && !(fieldPat instanceof WildcardPattern)) {
                            TypeExpr innerTypeExpr = extractGenericInnerTypeExpr(scrutTypeExpr, "Untrusted");
                            if (innerTypeExpr == null && scrutineeExpr != null) {
                                innerTypeExpr = resolveWrappedInnerTypeExpr(ctx, scrutineeExpr, "Untrusted");
                            }
                            String innerType = innerTypeExpr != null
                                ? getTypeName(innerTypeExpr)
                                : (scrutineeExpr != null ? resolveWrappedInnerTypeName(ctx, scrutineeExpr, "Untrusted") : "Object");
                            if ("_".equals(innerType)) {
                                innerType = "Object";
                            }
                            ctx.code.aload(scrutSlot);
                            ctx.code.checkcast(CD_UNTRUSTED_VALUE);
                            ctx.code.invokevirtual(
                                CD_UNTRUSTED_VALUE,
                                "raw",
                                MethodTypeDesc.of(ConstantDescs.CD_Object)
                            );
                            castOrUnboxToType(ctx, innerTypeExpr, innerType);
                            emitBoundOrNestedPattern(ctx, fieldPat, innerType, innerTypeExpr, failLabel);
                        }
                    }
                } else if (patTarget == null && tag.equals("ValidationError")
                    && (scrutTypeExpr != null
                        ? isBuiltinValidationErrorType(scrutTypeExpr)
                        : !isBuiltinValidationErrorShadowed())) {
                    ctx.code.aload(scrutSlot);
                    ctx.code.instanceOf(CD_VALIDATION_ERROR);
                    ctx.code.ifeq(failLabel);
                    TypeExpr strType = new SimpleTypeExpr("String", cp.span());
                    for (int i = 0; i < cp.fields().size(); i++) {
                        var pf = cp.fields().get(i);
                        Pattern fieldPat = extractSubPattern(pf);
                        if (fieldPat == null || fieldPat instanceof WildcardPattern) {
                            continue;
                        }
                        String accessor;
                        if ("code".equals(pf.name())) {
                            accessor = "code";
                        } else if ("message".equals(pf.name())) {
                            accessor = "message";
                        } else if (i == 0) {
                            accessor = "code";
                        } else if (i == 1) {
                            accessor = "message";
                        } else {
                            continue;
                        }
                        ctx.code.aload(scrutSlot);
                        ctx.code.checkcast(CD_VALIDATION_ERROR);
                        ctx.code.invokevirtual(
                            CD_VALIDATION_ERROR,
                            accessor,
                            MethodTypeDesc.of(ConstantDescs.CD_String)
                        );
                        emitBoundOrNestedPattern(ctx, fieldPat, "String", strType, failLabel);
                    }
                } else {
                    // User-defined enum variant, record, or data
                    EnumDecl matchedEnum = null;
                    Variant matchedVariant = null;
                    String variantShort = rawTag.contains(".") ? rawTag.substring(rawTag.lastIndexOf('.') + 1) : rawTag;
                    if (patTarget instanceof EnumDecl targetEnum) {
                        for (var v : targetEnum.variants()) {
                            if (v.name().equals(variantShort)) {
                                matchedEnum = targetEnum;
                                matchedVariant = v;
                                break;
                            }
                        }
                    }
                    if (matchedEnum == null && !(patTarget instanceof RecordDecl) && !(patTarget instanceof DataDecl)) {
                        String explicitEnum = rawTag.contains(".") ? rawTag.substring(0, rawTag.lastIndexOf('.')) : null;
                        if (explicitEnum != null) {
                            EnumDecl found = findEnum(explicitEnum);
                            if (found != null) {
                                for (var v : found.variants()) {
                                    if (v.name().equals(variantShort)) {
                                        matchedEnum = found;
                                        matchedVariant = v;
                                        break;
                                    }
                                }
                            }
                        } else {
                            String curPrefix = currentModule.isEmpty() ? "" : currentModule + ".";
                            for (var entry : qualifiedEnums.entrySet()) {
                                boolean inCurrent = currentModule.isEmpty()
                                    ? !entry.getKey().contains(".")
                                    : entry.getKey().startsWith(curPrefix) && !entry.getKey().substring(curPrefix.length()).contains(".");
                                if (!inCurrent) continue;
                                for (var v : entry.getValue().variants()) {
                                    if (v.name().equals(variantShort)) {
                                        matchedEnum = entry.getValue();
                                        matchedVariant = v;
                                        break;
                                    }
                                }
                                if (matchedVariant != null) break;
                            }
                            if (matchedEnum == null) {
                                for (var entry : enums.entrySet()) {
                                    for (var v : entry.getValue().variants()) {
                                        if (v.name().equals(variantShort)) {
                                            matchedEnum = entry.getValue();
                                            matchedVariant = v;
                                            break;
                                        }
                                    }
                                    if (matchedVariant != null) break;
                                }
                            }
                        }
                    }
                    if (matchedEnum != null && matchedVariant != null) {
                        var variantDesc = ClassDesc.ofInternalName(
                            internalNameForDecl(matchedEnum, matchedEnum.name() + "$" + matchedVariant.name()));
                        ctx.code.aload(scrutSlot);
                        ctx.code.instanceOf(variantDesc);
                        ctx.code.ifeq(failLabel);
                        for (int i = 0; i < cp.fields().size() && i < matchedVariant.fields().size(); i++) {
                            var pf = cp.fields().get(i);
                            var vf = matchedVariant.fields().get(i);
                            Pattern subPat = extractSubPattern(pf);
                            if (subPat == null || subPat instanceof WildcardPattern) {
                                continue;
                            }
                            String fType = getTypeName(vf.type());
                            ctx.code.aload(scrutSlot);
                            ctx.code.checkcast(variantDesc);
                            ctx.code.getfield(variantDesc, vf.name(), typeToClassDesc(vf.type()));
                            emitBoundOrNestedPattern(ctx, subPat, fType, typeNormalizer.resolve(vf.type()), failLabel);
                        }
                    } else {
                        RecordDecl matchedRec = patTarget instanceof RecordDecl r ? r : findRecord(rawTag);
                        if (matchedRec != null) {
                            var recDesc = classDescForDecl(matchedRec, matchedRec.name());
                            ctx.code.aload(scrutSlot);
                            ctx.code.instanceOf(recDesc);
                            ctx.code.ifeq(failLabel);
                            for (int i = 0; i < cp.fields().size() && i < matchedRec.params().size(); i++) {
                                var pf = cp.fields().get(i);
                                var vp = matchedRec.params().get(i);
                                Pattern subPat = extractSubPattern(pf);
                                if (subPat == null || subPat instanceof WildcardPattern) {
                                    continue;
                                }
                                String fType = getTypeName(vp.type());
                                ctx.code.aload(scrutSlot);
                                ctx.code.checkcast(recDesc);
                                ctx.code.getfield(recDesc, vp.name(), typeToClassDesc(vp.type()));
                                emitBoundOrNestedPattern(ctx, subPat, fType, typeNormalizer.resolve(vp.type()), failLabel);
                            }
                        } else {
                            DataDecl matchedData = patTarget instanceof DataDecl d ? d : findData(rawTag);
                            if (matchedData != null) {
                                var dataDesc = classDescForDecl(matchedData, matchedData.name());
                                ctx.code.aload(scrutSlot);
                                ctx.code.instanceOf(dataDesc);
                                ctx.code.ifeq(failLabel);
                                for (int i = 0; i < cp.fields().size() && i < matchedData.fields().size(); i++) {
                                    var pf = cp.fields().get(i);
                                    var vf = matchedData.fields().get(i);
                                    Pattern subPat = extractSubPattern(pf);
                                    if (subPat == null || subPat instanceof WildcardPattern) {
                                        continue;
                                    }
                                    String fType = getTypeName(vf.type());
                                    ctx.code.aload(scrutSlot);
                                    ctx.code.checkcast(dataDesc);
                                    ctx.code.getfield(dataDesc, vf.name(), typeToClassDesc(vf.type()));
                                    emitBoundOrNestedPattern(ctx, subPat, fType, typeNormalizer.resolve(vf.type()), failLabel);
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private TypeExpr inferWrappedInnerTypeExpr(CodeGenContext ctx, Expr scrutineeExpr, String variantTag) {
        if (scrutineeExpr == null) return null;
        Expr cur = scrutineeExpr;
        while (cur instanceof ParenExpr p) cur = p.inner();
        TypeExpr scrutType = typedProgram.typeOf(cur);
        if (cur instanceof IdentExpr id) {
            TypeExpr localType = ctx.localTypeExprs.get(id.name());
            if (localType != null && (scrutType == null || (containsPlaceholder(scrutType) && !containsPlaceholder(localType)))) {
                scrutType = localType;
            }
        }
        if (scrutType == null || containsPlaceholder(scrutType)) {
            TypeExpr resolvedExpr = resolveExpressionTypeExpr(ctx, cur);
            if (resolvedExpr != null && !containsPlaceholder(resolvedExpr)) {
                scrutType = resolvedExpr;
            }
        }
        if (scrutType == null && cur instanceof CallExpr call) {
            FnDecl resolvedFn = typedProgram.resolveCallTarget(call);
            if (resolvedFn == null && call.callee() instanceof IdentExpr id) {
                resolvedFn = findFunction(id.name());
            }
            if (resolvedFn != null) {
                scrutType = resolvedFn.returnType();
            }
        }
        if (scrutType != null) {
            return extractGenericInnerTypeExpr(scrutType, variantTag);
        }
        return null;
    }

    private String inferWrappedInnerType(CodeGenContext ctx, Expr scrutineeExpr, String variantTag) {
        if (scrutineeExpr == null) return "Object";
        Expr cur = scrutineeExpr;
        while (cur instanceof ParenExpr p) cur = p.inner();
        if (cur instanceof IdentExpr id) {
            if ("Validated".equals(variantTag) || "Untrusted".equals(variantTag)) {
                String known = ctx.wrappedInnerTypes.get(id.name());
                if (known != null) {
                    return known;
                }
            } else if (!variantTag.equals("Err")) {
                String known = ctx.resultOkTypes.get(id.name());
                if (known != null) {
                    return known;
                }
            }
        }
        if (cur instanceof ScopeExpr scope && variantTag.equals("Ok")) {
            return inferScopeOkType(ctx, scope);
        }
        if (cur instanceof CallExpr call) {
            FnDecl resolvedFn = typedProgram.resolveCallTarget(call);
            if (resolvedFn != null) {
                TypeExpr ret = typeNormalizer.unwrapToCarrier(resolvedFn.returnType());
                if (ret instanceof GenericTypeExpr gen) {
                    int idx = variantTag.equals("Err") ? 1 : 0;
                    if (idx < gen.typeArgs().size()) {
                        return getTypeName(gen.typeArgs().get(idx));
                    }
                }
            }
            if (call.callee() instanceof IdentExpr id) {
                if (id.name().equals("refine") && !call.typeArgs().isEmpty() && variantTag.equals("Ok")) {
                    return getTypeName(call.typeArgs().get(0));
                }
                if (id.name().equals("Ok") && !call.args().isEmpty() && variantTag.equals("Ok")) {
                    return inferTypeName(ctx, call.args().get(0));
                }
                if (id.name().equals("Some") && !call.args().isEmpty() && variantTag.equals("Some")) {
                    return inferTypeName(ctx, call.args().get(0));
                }
                if (id.name().equals("Validated") && !call.args().isEmpty() && variantTag.equals("Validated")) {
                    return inferTypeName(ctx, call.args().get(0));
                }
                if (id.name().equals("Untrusted") && !call.args().isEmpty() && variantTag.equals("Untrusted")) {
                    return inferTypeName(ctx, call.args().get(0));
                }
                FnDecl fn = findFunction(id.name());
                if (fn != null) {
                    TypeExpr ret = typeNormalizer.unwrapToCarrier(fn.returnType());
                    if (ret instanceof GenericTypeExpr gen) {
                        int idx = variantTag.equals("Err") ? 1 : 0;
                        if (idx < gen.typeArgs().size()) {
                            return getTypeName(gen.typeArgs().get(idx));
                        }
                    }
                }
            } else if (call.callee() instanceof FieldAccessExpr fa) {
                if (fa.fieldName().equals("join") && variantTag.equals("Ok")) {
                    Expr recv = fa.object();
                    while (recv instanceof ParenExpr p) recv = p.inner();
                    if (recv instanceof IdentExpr recvId && ctx.taskInnerTypes.containsKey(recvId.name())) {
                        return ctx.taskInnerTypes.get(recvId.name());
                    }
                    if (recv instanceof ForkExpr fork) {
                        return inferBlockValueType(ctx, fork.body());
                    }
                }
                String targetPath = extractQualifiedPath(fa.object());
                if (fa.fieldName().equals("of") && !call.args().isEmpty()
                    && (("Validated".equals(targetPath) && "Validated".equals(variantTag))
                        || ("Untrusted".equals(targetPath) && "Untrusted".equals(variantTag)))) {
                    return inferTypeName(ctx, call.args().get(0));
                }
            }
        }
        return "Object";
    }

    private void loadSlot(CodeBuilder code, int slot, String typeName) {
        switch (typeName) {
            case "Int", "Bool" -> code.iload(slot);
            case "Long" -> code.lload(slot);
            case "Float" -> code.fload(slot);
            case "Double" -> code.dload(slot);
            default -> code.aload(slot);
        }
    }

    private void storeSlot(CodeBuilder code, int slot, String typeName) {
        switch (typeName) {
            case "Int", "Bool" -> code.istore(slot);
            case "Long" -> code.lstore(slot);
            case "Float" -> code.fstore(slot);
            case "Double" -> code.dstore(slot);
            default -> code.astore(slot);
        }
    }

    private void boxSlotIfPrimitive(CodeBuilder code, String typeName) {
        switch (typeName) {
            case "Int" -> code.invokestatic(ClassDesc.of("java.lang.Integer"), "valueOf",
                MethodTypeDesc.of(ClassDesc.of("java.lang.Integer"), ConstantDescs.CD_int));
            case "Long" -> code.invokestatic(ClassDesc.of("java.lang.Long"), "valueOf",
                MethodTypeDesc.of(ClassDesc.of("java.lang.Long"), ConstantDescs.CD_long));
            case "Float" -> code.invokestatic(ClassDesc.of("java.lang.Float"), "valueOf",
                MethodTypeDesc.of(ClassDesc.of("java.lang.Float"), ConstantDescs.CD_float));
            case "Double" -> code.invokestatic(ClassDesc.of("java.lang.Double"), "valueOf",
                MethodTypeDesc.of(ClassDesc.of("java.lang.Double"), ConstantDescs.CD_double));
            case "Bool" -> code.invokestatic(ClassDesc.of("java.lang.Boolean"), "valueOf",
                MethodTypeDesc.of(ClassDesc.of("java.lang.Boolean"), ConstantDescs.CD_boolean));
            default -> {}
        }
    }
    
    private void generatePropagate(CodeGenContext ctx, PropagateExpr prop) {
        var unwrappedType = inferTypeName(ctx, prop);
        generateExpr(ctx, prop.inner());
        if (ctx.hasReturn) {
            return;
        }
        var resSlot = ctx.allocateLocal("$prop$" + ctx.nextSlot, "Object");
        ctx.code.astore(resSlot);
        
        ctx.code.aload(resSlot);
        ctx.code.invokevirtual(
            ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
            "getKey",
            MethodTypeDesc.of(ConstantDescs.CD_Object)
        );
        ctx.code.ldc("Err");
        ctx.code.invokevirtual(
            ConstantDescs.CD_Object,
            "equals",
            MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object)
        );
        
        var okLabel = ctx.code.newLabel();
        ctx.code.ifeq(okLabel);
        
        emitCancelAndCloseAllScopes(ctx);
        ctx.code.aload(resSlot);
        ctx.code.areturn();
        
        ctx.code.labelBinding(okLabel);
        ctx.code.aload(resSlot);
        ctx.code.invokevirtual(
            ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry"),
            "getValue",
            MethodTypeDesc.of(ConstantDescs.CD_Object)
        );
        unboxIfNeeded(ctx, unwrappedType);
        TypeExpr typedProp = typedProgram.typeOf(prop);
        if (typedProp != null && !containsPlaceholder(typedProp)) {
            ClassDesc targetDesc = typeToClassDesc(typedProp);
            if (!targetDesc.isPrimitive() && !targetDesc.equals(ConstantDescs.CD_Object)) {
                ctx.code.checkcast(targetDesc);
            }
        } else if (!"Int".equals(unwrappedType) && !"Long".equals(unwrappedType)
            && !"Float".equals(unwrappedType) && !"Double".equals(unwrappedType)
            && !"Bool".equals(unwrappedType) && !"Object".equals(unwrappedType)
            && !"Unit".equals(unwrappedType)) {
            ClassDesc targetDesc = typeNameToClassDesc(unwrappedType);
            if (!targetDesc.isPrimitive() && !targetDesc.equals(ConstantDescs.CD_Object)) {
                ctx.code.checkcast(targetDesc);
            }
        }
    }
    
    private void generateFieldAccess(CodeGenContext ctx, FieldAccessExpr access) {
        var objTypeName = inferTypeName(ctx, access.object());
        generateExpr(ctx, access.object());
        if ("Untrusted".equals(objTypeName) && "raw".equals(access.fieldName())
            && isBuiltinWrapperObject(ctx, access.object(), "Untrusted")) {
            ctx.code.checkcast(CD_UNTRUSTED_VALUE);
            ctx.code.invokevirtual(CD_UNTRUSTED_VALUE, "raw", MethodTypeDesc.of(ConstantDescs.CD_Object));
            TypeExpr innerTypeExpr = resolveWrappedInnerTypeExpr(ctx, access.object(), "Untrusted");
            String innerTypeName = innerTypeExpr != null
                ? getTypeName(innerTypeExpr)
                : resolveWrappedInnerTypeName(ctx, access.object(), "Untrusted");
            castOrUnboxToType(ctx, innerTypeExpr, innerTypeName);
            return;
        }
        if ("Validated".equals(objTypeName) && "value".equals(access.fieldName())
            && isBuiltinWrapperObject(ctx, access.object(), "Validated")) {
            ctx.code.checkcast(CD_VALIDATED_VALUE);
            ctx.code.invokevirtual(CD_VALIDATED_VALUE, "value", MethodTypeDesc.of(ConstantDescs.CD_Object));
            TypeExpr innerTypeExpr = resolveWrappedInnerTypeExpr(ctx, access.object(), "Validated");
            String innerTypeName = innerTypeExpr != null
                ? getTypeName(innerTypeExpr)
                : resolveWrappedInnerTypeName(ctx, access.object(), "Validated");
            castOrUnboxToType(ctx, innerTypeExpr, innerTypeName);
            return;
        }
        if ((BUILTIN_VALIDATION_ERROR_TYPE.equals(objTypeName) || "ValidationError".equals(objTypeName))
            && isBuiltinValidationErrorObject(ctx, access.object())) {
            if ("code".equals(access.fieldName())) {
                ctx.code.checkcast(CD_VALIDATION_ERROR);
                ctx.code.invokevirtual(CD_VALIDATION_ERROR, "code", MethodTypeDesc.of(ConstantDescs.CD_String));
                return;
            }
            if ("message".equals(access.fieldName())) {
                ctx.code.checkcast(CD_VALIDATION_ERROR);
                ctx.code.invokevirtual(CD_VALIDATION_ERROR, "message", MethodTypeDesc.of(ConstantDescs.CD_String));
                return;
            }
        }
        if ("AdapterError".equals(objTypeName)) {
            if ("errorType".equals(access.fieldName())) {
                ctx.code.invokevirtual(CD_ADAPTER_ERROR, "errorType", MethodTypeDesc.of(ConstantDescs.CD_String));
                return;
            }
            if ("message".equals(access.fieldName())) {
                ctx.code.invokevirtual(CD_ADAPTER_ERROR, "message", MethodTypeDesc.of(ConstantDescs.CD_String));
                return;
            }
        }
        TypeExpr typedObj = typedProgram.typeOf(access.object());
        TopLevelDecl objDecl = typedObj != null ? typedProgram.resolveTypeTarget(typedObj) : null;
        RecordDecl rec = objDecl instanceof RecordDecl r ? r : findRecord(objTypeName);
        if (rec != null) {
            var ownerDesc = classDescForDecl(rec, rec.name());
            for (var param : rec.params()) {
                if (param.name().equals(access.fieldName())) {
                    ctx.code.getfield(ownerDesc, access.fieldName(), typeToClassDesc(param.type()));
                    return;
                }
            }
        } else {
            DataDecl data = objDecl instanceof DataDecl d ? d : findData(objTypeName);
            if (data != null) {
                var ownerDesc = classDescForDecl(data, data.name());
                for (var field : data.fields()) {
                    if (field.name().equals(access.fieldName())) {
                        ctx.code.getfield(ownerDesc, access.fieldName(), typeToClassDesc(field.type()));
                        return;
                    }
                }
            }
        }
        ctx.code.getfield(ConstantDescs.CD_Object, access.fieldName(), ConstantDescs.CD_Object);
    }
    
    private static boolean hasAnnotation(List<yame.ast.Annotation> anns, String name) {
        return anns != null && anns.stream().anyMatch(a -> name.equals(a.name()));
    }

    private static boolean hasJsonCodec(List<yame.ast.Annotation> anns) {
        return anns != null && anns.stream().anyMatch(a ->
            "derive".equals(a.name()) && a.args().size() == 1 && "JsonCodec".equals(a.args().get(0)));
    }

    private static boolean hasBoundarySchema(List<yame.ast.Annotation> anns) {
        return hasAnnotation(anns, "boundary_schema");
    }

    private void generateRecordAccessors(ClassBuilder classBuilder, ClassDesc classDesc, List<Param> params) {
        for (var param : params) {
            String typeName = getTypeName(param.type());
            ClassDesc fieldDesc = typeToClassDesc(param.type());
            classBuilder.withMethod(param.name(), MethodTypeDesc.of(fieldDesc), ACC_PUBLIC, mb -> {
                mb.withCode(code -> {
                    code.aload(0);
                    code.getfield(classDesc, param.name(), fieldDesc);
                    switch (typeName) {
                        case "Int", "Bool" -> code.ireturn();
                        case "Long" -> code.lreturn();
                        case "Float" -> code.freturn();
                        case "Double" -> code.dreturn();
                        default -> code.areturn();
                    }
                });
            });
        }
    }

    private byte[] generateData(DataDecl data) {
        var classDesc = classDescForDecl(data, data.name());
        var fieldParams = data.fields().stream()
            .map(f -> new Param(f.name(), f.type(), f.span()))
            .toList();
        
        return ClassFile.of().build(classDesc, classBuilder -> {
            // VALUE-01: Use preview minor version for JEP 401 (or 0 for java25/valhalla-compat)
            classBuilder.withVersion(targetMajorVersion(), valueTypeMinorVersion());
            // VALUE-01: NO ACC_IDENTITY flag on Valhalla; ACC_IDENTITY on java25/valhalla-compat
            classBuilder.withFlags(ACC_PUBLIC | ACC_FINAL | identityFlag());
            classBuilder.withSuperclass(ConstantDescs.CD_Object);
            
            for (var field : data.fields()) {
                var fieldDesc = typeToClassDesc(field.type());
                classBuilder.withField(field.name(), fieldDesc, ACC_PUBLIC | ACC_FINAL);
            }
            
            var ctorParamTypes = data.fields().stream()
                .map(f -> typeToClassDesc(f.type()))
                .toArray(ClassDesc[]::new);
            var ctorDesc = MethodTypeDesc.of(ConstantDescs.CD_void, ctorParamTypes);
            
            classBuilder.withMethod(ConstantDescs.INIT_NAME, ctorDesc, ACC_PUBLIC, mb -> {
                mb.withCode(code -> {
                    // JEP 513 Flexible Constructor Bodies: validate refinements BEFORE super.<init>()
                    emitConstructorPrologueChecks(code, data.fields());

                    code.aload(0);
                    code.invokespecial(ConstantDescs.CD_Object, ConstantDescs.INIT_NAME, 
                        MethodTypeDesc.of(ConstantDescs.CD_void));
                    
                    int slot = 1;
                    for (var field : data.fields()) {
                        code.aload(0);
                        var typeName = getTypeName(field.type());
                        var fieldDesc = typeToClassDesc(field.type());
                        switch (typeName) {
                            case "Int", "Bool" -> code.iload(slot++);
                            case "Long" -> { code.lload(slot); slot += 2; }
                            case "Float" -> code.fload(slot++);
                            case "Double" -> { code.dload(slot); slot += 2; }
                            default -> code.aload(slot++);
                        }
                        code.putfield(classDesc, field.name(), fieldDesc);
                    }
                    
                    code.return_();
                });
            });
            
            generateRecordAccessors(classBuilder, classDesc, fieldParams);

            // VALUE-02: equals compares by field values for value types
            generateValueEquals(classBuilder, classDesc, fieldParams);
            
            // hashCode based on field values
            generateValueHashCode(classBuilder, classDesc, fieldParams);
        });
    }
    
    /**
     * VALUE-01: Generate record as a value class (no ACC_IDENTITY flag on Valhalla).
     * 
     * Value class properties:
     * - No object identity (== compares by field values)
     * - Implicitly final
     * - All fields are final
     * - equals/hashCode based on field values
     */
    private byte[] generateRecord(RecordDecl record) {
        var classDesc = classDescForDecl(record, record.name());
        boolean isBoundarySchema = hasBoundarySchema(record.annotations());
        boolean isJsonCodec = hasJsonCodec(record.annotations());

        return ClassFile.of().build(classDesc, classBuilder -> {
            // VALUE-01: Use preview minor version for JEP 401 (or 0 for java25/valhalla-compat)
            classBuilder.withVersion(targetMajorVersion(), valueTypeMinorVersion());
            // VALUE-01: NO ACC_IDENTITY flag on Valhalla; ACC_IDENTITY on java25/valhalla-compat
            classBuilder.withFlags(ACC_PUBLIC | ACC_FINAL | identityFlag());
            classBuilder.withSuperclass(ConstantDescs.CD_Object);
            
            for (var param : record.params()) {
                var fieldDesc = typeToClassDesc(param.type());
                classBuilder.withField(param.name(), fieldDesc, ACC_PUBLIC | ACC_FINAL);
            }
            
            var ctorParamTypes = record.params().stream()
                .map(p -> typeToClassDesc(p.type()))
                .toArray(ClassDesc[]::new);
            var ctorDesc = MethodTypeDesc.of(ConstantDescs.CD_void, ctorParamTypes);
            
            classBuilder.withMethod(ConstantDescs.INIT_NAME, ctorDesc, ACC_PUBLIC, mb -> {
                mb.withCode(code -> {
                    // JEP 513 Flexible Constructor Bodies: validate refinements BEFORE super.<init>()
                    emitConstructorPrologueChecks(
                        code,
                        record.params().stream().map(p -> new FieldDecl(p.name(), p.type(), p.span())).toList()
                    );

                    code.aload(0);
                    code.invokespecial(ConstantDescs.CD_Object, ConstantDescs.INIT_NAME, 
                        MethodTypeDesc.of(ConstantDescs.CD_void));
                    
                    int slot = 1;
                    for (var param : record.params()) {
                        code.aload(0);
                        var typeName = getTypeName(param.type());
                        var fieldDesc = typeToClassDesc(param.type());
                        switch (typeName) {
                            case "Int", "Bool" -> code.iload(slot++);
                            case "Long" -> { code.lload(slot); slot += 2; }
                            case "Float" -> code.fload(slot++);
                            case "Double" -> { code.dload(slot); slot += 2; }
                            default -> code.aload(slot++);
                        }
                        code.putfield(classDesc, param.name(), fieldDesc);
                    }
                    
                    code.return_();
                });
            });
            
            generateRecordAccessors(classBuilder, classDesc, record.params());

            // VALUE-02: equals compares by field values for value types
            generateValueEquals(classBuilder, classDesc, record.params());
            
            // hashCode based on field values
            generateValueHashCode(classBuilder, classDesc, record.params());

            if (isBoundarySchema) {
                generateBoundarySchemaMethods(classBuilder, classDesc, ctorDesc, record);
            } else if (isJsonCodec) {
                generateJsonCodecMethods(classBuilder, classDesc, ctorDesc, record.params());
            }
        });
    }

    private void emitConstructorPrologueChecks(CodeBuilder code, List<FieldDecl> fields) {
        Map<String, Integer> paramSlots = new LinkedHashMap<>();
        Map<String, String> paramTypes = new LinkedHashMap<>();
        int slot = 1;
        boolean hasAnyConstraint = false;
        for (var f : fields) {
            String tName = getTypeName(f.type());
            paramSlots.put(f.name(), slot);
            paramTypes.put(f.name(), tName);
            slot += (tName.equals("Long") || tName.equals("Double")) ? 2 : 1;
            if (hasRefinementOrRange(f.type())) {
                hasAnyConstraint = true;
            }
        }
        if (!hasAnyConstraint) {
            return;
        }
        var failLabel = code.newLabel();
        var passLabel = code.newLabel();
        for (var f : fields) {
            TypeExpr resolved = typeNormalizer.resolve(f.type());
            if (hasRefinementOrRange(resolved)) {
                emitTypeConstraintCheck(
                    code, resolved, paramSlots.get(f.name()), paramTypes.get(f.name()), failLabel, paramSlots, paramTypes, slot
                );
            }
        }
        code.goto_(passLabel);
        code.labelBinding(failLabel);
        code.new_(ClassDesc.of("java.lang.IllegalArgumentException"));
        code.dup();
        code.ldc("Refinement invariant violated in constructor");
        code.invokespecial(
            ClassDesc.of("java.lang.IllegalArgumentException"),
            ConstantDescs.INIT_NAME,
            MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String)
        );
        code.athrow();
        code.labelBinding(passLabel);
    }

    private boolean hasRefinementOrRange(TypeExpr type) {
        TypeExpr resolved = typeNormalizer.resolve(type);
        return switch (resolved) {
            case RangeTypeExpr _, RefinedTypeExpr _ -> true;
            case CapabilityTypeExpr cap -> hasRefinementOrRange(cap.inner());
            default -> false;
        };
    }

    private void emitTypeConstraintCheck(
        CodeBuilder code,
        TypeExpr type,
        int valSlot,
        String baseTypeName,
        Label failLabel,
        Map<String, Integer> allParamSlots
    ) {
        emitTypeConstraintCheck(code, type, valSlot, baseTypeName, failLabel, allParamSlots, Map.of(), valSlot + 2);
    }

    private void emitTypeConstraintCheck(
        CodeBuilder code,
        TypeExpr type,
        int valSlot,
        String baseTypeName,
        Label failLabel,
        Map<String, Integer> allParamSlots,
        Map<String, String> allParamTypes,
        int nextFreeSlot
    ) {
        TypeExpr resolved = typeNormalizer.resolve(type);
        if (resolved == null) {
            return;
        }
        int safeNextSlot = Math.max(nextFreeSlot, valSlot + 2);
        if (allParamSlots != null) {
            for (var entry : allParamSlots.entrySet()) {
                Integer paramSlot = entry.getValue();
                if (paramSlot != null) {
                    String paramType = allParamTypes != null ? allParamTypes.get(entry.getKey()) : null;
                    int slotWidth = (paramType == null || "Long".equals(paramType) || "Double".equals(paramType)) ? 2 : 1;
                    safeNextSlot = Math.max(safeNextSlot, paramSlot + slotWidth);
                }
            }
        }
        switch (resolved) {
            case CapabilityTypeExpr cap ->
                emitTypeConstraintCheck(code, cap.inner(), valSlot, baseTypeName, failLabel, allParamSlots, allParamTypes, safeNextSlot);
            case RangeTypeExpr rng -> {
                emitTypeConstraintCheck(code, rng.baseType(), valSlot, baseTypeName, failLabel, allParamSlots, allParamTypes, safeNextSlot);
                var tmpCtx = new CodeGenContext(code, null, null);
                tmpCtx.nextSlot = safeNextSlot;
                if (allParamSlots != null) {
                    tmpCtx.locals.putAll(allParamSlots);
                }
                if (allParamTypes != null) {
                    tmpCtx.localTypes.putAll(allParamTypes);
                }
                if (baseTypeName.equals("Long")) {
                    if (rng.lowerBound() != null) {
                        code.lload(valSlot);
                        generateExpr(tmpCtx, rng.lowerBound());
                        if (!inferTypeName(tmpCtx, rng.lowerBound()).equals("Long")) code.i2l();
                        code.lcmp();
                        code.iflt(failLabel);
                    }
                    if (rng.upperBound() != null) {
                        code.lload(valSlot);
                        generateExpr(tmpCtx, rng.upperBound());
                        if (!inferTypeName(tmpCtx, rng.upperBound()).equals("Long")) code.i2l();
                        code.lcmp();
                        if (rng.upperInclusive()) code.ifgt(failLabel);
                        else code.ifge(failLabel);
                    }
                } else {
                    if (rng.lowerBound() != null) {
                        code.iload(valSlot);
                        generateExpr(tmpCtx, rng.lowerBound());
                        code.if_icmplt(failLabel);
                    }
                    if (rng.upperBound() != null) {
                        code.iload(valSlot);
                        generateExpr(tmpCtx, rng.upperBound());
                        if (rng.upperInclusive()) code.if_icmpgt(failLabel);
                        else code.if_icmpge(failLabel);
                    }
                }
            }
            case RefinedTypeExpr ref -> {
                emitTypeConstraintCheck(code, ref.baseType(), valSlot, baseTypeName, failLabel, allParamSlots, allParamTypes, safeNextSlot);
                if (ref.predicate() != null) {
                    var tmpCtx = new CodeGenContext(code, null, null);
                    tmpCtx.nextSlot = safeNextSlot;
                    if (allParamSlots != null) {
                        tmpCtx.locals.putAll(allParamSlots);
                    }
                    if (allParamTypes != null) {
                        tmpCtx.localTypes.putAll(allParamTypes);
                    }
                    String binder = ref.binderName() != null ? ref.binderName() : "it";
                    tmpCtx.locals.put(binder, valSlot);
                    tmpCtx.localTypes.put(binder, baseTypeName);
                    generateExpr(tmpCtx, ref.predicate());
                    code.ifeq(failLabel);
                }
            }
            case SimpleTypeExpr _, GenericTypeExpr _, UnitTypeExpr _,
                 CaptureSetTypeExpr _, FunctionTypeExpr _, TupleTypeExpr _ -> {}
        }
    }

    private void generateJsonCodecMethods(
        ClassBuilder classBuilder,
        ClassDesc classDesc,
        MethodTypeDesc ctorDesc,
        List<Param> params
    ) {
        var codecDesc = ClassDesc.of("yame.runtime.BoundaryCodec");
        var mapDesc = ClassDesc.of("java.util.Map");
        var linkedMapDesc = ClassDesc.of("java.util.LinkedHashMap");
        var entryDesc = ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry");

        // 1. public String toJson()
        classBuilder.withMethod("toJson", MethodTypeDesc.of(ConstantDescs.CD_String), ACC_PUBLIC, mb -> {
            mb.withCode(code -> {
                code.new_(linkedMapDesc);
                code.dup();
                code.invokespecial(linkedMapDesc, ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void));
                code.astore(1);
                for (var param : params) {
                    ClassDesc fieldDesc = typeToClassDesc(param.type());
                    code.aload(1);
                    code.ldc(param.name());
                    code.aload(0);
                    code.getfield(classDesc, param.name(), fieldDesc);
                    emitEncodeJsonFieldValue(code, param.type(), 2);
                    code.invokeinterface(mapDesc, "put",
                        MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object, ConstantDescs.CD_Object));
                    code.pop();
                }
                code.aload(1);
                code.invokestatic(codecDesc, "encodeJsonObject",
                    MethodTypeDesc.of(ConstantDescs.CD_String, mapDesc));
                code.areturn();
            });
        });

        // 2. public static <Type> decodeJsonMap(Map<String, Object> map)
        classBuilder.withMethod("decodeJsonMap", MethodTypeDesc.of(classDesc, mapDesc),
            ACC_PUBLIC | ACC_STATIC, mb -> {
            mb.withCode(code -> {
                code.new_(classDesc);
                code.dup();
                for (var param : params) {
                    emitDecodeJsonMapField(code, param.name(), param.type(), 0, 1);
                }
                code.invokespecial(classDesc, ConstantDescs.INIT_NAME, ctorDesc);
                code.areturn();
            });
        });

        // 3. public static AbstractMap$SimpleImmutableEntry fromJson(String json)
        emitFromJsonMethod(classBuilder, classDesc, codecDesc, mapDesc, entryDesc, false);
    }

    private void emitFromJsonMethod(
        ClassBuilder classBuilder,
        ClassDesc classDesc,
        ClassDesc codecDesc,
        ClassDesc mapDesc,
        ClassDesc entryDesc,
        boolean isInterface
    ) {
        classBuilder.withMethod("fromJson", MethodTypeDesc.of(entryDesc, ConstantDescs.CD_String),
            ACC_PUBLIC | ACC_STATIC, mb -> {
            mb.withCode(code -> {
                var tryStart = code.newLabel();
                var tryEnd = code.newLabel();
                var catchStart = code.newLabel();
                code.exceptionCatch(tryStart, tryEnd, catchStart, ClassDesc.of("java.lang.Exception"));

                code.labelBinding(tryStart);
                code.aload(0);
                code.invokestatic(codecDesc, "decodeJsonObject", MethodTypeDesc.of(mapDesc, ConstantDescs.CD_String));
                code.invokestatic(classDesc, "decodeJsonMap", MethodTypeDesc.of(classDesc, mapDesc), isInterface);
                code.astore(1);
                code.new_(entryDesc);
                code.dup();
                code.ldc("Ok");
                code.aload(1);
                code.invokespecial(entryDesc, ConstantDescs.INIT_NAME,
                    MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object));
                code.labelBinding(tryEnd);
                code.areturn();

                code.labelBinding(catchStart);
                code.astore(2);
                code.aload(2);
                code.invokevirtual(ClassDesc.of("java.lang.Throwable"), "getMessage",
                    MethodTypeDesc.of(ConstantDescs.CD_String));
                code.astore(3);
                var hasMsg = code.newLabel();
                code.aload(3);
                code.ifnonnull(hasMsg);
                code.aload(2);
                code.invokevirtual(ConstantDescs.CD_Object, "getClass",
                    MethodTypeDesc.of(ClassDesc.of("java.lang.Class")));
                code.invokevirtual(ClassDesc.of("java.lang.Class"), "getSimpleName",
                    MethodTypeDesc.of(ConstantDescs.CD_String));
                code.astore(3);
                code.labelBinding(hasMsg);
                code.new_(entryDesc);
                code.dup();
                code.ldc("Err");
                code.aload(3);
                code.invokespecial(entryDesc, ConstantDescs.INIT_NAME,
                    MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object));
                code.areturn();
            });
        });
    }

    private void generateBoundarySchemaMethods(
        ClassBuilder classBuilder,
        ClassDesc classDesc,
        MethodTypeDesc ctorDesc,
        RecordDecl record
    ) {
        var okDesc = ClassDesc.ofInternalName(internalNameForDecl(record, record.name() + "$Ok"));
        var errDesc = ClassDesc.ofInternalName(internalNameForDecl(record, record.name() + "$Err"));
        var codecDesc = ClassDesc.of("yame.runtime.BoundaryCodec");
        var secretDesc = ClassDesc.of("yame.runtime.SecretValue");
        var mapDesc = ClassDesc.of("java.util.Map");
        var baosDesc = ClassDesc.of("java.io.ByteArrayOutputStream");
        var dosDesc = ClassDesc.of("java.io.DataOutputStream");
        var baisDesc = ClassDesc.of("java.io.ByteArrayInputStream");
        var disDesc = ClassDesc.of("java.io.DataInputStream");

        // 1, 2a, 3: toJson(), decodeJsonMap(Map), fromJson(String)
        generateJsonCodecMethods(classBuilder, classDesc, ctorDesc, record.params());

        // 2b. public static Object decodeJson(String json)
        classBuilder.withMethod("decodeJson", MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_String),
            ACC_PUBLIC | ACC_STATIC, mb -> {
            mb.withCode(code -> {
                var tryStart = code.newLabel();
                var tryEnd = code.newLabel();
                var catchStart = code.newLabel();
                code.exceptionCatch(tryStart, tryEnd, catchStart, ClassDesc.of("java.lang.Exception"));

                code.labelBinding(tryStart);
                code.aload(0);
                code.invokestatic(codecDesc, "decodeJsonObject", MethodTypeDesc.of(mapDesc, ConstantDescs.CD_String));
                code.invokestatic(classDesc, "decodeJsonMap", MethodTypeDesc.of(classDesc, mapDesc));
                code.astore(1);
                code.new_(okDesc);
                code.dup();
                code.aload(1);
                code.invokespecial(okDesc, ConstantDescs.INIT_NAME,
                    MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object));
                code.labelBinding(tryEnd);
                code.areturn();

                code.labelBinding(catchStart);
                code.pop();
                code.new_(errDesc);
                code.dup();
                code.ldc("BoundaryDecodeOrValidationFailed");
                code.invokespecial(errDesc, ConstantDescs.INIT_NAME,
                    MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object));
                code.areturn();
            });
        });

        // 3a. public void encodeBinaryStream(DataOutputStream dos)
        classBuilder.withMethod("encodeBinaryStream", MethodTypeDesc.of(ConstantDescs.CD_void, dosDesc), ACC_PUBLIC, mb -> {
            mb.withCode(code -> {
                for (var param : record.params()) {
                    String tName = getTypeName(param.type());
                    ClassDesc fieldDesc = typeToClassDesc(param.type());
                    if (isNestedBoundarySchemaRecord(param.type(), tName)) {
                        code.aload(0);
                        code.getfield(classDesc, param.name(), fieldDesc);
                        code.aload(1);
                        code.invokevirtual(fieldDesc, "encodeBinaryStream", MethodTypeDesc.of(ConstantDescs.CD_void, dosDesc));
                        continue;
                    }
                    code.aload(1);
                    code.aload(0);
                    code.getfield(classDesc, param.name(), fieldDesc);
                    switch (tName) {
                        case "Int" -> code.invokevirtual(dosDesc, "writeInt", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int));
                        case "Long" -> code.invokevirtual(dosDesc, "writeLong", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_long));
                        case "Float" -> code.invokevirtual(dosDesc, "writeFloat", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_float));
                        case "Double" -> code.invokevirtual(dosDesc, "writeDouble", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_double));
                        case "Bool" -> code.invokevirtual(dosDesc, "writeBoolean", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_boolean));
                        case "Secret" -> {
                            code.pop();
                            code.ldc("Secret(****)");
                            code.invokevirtual(dosDesc, "writeUTF", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String));
                        }
                        default -> {
                            code.invokestatic(ConstantDescs.CD_String, "valueOf",
                                MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_Object));
                            code.invokevirtual(dosDesc, "writeUTF", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String));
                        }
                    }
                }
                code.return_();
            });
        });

        // 3b. public byte[] encodeBinary()
        classBuilder.withMethod("encodeBinary", MethodTypeDesc.of(ConstantDescs.CD_byte.arrayType()), ACC_PUBLIC, mb -> {
            mb.withCode(code -> {
                code.new_(baosDesc);
                code.dup();
                code.invokespecial(baosDesc, ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void));
                code.astore(1);
                code.new_(dosDesc);
                code.dup();
                code.aload(1);
                code.invokespecial(dosDesc, ConstantDescs.INIT_NAME,
                    MethodTypeDesc.of(ConstantDescs.CD_void, ClassDesc.of("java.io.OutputStream")));
                code.astore(2);

                code.aload(0);
                code.aload(2);
                code.invokevirtual(classDesc, "encodeBinaryStream", MethodTypeDesc.of(ConstantDescs.CD_void, dosDesc));

                code.aload(2);
                code.invokevirtual(dosDesc, "flush", MethodTypeDesc.of(ConstantDescs.CD_void));
                code.aload(1);
                code.invokevirtual(baosDesc, "toByteArray", MethodTypeDesc.of(ConstantDescs.CD_byte.arrayType()));
                code.areturn();
            });
        });

        // 4a. public static <Record> decodeBinaryStream(DataInputStream dis)
        classBuilder.withMethod("decodeBinaryStream", MethodTypeDesc.of(classDesc, disDesc),
            ACC_PUBLIC | ACC_STATIC, mb -> {
            mb.withCode(code -> {
                code.new_(classDesc);
                code.dup();
                for (var param : record.params()) {
                    String tName = getTypeName(param.type());
                    ClassDesc fieldDesc = typeToClassDesc(param.type());
                    code.aload(0);
                    switch (tName) {
                        case "Int" -> code.invokevirtual(disDesc, "readInt", MethodTypeDesc.of(ConstantDescs.CD_int));
                        case "Long" -> code.invokevirtual(disDesc, "readLong", MethodTypeDesc.of(ConstantDescs.CD_long));
                        case "Float" -> code.invokevirtual(disDesc, "readFloat", MethodTypeDesc.of(ConstantDescs.CD_float));
                        case "Double" -> code.invokevirtual(disDesc, "readDouble", MethodTypeDesc.of(ConstantDescs.CD_double));
                        case "Bool" -> code.invokevirtual(disDesc, "readBoolean", MethodTypeDesc.of(ConstantDescs.CD_boolean));
                        case "String" -> code.invokevirtual(disDesc, "readUTF", MethodTypeDesc.of(ConstantDescs.CD_String));
                        case "Secret" -> {
                            code.invokevirtual(disDesc, "readUTF", MethodTypeDesc.of(ConstantDescs.CD_String));
                            code.invokestatic(secretDesc, "of", MethodTypeDesc.of(secretDesc, ConstantDescs.CD_Object));
                        }
                        default -> {
                            if (isNestedBoundarySchemaRecord(param.type(), tName)) {
                                code.invokestatic(fieldDesc, "decodeBinaryStream", MethodTypeDesc.of(fieldDesc, disDesc));
                            } else {
                                code.invokevirtual(disDesc, "readUTF", MethodTypeDesc.of(ConstantDescs.CD_String));
                                if (!fieldDesc.equals(ConstantDescs.CD_String) && !fieldDesc.equals(ConstantDescs.CD_Object)) {
                                    code.checkcast(fieldDesc);
                                }
                            }
                        }
                    }
                }
                code.invokespecial(classDesc, ConstantDescs.INIT_NAME, ctorDesc);
                code.areturn();
            });
        });

        // 4b. public static Object decodeBinary(byte[] bytes)
        classBuilder.withMethod("decodeBinary", MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_byte.arrayType()),
            ACC_PUBLIC | ACC_STATIC, mb -> {
            mb.withCode(code -> {
                var tryStart = code.newLabel();
                var tryEnd = code.newLabel();
                var catchStart = code.newLabel();
                code.exceptionCatch(tryStart, tryEnd, catchStart, ClassDesc.of("java.lang.Exception"));

                code.labelBinding(tryStart);
                code.new_(disDesc);
                code.dup();
                code.new_(baisDesc);
                code.dup();
                code.aload(0);
                code.invokespecial(baisDesc, ConstantDescs.INIT_NAME,
                    MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_byte.arrayType()));
                code.invokespecial(disDesc, ConstantDescs.INIT_NAME,
                    MethodTypeDesc.of(ConstantDescs.CD_void, ClassDesc.of("java.io.InputStream")));
                code.invokestatic(classDesc, "decodeBinaryStream", MethodTypeDesc.of(classDesc, disDesc));
                code.astore(1);
                code.new_(okDesc);
                code.dup();
                code.aload(1);
                code.invokespecial(okDesc, ConstantDescs.INIT_NAME,
                    MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object));
                code.labelBinding(tryEnd);
                code.areturn();

                code.labelBinding(catchStart);
                code.pop();
                code.new_(errDesc);
                code.dup();
                code.ldc("BoundaryBinaryDecodeFailed");
                code.invokespecial(errDesc, ConstantDescs.INIT_NAME,
                    MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object));
                code.areturn();
            });
        });
    }

    private TopLevelDecl resolveJsonCodecTarget(TypeExpr type, String typeName) {
        String fallbackName = typeName;
        if (type != null) {
            TypeExpr unwrapped = typeNormalizer.unwrapToCarrier(type);
            TopLevelDecl target = typedProgram.resolveTypeTarget(unwrapped);
            if (target instanceof RecordDecl || target instanceof DataDecl || target instanceof EnumDecl) {
                return target;
            }
            TopLevelDecl direct = typedProgram.resolveTypeTarget(type);
            if (direct instanceof RecordDecl || direct instanceof DataDecl || direct instanceof EnumDecl) {
                return direct;
            }
            fallbackName = getTypeName(unwrapped);
        }
        RecordDecl r = findRecord(fallbackName);
        if (r != null) return r;
        DataDecl d = findData(fallbackName);
        if (d != null) return d;
        EnumDecl e = findEnum(fallbackName);
        if (e != null) return e;
        if (fallbackName != null && !fallbackName.equals(typeName)) {
            r = findRecord(typeName);
            if (r != null) return r;
            d = findData(typeName);
            if (d != null) return d;
            return findEnum(typeName);
        }
        return null;
    }

    private boolean isNestedJsonCodecType(TypeExpr type, String typeName) {
        TopLevelDecl target = resolveJsonCodecTarget(type, typeName);
        return switch (target) {
            case RecordDecl r -> hasJsonCodec(r.annotations()) || hasBoundarySchema(r.annotations());
            case EnumDecl e -> hasJsonCodec(e.annotations()) || hasBoundarySchema(e.annotations());
            case null, default -> false;
        };
    }

    private boolean needsCustomJsonEncode(TypeExpr type) {
        TypeExpr resolved = typeNormalizer.unwrapToCarrier(type);
        String tName = getTypeName(type);
        if (isNestedJsonCodecType(type, tName)) {
            return true;
        }
        if (resolved instanceof GenericTypeExpr g) {
            if ("Option".equals(g.name()) && !g.typeArgs().isEmpty()) {
                return needsCustomJsonEncode(g.typeArgs().get(0));
            }
            if ("List".equals(g.name()) && !g.typeArgs().isEmpty()) {
                return needsCustomJsonEncode(g.typeArgs().get(0));
            }
            if ("Map".equals(g.name()) && g.typeArgs().size() >= 2) {
                return needsCustomJsonEncode(g.typeArgs().get(1));
            }
        }
        return false;
    }

    private static boolean isPrimitiveTypeName(String typeName) {
        return "Int".equals(typeName) || "Long".equals(typeName) || "Float".equals(typeName)
            || "Double".equals(typeName) || "Bool".equals(typeName);
    }

    private void emitEncodeJsonFieldValue(CodeBuilder code, TypeExpr type, int nextSlot) {
        TypeExpr resolved = typeNormalizer.unwrapToCarrier(type);
        String tName = getTypeName(type);
        var codecDesc = ClassDesc.of("yame.runtime.BoundaryCodec");
        var rawJsonDesc = ClassDesc.of("yame.runtime.BoundaryCodec$RawJson");

        if (isPrimitiveTypeName(tName)) {
            boxSlotIfPrimitive(code, tName);
            return;
        }
        if (isNestedJsonCodecType(type, tName)) {
            TopLevelDecl target = resolveJsonCodecTarget(type, tName);
            ClassDesc targetDesc = typeToClassDesc(type);
            if (target instanceof EnumDecl && isJava25Target()) {
                code.invokeinterface(targetDesc, "toJson", MethodTypeDesc.of(ConstantDescs.CD_String));
            } else {
                code.invokevirtual(targetDesc, "toJson", MethodTypeDesc.of(ConstantDescs.CD_String));
            }
            code.invokestatic(codecDesc, "rawJson", MethodTypeDesc.of(rawJsonDesc, ConstantDescs.CD_String));
            return;
        }
        if (resolved instanceof GenericTypeExpr g && "Option".equals(g.name()) && !g.typeArgs().isEmpty()) {
            TypeExpr inner = g.typeArgs().get(0);
            if (!needsCustomJsonEncode(inner)) {
                return;
            }
            int optSlot = nextSlot;
            code.astore(optSlot);
            var emptyLabel = code.newLabel();
            var endLabel = code.newLabel();
            code.aload(optSlot);
            code.invokevirtual(ClassDesc.of("java.util.Optional"), "isPresent", MethodTypeDesc.of(ConstantDescs.CD_boolean));
            code.ifeq(emptyLabel);
            code.aload(optSlot);
            code.invokevirtual(ClassDesc.of("java.util.Optional"), "get", MethodTypeDesc.of(ConstantDescs.CD_Object));
            String innerName = getTypeName(inner);
            if (!isPrimitiveTypeName(innerName)) {
                ClassDesc innerDesc = typeToClassDesc(inner);
                if (!innerDesc.equals(ConstantDescs.CD_Object)) {
                    code.checkcast(innerDesc);
                }
            }
            emitEncodeJsonFieldValue(code, inner, nextSlot + 1);
            code.goto_(endLabel);
            code.labelBinding(emptyLabel);
            code.aconst_null();
            code.labelBinding(endLabel);
            return;
        }
        if (resolved instanceof GenericTypeExpr g && "List".equals(g.name()) && !g.typeArgs().isEmpty()) {
            TypeExpr elem = g.typeArgs().get(0);
            if (!needsCustomJsonEncode(elem)) {
                return;
            }
            ClassDesc listDesc = ClassDesc.of("java.util.List");
            ClassDesc arrayListDesc = ClassDesc.of("java.util.ArrayList");
            int srcSlot = nextSlot;
            int outSlot = nextSlot + 1;
            int idxSlot = nextSlot + 2;
            code.astore(srcSlot);
            code.new_(arrayListDesc);
            code.dup();
            code.invokespecial(arrayListDesc, ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void));
            code.astore(outSlot);
            code.ldc(0);
            code.istore(idxSlot);
            var loopStart = code.newLabel();
            var loopEnd = code.newLabel();
            code.labelBinding(loopStart);
            code.iload(idxSlot);
            code.aload(srcSlot);
            code.invokeinterface(listDesc, "size", MethodTypeDesc.of(ConstantDescs.CD_int));
            code.if_icmpge(loopEnd);
            code.aload(outSlot);
            code.aload(srcSlot);
            code.iload(idxSlot);
            code.invokeinterface(listDesc, "get", MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_int));
            String elemName = getTypeName(elem);
            if (!isPrimitiveTypeName(elemName)) {
                ClassDesc elemDesc = typeToClassDesc(elem);
                if (!elemDesc.equals(ConstantDescs.CD_Object)) {
                    code.checkcast(elemDesc);
                }
            }
            emitEncodeJsonFieldValue(code, elem, nextSlot + 3);
            code.invokeinterface(listDesc, "add", MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object));
            code.pop();
            code.iinc(idxSlot, 1);
            code.goto_(loopStart);
            code.labelBinding(loopEnd);
            code.aload(outSlot);
            return;
        }
        if (resolved instanceof GenericTypeExpr g && "Map".equals(g.name()) && g.typeArgs().size() >= 2) {
            TypeExpr val = g.typeArgs().get(1);
            if (!needsCustomJsonEncode(val)) {
                return;
            }
            ClassDesc mapDesc = ClassDesc.of("java.util.Map");
            ClassDesc linkedMapDesc = ClassDesc.of("java.util.LinkedHashMap");
            ClassDesc iterDesc = ClassDesc.of("java.util.Iterator");
            ClassDesc entryDesc = ClassDesc.of("java.util.Map$Entry");
            int srcSlot = nextSlot;
            int outSlot = nextSlot + 1;
            int iterSlot = nextSlot + 2;
            int entrySlot = nextSlot + 3;
            code.astore(srcSlot);
            code.new_(linkedMapDesc);
            code.dup();
            code.invokespecial(linkedMapDesc, ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void));
            code.astore(outSlot);
            code.aload(srcSlot);
            code.invokeinterface(mapDesc, "entrySet", MethodTypeDesc.of(ClassDesc.of("java.util.Set")));
            code.invokeinterface(ClassDesc.of("java.util.Set"), "iterator", MethodTypeDesc.of(iterDesc));
            code.astore(iterSlot);
            var loopStart = code.newLabel();
            var loopEnd = code.newLabel();
            code.labelBinding(loopStart);
            code.aload(iterSlot);
            code.invokeinterface(iterDesc, "hasNext", MethodTypeDesc.of(ConstantDescs.CD_boolean));
            code.ifeq(loopEnd);
            code.aload(iterSlot);
            code.invokeinterface(iterDesc, "next", MethodTypeDesc.of(ConstantDescs.CD_Object));
            code.checkcast(entryDesc);
            code.astore(entrySlot);
            code.aload(outSlot);
            code.aload(entrySlot);
            code.invokeinterface(entryDesc, "getKey", MethodTypeDesc.of(ConstantDescs.CD_Object));
            code.aload(entrySlot);
            code.invokeinterface(entryDesc, "getValue", MethodTypeDesc.of(ConstantDescs.CD_Object));
            String valName = getTypeName(val);
            if (!isPrimitiveTypeName(valName)) {
                ClassDesc valDesc = typeToClassDesc(val);
                if (!valDesc.equals(ConstantDescs.CD_Object)) {
                    code.checkcast(valDesc);
                }
            }
            emitEncodeJsonFieldValue(code, val, nextSlot + 4);
            code.invokeinterface(mapDesc, "put",
                MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object, ConstantDescs.CD_Object));
            code.pop();
            code.goto_(loopStart);
            code.labelBinding(loopEnd);
            code.aload(outSlot);
        }
    }

    private void emitDecodeJsonMapField(CodeBuilder code, String fieldName, TypeExpr fieldType, int mapSlot, int tempSlot) {
        ClassDesc mapDesc = ClassDesc.of("java.util.Map");
        code.aload(mapSlot);
        code.ldc(fieldName);
        code.invokeinterface(mapDesc, "get", MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object));
        code.astore(tempSlot);

        TypeExpr resolved = typeNormalizer.unwrapToCarrier(fieldType);
        boolean isOption = resolved instanceof GenericTypeExpr g && "Option".equals(g.name()) && !g.typeArgs().isEmpty();
        if (!isOption) {
            code.aload(tempSlot);
            var nonNullLabel = code.newLabel();
            code.ifnonnull(nonNullLabel);
            code.new_(ClassDesc.of("java.lang.IllegalArgumentException"));
            code.dup();
            code.ldc("Missing required field: " + fieldName);
            code.invokespecial(ClassDesc.of("java.lang.IllegalArgumentException"), ConstantDescs.INIT_NAME,
                MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String));
            code.athrow();
            code.labelBinding(nonNullLabel);
        }
        emitDecodeJsonValue(code, fieldType, tempSlot, tempSlot + 1, false);
    }

    private void emitDecodeJsonValue(CodeBuilder code, TypeExpr type, int objSlot, int nextSlot, boolean boxPrimitive) {
        TypeExpr resolved = typeNormalizer.unwrapToCarrier(type);
        String tName = getTypeName(type);
        ClassDesc fieldDesc = typeToClassDesc(type);
        var codecDesc = ClassDesc.of("yame.runtime.BoundaryCodec");
        var secretDesc = ClassDesc.of("yame.runtime.SecretValue");
        var mapDesc = ClassDesc.of("java.util.Map");
        var listDesc = ClassDesc.of("java.util.List");

        if (resolved instanceof GenericTypeExpr g && "Option".equals(g.name()) && !g.typeArgs().isEmpty()) {
            TypeExpr inner = g.typeArgs().get(0);
            var presentLabel = code.newLabel();
            var endLabel = code.newLabel();
            code.aload(objSlot);
            code.ifnonnull(presentLabel);
            code.invokestatic(ClassDesc.of("java.util.Optional"), "empty",
                MethodTypeDesc.of(ClassDesc.of("java.util.Optional")));
            code.goto_(endLabel);
            code.labelBinding(presentLabel);
            emitDecodeJsonValue(code, inner, objSlot, nextSlot, true);
            code.invokestatic(ClassDesc.of("java.util.Optional"), "of",
                MethodTypeDesc.of(ClassDesc.of("java.util.Optional"), ConstantDescs.CD_Object));
            code.labelBinding(endLabel);
            return;
        }
        if (resolved instanceof GenericTypeExpr g && "List".equals(g.name()) && !g.typeArgs().isEmpty()) {
            TypeExpr elemType = g.typeArgs().get(0);
            TypeExpr elemResolved = typeNormalizer.unwrapToCarrier(elemType);
            boolean elemIsOption = elemResolved instanceof GenericTypeExpr eg && "Option".equals(eg.name());
            ClassDesc arrayListDesc = ClassDesc.of("java.util.ArrayList");

            var isListLabel = code.newLabel();
            code.aload(objSlot);
            code.instanceOf(listDesc);
            code.ifne(isListLabel);
            code.new_(ClassDesc.of("java.lang.IllegalArgumentException"));
            code.dup();
            code.ldc("Expected JSON array");
            code.invokespecial(ClassDesc.of("java.lang.IllegalArgumentException"), ConstantDescs.INIT_NAME,
                MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String));
            code.athrow();
            code.labelBinding(isListLabel);

            int srcSlot = nextSlot;
            int outSlot = nextSlot + 1;
            int idxSlot = nextSlot + 2;
            int elemObjSlot = nextSlot + 3;
            code.aload(objSlot);
            code.checkcast(listDesc);
            code.astore(srcSlot);
            code.new_(arrayListDesc);
            code.dup();
            code.invokespecial(arrayListDesc, ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void));
            code.astore(outSlot);
            code.ldc(0);
            code.istore(idxSlot);

            var loopStart = code.newLabel();
            var loopEnd = code.newLabel();
            code.labelBinding(loopStart);
            code.iload(idxSlot);
            code.aload(srcSlot);
            code.invokeinterface(listDesc, "size", MethodTypeDesc.of(ConstantDescs.CD_int));
            code.if_icmpge(loopEnd);

            code.aload(srcSlot);
            code.iload(idxSlot);
            code.invokeinterface(listDesc, "get", MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_int));
            code.astore(elemObjSlot);
            if (!elemIsOption) {
                var nonNullElem = code.newLabel();
                code.aload(elemObjSlot);
                code.ifnonnull(nonNullElem);
                code.new_(ClassDesc.of("java.lang.IllegalArgumentException"));
                code.dup();
                code.ldc("Null element in JSON array");
                code.invokespecial(ClassDesc.of("java.lang.IllegalArgumentException"), ConstantDescs.INIT_NAME,
                    MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String));
                code.athrow();
                code.labelBinding(nonNullElem);
            }
            code.aload(outSlot);
            emitDecodeJsonValue(code, elemType, elemObjSlot, nextSlot + 4, true);
            code.invokeinterface(listDesc, "add", MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object));
            code.pop();
            code.iinc(idxSlot, 1);
            code.goto_(loopStart);
            code.labelBinding(loopEnd);

            code.aload(outSlot);
            code.invokestatic(ClassDesc.of("java.util.Collections"), "unmodifiableList",
                MethodTypeDesc.of(listDesc, listDesc));
            return;
        }
        if (resolved instanceof GenericTypeExpr g && "Map".equals(g.name()) && g.typeArgs().size() >= 2) {
            TypeExpr valType = g.typeArgs().get(1);
            TypeExpr valResolved = typeNormalizer.unwrapToCarrier(valType);
            boolean valIsOption = valResolved instanceof GenericTypeExpr vg && "Option".equals(vg.name());
            ClassDesc linkedMapDesc = ClassDesc.of("java.util.LinkedHashMap");
            ClassDesc iterDesc = ClassDesc.of("java.util.Iterator");
            ClassDesc mapEntryDesc = ClassDesc.of("java.util.Map$Entry");

            var isMapLabel = code.newLabel();
            code.aload(objSlot);
            code.instanceOf(mapDesc);
            code.ifne(isMapLabel);
            code.new_(ClassDesc.of("java.lang.IllegalArgumentException"));
            code.dup();
            code.ldc("Expected JSON object");
            code.invokespecial(ClassDesc.of("java.lang.IllegalArgumentException"), ConstantDescs.INIT_NAME,
                MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String));
            code.athrow();
            code.labelBinding(isMapLabel);

            int srcSlot = nextSlot;
            int outSlot = nextSlot + 1;
            int iterSlot = nextSlot + 2;
            int entrySlot = nextSlot + 3;
            int valObjSlot = nextSlot + 4;
            code.aload(objSlot);
            code.checkcast(mapDesc);
            code.astore(srcSlot);
            code.new_(linkedMapDesc);
            code.dup();
            code.invokespecial(linkedMapDesc, ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void));
            code.astore(outSlot);
            code.aload(srcSlot);
            code.invokeinterface(mapDesc, "entrySet", MethodTypeDesc.of(ClassDesc.of("java.util.Set")));
            code.invokeinterface(ClassDesc.of("java.util.Set"), "iterator", MethodTypeDesc.of(iterDesc));
            code.astore(iterSlot);

            var loopStart = code.newLabel();
            var loopEnd = code.newLabel();
            code.labelBinding(loopStart);
            code.aload(iterSlot);
            code.invokeinterface(iterDesc, "hasNext", MethodTypeDesc.of(ConstantDescs.CD_boolean));
            code.ifeq(loopEnd);

            code.aload(iterSlot);
            code.invokeinterface(iterDesc, "next", MethodTypeDesc.of(ConstantDescs.CD_Object));
            code.checkcast(mapEntryDesc);
            code.astore(entrySlot);
            code.aload(entrySlot);
            code.invokeinterface(mapEntryDesc, "getValue", MethodTypeDesc.of(ConstantDescs.CD_Object));
            code.astore(valObjSlot);
            if (!valIsOption) {
                var nonNullVal = code.newLabel();
                code.aload(valObjSlot);
                code.ifnonnull(nonNullVal);
                code.new_(ClassDesc.of("java.lang.IllegalArgumentException"));
                code.dup();
                code.ldc("Null value in JSON object");
                code.invokespecial(ClassDesc.of("java.lang.IllegalArgumentException"), ConstantDescs.INIT_NAME,
                    MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String));
                code.athrow();
                code.labelBinding(nonNullVal);
            }
            code.aload(outSlot);
            code.aload(entrySlot);
            code.invokeinterface(mapEntryDesc, "getKey", MethodTypeDesc.of(ConstantDescs.CD_Object));
            code.invokestatic(codecDesc, "requireString", MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_Object));
            emitDecodeJsonValue(code, valType, valObjSlot, nextSlot + 5, true);
            code.invokeinterface(mapDesc, "put",
                MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object, ConstantDescs.CD_Object));
            code.pop();
            code.goto_(loopStart);
            code.labelBinding(loopEnd);

            code.aload(outSlot);
            code.invokestatic(ClassDesc.of("java.util.Collections"), "unmodifiableMap",
                MethodTypeDesc.of(mapDesc, mapDesc));
            return;
        }

        switch (tName) {
            case "Int" -> {
                code.aload(objSlot);
                code.invokestatic(codecDesc, "requireInt", MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_Object));
                if (boxPrimitive) boxSlotIfPrimitive(code, "Int");
            }
            case "Long" -> {
                code.aload(objSlot);
                code.invokestatic(codecDesc, "requireLong", MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_Object));
                if (boxPrimitive) boxSlotIfPrimitive(code, "Long");
            }
            case "Float" -> {
                code.aload(objSlot);
                code.invokestatic(codecDesc, "requireFloat", MethodTypeDesc.of(ConstantDescs.CD_float, ConstantDescs.CD_Object));
                if (boxPrimitive) boxSlotIfPrimitive(code, "Float");
            }
            case "Double" -> {
                code.aload(objSlot);
                code.invokestatic(codecDesc, "requireDouble", MethodTypeDesc.of(ConstantDescs.CD_double, ConstantDescs.CD_Object));
                if (boxPrimitive) boxSlotIfPrimitive(code, "Double");
            }
            case "Bool" -> {
                code.aload(objSlot);
                code.invokestatic(codecDesc, "requireBool", MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object));
                if (boxPrimitive) boxSlotIfPrimitive(code, "Bool");
            }
            case "String" -> {
                code.aload(objSlot);
                code.invokestatic(codecDesc, "requireString", MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_Object));
            }
            case "Secret" -> {
                code.aload(objSlot);
                code.invokestatic(secretDesc, "of", MethodTypeDesc.of(secretDesc, ConstantDescs.CD_Object));
            }
            default -> {
                if (isNestedJsonCodecType(type, tName)) {
                    var isMapLabel = code.newLabel();
                    code.aload(objSlot);
                    code.instanceOf(mapDesc);
                    code.ifne(isMapLabel);
                    code.new_(ClassDesc.of("java.lang.IllegalArgumentException"));
                    code.dup();
                    code.ldc("Expected JSON object for " + tName);
                    code.invokespecial(ClassDesc.of("java.lang.IllegalArgumentException"), ConstantDescs.INIT_NAME,
                        MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String));
                    code.athrow();
                    code.labelBinding(isMapLabel);

                    TopLevelDecl nestedTarget = resolveJsonCodecTarget(type, tName);
                    boolean isIface = nestedTarget instanceof EnumDecl && isJava25Target();
                    code.aload(objSlot);
                    code.checkcast(mapDesc);
                    code.invokestatic(fieldDesc, "decodeJsonMap", MethodTypeDesc.of(fieldDesc, mapDesc), isIface);
                } else {
                    code.aload(objSlot);
                    if (!fieldDesc.equals(ConstantDescs.CD_Object)) {
                        code.checkcast(fieldDesc);
                    }
                }
            }
        }
    }

    private boolean isNestedBoundarySchemaRecord(TypeExpr type, String typeName) {
        TopLevelDecl target = resolveJsonCodecTarget(type, typeName);
        return target instanceof RecordDecl rec && hasBoundarySchema(rec.annotations());
    }
    
    /**
     * VALUE-02: Generate equals method that compares by field values.
     * This is the semantic guarantee of == for value types.
     */
    private void generateValueEquals(ClassBuilder classBuilder, ClassDesc classDesc, List<Param> params) {
        classBuilder.withMethod("equals", MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object),
            ACC_PUBLIC, mb -> {
            mb.withCode(code -> {
                // Check if same object (optimization)
                code.aload(0);
                code.aload(1);
                var notSame = code.newLabel();
                var returnFalse = code.newLabel();
                var end = code.newLabel();
                
                code.if_acmpne(notSame);
                code.ldc(1);
                code.goto_(end);
                
                code.labelBinding(notSame);
                // Check if other is null or different class
                code.aload(1);
                code.aconst_null();
                code.if_acmpeq(returnFalse);  // Jump to returnFalse if arg is null
                code.aload(1);
                code.instanceOf(classDesc);
                code.ifeq(returnFalse);
                
                // Cast and compare fields
                code.aload(1);
                code.checkcast(classDesc);
                int otherSlot = 2;
                code.astore(otherSlot);
                
                // Compare each field
                for (var param : params) {
                    var fieldDesc = typeToClassDesc(param.type());
                    var typeName = getTypeName(param.type());
                    
                    code.aload(0);
                    code.getfield(classDesc, param.name(), fieldDesc);
                    code.aload(otherSlot);
                    code.getfield(classDesc, param.name(), fieldDesc);
                    
                    switch (typeName) {
                        case "Int", "Bool" -> code.if_icmpne(returnFalse);
                        case "Long" -> {
                            code.lcmp();
                            code.ifne(returnFalse);
                        }
                        case "Float" -> {
                            code.invokestatic(ClassDesc.of("java.lang.Float"), "compare",
                                MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_float, ConstantDescs.CD_float));
                            code.ifne(returnFalse);
                        }
                        case "Double" -> {
                            code.invokestatic(ClassDesc.of("java.lang.Double"), "compare",
                                MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_double, ConstantDescs.CD_double));
                            code.ifne(returnFalse);
                        }
                        default -> {
                            // Reference types: use Objects.equals
                            code.invokestatic(ClassDesc.of("java.util.Objects"), "equals",
                                MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object, ConstantDescs.CD_Object));
                            code.ifeq(returnFalse);
                        }
                    }
                }
                
                code.ldc(1);
                code.goto_(end);
                
                code.labelBinding(returnFalse);
                code.ldc(0);
                
                code.labelBinding(end);
                code.ireturn();
            });
        });
    }
    
    private void generateValueHashCode(ClassBuilder classBuilder, ClassDesc classDesc, List<Param> params) {
        classBuilder.withMethod("hashCode", MethodTypeDesc.of(ConstantDescs.CD_int), ACC_PUBLIC, mb -> {
            mb.withCode(code -> {
                code.ldc(17);
                for (var param : params) {
                    code.ldc(31);
                    code.imul();
                    var fieldDesc = typeToClassDesc(param.type());
                    var typeName = getTypeName(param.type());
                    code.aload(0);
                    code.getfield(classDesc, param.name(), fieldDesc);
                    switch (typeName) {
                        case "Int" -> {}
                        case "Bool" -> code.invokestatic(ClassDesc.of("java.lang.Boolean"), "hashCode",
                            MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_boolean));
                        case "Long" -> code.invokestatic(ClassDesc.of("java.lang.Long"), "hashCode",
                            MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_long));
                        case "Float" -> code.invokestatic(ClassDesc.of("java.lang.Float"), "hashCode",
                            MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_float));
                        case "Double" -> code.invokestatic(ClassDesc.of("java.lang.Double"), "hashCode",
                            MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_double));
                        default -> code.invokestatic(ClassDesc.of("java.util.Objects"), "hashCode",
                            MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_Object));
                    }
                    code.iadd();
                }
                code.ireturn();
            });
        });
    }
    
    /**
     * VALUE-01: Generate enum as a sealed hierarchy of value classes (Valhalla)
     * or a sealed interface + final identity variant classes (java25 / valhalla-compat).
     */
    private byte[] generateEnum(EnumDecl enumDecl) {
        var className = internalNameForDecl(enumDecl, enumDecl.name());
        var classDesc = ClassDesc.ofInternalName(className);
        boolean hasCodec = hasJsonCodec(enumDecl.annotations()) || hasBoundarySchema(enumDecl.annotations());
        
        // Build list of permitted subclass descriptors for sealed hierarchy
        var permittedSubclasses = enumDecl.variants().stream()
            .map(v -> ClassDesc.ofInternalName(className + "$" + v.name()))
            .toList();
        
        return ClassFile.of().build(classDesc, classBuilder -> {
            classBuilder.withVersion(targetMajorVersion(), valueTypeMinorVersion());
            if (isJava25Target()) {
                classBuilder.withFlags(ACC_PUBLIC | ACC_ABSTRACT | ACC_INTERFACE);
            } else {
                // VALUE-01: NO ACC_IDENTITY flag - this is a value class base
                classBuilder.withFlags(ACC_PUBLIC | ACC_ABSTRACT);
            }
            classBuilder.withSuperclass(ConstantDescs.CD_Object);
            
            // Add PermittedSubclasses attribute for sealed hierarchy
            if (!permittedSubclasses.isEmpty()) {
                classBuilder.with(PermittedSubclassesAttribute.ofSymbols(permittedSubclasses));
            }
            
            if (!isJava25Target()) {
                // Protected constructor for subclass use on Valhalla abstract value base
                classBuilder.withMethod(ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void),
                    ACC_PROTECTED, mb -> {
                    mb.withCode(code -> {
                        code.aload(0);
                        code.invokespecial(ConstantDescs.CD_Object, ConstantDescs.INIT_NAME,
                            MethodTypeDesc.of(ConstantDescs.CD_void));
                        code.return_();
                    });
                });
            }

            if (hasCodec) {
                var codecDesc = ClassDesc.of("yame.runtime.BoundaryCodec");
                var mapDesc = ClassDesc.of("java.util.Map");
                var entryDesc = ClassDesc.of("java.util.AbstractMap$SimpleImmutableEntry");

                // public abstract String toJson();
                classBuilder.withMethod("toJson", MethodTypeDesc.of(ConstantDescs.CD_String),
                    ACC_PUBLIC | ACC_ABSTRACT, mb -> {});

                // public static Enum decodeJsonMap(Map<String, Object> map)
                classBuilder.withMethod("decodeJsonMap", MethodTypeDesc.of(classDesc, mapDesc),
                    ACC_PUBLIC | ACC_STATIC, mb -> {
                    mb.withCode(code -> {
                        code.aload(0);
                        code.ldc("$tag");
                        code.invokeinterface(mapDesc, "get",
                            MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object));
                        code.astore(1);
                        code.aload(1);
                        code.instanceOf(ConstantDescs.CD_String);
                        var hasTag = code.newLabel();
                        code.ifne(hasTag);
                        code.new_(ClassDesc.of("java.lang.IllegalArgumentException"));
                        code.dup();
                        code.ldc("Missing or invalid $tag field for enum " + enumDecl.name());
                        code.invokespecial(ClassDesc.of("java.lang.IllegalArgumentException"), ConstantDescs.INIT_NAME,
                            MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String));
                        code.athrow();
                        code.labelBinding(hasTag);

                        code.aload(1);
                        code.checkcast(ConstantDescs.CD_String);
                        code.astore(2);

                        for (var variant : enumDecl.variants()) {
                            var nextVariant = code.newLabel();
                            code.aload(2);
                            code.ldc(variant.name());
                            code.invokevirtual(ConstantDescs.CD_String, "equals",
                                MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object));
                            code.ifeq(nextVariant);

                            var variantDesc = ClassDesc.ofInternalName(className + "$" + variant.name());
                            var variantCtorDesc = MethodTypeDesc.of(ConstantDescs.CD_void,
                                variant.fields().stream().map(f -> typeToClassDesc(f.type())).toArray(ClassDesc[]::new));
                            code.new_(variantDesc);
                            code.dup();
                            for (var field : variant.fields()) {
                                emitDecodeJsonMapField(code, field.name(), field.type(), 0, 3);
                            }
                            code.invokespecial(variantDesc, ConstantDescs.INIT_NAME, variantCtorDesc);
                            code.areturn();

                            code.labelBinding(nextVariant);
                        }

                        code.new_(ClassDesc.of("java.lang.IllegalArgumentException"));
                        code.dup();
                        code.ldc("Unknown enum $tag for " + enumDecl.name());
                        code.invokespecial(ClassDesc.of("java.lang.IllegalArgumentException"), ConstantDescs.INIT_NAME,
                            MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String));
                        code.athrow();
                    });
                });

                // public static AbstractMap$SimpleImmutableEntry fromJson(String json)
                emitFromJsonMethod(classBuilder, classDesc, codecDesc, mapDesc, entryDesc, isJava25Target());
            }
        });
    }
    
    /**
     * Generate variant classes as nested classes within the enum.
     */
    public List<Path> generateEnumVariants(EnumDecl enumDecl) throws CodeGenException {
        var outputs = new ArrayList<Path>();
        var baseClassName = internalNameForDecl(enumDecl, enumDecl.name());
        var baseClassDesc = ClassDesc.ofInternalName(baseClassName);
        boolean hasCodec = hasJsonCodec(enumDecl.annotations()) || hasBoundarySchema(enumDecl.annotations());
        
        try {
            var moduleDir = currentModule.isEmpty() ? outputDir : outputDir.resolve(currentModule.replace('.', '/'));
            Files.createDirectories(moduleDir);
            
            for (var variant : enumDecl.variants()) {
                var variantClassName = baseClassName + "$" + variant.name();
                var variantClassDesc = ClassDesc.ofInternalName(variantClassName);
                
                // Capture variant fields for use in lambda
                final var variantFields = variant.fields();
                final var variantParams = variantFields.stream()
                    .map(f -> new Param(f.name(), f.type(), f.span()))
                    .toList();
                final var finalVariantClassDesc = variantClassDesc;
                final boolean java25 = isJava25Target();
                
                var classFile = ClassFile.of().build(variantClassDesc, classBuilder -> {
                    classBuilder.withVersion(targetMajorVersion(), valueTypeMinorVersion());
                    classBuilder.withFlags(ACC_PUBLIC | ACC_FINAL | identityFlag());
                    if (java25) {
                        classBuilder.withSuperclass(ConstantDescs.CD_Object);
                        classBuilder.withInterfaceSymbols(baseClassDesc);
                    } else {
                        classBuilder.withSuperclass(baseClassDesc);
                    }
                    
                    // Add fields for variant payload
                    for (var field : variantFields) {
                        var fieldDesc = typeToClassDesc(field.type());
                        classBuilder.withField(field.name(), fieldDesc, ACC_PUBLIC | ACC_FINAL);
                    }
                    
                    // Constructor
                    var ctorParamTypes = variantFields.stream()
                        .map(f -> typeToClassDesc(f.type()))
                        .toArray(ClassDesc[]::new);
                    var ctorDesc = MethodTypeDesc.of(ConstantDescs.CD_void, ctorParamTypes);
                    
                    classBuilder.withMethod(ConstantDescs.INIT_NAME, ctorDesc, ACC_PUBLIC, mb -> {
                        mb.withCode(code -> {
                            // JEP 513 Flexible Constructor Bodies: validate refinements BEFORE super.<init>()
                            emitConstructorPrologueChecks(code, variantFields);

                            code.aload(0);
                            code.invokespecial(java25 ? ConstantDescs.CD_Object : baseClassDesc, ConstantDescs.INIT_NAME,
                                MethodTypeDesc.of(ConstantDescs.CD_void));
                            
                            int slot = 1;
                            for (var field : variantFields) {
                                code.aload(0);
                                var typeName = getTypeName(field.type());
                                var fieldDesc = typeToClassDesc(field.type());
                                switch (typeName) {
                                    case "Int", "Bool" -> code.iload(slot++);
                                    case "Long" -> { code.lload(slot); slot += 2; }
                                    case "Float" -> code.fload(slot++);
                                    case "Double" -> { code.dload(slot); slot += 2; }
                                    default -> code.aload(slot++);
                                }
                                code.putfield(finalVariantClassDesc, field.name(), fieldDesc);
                            }
                            
                            code.return_();
                        });
                    });

                    generateRecordAccessors(classBuilder, finalVariantClassDesc, variantParams);
                    generateValueEquals(classBuilder, finalVariantClassDesc, variantParams);
                    generateValueHashCode(classBuilder, finalVariantClassDesc, variantParams);

                    if (hasCodec) {
                        var codecDesc = ClassDesc.of("yame.runtime.BoundaryCodec");
                        var mapDesc = ClassDesc.of("java.util.Map");
                        var linkedMapDesc = ClassDesc.of("java.util.LinkedHashMap");
                        classBuilder.withMethod("toJson", MethodTypeDesc.of(ConstantDescs.CD_String), ACC_PUBLIC, mb -> {
                            mb.withCode(code -> {
                                code.new_(linkedMapDesc);
                                code.dup();
                                code.invokespecial(linkedMapDesc, ConstantDescs.INIT_NAME,
                                    MethodTypeDesc.of(ConstantDescs.CD_void));
                                code.astore(1);

                                code.aload(1);
                                code.ldc("$tag");
                                code.ldc(variant.name());
                                code.invokeinterface(mapDesc, "put",
                                    MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object, ConstantDescs.CD_Object));
                                code.pop();

                                for (var field : variantFields) {
                                    ClassDesc fieldDesc = typeToClassDesc(field.type());
                                    code.aload(1);
                                    code.ldc(field.name());
                                    code.aload(0);
                                    code.getfield(finalVariantClassDesc, field.name(), fieldDesc);
                                    emitEncodeJsonFieldValue(code, field.type(), 2);
                                    code.invokeinterface(mapDesc, "put",
                                        MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object, ConstantDescs.CD_Object));
                                    code.pop();
                                }

                                code.aload(1);
                                code.invokestatic(codecDesc, "encodeJsonObject",
                                    MethodTypeDesc.of(ConstantDescs.CD_String, mapDesc));
                                code.areturn();
                            });
                        });
                    }
                });
                
                var outputPath = moduleDir.resolve(enumDecl.name() + "$" + variant.name() + ".class");
                Files.write(outputPath, classFile);
                outputs.add(outputPath);
            }
            
            return outputs;
        } catch (Exception e) {
            throw new CodeGenException("Failed to generate enum variants: " + e.getMessage(), e);
        }
    }
    
    private String getTypeName(TypeExpr type) {
        TopLevelDecl directTarget = typedProgram.resolveTypeTarget(type);
        if (directTarget instanceof RecordDecl || directTarget instanceof DataDecl
            || directTarget instanceof EnumDecl || directTarget instanceof ProtocolDecl) {
            return qualifiedDeclName(directTarget);
        }
        TypeExpr resolved = typeNormalizer.resolve(type);
        TopLevelDecl resolvedTarget = typedProgram.resolveTypeTarget(resolved);
        if (resolvedTarget instanceof RecordDecl || resolvedTarget instanceof DataDecl
            || resolvedTarget instanceof EnumDecl || resolvedTarget instanceof ProtocolDecl) {
            return qualifiedDeclName(resolvedTarget);
        }
        return switch (resolved) {
            case SimpleTypeExpr simple -> {
                if ("ValidationError".equals(simple.name())) {
                    if (isLegacyUntypedMode()) {
                        TopLevelDecl shadowed = findUserTypeInCurrentScope("ValidationError");
                        if (shadowed != null) {
                            yield qualifiedDeclName(shadowed);
                        }
                    }
                    yield BUILTIN_VALIDATION_ERROR_TYPE;
                }
                ProtocolDecl p = findProtocol(simple.name());
                if (p != null) {
                    yield qualifiedDeclName(p);
                }
                yield simple.name();
            }
            case GenericTypeExpr generic -> {
                ProtocolDecl p = findProtocol(generic.name());
                if (p != null) {
                    yield qualifiedDeclName(p);
                }
                yield generic.name();
            }
            case UnitTypeExpr _ -> "Unit";
            case CapabilityTypeExpr cap -> getTypeName(cap.inner());
            case CaptureSetTypeExpr _ -> "Object";
            case RefinedTypeExpr ref -> getTypeName(ref.baseType());
            case RangeTypeExpr rng -> getTypeName(rng.baseType());
            case FunctionTypeExpr fnType -> switch (fnType.paramTypes().size()) {
                case 0 -> "Supplier";
                case 1 -> "Function";
                case 2 -> "BiFunction";
                default -> "Object";
            };
            case TupleTypeExpr _ -> "Tuple";
        };
    }
    
    private class CodeGenContext {
        final CodeBuilder code;
        final FnDecl fn;
        final ClassDesc ownerClass;
        final Map<String, Integer> locals = new HashMap<>();
        final Map<String, String> localTypes = new HashMap<>();
        final List<Integer> scopeSlots = new ArrayList<>();
        final Map<String, String> taskInnerTypes = new HashMap<>();
        final Map<String, String> resultOkTypes = new HashMap<>();
        final Map<String, String> fnReturnTypes = new HashMap<>();
        final Map<String, String> wrappedInnerTypes = new HashMap<>();
        final Map<String, TypeExpr> localTypeExprs = new HashMap<>();
        int nextSlot;
        boolean hasReturn = false;
        
        CodeGenContext(CodeBuilder code, FnDecl fn, ClassDesc ownerClass) {
            this.code = code;
            this.fn = fn;
            this.ownerClass = ownerClass;
            this.nextSlot = 0;
            
            if (fn != null) {
                for (var param : fn.params()) {
                    locals.put(param.name(), nextSlot);
                    var typeName = getTypeName(param.type());
                    localTypes.put(param.name(), typeName);
                    TypeExpr resolved = typeNormalizer.unwrapToCarrier(param.type());
                    localTypeExprs.put(param.name(), resolved);
                    if (resolved instanceof GenericTypeExpr gen && !gen.typeArgs().isEmpty()) {
                        if (gen.name().equals("Task")) {
                            taskInnerTypes.put(param.name(), getTypeName(gen.typeArgs().get(0)));
                        } else if (gen.name().equals("Result") || gen.name().equals("Option")) {
                            resultOkTypes.put(param.name(), getTypeName(gen.typeArgs().get(0)));
                        } else if (gen.name().equals("Untrusted") || gen.name().equals("Validated")) {
                            wrappedInnerTypes.put(param.name(), getTypeName(gen.typeArgs().get(0)));
                        }
                    } else if (resolved instanceof FunctionTypeExpr fnType) {
                        fnReturnTypes.put(param.name(), getTypeName(fnType.returnType()));
                    }
                    if (typeName.equals("Long") || typeName.equals("Double")) {
                        nextSlot += 2;
                    } else {
                        nextSlot++;
                    }
                }
            }
        }
        
        CodeGenContext withCode(CodeBuilder newCode) {
            var ctx = new CodeGenContext(newCode, fn, ownerClass);
            ctx.locals.putAll(this.locals);
            ctx.localTypes.putAll(this.localTypes);
            ctx.scopeSlots.addAll(this.scopeSlots);
            ctx.taskInnerTypes.putAll(this.taskInnerTypes);
            ctx.resultOkTypes.putAll(this.resultOkTypes);
            ctx.fnReturnTypes.putAll(this.fnReturnTypes);
            ctx.wrappedInnerTypes.putAll(this.wrappedInnerTypes);
            ctx.localTypeExprs.putAll(this.localTypeExprs);
            ctx.nextSlot = this.nextSlot;
            ctx.hasReturn = this.hasReturn;
            return ctx;
        }
        
        int allocateLocal(String name, String typeName) {
            int slot = nextSlot;
            locals.put(name, slot);
            localTypes.put(name, typeName);
            if (typeName.equals("Long") || typeName.equals("Double")) {
                nextSlot += 2;
            } else {
                nextSlot++;
            }
            return slot;
        }
        
        Integer getLocal(String name) {
            return locals.get(name);
        }
        
        String getLocalType(String name) {
            return localTypes.getOrDefault(name, "Object");
        }
    }
}
