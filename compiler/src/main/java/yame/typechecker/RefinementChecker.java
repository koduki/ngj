package yame.typechecker;

import yame.ast.*;
import yame.diagnostic.*;
import yame.typechecker.refinement.EGraph;
import yame.typechecker.refinement.IntervalDomain;
import yame.typechecker.refinement.IntervalDomain.BitWidth;
import yame.typechecker.refinement.IntervalDomain.Interval;

import java.math.BigInteger;
import java.util.*;

/**
 * Phase 2 Refinement & Range Type Checker (REF-01):
 * - TypeAliasDecl expansion with cycle detection (YAME-TYPE-026)
 * - Predicate purity enforcement (YAME-REF-002)
 * - Tier 1 deterministic solving via IntervalDomain + EGraph
 * - Guard narrowing (if/else, early-return, match) and ranger-style while monotonicity
 * - refine::<T>(expr) validation (YAME-REF-003) and constructor/assignment refinement checks (YAME-REF-001)
 */
public final class RefinementChecker {
    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private final Map<String, TypeAliasDecl> typeAliases = new HashMap<>();
    private final Map<String, FnDecl> fnDecls = new HashMap<>();
    private final Map<String, RecordDecl> recordDecls = new HashMap<>();
    private final Map<String, DataDecl> dataDecls = new HashMap<>();
    private final Map<String, EnumDecl> enumDecls = new HashMap<>();
    private final Set<String> secretVars = new HashSet<>();
    private final Set<String> reportedPurityErrors = new HashSet<>();
    private TypedProgram typedProgram = TypedProgram.empty();
    private String activeRefinementModule = "";
    private int obligationCounter = 0;

    public List<Diagnostic> getDiagnostics() {
        return diagnostics;
    }

    public Map<String, TypeAliasDecl> getTypeAliases() {
        return typeAliases;
    }

    public void checkAll(List<CompilationUnit> units) {
        checkAll(units, TypedProgram.fromUnits(units));
    }

    public void checkAll(List<CompilationUnit> units, TypedProgram typedProgram) {
        this.typedProgram = typedProgram != null ? typedProgram : TypedProgram.fromUnits(units);
        typeAliases.clear();
        fnDecls.clear();
        recordDecls.clear();
        dataDecls.clear();
        enumDecls.clear();
        secretVars.clear();
        reportedPurityErrors.clear();
        obligationCounter = 0;

        for (var unit : units) {
            for (var decl : unit.declarations()) {
                switch (decl) {
                    case TypeAliasDecl alias -> typeAliases.put(alias.name(), alias);
                    case FnDecl fn -> fnDecls.put(fn.name(), fn);
                    case RecordDecl rec -> recordDecls.put(rec.name(), rec);
                    case DataDecl data -> dataDecls.put(data.name(), data);
                    case EnumDecl en -> enumDecls.put(en.name(), en);
                    case ProtocolDecl _, SpecFnDecl _, LemmaDecl _ -> {}
                }
            }
        }

        // Check type alias cycles and predicate purity
        for (var alias : typeAliases.values()) {
            expandType(new SimpleTypeExpr(alias.name(), alias.span()), new LinkedHashSet<>(), alias.span());
            checkTypeRefinements(alias.targetType(), Set.of());
        }

        for (var unit : units) {
            for (var decl : unit.declarations()) {
                switch (decl) {
                    case RecordDecl rec -> checkRecordDecl(rec);
                    case DataDecl data -> {
                        for (var f : data.fields()) {
                            checkTypeRefinements(f.type(), Set.of());
                        }
                    }
                    case EnumDecl en -> {
                        for (var v : en.variants()) {
                            for (var f : v.fields()) {
                                checkTypeRefinements(f.type(), Set.of());
                            }
                        }
                    }
                    case FnDecl fn -> checkFnDecl(fn);
                    case TypeAliasDecl _, ProtocolDecl _, SpecFnDecl _, LemmaDecl _ -> {}
                }
            }
        }
    }

    /**
     * Expands type aliases with cycle detection (YAME-TYPE-026).
     */
    public TypeExpr expandType(TypeExpr type, Set<String> visiting, SourceSpan reportSpan) {
        if (type == null) return null;
        return switch (type) {
            case SimpleTypeExpr simple -> {
                TypeAliasDecl alias = typedProgram.resolveTypeTarget(simple) instanceof TypeAliasDecl ta
                    ? ta
                    : typeAliases.get(simple.name());
                if (alias != null) {
                    if (!visiting.add(simple.name())) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-026",
                            "Cyclic type alias detected: " + simple.name(),
                            reportSpan != null ? reportSpan : simple.span()
                        ));
                        yield type;
                    }
                    TypeExpr expanded = expandType(alias.targetType(), visiting, reportSpan);
                    visiting.remove(simple.name());
                    yield expanded;
                }
                yield simple;
            }
            case GenericTypeExpr generic -> {
                TypeAliasDecl alias = typedProgram.resolveTypeTarget(generic) instanceof TypeAliasDecl ta
                    ? ta
                    : typeAliases.get(generic.name());
                if (alias != null) {
                    if (!visiting.add(generic.name())) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-TYPE-026",
                            "Cyclic type alias detected: " + generic.name(),
                            reportSpan != null ? reportSpan : generic.span()
                        ));
                        yield type;
                    }
                    Map<String, TypeExpr> subst = new HashMap<>();
                    for (int i = 0; i < Math.min(alias.typeParams().size(), generic.typeArgs().size()); i++) {
                        subst.put(alias.typeParams().get(i), generic.typeArgs().get(i));
                    }
                    TypeExpr substituted = TypeNormalizer.substituteTypeParams(alias.targetType(), subst);
                    TypeExpr expanded = expandType(substituted, visiting, reportSpan);
                    visiting.remove(generic.name());
                    yield expanded;
                }
                List<TypeExpr> expandedArgs = new ArrayList<>();
                for (var arg : generic.typeArgs()) {
                    expandedArgs.add(expandType(arg, visiting, reportSpan));
                }
                yield new GenericTypeExpr(generic.name(), expandedArgs, generic.span());
            }
            case UnitTypeExpr u -> u;
            case CapabilityTypeExpr cap -> new CapabilityTypeExpr(
                cap.mode(), expandType(cap.inner(), visiting, reportSpan), cap.span());
            case CaptureSetTypeExpr cs -> cs;
            case RefinedTypeExpr ref -> new RefinedTypeExpr(
                ref.binderName(), expandType(ref.baseType(), visiting, reportSpan), ref.predicate(), ref.span());
            case RangeTypeExpr range -> new RangeTypeExpr(
                expandType(range.baseType(), visiting, reportSpan),
                range.lowerBound(), range.upperBound(), range.upperInclusive(), range.span());
            case TupleTypeExpr tup -> new TupleTypeExpr(
                tup.elements().stream().map(e -> expandType(e, visiting, reportSpan)).toList(),
                tup.span());
            case FunctionTypeExpr fn -> new FunctionTypeExpr(
                fn.paramTypes().stream().map(p -> expandType(p, visiting, reportSpan)).toList(),
                expandType(fn.returnType(), visiting, reportSpan),
                fn.effects(), fn.captureBounds(), fn.span());
        };
    }

    private void checkRecordDecl(RecordDecl rec) {
        Set<String> mutVars = Set.of();
        for (var param : rec.params()) {
            checkTypeRefinements(param.type(), mutVars);
        }
    }

    private void checkFnDecl(FnDecl fn) {
        String prevModule = activeRefinementModule;
        activeRefinementModule = typedProgram.moduleOf(fn);
        try {
            RefinementEnv env = new RefinementEnv();
            for (var param : fn.params()) {
                checkTypeRefinements(param.type(), env.mutableVars);
                TypeExpr expanded = typedProgram.resolveAlias(param.type());
                recordSecretIfApplicable(param.name(), expanded);
                env.bind(param.name(), expanded, intervalForType(expanded, env), false);
                if (unwrapCapability(expanded) instanceof TupleTypeExpr tt) {
                    env.setTupleElements(param.name(), tupleElementsFromType(tt, env));
                }
            }
            checkTypeRefinements(fn.returnType(), env.mutableVars);
            TypeExpr retExpanded = typedProgram.resolveAlias(fn.returnType());
            if (fn.body() != null) {
                checkBlock(fn.body(), env, retExpanded);
            }
        } finally {
            activeRefinementModule = prevModule;
        }
    }

    private void checkTypeRefinements(TypeExpr type, Set<String> mutableVars) {
        if (type == null) return;
        TypeExpr resolved = typedProgram.resolveAlias(type);
        checkResolvedTypeRefinements(resolved, mutableVars);
    }

    private void checkResolvedTypeRefinements(TypeExpr type, Set<String> mutableVars) {
        if (type == null) return;
        switch (type) {
            case RefinedTypeExpr ref -> {
                checkResolvedTypeRefinements(ref.baseType(), mutableVars);
                if (ref.predicate() != null) {
                    checkPredicatePurity(ref.predicate(), mutableVars, ref.span());
                }
            }
            case RangeTypeExpr range -> {
                checkResolvedTypeRefinements(range.baseType(), mutableVars);
                String baseName = baseTypeName(range.baseType());
                if (!baseName.equals("Int") && !baseName.equals("Long")) {
                    reportPurityError(
                        "Range refinement base type must be Int or Long, got: " + baseName,
                        range.span()
                    );
                }
                if (range.lowerBound() != null) {
                    checkPredicatePurity(range.lowerBound(), mutableVars, range.span());
                }
                if (range.upperBound() != null) {
                    checkPredicatePurity(range.upperBound(), mutableVars, range.span());
                }
            }
            case GenericTypeExpr gen -> {
                for (var arg : gen.typeArgs()) {
                    checkResolvedTypeRefinements(arg, mutableVars);
                }
            }
            case TupleTypeExpr tup -> {
                for (var elem : tup.elements()) {
                    checkResolvedTypeRefinements(elem, mutableVars);
                }
            }
            case FunctionTypeExpr fn -> {
                for (var p : fn.paramTypes()) {
                    checkResolvedTypeRefinements(p, mutableVars);
                }
                checkResolvedTypeRefinements(fn.returnType(), mutableVars);
            }
            case CapabilityTypeExpr cap -> checkResolvedTypeRefinements(cap.inner(), mutableVars);
            case SimpleTypeExpr _, UnitTypeExpr _, CaptureSetTypeExpr _ -> {}
        }
    }

    private void reportPurityError(String message, SourceSpan span) {
        String key = message + "@"
            + (span != null ? span.file() + ":" + span.startByte() + ":" + span.endByte() : "null");
        if (reportedPurityErrors.add(key)) {
            diagnostics.add(Diagnostic.error("YAME-REF-002", message, span));
        }
    }

    private static String extractQualifiedPath(Expr expr) {
        if (expr instanceof IdentExpr id) return id.name();
        if (expr instanceof FieldAccessExpr fa) {
            String base = extractQualifiedPath(fa.object());
            return base != null ? base + "." + fa.fieldName() : null;
        }
        return null;
    }

    private void checkPredicatePurity(Expr expr, Set<String> mutableVars, SourceSpan contextSpan) {
        if (expr == null) return;
        switch (expr) {
            case IdentExpr id -> {
                if (mutableVars.contains(id.name())) {
                    reportPurityError(
                        "Refinement predicate cannot reference mutable 'var' '" + id.name() + "'",
                        id.span() != null ? id.span() : contextSpan
                    );
                }
            }
            case BinaryExpr bin -> {
                checkPredicatePurity(bin.left(), mutableVars, contextSpan);
                checkPredicatePurity(bin.right(), mutableVars, contextSpan);
            }
            case UnaryExpr un -> checkPredicatePurity(un.operand(), mutableVars, contextSpan);
            case ParenExpr par -> checkPredicatePurity(par.inner(), mutableVars, contextSpan);
            case CallExpr call -> {
                FnDecl resolvedCall = typedProgram.resolveCallTarget(call);
                if (resolvedCall == null && call.callee() instanceof IdentExpr id) {
                    if (activeRefinementModule != null && !activeRefinementModule.isEmpty()) {
                        resolvedCall = typedProgram.qualifiedFnDecls().get(activeRefinementModule + "." + id.name());
                    }
                    if (resolvedCall == null) {
                        resolvedCall = fnDecls.get(id.name());
                    }
                } else if (resolvedCall == null && call.callee() instanceof FieldAccessExpr fa) {
                    String qPath = extractQualifiedPath(fa);
                    if (qPath != null) {
                        resolvedCall = typedProgram.qualifiedFnDecls().get(qPath);
                    }
                }
                if (resolvedCall != null) {
                    if (!resolvedCall.effects().isEmpty() || !resolvedCall.captureBounds().isEmpty()) {
                        reportPurityError(
                            "Refinement predicate cannot call effectful or capturing function '" + resolvedCall.name() + "'",
                            call.span() != null ? call.span() : contextSpan
                        );
                    }
                } else if (call.callee() instanceof FieldAccessExpr fa) {
                    checkPredicatePurity(fa.object(), mutableVars, contextSpan);
                }
                for (var arg : call.args()) {
                    checkPredicatePurity(arg, mutableVars, contextSpan);
                }
            }
            case FieldAccessExpr fa -> checkPredicatePurity(fa.object(), mutableVars, contextSpan);
            case ScopeExpr _, ForkExpr _, ConsumeExpr _ -> reportPurityError(
                "Refinement predicate must be pure and cannot use scope/fork/consume",
                expr.span() != null ? expr.span() : contextSpan
            );
            case BlockExpr block -> {
                for (var st : block.statements()) {
                    if (st instanceof VarStmt || st instanceof AssignStmt) {
                        reportPurityError(
                            "Refinement predicate cannot contain mutable 'var' or assignments",
                            st.span()
                        );
                    }
                }
                if (block.tailExpr() != null) {
                    checkPredicatePurity(block.tailExpr(), mutableVars, contextSpan);
                }
            }
            case IfExpr ifExpr -> {
                checkPredicatePurity(ifExpr.condition(), mutableVars, contextSpan);
                checkPredicatePurity(ifExpr.thenBranch(), mutableVars, contextSpan);
                if (ifExpr.elseBranch() != null) {
                    checkPredicatePurity(ifExpr.elseBranch(), mutableVars, contextSpan);
                }
            }
            case MatchExpr matchExpr -> {
                checkPredicatePurity(matchExpr.scrutinee(), mutableVars, contextSpan);
                for (var arm : matchExpr.arms()) {
                    Set<String> armMutable = new LinkedHashSet<>(mutableVars);
                    Set<String> patLocals = new LinkedHashSet<>();
                    collectPatternLocals(arm.pattern(), patLocals);
                    armMutable.removeAll(patLocals);
                    checkPredicatePurity(arm.body(), armMutable, contextSpan);
                }
            }
            case TupleExpr tup -> {
                for (var elem : tup.elements()) {
                    checkPredicatePurity(elem, mutableVars, contextSpan);
                }
            }
            case ConstructorExpr ctor -> {
                for (var f : ctor.fields()) {
                    checkPredicatePurity(f.value(), mutableVars, contextSpan);
                }
            }
            case PropagateExpr prop -> checkPredicatePurity(prop.inner(), mutableVars, contextSpan);
            case WhileExpr w -> {
                checkPredicatePurity(w.condition(), mutableVars, contextSpan);
                checkPredicatePurity(w.body(), mutableVars, contextSpan);
            }
            case ForExpr f -> {
                checkPredicatePurity(f.iterable(), mutableVars, contextSpan);
                Set<String> innerMutable = new LinkedHashSet<>(mutableVars);
                innerMutable.remove(f.varName());
                checkPredicatePurity(f.body(), innerMutable, contextSpan);
            }
            case LambdaExpr l -> {
                Set<String> innerMutable = new LinkedHashSet<>(mutableVars);
                for (var p : l.params()) innerMutable.remove(p.name());
                checkPredicatePurity(l.body(), innerMutable, contextSpan);
            }
            case LiteralExpr _, HoleExpr _ -> {}
        }
    }

    private EvalValue checkBlock(BlockExpr block, RefinementEnv env, TypeExpr expectedReturnType) {
        if (block == null) return EvalValue.TOP;
        Map<String, SavedBinding> preShadow = new LinkedHashMap<>();
        Set<String> declaredInBlock = new LinkedHashSet<>();
        for (var stmt : block.statements()) {
            checkStmt(stmt, env, expectedReturnType, declaredInBlock, preShadow);
        }
        EvalValue result = EvalValue.TOP;
        if (block.tailExpr() != null) {
            result = checkExpr(block.tailExpr(), env, expectedReturnType);
        }
        for (String name : declaredInBlock) {
            SavedBinding saved = preShadow.get(name);
            if (saved != null) {
                env.restoreBinding(name, saved);
            } else {
                env.removeLocalBinding(name);
            }
        }
        return result;
    }

    private void checkStmt(
        Statement stmt,
        RefinementEnv env,
        TypeExpr expectedReturnType,
        Set<String> declaredInBlock,
        Map<String, SavedBinding> preShadow
    ) {
        switch (stmt) {
            case ValStmt val -> bindLocalValue(val.name(), val.explicitType(), val.initializer(), false, val.span(),
                env, declaredInBlock, preShadow);
            case LetStmt let -> bindLocalValue(let.name(), let.explicitType(), let.initializer(), false, let.span(),
                env, declaredInBlock, preShadow);
            case VarStmt varStmt -> bindLocalValue(varStmt.name(), varStmt.explicitType(), varStmt.initializer(), true,
                varStmt.span(), env, declaredInBlock, preShadow);
            case AssignStmt assign -> {
                EvalValue rhsVal = checkExpr(assign.value(), env);
                TypeExpr targetType = env.types.get(assign.name());
                if (targetType != null) {
                    verifyRefinementAssignment(targetType, assign.value(), rhsVal, env, assign.span());
                }
                Interval valInterval = rhsVal.interval();
                if (targetType != null) {
                    valInterval = valInterval.meet(intervalForType(targetType, env));
                }
                List<TupleElementInfo> valElems = resolveBoundTupleElements(rhsVal, targetType, env);
                env.intervals.put(assign.name(), valInterval);
                env.diff.assignInterval(assign.name(), valInterval);
                env.invalidateEClass(assign.name());
                env.setTupleElements(assign.name(), valElems);
            }
            case ReturnStmt ret -> {
                if (ret.value() != null) {
                    EvalValue retVal = checkExpr(ret.value(), env);
                    if (expectedReturnType != null) {
                        verifyRefinementAssignment(expectedReturnType, ret.value(), retVal, env, ret.span());
                    }
                }
            }
            case ExprStmt es -> checkExpr(es.expr(), env, expectedReturnType);
            case TupleDestructureStmt td -> {
                int count = td.names().size();
                TypeExpr[] targets = new TypeExpr[count];
                for (int i = 0; i < count; i++) {
                    TypeExpr rawTarget = i < td.explicitTypes().size() ? td.explicitTypes().get(i) : null;
                    if (rawTarget != null) {
                        targets[i] = typedProgram.resolveAlias(rawTarget);
                        checkTypeRefinements(targets[i], env.mutableVars);
                    }
                }
                TupleElementInfo[] resolvedInfos = new TupleElementInfo[count];
                Integer[] elemEClasses = new Integer[count];
                String[] elemIdentSources = new String[count];

                Expr unwrappedInit = td.initializer();
                while (unwrappedInit instanceof ParenExpr p) {
                    unwrappedInit = p.inner();
                }
                if (unwrappedInit instanceof TupleExpr te) {
                    for (int i = 0; i < te.elements().size(); i++) {
                        Expr elem = te.elements().get(i);
                        EvalValue ev = checkExpr(elem, env);
                        if (i < count) {
                            if (targets[i] != null) {
                                verifyRefinementAssignment(
                                    targets[i],
                                    elem,
                                    ev,
                                    env,
                                    elem.span() != null ? elem.span() : td.span()
                                );
                            }
                            resolvedInfos[i] = ev.toElementInfo();
                            elemEClasses[i] = ev.eclass();
                            Expr uElem = elem;
                            while (uElem instanceof ParenExpr p) {
                                uElem = p.inner();
                            }
                            if (uElem instanceof IdentExpr id) {
                                elemIdentSources[i] = id.name();
                            }
                        }
                    }
                    for (int i = te.elements().size(); i < count; i++) {
                        if (targets[i] != null) {
                            verifyRefinementAgainstInfo(
                                targets[i], null, td.initializer() + "." + i, env, td.span());
                        }
                    }
                } else {
                    EvalValue initVal = checkExpr(td.initializer(), env);
                    List<TupleElementInfo> elems = initVal.tupleElements();
                    for (int i = 0; i < count; i++) {
                        TupleElementInfo info = (elems != null && i < elems.size()) ? elems.get(i) : null;
                        if (targets[i] != null) {
                            verifyRefinementAgainstInfo(
                                targets[i], info, td.initializer() + "." + i, env, td.span());
                        }
                        resolvedInfos[i] = info;
                    }
                }

                Set<String> boundNames = new HashSet<>(td.names());
                for (int i = 0; i < count; i++) {
                    String name = td.names().get(i);
                    TypeExpr target = targets[i];
                    TupleElementInfo info = resolvedInfos[i];
                    TypeExpr boundType = target != null ? target : (info != null ? info.type() : null);
                    Interval boundInterval = (info != null && info.interval() != null)
                        ? info.interval()
                        : Interval.top();
                    if (target != null) {
                        boundInterval = boundInterval.meet(intervalForType(target, env));
                    }
                    List<TupleElementInfo> nested = info != null ? info.nestedElements() : null;
                    if (typedProgram.normalizer().unwrapToCarrier(target) instanceof TupleTypeExpr tt) {
                        List<TupleElementInfo> targetElems = tupleElementsFromType(tt, env);
                        nested = nested != null ? meetTupleElements(nested, targetElems) : targetElems;
                    }
                    recordSecretIfApplicable(name, boundType);
                    saveBeforeShadow(name, env, declaredInBlock, preShadow);
                    env.bind(name, boundType, boundInterval, false);
                    env.setTupleElements(name, nested);
                    if (elemEClasses[i] != null) {
                        Integer lhs = env.varClasses.get(name);
                        if (lhs != null) {
                            env.egraph.union(lhs, elemEClasses[i]);
                        }
                    }
                    if (elemIdentSources[i] != null && !boundNames.contains(elemIdentSources[i])) {
                        env.diff.addDifferenceBound(name, elemIdentSources[i], BigInteger.ZERO);
                        env.diff.addDifferenceBound(elemIdentSources[i], name, BigInteger.ZERO);
                    }
                }
            }
            case InvariantStmt inv -> checkExpr(inv.condition(), env);
            case ProofStmt proof -> checkBlock(proof.body(), env.copy(), null);
            case AssumeStmt assume -> {
                checkExpr(assume.condition(), env);
                env.narrow(assume.condition(), true);
            }
        }
    }

    private void bindLocalValue(
        String name,
        TypeExpr explicitType,
        Expr initializer,
        boolean isMutable,
        SourceSpan span,
        RefinementEnv env,
        Set<String> declaredInBlock,
        Map<String, SavedBinding> preShadow
    ) {
        EvalValue initVal = checkExpr(initializer, env);
        TypeExpr target = explicitType != null
            ? typedProgram.resolveAlias(explicitType)
            : null;
        if (target != null) {
            checkTypeRefinements(target, env.mutableVars);
            verifyRefinementAssignment(target, initializer, initVal, env, span);
        }
        Interval initInterval = initVal.interval();
        if (target != null) {
            initInterval = initInterval.meet(intervalForType(target, env));
        }
        TypeExpr inferredType = initVal.type() != null ? initVal.type() : typedProgram.typeOf(initializer);
        if (isMutable && target == null) {
            inferredType = stripTopLevelRefinement(inferredType);
        }
        TypeExpr boundType = target != null ? target : inferredType;
        List<TupleElementInfo> initElems = resolveBoundTupleElements(initVal, boundType, env);
        recordSecretIfApplicable(name, boundType);
        saveBeforeShadow(name, env, declaredInBlock, preShadow);
        env.bind(name, boundType, initInterval, isMutable);
        env.setTupleElements(name, initElems);
        if (!isMutable) {
            if (initVal.eclass() != null) {
                Integer lhs = env.varClasses.get(name);
                if (lhs != null) {
                    env.egraph.union(lhs, initVal.eclass());
                }
            }
            Expr unwrapped = unwrapParen(initializer);
            if (unwrapped instanceof IdentExpr rhsId && !rhsId.name().equals(name)) {
                env.diff.addDifferenceBound(name, rhsId.name(), BigInteger.ZERO);
                env.diff.addDifferenceBound(rhsId.name(), name, BigInteger.ZERO);
            }
        }
    }

    private void saveBeforeShadow(
        String name,
        RefinementEnv env,
        Set<String> declaredInBlock,
        Map<String, SavedBinding> preShadow
    ) {
        if (declaredInBlock.add(name) && env.hasBinding(name)) {
            preShadow.put(name, env.snapshotBinding(name));
        }
    }

    private EvalValue checkExpr(Expr expr, RefinementEnv env) {
        return checkExpr(expr, env, null);
    }

    private EvalValue checkExpr(Expr expr, RefinementEnv env, TypeExpr expectedReturnType) {
        if (expr == null) return EvalValue.TOP;
        return switch (expr) {
            case LiteralExpr lit -> {
                Interval iv = (lit.kind() == LiteralExpr.LiteralKind.INT || lit.kind() == LiteralExpr.LiteralKind.LONG)
                    ? Interval.singleton(((Number) lit.value()).longValue())
                    : Interval.top();
                TypeExpr ty = switch (lit.kind()) {
                    case INT -> new SimpleTypeExpr("Int", lit.span());
                    case LONG -> new SimpleTypeExpr("Long", lit.span());
                    case FLOAT -> new SimpleTypeExpr("Float", lit.span());
                    case DOUBLE -> new SimpleTypeExpr("Double", lit.span());
                    case BOOL -> new SimpleTypeExpr("Bool", lit.span());
                    case STRING -> new SimpleTypeExpr("String", lit.span());
                    case UNIT -> new UnitTypeExpr(lit.span());
                };
                yield new EvalValue(iv, ty, null, env.toEClass(lit));
            }
            case IdentExpr id -> {
                Interval iv = env.intervals.getOrDefault(id.name(), Interval.top());
                TypeExpr ty = env.types.get(id.name());
                List<TupleElementInfo> tup = env.tupleElements.get(id.name());
                if (tup == null && ty != null) {
                    TypeExpr exp = unwrapCapability(ty);
                    if (exp instanceof TupleTypeExpr tt) {
                        tup = tupleElementsFromType(tt, env);
                    }
                }
                yield new EvalValue(iv, ty, tup, env.toEClass(id));
            }
            case IfExpr ifExpr -> {
                checkExpr(ifExpr.condition(), env);
                RefinementEnv thenEnv = env.copy();
                thenEnv.narrow(ifExpr.condition(), true);
                EvalValue thenVal = checkBlock(ifExpr.thenBranch(), thenEnv, expectedReturnType);

                RefinementEnv elseEnv = env.copy();
                elseEnv.narrow(ifExpr.condition(), false);
                if (ifExpr.elseBranch() != null) {
                    EvalValue elseVal = ifExpr.elseBranch() instanceof BlockExpr eb
                        ? checkBlock(eb, elseEnv, expectedReturnType)
                        : checkExpr(ifExpr.elseBranch(), elseEnv, expectedReturnType);
                    boolean thenReturns = blockAlwaysReturns(ifExpr.thenBranch());
                    boolean elseReturns = exprAlwaysReturns(ifExpr.elseBranch());
                    if (thenReturns && !elseReturns) {
                        env.copyFrom(elseEnv);
                        yield elseVal;
                    } else if (!thenReturns && elseReturns) {
                        env.copyFrom(thenEnv);
                        yield thenVal;
                    } else if (!thenReturns && !elseReturns) {
                        env.joinFrom(thenEnv, elseEnv);
                        yield joinEvalValues(thenVal, elseVal);
                    }
                    yield EvalValue.EMPTY;
                } else if (blockAlwaysReturns(ifExpr.thenBranch())) {
                    env.copyFrom(elseEnv);
                    yield EvalValue.TOP;
                } else {
                    env.joinFrom(thenEnv, elseEnv);
                    yield EvalValue.TOP;
                }
            }
            case MatchExpr matchExpr -> {
                EvalValue scrutineeVal = checkExpr(matchExpr.scrutinee(), env);
                Expr unwrappedScrutinee = unwrapParen(matchExpr.scrutinee());
                String scrutineeVar = unwrappedScrutinee instanceof IdentExpr id ? id.name() : null;
                TypeExpr scrutineeType = resolveMatchScrutineeType(matchExpr.scrutinee(), scrutineeVal, env);
                List<RefinementEnv> continuingArms = new ArrayList<>();
                List<EvalValue> continuingVals = new ArrayList<>();
                for (var arm : matchExpr.arms()) {
                    RefinementEnv armEnv = bindMatchArm(arm.pattern(), scrutineeVar, scrutineeType, env);
                    EvalValue armVal = arm.body() instanceof BlockExpr eb
                        ? checkBlock(eb, armEnv, expectedReturnType)
                        : checkExpr(arm.body(), armEnv, expectedReturnType);
                    if (!exprAlwaysReturns(arm.body())) {
                        continuingArms.add(armEnv);
                        continuingVals.add(armVal);
                    }
                }
                if (!continuingArms.isEmpty()) {
                    env.joinAll(continuingArms);
                    yield joinAllEvalValues(continuingVals);
                }
                yield EvalValue.EMPTY;
            }
            case WhileExpr whileExpr -> {
                // Ranger-style monotonicity and per-iteration step bound analysis across condition and body
                Map<String, LoopUpdate> updates = analyzeExprLoopUpdates(
                    whileExpr.condition(), new LinkedHashMap<>(), new LinkedHashSet<>());
                mergeSeq(updates, analyzeLoopUpdates(whileExpr.body()));
                Map<String, Interval> preLoop = new LinkedHashMap<>(env.intervals);
                for (var entry : updates.entrySet()) {
                    String varName = entry.getKey();
                    Interval pre = env.intervals.getOrDefault(varName, Interval.top());
                    BitWidth width = bitWidthOf(env.types.get(varName));
                    Interval widthMax = Interval.forWidth(width);
                    Interval widened = switch (entry.getValue().monotonicity()) {
                        case NON_DECREASING -> Interval.closed(pre.lower(), widthMax.upper());
                        case NON_INCREASING -> Interval.closed(widthMax.lower(), pre.upper());
                        case ARBITRARY -> widthMax;
                    };
                    env.intervals.put(varName, widened);
                    env.diff.assignInterval(varName, widened);
                    env.invalidateEClass(varName);
                    env.resetTupleElementsOnWidening(varName);
                }
                checkExpr(whileExpr.condition(), env);
                boolean condMutates = exprContainsMutation(whileExpr.condition());
                RefinementEnv bodyEnv = env.copy();
                if (!condMutates) {
                    bodyEnv.narrow(whileExpr.condition(), true);
                }
                checkBlock(whileExpr.body(), bodyEnv, expectedReturnType);
                RefinementEnv preNarrowEnv = env.copy();
                if (!condMutates) {
                    env.narrow(whileExpr.condition(), false);
                    tightenWhileLoopIndex(whileExpr, updates, preLoop, preNarrowEnv, env);
                }
                yield EvalValue.TOP;
            }
            case CallExpr call -> checkCallRefinement(call, env);
            case ConstructorExpr ctor -> {
                List<Expr> fieldExprs = ctor.fields().stream().map(ConstructorExpr.FieldInit::value).toList();
                checkConstructorRefinements(typedProgram.resolveConstructorTarget(ctor), ctor.typePath(), fieldExprs, env, ctor.span());
                String shortName = ctor.typePath().contains(".")
                    ? ctor.typePath().substring(ctor.typePath().lastIndexOf('.') + 1)
                    : ctor.typePath();
                yield new EvalValue(Interval.top(), new SimpleTypeExpr(shortName, ctor.span()), null, null);
            }
            case BlockExpr b -> checkBlock(b, env, expectedReturnType);
            case ScopeExpr s -> checkBlock(s.body(), env, expectedReturnType);
            case ForkExpr f -> {
                checkBlock(f.body(), env.copy(), null);
                yield EvalValue.TOP;
            }
            case BinaryExpr bin -> {
                if (bin.op() == BinaryExpr.BinaryOp.AND || bin.op() == BinaryExpr.BinaryOp.OR) {
                    checkExpr(bin.left(), env);
                    RefinementEnv rhsEnv = env.copy();
                    rhsEnv.narrow(bin.left(), bin.op() == BinaryExpr.BinaryOp.AND);
                    checkExpr(bin.right(), rhsEnv);
                    env.joinFrom(env.copy(), rhsEnv);
                    yield new EvalValue(Interval.top(), new SimpleTypeExpr("Bool", bin.span()), null, null);
                }
                EvalValue lv = checkExpr(bin.left(), env);
                EvalValue rv = checkExpr(bin.right(), env);
                Interval res = switch (bin.op()) {
                    case ADD -> lv.interval().add(rv.interval());
                    case SUB -> lv.interval().sub(rv.interval());
                    case MUL -> lv.interval().mul(rv.interval());
                    case DIV -> lv.interval().div(rv.interval());
                    case MOD -> lv.interval().rem(rv.interval());
                    default -> Interval.top();
                };
                Integer ec = null;
                if (lv.eclass() != null && rv.eclass() != null) {
                    if (bin.op() == BinaryExpr.BinaryOp.ADD || bin.op() == BinaryExpr.BinaryOp.MUL) {
                        ec = env.egraph.addCommutativeApp(bin.op().name(), lv.eclass(), rv.eclass());
                    } else {
                        ec = env.egraph.addApp(bin.op().name(), lv.eclass(), rv.eclass());
                    }
                }
                TypeExpr resType = switch (bin.op()) {
                    case EQ, NE, LT, LE, GT, GE -> new SimpleTypeExpr("Bool", bin.span());
                    default -> lv.type() != null ? lv.type() : rv.type();
                };
                yield new EvalValue(res, resType, null, ec);
            }
            case UnaryExpr un -> {
                EvalValue op = checkExpr(un.operand(), env);
                if (un.op() == UnaryExpr.UnaryOp.NEG) {
                    yield new EvalValue(op.interval().negate(), op.type(), null, null);
                }
                yield EvalValue.TOP;
            }
            case ParenExpr par -> checkExpr(par.inner(), env, expectedReturnType);
            case PropagateExpr prop -> {
                checkExpr(prop.inner(), env);
                yield EvalValue.TOP;
            }
            case ConsumeExpr c -> checkExpr(c.target(), env);
            case TupleExpr t -> {
                List<TupleElementInfo> elems = new ArrayList<>(t.elements().size());
                for (var e : t.elements()) {
                    EvalValue ev = checkExpr(e, env);
                    elems.add(ev.toElementInfo());
                }
                yield new EvalValue(Interval.top(), null, elems, null);
            }
            case FieldAccessExpr fa -> {
                EvalValue objVal = checkExpr(fa.object(), env);
                yield resolveFieldEvalValue(fa, objVal, env);
            }
            case ForExpr fe -> {
                checkExpr(fe.iterable(), env);
                Map<String, LoopUpdate> forUpdates = analyzeLoopUpdates(fe.body());
                for (String varName : forUpdates.keySet()) {
                    if (env.hasBinding(varName)) {
                        BitWidth width = bitWidthOf(env.types.get(varName));
                        Interval widened = Interval.forWidth(width);
                        env.intervals.put(varName, widened);
                        env.diff.assignInterval(varName, widened);
                        env.invalidateEClass(varName);
                        env.resetTupleElementsOnWidening(varName);
                    }
                }
                RefinementEnv bodyEnv = env.copy();
                bodyEnv.bind(fe.varName(), null, Interval.top(), false);
                checkBlock(fe.body(), bodyEnv, null);
                yield EvalValue.TOP;
            }
            case LambdaExpr le -> {
                checkBlock(le.body(), env.copy(), null);
                yield EvalValue.TOP;
            }
            case HoleExpr _ -> EvalValue.TOP;
        };
    }

    private EvalValue checkCallRefinement(CallExpr call, RefinementEnv env) {
        Expr rawCallee = call.callee();
        while (rawCallee instanceof ParenExpr p) rawCallee = p.inner();
        if (rawCallee instanceof IdentExpr id) {
            String name = id.name();
            if (name.equals("refine")) {
                for (var arg : call.args()) {
                    checkExpr(arg, env);
                }
                if (call.typeArgs().size() != 1 || call.args().size() != 1) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-REF-003",
                        "refine::<T>(expr) requires exactly 1 type argument and 1 value argument",
                        call.span()
                    ));
                    return EvalValue.TOP;
                }
                TypeExpr targetType = typedProgram.resolveAlias(call.typeArgs().get(0));
                String targetBase = baseTypeName(targetType);
                String argBase = inferBaseTypeName(call.args().get(0), env);
                if (argBase != null && !targetBase.equals(argBase) && !targetBase.equals("_")) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-REF-003",
                        "refine::<" + targetType + "> base type mismatch: expected " + targetBase + ", got " + argBase,
                        call.span(),
                        new ExpectedActual(targetBase),
                        new ExpectedActual(argBase)
                    ));
                }
                return EvalValue.TOP;
            }

            if (env.types.containsKey(name)) {
                TypeExpr localType = typedProgram.normalizer().unwrapToCarrier(env.types.get(name));
                if (localType instanceof FunctionTypeExpr fnType) {
                    return checkFunctionTypeCall(fnType, call, env);
                }
            }

            FnDecl resolvedFn = typedProgram.resolveCallTarget(call);
            var fn = resolvedFn != null ? resolvedFn : fnDecls.get(name);
            if (fn != null && call.args().size() == fn.params().size()) {
                Map<String, Expr> paramSubst = new LinkedHashMap<>();
                List<String> synthVars = new ArrayList<>();
                int[] argEClasses = new int[fn.params().size()];
                boolean allEClasses = true;
                for (int i = 0; i < fn.params().size(); i++) {
                    Param p = fn.params().get(i);
                    Expr arg = call.args().get(i);
                    EvalValue argVal = checkExpr(arg, env);
                    TypeExpr paramType = substituteExprParams(
                        typedProgram.resolveAlias(p.type()), paramSubst);
                    String prevModule = activeRefinementModule;
                    activeRefinementModule = typedProgram.moduleOf(fn);
                    try {
                        verifyRefinementAssignment(paramType, arg, argVal, env, arg.span());
                    } finally {
                        activeRefinementModule = prevModule;
                    }
                    paramSubst.put(p.name(), snapshotCallArgForSubst(arg, argVal, env, synthVars));
                    if (argVal.eclass() != null) {
                        argEClasses[i] = argVal.eclass();
                    } else {
                        allEClasses = false;
                    }
                }
                TypeExpr ret = substituteExprParams(
                    typedProgram.resolveAlias(fn.returnType()), paramSubst);
                EvalValue retVal = evalValueForType(ret, env);
                for (String synth : synthVars) {
                    env.removeLocalBinding(synth);
                }
                String fnSym = resolvedFn != null ? typedProgram.qualifiedName(resolvedFn)
                    : (fn != null ? typedProgram.qualifiedName(fn) : name);
                Integer callEc = allEClasses ? env.egraph.addApp(fnSym, argEClasses) : null;
                return new EvalValue(retVal.interval(), retVal.type(), retVal.tupleElements(), callEc);
            }

            TopLevelDecl ctorTarget = typedProgram.resolveCallConstructorTarget(call);
            if (ctorTarget instanceof RecordDecl || ctorTarget instanceof DataDecl
                || recordDecls.containsKey(name) || dataDecls.containsKey(name)) {
                checkConstructorRefinements(ctorTarget, name, call.args(), env, call.span());
                TypeExpr recordedType = typedProgram.typeOf(call);
                TypeExpr ctorType = recordedType != null ? recordedType : (call.typeArgs().isEmpty()
                    ? new SimpleTypeExpr(name, call.span())
                    : new GenericTypeExpr(name, call.typeArgs(), call.span()));
                return new EvalValue(Interval.top(), ctorType, null, null);
            }
        } else {
            FnDecl resolvedFn = typedProgram.resolveCallTarget(call);
            if (resolvedFn != null && call.args().size() == resolvedFn.params().size()) {
                Map<String, Expr> paramSubst = new LinkedHashMap<>();
                List<String> synthVars = new ArrayList<>();
                int[] argEClasses = new int[resolvedFn.params().size()];
                boolean allEClasses = true;
                for (int i = 0; i < resolvedFn.params().size(); i++) {
                    Param p = resolvedFn.params().get(i);
                    Expr arg = call.args().get(i);
                    EvalValue argVal = checkExpr(arg, env);
                    TypeExpr paramType = substituteExprParams(
                        typedProgram.resolveAlias(p.type()), paramSubst);
                    String prevModule = activeRefinementModule;
                    activeRefinementModule = typedProgram.moduleOf(resolvedFn);
                    try {
                        verifyRefinementAssignment(paramType, arg, argVal, env, arg.span());
                    } finally {
                        activeRefinementModule = prevModule;
                    }
                    paramSubst.put(p.name(), snapshotCallArgForSubst(arg, argVal, env, synthVars));
                    if (argVal.eclass() != null) {
                        argEClasses[i] = argVal.eclass();
                    } else {
                        allEClasses = false;
                    }
                }
                TypeExpr ret = substituteExprParams(
                    typedProgram.resolveAlias(resolvedFn.returnType()), paramSubst);
                EvalValue retVal = evalValueForType(ret, env);
                for (String synth : synthVars) {
                    env.removeLocalBinding(synth);
                }
                Integer callEc = allEClasses ? env.egraph.addApp(typedProgram.qualifiedName(resolvedFn), argEClasses) : null;
                return new EvalValue(retVal.interval(), retVal.type(), retVal.tupleElements(), callEc);
            }
            TopLevelDecl ctorTarget = typedProgram.resolveCallConstructorTarget(call);
            if (ctorTarget instanceof RecordDecl || ctorTarget instanceof DataDecl) {
                String ctorName = ctorTarget instanceof RecordDecl r ? r.name() : ((DataDecl) ctorTarget).name();
                checkConstructorRefinements(ctorTarget, ctorName, call.args(), env, call.span());
                TypeExpr recordedType = typedProgram.typeOf(call);
                TypeExpr ctorType = recordedType != null ? recordedType : new SimpleTypeExpr(ctorName, call.span());
                return new EvalValue(Interval.top(), ctorType, null, null);
            }
            if (rawCallee instanceof FieldAccessExpr fa) {
                EvalValue objVal = checkExpr(fa.object(), env);
                EvalValue fieldVal = resolveFieldEvalValue(fa, objVal, env);
                TypeExpr calleeRawType = fieldVal.type() != null
                    ? fieldVal.type()
                    : inferTypeExprForRefinement(fa, env);
                TypeExpr calleeType = calleeRawType != null
                    ? typedProgram.normalizer().unwrapToCarrier(calleeRawType)
                    : null;
                if (calleeType instanceof FunctionTypeExpr fnType) {
                    return checkFunctionTypeCall(fnType, call, env);
                }
                for (var arg : call.args()) {
                    checkExpr(arg, env);
                }
                if (fa.fieldName().equals("len")) {
                    return new EvalValue(Interval.atLeast(0L), new SimpleTypeExpr("Long", call.span()), null, null);
                }
                return EvalValue.TOP;
            }
        }
        EvalValue calleeVal = checkExpr(call.callee(), env);
        TypeExpr calleeRawType = calleeVal.type() != null
            ? calleeVal.type()
            : inferTypeExprForRefinement(call.callee(), env);
        TypeExpr calleeType = calleeRawType != null
            ? typedProgram.normalizer().unwrapToCarrier(calleeRawType)
            : null;
        if (calleeType instanceof FunctionTypeExpr fnType) {
            return checkFunctionTypeCall(fnType, call, env);
        }
        for (var arg : call.args()) {
            checkExpr(arg, env);
        }
        return EvalValue.TOP;
    }

    private EvalValue checkFunctionTypeCall(FunctionTypeExpr fnType, CallExpr call, RefinementEnv env) {
        for (int i = 0; i < call.args().size(); i++) {
            Expr arg = call.args().get(i);
            EvalValue argVal = checkExpr(arg, env);
            if (i < fnType.paramTypes().size()) {
                TypeExpr paramType = typedProgram.resolveAlias(fnType.paramTypes().get(i));
                verifyRefinementAssignment(paramType, arg, argVal, env, arg.span());
            }
        }
        TypeExpr ret = typedProgram.resolveAlias(fnType.returnType());
        return evalValueForType(ret, env);
    }

    private Expr snapshotCallArgForSubst(Expr arg, EvalValue argVal, RefinementEnv env, List<String> synthVars) {
        Expr unwrapped = unwrapParen(arg);
        if (unwrapped instanceof IdentExpr id && !env.mutableVars.contains(id.name())) {
            return unwrapped;
        }
        String synth = "$arg" + (++egraphVersionCounter);
        synthVars.add(synth);
        env.bind(synth, argVal.type(), argVal.interval(), false);
        if (argVal.eclass() != null) {
            Integer sc = env.varClasses.get(synth);
            if (sc != null) {
                env.egraph.union(sc, argVal.eclass());
            }
        }
        if (unwrapped instanceof IdentExpr id) {
            env.diff.addDifferenceBound(synth, id.name(), BigInteger.ZERO);
            env.diff.addDifferenceBound(id.name(), synth, BigInteger.ZERO);
        }
        return new IdentExpr(synth, arg.span());
    }

    private void checkConstructorRefinements(TopLevelDecl targetDecl, String typeName, List<Expr> args, RefinementEnv env, SourceSpan span) {
        RecordDecl rec = targetDecl instanceof RecordDecl r ? r : recordDecls.get(typeName);
        if (rec != null && args.size() == rec.params().size()) {
            Map<String, Expr> paramSubst = new LinkedHashMap<>();
            List<String> synthVars = new ArrayList<>();
            for (int i = 0; i < rec.params().size(); i++) {
                Param p = rec.params().get(i);
                Expr arg = args.get(i);
                EvalValue argVal = checkExpr(arg, env);
                TypeExpr paramType = substituteExprParams(
                    typedProgram.resolveAlias(p.type()), paramSubst);
                verifyRefinementAssignment(paramType, arg, argVal, env, arg.span() != null ? arg.span() : span);
                paramSubst.put(p.name(), snapshotCallArgForSubst(arg, argVal, env, synthVars));
            }
            for (String synth : synthVars) {
                env.removeLocalBinding(synth);
            }
            return;
        }
        DataDecl data = targetDecl instanceof DataDecl d ? d : dataDecls.get(typeName);
        if (data != null && args.size() == data.fields().size()) {
            for (int i = 0; i < data.fields().size(); i++) {
                var f = data.fields().get(i);
                Expr arg = args.get(i);
                EvalValue argVal = checkExpr(arg, env);
                TypeExpr fType = typedProgram.resolveAlias(f.type());
                verifyRefinementAssignment(fType, arg, argVal, env, arg.span() != null ? arg.span() : span);
            }
            return;
        }
        for (var arg : args) {
            checkExpr(arg, env);
        }
    }

    private void verifyRefinementAssignment(
        TypeExpr targetType,
        Expr valueExpr,
        EvalValue evalVal,
        RefinementEnv env,
        SourceSpan span
    ) {
        if (targetType == null || valueExpr == null || valueExpr instanceof HoleExpr) {
            return;
        }
        EvalValue actualVal = evalVal != null ? evalVal : EvalValue.TOP;
        TypeExpr expanded = unwrapCapability(targetType);
        if (expanded instanceof RangeTypeExpr range) {
            Interval actual = actualVal.interval() != null ? actualVal.interval() : Interval.top();
            Interval expectedOuter = intervalForRange(range, env);
            if (!expectedOuter.isEmpty() && !actual.isEmpty() && !actual.isSubsetOf(expectedOuter)) {
                emitRefinementFailure(expanded, valueExpr, actual, expectedOuter, env, span);
                return;
            }
            if (!expectedOuter.isEmpty() && actual.isUnbounded()) {
                emitRefinementFailure(expanded, valueExpr, actual, expectedOuter, env, span);
                return;
            }
            if (range.lowerBound() != null && !isLowerBoundProved(valueExpr, actualVal.eclass(), range.lowerBound(), env)) {
                Interval loI = evalInterval(range.lowerBound(), env);
                BigInteger guaranteedLo = loI.upper();
                if (guaranteedLo == null || actual.lower() == null || actual.lower().compareTo(guaranteedLo) < 0) {
                    emitRefinementFailure(expanded, valueExpr, actual, strictIntervalForRange(range, env), env, span);
                    return;
                }
            }
            if (range.upperBound() != null
                && !isUpperBoundProved(valueExpr, actualVal.eclass(), range.upperBound(), range.upperInclusive(), env)) {
                Interval hiI = evalInterval(range.upperBound(), env);
                BigInteger guaranteedHi = hiI.lower();
                if (guaranteedHi != null && !range.upperInclusive()) {
                    guaranteedHi = guaranteedHi.subtract(BigInteger.ONE);
                }
                if (guaranteedHi == null || actual.upper() == null || actual.upper().compareTo(guaranteedHi) > 0) {
                    emitRefinementFailure(expanded, valueExpr, actual, strictIntervalForRange(range, env), env, span);
                    return;
                }
            }
        } else if (expanded instanceof RefinedTypeExpr ref) {
            Interval actual = actualVal.interval() != null ? actualVal.interval() : Interval.top();
            Interval expected = intervalForRefined(ref, env);
            if (!expected.isEmpty() && (actual.isUnbounded() || !actual.isSubsetOf(expected))) {
                emitRefinementFailure(expanded, valueExpr, actual, expected, env, span);
                return;
            }
            if (ref.predicate() != null && !isIntervalRepresentable(ref.binderName(), ref.predicate())) {
                if (hasMatchingRefinedType(actualVal.type(), ref, span) || hasMatchingRefinedType(valueExpr, ref, env)) {
                    return;
                }
                Boolean holds = null;
                if (actual.isSingleton()) {
                    LiteralExpr.LiteralKind kind = bitWidthOf(ref.baseType()) == BitWidth.LONG64
                        ? LiteralExpr.LiteralKind.LONG
                        : LiteralExpr.LiteralKind.INT;
                    Object val = kind == LiteralExpr.LiteralKind.LONG
                        ? actual.lower().longValue()
                        : actual.lower().intValue();
                    LiteralExpr lit = new LiteralExpr(kind, val, span);
                    holds = evalPredicateHolds(ref.binderName(), lit, ref.predicate(), env);
                } else if (!exprContainsMutation(valueExpr)) {
                    holds = evalPredicateHolds(ref.binderName(), valueExpr, ref.predicate(), env);
                }
                if (!Boolean.TRUE.equals(holds)) {
                    emitRefinementFailure(expanded, valueExpr, actual, expected, env, span);
                }
            }
        } else if (expanded instanceof TupleTypeExpr targetTuple) {
            List<TupleElementInfo> actualElems = actualVal.tupleElements();
            for (int i = 0; i < targetTuple.elements().size(); i++) {
                TupleElementInfo child = (actualElems != null && i < actualElems.size())
                    ? actualElems.get(i)
                    : null;
                verifyRefinementAgainstInfo(
                    targetTuple.elements().get(i), child, valueExpr + "." + i, env, span);
            }
        }
    }

    private void verifyRefinementAgainstInfo(
        TypeExpr targetType,
        TupleElementInfo info,
        String snippet,
        RefinementEnv env,
        SourceSpan span
    ) {
        if (targetType == null) {
            return;
        }
        TypeExpr expanded = unwrapCapability(targetType);
        if (expanded instanceof RangeTypeExpr range) {
            Interval actual = (info != null && info.interval() != null) ? info.interval() : Interval.top();
            Interval expectedOuter = intervalForRange(range, env);
            if (!expectedOuter.isEmpty() && !actual.isEmpty() && !actual.isSubsetOf(expectedOuter)) {
                emitRefinementFailureForSnippet(expanded, snippet, null, actual, expectedOuter, env, span);
                return;
            }
            if (!expectedOuter.isEmpty() && actual.isUnbounded()) {
                emitRefinementFailureForSnippet(expanded, snippet, null, actual, expectedOuter, env, span);
                return;
            }
            TypeExpr actualExpandedType = (info != null && info.type() != null)
                ? unwrapCapability(info.type())
                : null;
            RangeTypeExpr actualRange = actualExpandedType instanceof RangeTypeExpr ar ? ar : null;
            if (range.lowerBound() != null) {
                boolean provedByType = actualRange != null
                    && actualRange.lowerBound() != null
                    && exprsEqualInEnv(actualRange.lowerBound(), range.lowerBound(), env);
                if (!provedByType) {
                    Interval loI = evalInterval(range.lowerBound(), env);
                    BigInteger guaranteedLo = loI.upper();
                    if (guaranteedLo == null || actual.lower() == null || actual.lower().compareTo(guaranteedLo) < 0) {
                        emitRefinementFailureForSnippet(
                            expanded, snippet, null, actual, strictIntervalForRange(range, env), env, span);
                        return;
                    }
                }
            }
            if (range.upperBound() != null) {
                boolean provedByType = actualRange != null
                    && actualRange.upperBound() != null
                    && exprsEqualInEnv(actualRange.upperBound(), range.upperBound(), env)
                    && (!actualRange.upperInclusive() || range.upperInclusive());
                if (!provedByType) {
                    Interval hiI = evalInterval(range.upperBound(), env);
                    BigInteger guaranteedHi = hiI.lower();
                    if (guaranteedHi != null && !range.upperInclusive()) {
                        guaranteedHi = guaranteedHi.subtract(BigInteger.ONE);
                    }
                    if (guaranteedHi == null || actual.upper() == null || actual.upper().compareTo(guaranteedHi) > 0) {
                        emitRefinementFailureForSnippet(
                            expanded, snippet, null, actual, strictIntervalForRange(range, env), env, span);
                        return;
                    }
                }
            }
        } else if (expanded instanceof RefinedTypeExpr ref) {
            Interval actual = (info != null && info.interval() != null) ? info.interval() : Interval.top();
            Interval expected = intervalForRefined(ref, env);
            if (!expected.isEmpty() && (actual.isUnbounded() || !actual.isSubsetOf(expected))) {
                emitRefinementFailureForSnippet(expanded, snippet, null, actual, expected, env, span);
                return;
            }
            if (ref.predicate() != null && !isIntervalRepresentable(ref.binderName(), ref.predicate())) {
                if (info != null && hasMatchingRefinedType(info.type(), ref, span)) {
                    return;
                }
                Boolean holds = null;
                if (actual.isSingleton()) {
                    LiteralExpr.LiteralKind kind = bitWidthOf(ref.baseType()) == BitWidth.LONG64
                        ? LiteralExpr.LiteralKind.LONG
                        : LiteralExpr.LiteralKind.INT;
                    Object val = kind == LiteralExpr.LiteralKind.LONG
                        ? actual.lower().longValue()
                        : actual.lower().intValue();
                    LiteralExpr lit = new LiteralExpr(kind, val, span);
                    holds = evalPredicateHolds(ref.binderName(), lit, ref.predicate(), env);
                }
                if (!Boolean.TRUE.equals(holds)) {
                    emitRefinementFailureForSnippet(expanded, snippet, null, actual, expected, env, span);
                }
            }
        } else if (expanded instanceof TupleTypeExpr targetTuple) {
            List<TupleElementInfo> actualElems = info != null ? info.nestedElements() : null;
            if (actualElems == null && info != null && info.type() != null) {
                TypeExpr expInfoType = unwrapCapability(info.type());
                if (expInfoType instanceof TupleTypeExpr at) {
                    actualElems = tupleElementsFromType(at, env);
                }
            }
            for (int i = 0; i < targetTuple.elements().size(); i++) {
                TupleElementInfo child = (actualElems != null && i < actualElems.size())
                    ? actualElems.get(i)
                    : null;
                verifyRefinementAgainstInfo(
                    targetTuple.elements().get(i), child, snippet + "." + i, env, span);
            }
        }
    }

    private boolean exprsEqualInEnv(Expr a, Expr b, RefinementEnv env) {
        if (a == null || b == null) return false;
        if (a.toString().equals(b.toString())) return true;
        Integer ac = env.toEClass(a);
        Integer bc = env.toEClass(b);
        return ac != null && bc != null && env.egraph.areEqual(ac, bc);
    }

    private boolean isLowerBoundProved(Expr actualExpr, Integer actualEClass, Expr boundExpr, RefinementEnv env) {
        Expr unwrapped = actualExpr;
        while (unwrapped instanceof ParenExpr p) unwrapped = p.inner();
        if (unwrapped instanceof IdentExpr ax && boundExpr instanceof IdentExpr bx) {
            var diffBound = env.diff.getDifferenceBound(bx.name(), ax.name());
            if (diffBound.isPresent() && diffBound.get().signum() <= 0) {
                return true;
            }
        }
        Integer ac = actualEClass != null ? actualEClass : (!exprContainsMutation(actualExpr) ? env.toEClass(actualExpr) : null);
        Integer bc = env.toEClass(boundExpr);
        return ac != null && bc != null && env.egraph.areEqual(ac, bc);
    }

    private boolean isUpperBoundProved(
        Expr actualExpr,
        Integer actualEClass,
        Expr boundExpr,
        boolean inclusive,
        RefinementEnv env
    ) {
        Expr unwrapped = actualExpr;
        while (unwrapped instanceof ParenExpr p) unwrapped = p.inner();
        if (unwrapped instanceof IdentExpr ax && boundExpr instanceof IdentExpr bx) {
            var diffBound = env.diff.getDifferenceBound(ax.name(), bx.name());
            if (diffBound.isPresent()) {
                int limit = inclusive ? 0 : -1;
                if (diffBound.get().compareTo(BigInteger.valueOf(limit)) <= 0) {
                    return true;
                }
            }
        }
        if (inclusive) {
            Integer ac = actualEClass != null ? actualEClass : (!exprContainsMutation(actualExpr) ? env.toEClass(actualExpr) : null);
            Integer bc = env.toEClass(boundExpr);
            if (ac != null && bc != null && env.egraph.areEqual(ac, bc)) {
                return true;
            }
        }
        return false;
    }

    private Interval strictIntervalForRange(RangeTypeExpr range, RefinementEnv env) {
        BigInteger lo = null;
        if (range.lowerBound() != null) {
            Interval loI = evalInterval(range.lowerBound(), env);
            lo = loI.upper();
        }
        BigInteger hi = null;
        if (range.upperBound() != null) {
            Interval hiI = evalInterval(range.upperBound(), env);
            if (hiI.lower() != null) {
                hi = range.upperInclusive() ? hiI.lower() : hiI.lower().subtract(BigInteger.ONE);
            }
        }
        BitWidth width = bitWidthOf(range.baseType());
        return Interval.closed(lo, hi).clamp(width);
    }

    private void emitRefinementFailure(
        TypeExpr targetType,
        Expr valueExpr,
        Interval actual,
        Interval expected,
        RefinementEnv env,
        SourceSpan span
    ) {
        String varName = valueExpr instanceof IdentExpr id ? id.name() : null;
        emitRefinementFailureForSnippet(targetType, valueExpr.toString(), varName, actual, expected, env, span);
    }

    private void emitRefinementFailureForSnippet(
        TypeExpr targetType,
        String snippet,
        String valueVarName,
        Interval actual,
        Interval expected,
        RefinementEnv env,
        SourceSpan span
    ) {
        obligationCounter++;
        String obId = "ob-ref-" + obligationCounter;
        Map<String, String> ceState = new LinkedHashMap<>();
        if (valueVarName != null) {
            ceState.put(valueVarName, actual.toString());
        } else {
            ceState.put("value", actual.toString());
        }
        for (var e : env.intervals.entrySet()) {
            if (!e.getValue().isUnbounded()) {
                ceState.putIfAbsent(e.getKey(), e.getValue().toString());
            }
        }
        Map<String, String> redactedCe = SecretRedactor.redactState(ceState, secretVars);
        var diagnosis = new SolverDiagnosis("counterexample_found", span, redactedCe);
        var trace = List.of(
            new DerivationStep(1, span, snippet,
                "Evaluated interval " + actual + " is not contained in required " + expected)
        );
        var diag = new Diagnostic(
            "YAME-REF-001",
            Severity.ERROR,
            Certainty.DEFINITE,
            "Refinement check failed: value " + snippet + " with interval " + actual
                + " may violate constraint " + targetType,
            span,
            null,
            new ExpectedActual(targetType.toString()),
            new ExpectedActual(actual.toString()),
            List.of(),
            List.of(new Suggestion("add_refine_or_guard",
                "Add a runtime guard or use refine::<" + targetType + ">(" + snippet + ")",
                Suggestion.REQUIRES_REVIEW)),
            snippet,
            trace,
            obId,
            diagnosis
        );
        diagnostics.add(SecretRedactor.redactDiagnostic(diag, secretVars));
    }

    private Interval intervalForType(TypeExpr type, RefinementEnv env) {
        if (type == null) return Interval.top();
        TypeExpr resolved = typedProgram.resolveAlias(type);
        if (resolved == null) return Interval.top();
        return switch (resolved) {
            case SimpleTypeExpr s -> switch (s.name()) {
                case "Int" -> Interval.int32();
                case "Long" -> Interval.long64();
                default -> Interval.top();
            };
            case RangeTypeExpr r -> intervalForRange(r, env);
            case RefinedTypeExpr ref -> intervalForRefined(ref, env);
            case CapabilityTypeExpr cap -> intervalForType(cap.inner(), env);
            case GenericTypeExpr _, UnitTypeExpr _, CaptureSetTypeExpr _,
                 FunctionTypeExpr _, TupleTypeExpr _ -> Interval.top();
        };
    }

    private Interval intervalForRange(RangeTypeExpr range, RefinementEnv env) {
        Interval loI = range.lowerBound() != null ? evalInterval(range.lowerBound(), env) : Interval.top();
        BigInteger lo = loI.lower();
        BigInteger hi = null;
        if (range.upperBound() != null) {
            Interval hiI = evalInterval(range.upperBound(), env);
            if (hiI.upper() != null) {
                hi = range.upperInclusive() ? hiI.upper() : hiI.upper().subtract(BigInteger.ONE);
            }
        }
        BitWidth width = bitWidthOf(range.baseType());
        Interval bounded = Interval.closed(lo, hi);
        return bounded.clamp(width);
    }

    private Interval intervalForRefined(RefinedTypeExpr ref, RefinementEnv env) {
        Interval base = intervalForType(ref.baseType(), env);
        if (ref.predicate() == null || ref.binderName() == null) {
            return base;
        }
        RefinementEnv tmp = env.copy();
        tmp.intervals.put(ref.binderName(), base);
        tmp.narrow(ref.predicate(), true);
        return tmp.intervals.getOrDefault(ref.binderName(), base);
    }

    private Interval evalInterval(Expr expr, RefinementEnv env) {
        if (expr == null) return Interval.top();
        return switch (expr) {
            case LiteralExpr lit -> {
                if (lit.kind() == LiteralExpr.LiteralKind.INT || lit.kind() == LiteralExpr.LiteralKind.LONG) {
                    long v = ((Number) lit.value()).longValue();
                    yield Interval.singleton(v);
                }
                yield Interval.top();
            }
            case IdentExpr id -> env.intervals.getOrDefault(id.name(), Interval.top());
            case ParenExpr p -> evalInterval(p.inner(), env);
            case UnaryExpr u -> {
                Interval op = evalInterval(u.operand(), env);
                yield u.op() == UnaryExpr.UnaryOp.NEG ? op.negate() : Interval.top();
            }
            case BinaryExpr b -> {
                Interval l = evalInterval(b.left(), env);
                Interval r = evalInterval(b.right(), env);
                yield switch (b.op()) {
                    case ADD -> l.add(r);
                    case SUB -> l.sub(r);
                    case MUL -> l.mul(r);
                    case DIV -> l.div(r);
                    case MOD -> l.rem(r);
                    default -> Interval.top();
                };
            }
            case CallExpr c -> {
                Expr rawCallee = c.callee();
                while (rawCallee instanceof ParenExpr p) rawCallee = p.inner();
                FnDecl resolvedFn = typedProgram.resolveCallTarget(c);
                if (resolvedFn != null && !(rawCallee instanceof IdentExpr id && env.types.containsKey(id.name()))) {
                    TypeExpr ret = typedProgram.resolveAlias(resolvedFn.returnType());
                    if (c.args().size() == resolvedFn.params().size()) {
                        Map<String, Expr> paramSubst = new LinkedHashMap<>();
                        for (int i = 0; i < resolvedFn.params().size(); i++) {
                            paramSubst.put(resolvedFn.params().get(i).name(), c.args().get(i));
                        }
                        ret = substituteExprParams(ret, paramSubst);
                    }
                    yield intervalForType(ret, env);
                }
                if (rawCallee instanceof FieldAccessExpr fa && fa.fieldName().equals("len")) {
                    yield Interval.atLeast(0L);
                }
                if (rawCallee instanceof IdentExpr id) {
                    if (env.types.containsKey(id.name())) {
                        TypeExpr localType = typedProgram.resolveAlias(env.types.get(id.name()));
                        if (localType instanceof FunctionTypeExpr fnType) {
                            TypeExpr ret = typedProgram.resolveAlias(fnType.returnType());
                            yield intervalForType(ret, env);
                        }
                    }
                    FnDecl fn = fnDecls.get(id.name());
                    if (fn != null) {
                        TypeExpr ret = typedProgram.resolveAlias(fn.returnType());
                        if (c.args().size() == fn.params().size()) {
                            Map<String, Expr> paramSubst = new LinkedHashMap<>();
                            for (int i = 0; i < fn.params().size(); i++) {
                                paramSubst.put(fn.params().get(i).name(), c.args().get(i));
                            }
                            ret = substituteExprParams(ret, paramSubst);
                        }
                        yield intervalForType(ret, env);
                    }
                }
                yield Interval.top();
            }
            case BlockExpr b -> {
                if (b.tailExpr() != null) {
                    yield evalInterval(b.tailExpr(), blockSafeEnv(b, env));
                }
                yield Interval.top();
            }
            case ScopeExpr s -> {
                if (s.body() != null && s.body().tailExpr() != null) {
                    yield evalInterval(s.body().tailExpr(), blockSafeEnv(s.body(), env));
                }
                yield Interval.top();
            }
            case IfExpr i -> {
                RefinementEnv thenEnv = env.copy();
                thenEnv.narrow(i.condition(), true);
                boolean thenRet = blockAlwaysReturns(i.thenBranch());
                Interval thenI = thenRet ? Interval.empty() : evalInterval(i.thenBranch(), thenEnv);
                if (i.elseBranch() != null) {
                    RefinementEnv elseEnv = env.copy();
                    elseEnv.narrow(i.condition(), false);
                    boolean elseRet = exprAlwaysReturns(i.elseBranch());
                    Interval elseI = elseRet ? Interval.empty() : evalInterval(i.elseBranch(), elseEnv);
                    if (thenRet && !elseRet) yield elseI;
                    if (!thenRet && elseRet) yield thenI;
                    yield thenI.join(elseI);
                }
                yield thenI;
            }
            case MatchExpr m -> {
                Expr unwrappedScrutinee = unwrapParen(m.scrutinee());
                String scrutineeVar = unwrappedScrutinee instanceof IdentExpr id ? id.name() : null;
                TypeExpr scrutineeType = resolveMatchScrutineeType(m.scrutinee(), null, env);
                Interval joined = Interval.empty();
                for (var arm : m.arms()) {
                    if (exprAlwaysReturns(arm.body())) continue;
                    RefinementEnv armEnv = bindMatchArm(arm.pattern(), scrutineeVar, scrutineeType, env);
                    joined = joined.join(evalInterval(arm.body(), armEnv));
                }
                yield m.arms().isEmpty() ? Interval.top() : joined;
            }
            case ConsumeExpr c -> evalInterval(c.target(), env);
            case FieldAccessExpr fa -> evalFieldInterval(fa, env);
            case HoleExpr _, ConstructorExpr _, PropagateExpr _,
                 ForExpr _, WhileExpr _, LambdaExpr _, ForkExpr _, TupleExpr _ -> Interval.top();
        };
    }

    private RefinementEnv blockSafeEnv(BlockExpr block, RefinementEnv env) {
        if (block == null || block.statements().isEmpty()) {
            return env;
        }
        RefinementEnv copy = env.copy();
        for (var stmt : block.statements()) {
            switch (stmt) {
                case ValStmt v -> copy.removeLocalBinding(v.name());
                case LetStmt l -> copy.removeLocalBinding(l.name());
                case VarStmt v -> copy.removeLocalBinding(v.name());
                case AssignStmt a -> copy.removeLocalBinding(a.name());
                case TupleDestructureStmt td -> {
                    for (String n : td.names()) {
                        copy.removeLocalBinding(n);
                    }
                }
                case ReturnStmt _, ExprStmt _, InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
            }
        }
        for (String mutated : analyzeLoopUpdates(block).keySet()) {
            copy.removeLocalBinding(mutated);
        }
        return copy;
    }

    private List<TupleElementInfo> resolveBoundTupleElements(EvalValue initVal, TypeExpr targetType, RefinementEnv env) {
        List<TupleElementInfo> initElems = initVal != null ? initVal.tupleElements() : null;
        if (unwrapCapability(targetType) instanceof TupleTypeExpr tt) {
            List<TupleElementInfo> targetElems = tupleElementsFromType(tt, env);
            return initElems != null ? meetTupleElements(initElems, targetElems) : targetElems;
        }
        return initElems;
    }

    private EvalValue evalValueForType(TypeExpr type, RefinementEnv env) {
        if (type == null) return EvalValue.TOP;
        TypeExpr exp = typedProgram.resolveAlias(type);
        TypeExpr unwrapped = unwrapCapability(exp);
        Interval iv = intervalForType(unwrapped, env);
        List<TupleElementInfo> tup = unwrapped instanceof TupleTypeExpr tt ? tupleElementsFromType(tt, env) : null;
        return new EvalValue(iv, exp, tup, null);
    }

    private TypeExpr unwrapCapability(TypeExpr type) {
        TypeExpr cur = type != null ? typedProgram.resolveAlias(type) : null;
        while (cur instanceof CapabilityTypeExpr cap) {
            cur = typedProgram.resolveAlias(cap.inner());
        }
        return cur;
    }

    private TypeExpr stripTopLevelRefinement(TypeExpr type) {
        TypeExpr cur = type != null ? typedProgram.resolveAlias(type) : null;
        while (cur != null) {
            if (cur instanceof RangeTypeExpr r) {
                cur = typedProgram.resolveAlias(r.baseType());
            } else if (cur instanceof RefinedTypeExpr r) {
                cur = typedProgram.resolveAlias(r.baseType());
            } else {
                break;
            }
        }
        return cur;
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

    private EvalValue resolveFieldEvalValue(FieldAccessExpr fa, EvalValue objVal, RefinementEnv env) {
        if (objVal != null && objVal.tupleElements() != null) {
            Integer idx = parseTupleIndex(fa.fieldName());
            if (idx != null && idx >= 0 && idx < objVal.tupleElements().size()) {
                TupleElementInfo info = objVal.tupleElements().get(idx);
                if (info != null) {
                    Interval iv = info.interval() != null ? info.interval() : Interval.top();
                    TypeExpr ty = info.type();
                    if (ty != null) {
                        Interval typeIv = intervalForType(ty, env);
                        if (!typeIv.isUnbounded()) {
                            iv = iv.meet(typeIv);
                        }
                    }
                    return new EvalValue(iv, ty, info.nestedElements(), null);
                }
            }
        }
        TypeExpr ownerType = (objVal != null && objVal.type() != null)
            ? objVal.type()
            : inferOwnerTypeForField(fa.object(), env);
        TypeExpr fieldType = ownerType != null
            ? typedProgram.resolveFieldType(ownerType, fa.fieldName())
            : null;
        if (fieldType == null) {
            TypeExpr recorded = typedProgram.typeOf(fa);
            if (recorded != null && !(recorded instanceof SimpleTypeExpr s && s.name().equals("_"))) {
                fieldType = recorded;
            }
        }
        if (fieldType == null) {
            return EvalValue.TOP;
        }
        RefinementEnv fieldEnv = buildOwnerFieldEnv(ownerType, fa.fieldName(), env);
        return evalValueForType(fieldType, fieldEnv);
    }

    private Interval evalFieldInterval(FieldAccessExpr fa, RefinementEnv env) {
        Expr obj = unwrapParen(fa.object());
        Integer idx = parseTupleIndex(fa.fieldName());
        if (idx != null && obj instanceof IdentExpr id) {
            List<TupleElementInfo> elems = env.tupleElements.get(id.name());
            if (elems != null && idx >= 0 && idx < elems.size()) {
                TupleElementInfo info = elems.get(idx);
                if (info != null && info.interval() != null) {
                    return info.interval();
                }
            }
        }
        TypeExpr ownerType = inferOwnerTypeForField(fa.object(), env);
        TypeExpr fieldType = ownerType != null
            ? typedProgram.resolveFieldType(ownerType, fa.fieldName())
            : null;
        if (fieldType == null) {
            TypeExpr recorded = typedProgram.typeOf(fa);
            if (recorded != null && !(recorded instanceof SimpleTypeExpr s && s.name().equals("_"))) {
                fieldType = recorded;
            }
        }
        if (fieldType == null) {
            return Interval.top();
        }
        RefinementEnv fieldEnv = buildOwnerFieldEnv(ownerType, fa.fieldName(), env);
        return intervalForType(fieldType, fieldEnv);
    }

    private TypeExpr inferOwnerTypeForField(Expr object, RefinementEnv env) {
        Expr unwrapped = unwrapParen(object);
        if (unwrapped == null) return null;
        if (unwrapped instanceof IdentExpr id && env.types.containsKey(id.name())) {
            return env.types.get(id.name());
        }
        if (unwrapped instanceof FieldAccessExpr nestedFa) {
            TypeExpr nestedOwner = inferOwnerTypeForField(nestedFa.object(), env);
            TypeExpr nestedField = nestedOwner != null
                ? typedProgram.resolveFieldType(nestedOwner, nestedFa.fieldName())
                : null;
            if (nestedField != null) return nestedField;
        }
        if (unwrapped instanceof ConstructorExpr ctor) {
            TypeExpr recorded = typedProgram.typeOf(ctor);
            if (recorded != null) return recorded;
            String shortName = ctor.typePath().contains(".")
                ? ctor.typePath().substring(ctor.typePath().lastIndexOf('.') + 1)
                : ctor.typePath();
            return new SimpleTypeExpr(shortName, ctor.span());
        }
        if (unwrapped instanceof CallExpr c) {
            TypeExpr recordedCall = typedProgram.typeOf(c);
            if (recordedCall != null) return recordedCall;
            FnDecl resolvedFn = typedProgram.resolveCallTarget(c);
            if (resolvedFn != null) {
                return typedProgram.resolveAlias(resolvedFn.returnType());
            }
            Expr callee = unwrapParen(c.callee());
            if (callee instanceof IdentExpr id) {
                if (recordDecls.containsKey(id.name()) || dataDecls.containsKey(id.name())) {
                    return c.typeArgs().isEmpty()
                        ? new SimpleTypeExpr(id.name(), c.span())
                        : new GenericTypeExpr(id.name(), c.typeArgs(), c.span());
                }
                FnDecl fn = fnDecls.get(id.name());
                if (fn != null) {
                    return typedProgram.resolveAlias(fn.returnType());
                }
            }
        }
        TypeExpr recorded = typedProgram.typeOf(unwrapped);
        if (recorded instanceof SimpleTypeExpr s && s.name().equals("_")) {
            return null;
        }
        return recorded;
    }

    private RefinementEnv buildOwnerFieldEnv(TypeExpr ownerType, String fieldName, RefinementEnv env) {
        if (ownerType == null) {
            return new RefinementEnv();
        }
        TypeExpr carrier = typedProgram.normalizer().unwrapToCarrier(ownerType);
        if (carrier == null) {
            return new RefinementEnv();
        }
        if (carrier instanceof TupleTypeExpr) {
            return env;
        }
        RefinementEnv fieldEnv = new RefinementEnv();
        String ownerName = switch (carrier) {
            case SimpleTypeExpr s -> s.name();
            case GenericTypeExpr g -> g.name();
            case UnitTypeExpr _, CapabilityTypeExpr _, CaptureSetTypeExpr _,
                 RefinedTypeExpr _, RangeTypeExpr _, FunctionTypeExpr _, TupleTypeExpr _ -> null;
        };
        if (ownerName == null) {
            return fieldEnv;
        }
        TopLevelDecl target = typedProgram.resolveTypeTarget(carrier);
        RecordDecl rec = target instanceof RecordDecl tr ? tr
            : typedProgram.qualifiedRecordDecls().getOrDefault(ownerName,
                recordDecls.getOrDefault(ownerName, typedProgram.recordDecls().get(ownerName)));
        if (rec != null) {
            for (Param p : rec.params()) {
                if (p.name().equals(fieldName)) {
                    break;
                }
                TypeExpr pt = typedProgram.resolveAlias(p.type());
                fieldEnv.bind(p.name(), pt, intervalForType(pt, fieldEnv), false);
            }
            return fieldEnv;
        }
        DataDecl data = target instanceof DataDecl td ? td
            : typedProgram.qualifiedDataDecls().getOrDefault(ownerName,
                dataDecls.getOrDefault(ownerName, typedProgram.dataDecls().get(ownerName)));
        if (data != null) {
            for (FieldDecl f : data.fields()) {
                if (f.name().equals(fieldName)) {
                    break;
                }
                TypeExpr ft = typedProgram.resolveAlias(f.type());
                fieldEnv.bind(f.name(), ft, intervalForType(ft, fieldEnv), false);
            }
        }
        return fieldEnv;
    }

    private void tightenWhileLoopIndex(
        WhileExpr whileExpr,
        Map<String, LoopUpdate> updates,
        Map<String, Interval> preLoop,
        RefinementEnv preNarrowEnv,
        RefinementEnv env
    ) {
        Expr cond = unwrapParen(whileExpr.condition());
        if (!(cond instanceof BinaryExpr b)) {
            return;
        }
        Expr lhs = unwrapParen(b.left());
        Expr rhs = unwrapParen(b.right());
        switch (b.op()) {
            case LT -> {
                if (lhs instanceof IdentExpr id) {
                    tightenNonDecreasingUpper(id.name(), rhs, false, updates, preLoop, preNarrowEnv, env);
                }
                if (rhs instanceof IdentExpr id) {
                    tightenNonIncreasingLower(id.name(), lhs, false, updates, preLoop, preNarrowEnv, env);
                }
            }
            case LE -> {
                if (lhs instanceof IdentExpr id) {
                    tightenNonDecreasingUpper(id.name(), rhs, true, updates, preLoop, preNarrowEnv, env);
                }
                if (rhs instanceof IdentExpr id) {
                    tightenNonIncreasingLower(id.name(), lhs, true, updates, preLoop, preNarrowEnv, env);
                }
            }
            case GT -> {
                if (rhs instanceof IdentExpr id) {
                    tightenNonDecreasingUpper(id.name(), lhs, false, updates, preLoop, preNarrowEnv, env);
                }
                if (lhs instanceof IdentExpr id) {
                    tightenNonIncreasingLower(id.name(), rhs, false, updates, preLoop, preNarrowEnv, env);
                }
            }
            case GE -> {
                if (rhs instanceof IdentExpr id) {
                    tightenNonDecreasingUpper(id.name(), lhs, true, updates, preLoop, preNarrowEnv, env);
                }
                if (lhs instanceof IdentExpr id) {
                    tightenNonIncreasingLower(id.name(), rhs, true, updates, preLoop, preNarrowEnv, env);
                }
            }
            default -> {}
        }
    }

    private void tightenNonDecreasingUpper(
        String varName,
        Expr boundExpr,
        boolean inclusive,
        Map<String, LoopUpdate> updates,
        Map<String, Interval> preLoop,
        RefinementEnv preNarrowEnv,
        RefinementEnv env
    ) {
        LoopUpdate idxUpdate = updates.get(varName);
        if (idxUpdate == null
            || idxUpdate.monotonicity() != Monotonicity.NON_DECREASING
            || idxUpdate.maxStep() == null
            || idxUpdate.maxStep().signum() < 0) {
            return;
        }
        Interval limitInterval = evalInterval(boundExpr, preNarrowEnv);
        Interval pre = preLoop.getOrDefault(varName, Interval.top());
        if (limitInterval.isEmpty() || limitInterval.upper() == null || pre.isEmpty() || pre.upper() == null) {
            return;
        }
        BigInteger maxEntryValue = inclusive
            ? limitInterval.upper()
            : limitInterval.upper().subtract(BigInteger.ONE);
        BigInteger overshootUpper = maxEntryValue.add(idxUpdate.maxStep());
        Interval widthMax = Interval.forWidth(bitWidthOf(env.types.get(varName)));
        if (widthMax.upper() != null && overshootUpper.compareTo(widthMax.upper()) > 0) {
            return;
        }
        BigInteger finalUpper = pre.upper().max(overshootUpper);
        Interval cur = env.intervals.getOrDefault(varName, Interval.top());
        Interval tightened = Interval.closed(pre.lower(), finalUpper).meet(cur);
        env.intervals.put(varName, tightened);
        env.diff.constrainInterval(varName, tightened);
    }

    private void tightenNonIncreasingLower(
        String varName,
        Expr boundExpr,
        boolean inclusive,
        Map<String, LoopUpdate> updates,
        Map<String, Interval> preLoop,
        RefinementEnv preNarrowEnv,
        RefinementEnv env
    ) {
        LoopUpdate idxUpdate = updates.get(varName);
        if (idxUpdate == null
            || idxUpdate.monotonicity() != Monotonicity.NON_INCREASING
            || idxUpdate.maxStep() == null
            || idxUpdate.maxStep().signum() < 0) {
            return;
        }
        Interval limitInterval = evalInterval(boundExpr, preNarrowEnv);
        Interval pre = preLoop.getOrDefault(varName, Interval.top());
        if (limitInterval.isEmpty() || limitInterval.lower() == null || pre.isEmpty() || pre.lower() == null) {
            return;
        }
        BigInteger minEntryValue = inclusive
            ? limitInterval.lower()
            : limitInterval.lower().add(BigInteger.ONE);
        BigInteger overshootLower = minEntryValue.subtract(idxUpdate.maxStep());
        Interval widthMax = Interval.forWidth(bitWidthOf(env.types.get(varName)));
        if (widthMax.lower() != null && overshootLower.compareTo(widthMax.lower()) < 0) {
            return;
        }
        BigInteger finalLower = pre.lower().min(overshootLower);
        Interval cur = env.intervals.getOrDefault(varName, Interval.top());
        Interval tightened = Interval.closed(finalLower, pre.upper()).meet(cur);
        env.intervals.put(varName, tightened);
        env.diff.constrainInterval(varName, tightened);
    }

    private EvalValue joinEvalValues(EvalValue a, EvalValue b) {
        if (a == null) return b != null ? b : EvalValue.TOP;
        if (b == null) return a;
        Interval ia = a.interval() != null ? a.interval() : Interval.top();
        Interval ib = b.interval() != null ? b.interval() : Interval.top();
        TypeExpr ty = (a.type() != null && b.type() != null && a.type().toString().equals(b.type().toString()))
            ? a.type()
            : null;
        List<TupleElementInfo> tup = joinTupleElements(a.tupleElements(), b.tupleElements());
        return new EvalValue(ia.join(ib), ty, tup, null);
    }

    private EvalValue joinAllEvalValues(List<EvalValue> vals) {
        if (vals == null || vals.isEmpty()) return EvalValue.TOP;
        EvalValue acc = vals.get(0);
        for (int i = 1; i < vals.size(); i++) {
            acc = joinEvalValues(acc, vals.get(i));
        }
        return acc;
    }

    private boolean exprContainsMutation(Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case BlockExpr b -> blockContainsMutation(b);
            case ScopeExpr s -> blockContainsMutation(s.body());
            case ForkExpr f -> blockContainsMutation(f.body());
            case WhileExpr _, ForExpr _ -> true;
            case IfExpr i -> exprContainsMutation(i.condition())
                || blockContainsMutation(i.thenBranch())
                || exprContainsMutation(i.elseBranch());
            case MatchExpr m -> exprContainsMutation(m.scrutinee())
                || m.arms().stream().anyMatch(arm -> exprContainsMutation(arm.body()));
            case BinaryExpr b -> exprContainsMutation(b.left()) || exprContainsMutation(b.right());
            case UnaryExpr u -> exprContainsMutation(u.operand());
            case ParenExpr p -> exprContainsMutation(p.inner());
            case PropagateExpr p -> exprContainsMutation(p.inner());
            case ConsumeExpr c -> exprContainsMutation(c.target());
            case FieldAccessExpr fa -> exprContainsMutation(fa.object());
            case TupleExpr t -> t.elements().stream().anyMatch(this::exprContainsMutation);
            case CallExpr c -> exprContainsMutation(c.callee())
                || c.args().stream().anyMatch(this::exprContainsMutation);
            case ConstructorExpr c -> c.fields().stream().anyMatch(f -> exprContainsMutation(f.value()));
            case LiteralExpr _, IdentExpr _, HoleExpr _, LambdaExpr _ -> false;
        };
    }

    private boolean blockContainsMutation(BlockExpr block) {
        if (block == null) return false;
        for (var stmt : block.statements()) {
            switch (stmt) {
                case AssignStmt _, VarStmt _ -> { return true; }
                case ValStmt v -> { if (exprContainsMutation(v.initializer())) return true; }
                case LetStmt l -> { if (exprContainsMutation(l.initializer())) return true; }
                case TupleDestructureStmt td -> { if (exprContainsMutation(td.initializer())) return true; }
                case ReturnStmt r -> { if (exprContainsMutation(r.value())) return true; }
                case ExprStmt es -> { if (exprContainsMutation(es.expr())) return true; }
                case InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
            }
        }
        return exprContainsMutation(block.tailExpr());
    }

    private List<TupleElementInfo> tupleElementsFromType(TupleTypeExpr tt, RefinementEnv env) {
        List<TupleElementInfo> out = new ArrayList<>(tt.elements().size());
        for (TypeExpr elemType : tt.elements()) {
            TypeExpr exp = typedProgram.resolveAlias(elemType);
            TypeExpr unwrapped = unwrapCapability(exp);
            Interval iv = intervalForType(unwrapped, env);
            List<TupleElementInfo> nested = unwrapped instanceof TupleTypeExpr nt ? tupleElementsFromType(nt, env) : null;
            out.add(new TupleElementInfo(iv, exp, nested));
        }
        return out;
    }

    private List<TupleElementInfo> meetTupleElements(List<TupleElementInfo> actual, List<TupleElementInfo> target) {
        if (actual == null) return target;
        if (target == null) return actual;
        if (actual.size() != target.size()) return target;
        List<TupleElementInfo> out = new ArrayList<>(target.size());
        for (int i = 0; i < target.size(); i++) {
            TupleElementInfo a = actual.get(i);
            TupleElementInfo t = target.get(i);
            Interval iv = (a.interval() != null ? a.interval() : Interval.top())
                .meet(t.interval() != null ? t.interval() : Interval.top());
            TypeExpr ty = t.type() != null ? t.type() : a.type();
            List<TupleElementInfo> nested = meetTupleElements(a.nestedElements(), t.nestedElements());
            out.add(new TupleElementInfo(iv, ty, nested));
        }
        return out;
    }

    private List<TupleElementInfo> joinTupleElements(List<TupleElementInfo> a, List<TupleElementInfo> b) {
        if (a == null || b == null || a.size() != b.size()) return null;
        List<TupleElementInfo> out = new ArrayList<>(a.size());
        for (int i = 0; i < a.size(); i++) {
            TupleElementInfo ea = a.get(i);
            TupleElementInfo eb = b.get(i);
            Interval ia = ea.interval() != null ? ea.interval() : Interval.top();
            Interval ib = eb.interval() != null ? eb.interval() : Interval.top();
            TypeExpr ty = (ea.type() != null && eb.type() != null && ea.type().toString().equals(eb.type().toString()))
                ? ea.type()
                : null;
            List<TupleElementInfo> nested = joinTupleElements(ea.nestedElements(), eb.nestedElements());
            out.add(new TupleElementInfo(ia.join(ib), ty, nested));
        }
        return out;
    }

    private record PatternFieldSpec(String name, TypeExpr type) {}

    private TypeExpr resolveMatchScrutineeType(Expr scrutinee, EvalValue scrutineeVal, RefinementEnv env) {
        if (scrutinee == null) return null;
        Expr unwrapped = unwrapParen(scrutinee);
        if (unwrapped instanceof IdentExpr id && env.types.containsKey(id.name())) {
            TypeExpr local = env.types.get(id.name());
            if (local != null) {
                return typedProgram.resolveAlias(local);
            }
        }
        if (scrutineeVal != null && scrutineeVal.type() != null) {
            return typedProgram.resolveAlias(scrutineeVal.type());
        }
        TypeExpr recorded = typedProgram.typeOf(scrutinee);
        if (recorded != null && !(recorded instanceof SimpleTypeExpr s && s.name().equals("_"))) {
            return recorded;
        }
        TypeExpr inferred = inferOwnerTypeForField(scrutinee, env);
        return inferred != null ? typedProgram.resolveAlias(inferred) : null;
    }

    private RefinementEnv bindMatchArm(Pattern pattern, String scrutineeVar, TypeExpr scrutineeType, RefinementEnv env) {
        RefinementEnv armEnv = env.copy();
        bindPattern(pattern, scrutineeVar, scrutineeType, null, armEnv);
        return armEnv;
    }

    private void bindPattern(
        Pattern pattern,
        String scrutineeVar,
        TypeExpr scrutineeType,
        Interval explicitInterval,
        RefinementEnv armEnv
    ) {
        if (pattern == null) return;
        TypeExpr resolvedScrutinee = scrutineeType != null ? typedProgram.resolveAlias(scrutineeType) : null;
        switch (pattern) {
            case WildcardPattern _ -> {}
            case LiteralPattern lit -> {
                if (scrutineeVar != null) {
                    Object val = lit.literal().value();
                    if (val instanceof Integer i) {
                        Interval iv = Interval.singleton(i);
                        armEnv.intervals.put(scrutineeVar, iv);
                        armEnv.diff.assignInterval(scrutineeVar, iv);
                    } else if (val instanceof Long l) {
                        Interval iv = Interval.singleton(l);
                        armEnv.intervals.put(scrutineeVar, iv);
                        armEnv.diff.assignInterval(scrutineeVar, iv);
                    }
                }
            }
            case BindingPattern bp -> {
                List<TupleElementInfo> scrutineeTuple = scrutineeVar != null
                    ? armEnv.tupleElements.get(scrutineeVar)
                    : null;
                Interval iv;
                if (explicitInterval != null) {
                    iv = explicitInterval;
                } else if (scrutineeVar != null) {
                    iv = armEnv.intervals.getOrDefault(scrutineeVar, intervalForType(resolvedScrutinee, armEnv));
                } else {
                    iv = intervalForType(resolvedScrutinee, armEnv);
                }
                armEnv.bind(bp.name(), resolvedScrutinee, iv, false);
                recordSecretIfApplicable(bp.name(), resolvedScrutinee);
                if (scrutineeTuple != null) {
                    armEnv.setTupleElements(bp.name(), scrutineeTuple);
                } else if (unwrapCapability(resolvedScrutinee) instanceof TupleTypeExpr tt) {
                    armEnv.setTupleElements(bp.name(), tupleElementsFromType(tt, armEnv));
                }
                if (scrutineeVar != null && !bp.name().equals(scrutineeVar)) {
                    armEnv.equate(bp.name(), new IdentExpr(scrutineeVar, bp.span()));
                }
            }
            case ConstructorPattern cp -> bindConstructorPattern(cp, resolvedScrutinee, armEnv);
        }
    }

    private void bindConstructorPattern(ConstructorPattern cp, TypeExpr resolvedScrutinee, RefinementEnv armEnv) {
        TypeExpr carrier = resolvedScrutinee != null
            ? typedProgram.normalizer().unwrapToCarrier(resolvedScrutinee)
            : null;
        String path = cp.typePath();
        int lastDot = path.lastIndexOf('.');
        String shortName = lastDot >= 0 ? path.substring(lastDot + 1) : path;
        String qualifier = lastDot >= 0 ? path.substring(0, lastDot) : null;
        String carrierName = carrier != null ? baseTypeName(carrier) : "";
        List<TypeExpr> typeArgs = carrier instanceof GenericTypeExpr gen ? gen.typeArgs() : List.of();

        List<PatternFieldSpec> resolvedFields = new ArrayList<>();
        boolean matched = false;
        boolean inheritOuterEnv = false;

        // 1. Built-in generic enums (Option.Some/None, Result.Ok/Err)
        if (carrier instanceof GenericTypeExpr gen) {
            if (gen.name().equals("Option") && shortName.equals("Some") && !gen.typeArgs().isEmpty()) {
                resolvedFields.add(new PatternFieldSpec("value", typedProgram.resolveAlias(gen.typeArgs().get(0))));
                matched = true;
                inheritOuterEnv = true;
            } else if (gen.name().equals("Option") && shortName.equals("None")) {
                matched = true;
                inheritOuterEnv = true;
            } else if (gen.name().equals("Result")) {
                if (shortName.equals("Ok") && gen.typeArgs().size() >= 1) {
                    resolvedFields.add(new PatternFieldSpec("value", typedProgram.resolveAlias(gen.typeArgs().get(0))));
                    matched = true;
                    inheritOuterEnv = true;
                } else if (shortName.equals("Err") && gen.typeArgs().size() >= 2) {
                    resolvedFields.add(new PatternFieldSpec("error", typedProgram.resolveAlias(gen.typeArgs().get(1))));
                    matched = true;
                    inheritOuterEnv = true;
                }
            }
        }

        TopLevelDecl patTarget = typedProgram.resolvePatternTarget(cp);

        // 2. User-defined EnumDecl (with generic type-parameter substitution)
        if (!matched) {
            EnumDecl enumDecl = patTarget instanceof EnumDecl pe ? pe
                : (carrier != null && typedProgram.resolveTypeTarget(carrier) instanceof EnumDecl te ? te
                    : (!carrierName.isEmpty()
                        ? typedProgram.qualifiedEnumDecls().getOrDefault(carrierName,
                            enumDecls.getOrDefault(carrierName, typedProgram.enumDecls().get(carrierName)))
                        : null));
            if (enumDecl == null && qualifier != null) {
                TypeExpr qCarrier = typedProgram.normalizer().unwrapToCarrier(new SimpleTypeExpr(qualifier, cp.span()));
                String qName = qCarrier != null ? baseTypeName(qCarrier) : qualifier;
                enumDecl = typedProgram.qualifiedEnumDecls().getOrDefault(qName,
                    enumDecls.getOrDefault(qName, typedProgram.enumDecls().get(qName)));
            }
            if (enumDecl != null) {
                Map<String, TypeExpr> typeSubst = new LinkedHashMap<>();
                for (int j = 0; j < Math.min(enumDecl.typeParams().size(), typeArgs.size()); j++) {
                    typeSubst.put(enumDecl.typeParams().get(j), typeArgs.get(j));
                }
                for (var v : enumDecl.variants()) {
                    if (v.name().equals(shortName)) {
                        for (var vf : v.fields()) {
                            TypeExpr ft = typedProgram.resolveAlias(
                                TypeNormalizer.substituteTypeParams(vf.type(), typeSubst));
                            resolvedFields.add(new PatternFieldSpec(vf.name(), ft));
                        }
                        matched = true;
                        inheritOuterEnv = !typeSubst.isEmpty();
                        break;
                    }
                }
            }
        }

        // 3. User-defined RecordDecl
        if (!matched) {
            RecordDecl rec = patTarget instanceof RecordDecl pr ? pr
                : (carrier != null && typedProgram.resolveTypeTarget(carrier) instanceof RecordDecl tr ? tr
                    : (!carrierName.isEmpty()
                        ? typedProgram.qualifiedRecordDecls().getOrDefault(carrierName,
                            recordDecls.getOrDefault(carrierName, typedProgram.recordDecls().get(carrierName)))
                        : null));
            if (rec == null) {
                rec = typedProgram.qualifiedRecordDecls().getOrDefault(path,
                    recordDecls.getOrDefault(path, typedProgram.recordDecls().get(path)));
            }
            if (rec == null && qualifier == null) {
                rec = recordDecls.getOrDefault(shortName, typedProgram.recordDecls().get(shortName));
                if (rec == null) {
                    TypeExpr resolvedShort = typedProgram.normalizer().unwrapToCarrier(new SimpleTypeExpr(shortName, cp.span()));
                    String resolvedName = resolvedShort != null ? baseTypeName(resolvedShort) : "";
                    if (!resolvedName.isEmpty()) {
                        rec = recordDecls.getOrDefault(resolvedName, typedProgram.recordDecls().get(resolvedName));
                    }
                }
            }
            if (rec != null) {
                for (var p : rec.params()) {
                    resolvedFields.add(new PatternFieldSpec(p.name(), typedProgram.resolveAlias(p.type())));
                }
                matched = true;
            }
        }

        // 4. User-defined DataDecl
        if (!matched) {
            DataDecl data = patTarget instanceof DataDecl pd ? pd
                : (carrier != null && typedProgram.resolveTypeTarget(carrier) instanceof DataDecl td ? td
                    : (!carrierName.isEmpty()
                        ? typedProgram.qualifiedDataDecls().getOrDefault(carrierName,
                            dataDecls.getOrDefault(carrierName, typedProgram.dataDecls().get(carrierName)))
                        : null));
            if (data == null) {
                data = typedProgram.qualifiedDataDecls().getOrDefault(path,
                    dataDecls.getOrDefault(path, typedProgram.dataDecls().get(path)));
            }
            if (data == null && qualifier == null) {
                data = dataDecls.getOrDefault(shortName, typedProgram.dataDecls().get(shortName));
                if (data == null) {
                    TypeExpr resolvedShort = typedProgram.normalizer().unwrapToCarrier(new SimpleTypeExpr(shortName, cp.span()));
                    String resolvedName = resolvedShort != null ? baseTypeName(resolvedShort) : "";
                    if (!resolvedName.isEmpty()) {
                        data = dataDecls.getOrDefault(resolvedName, typedProgram.dataDecls().get(resolvedName));
                    }
                }
            }
            if (data != null) {
                for (var f : data.fields()) {
                    resolvedFields.add(new PatternFieldSpec(f.name(), typedProgram.resolveAlias(f.type())));
                }
                matched = true;
            }
        }

        // 5. Fallback unqualified EnumDecl search when scrutinee carrier is unknown
        if (!matched && carrier == null) {
            Map<String, EnumDecl> allEnums = new LinkedHashMap<>(typedProgram.enumDecls());
            allEnums.putAll(enumDecls);
            outerEnumSearch:
            for (var ed : allEnums.values()) {
                for (var v : ed.variants()) {
                    if (v.name().equals(shortName)) {
                        for (var vf : v.fields()) {
                            resolvedFields.add(new PatternFieldSpec(vf.name(), typedProgram.resolveAlias(vf.type())));
                        }
                        matched = true;
                        break outerEnumSearch;
                    }
                }
            }
        }

        Map<String, Integer> fieldIndexByName = new LinkedHashMap<>();
        for (int i = 0; i < resolvedFields.size(); i++) {
            fieldIndexByName.put(resolvedFields.get(i).name(), i);
        }

        Map<Integer, ConstructorPattern.PatternField> patternByDeclIdx = new LinkedHashMap<>();
        List<ConstructorPattern.PatternField> unmatchedPatternFields = new ArrayList<>();
        for (int i = 0; i < cp.fields().size(); i++) {
            var pf = cp.fields().get(i);
            int declIdx = -1;
            if (pf.name() != null && fieldIndexByName.containsKey(pf.name())) {
                declIdx = fieldIndexByName.get(pf.name());
            } else if (i < resolvedFields.size()) {
                declIdx = i;
            }
            if (declIdx >= 0 && !patternByDeclIdx.containsKey(declIdx)) {
                patternByDeclIdx.put(declIdx, pf);
            } else {
                unmatchedPatternFields.add(pf);
            }
        }

        RefinementEnv fieldEnv = inheritOuterEnv ? armEnv.copy() : new RefinementEnv();
        Map<String, Expr> paramSubst = new LinkedHashMap<>();
        Set<String> unboundFieldNames = new LinkedHashSet<>();

        for (int d = 0; d < resolvedFields.size(); d++) {
            var spec = resolvedFields.get(d);
            TypeExpr rawType = spec.type();
            Interval fieldIv = intervalForType(rawType, fieldEnv);
            ConstructorPattern.PatternField pf = patternByDeclIdx.get(d);

            if (pf != null && pf.pattern() instanceof LiteralPattern lit) {
                Object val = lit.literal().value();
                if (val instanceof Integer ivVal) {
                    Interval narrowed = fieldIv.meet(Interval.singleton(ivVal));
                    if (!narrowed.isEmpty()) fieldIv = narrowed;
                } else if (val instanceof Long lvVal) {
                    Interval narrowed = fieldIv.meet(Interval.singleton(lvVal));
                    if (!narrowed.isEmpty()) fieldIv = narrowed;
                }
            }
            fieldEnv.bind(spec.name(), rawType, fieldIv, false);

            if (pf != null) {
                TypeExpr boundType = rawType;
                if (!paramSubst.isEmpty() && boundType != null) {
                    boundType = substituteExprParams(boundType, paramSubst);
                }
                if (!unboundFieldNames.isEmpty() && typeMentionsAny(boundType, unboundFieldNames)) {
                    boundType = stripTopLevelRefinement(boundType);
                }
                if (pf.pattern() != null) {
                    bindPattern(pf.pattern(), null, boundType, fieldIv, armEnv);
                    if (pf.pattern() instanceof BindingPattern bp) {
                        paramSubst.put(spec.name(), new IdentExpr(bp.name(), bp.span()));
                    } else if (pf.pattern() instanceof LiteralPattern lit) {
                        paramSubst.put(spec.name(), lit.literal());
                    } else {
                        unboundFieldNames.add(spec.name());
                    }
                } else if (pf.name() != null && !pf.name().isEmpty()) {
                    armEnv.bind(pf.name(), boundType, fieldIv, false);
                    recordSecretIfApplicable(pf.name(), boundType);
                    paramSubst.put(spec.name(), new IdentExpr(pf.name(), pf.span()));
                } else {
                    unboundFieldNames.add(spec.name());
                }
            } else {
                unboundFieldNames.add(spec.name());
            }
        }

        for (var pf : unmatchedPatternFields) {
            if (pf.pattern() != null) {
                bindPattern(pf.pattern(), null, null, null, armEnv);
            } else if (pf.name() != null && !pf.name().isEmpty()) {
                armEnv.bind(pf.name(), null, Interval.top(), false);
            }
        }
    }

    private boolean typeMentionsAny(TypeExpr type, Set<String> names) {
        if (type == null || names.isEmpty()) return false;
        return switch (type) {
            case RangeTypeExpr r -> exprMentionsAny(r.lowerBound(), names)
                || exprMentionsAny(r.upperBound(), names)
                || typeMentionsAny(r.baseType(), names);
            case RefinedTypeExpr r -> {
                Set<String> innerNames = new LinkedHashSet<>(names);
                if (r.binderName() != null) innerNames.remove(r.binderName());
                yield typeMentionsAny(r.baseType(), names) || exprMentionsAny(r.predicate(), innerNames);
            }
            case CapabilityTypeExpr c -> typeMentionsAny(c.inner(), names);
            case GenericTypeExpr g -> g.typeArgs().stream().anyMatch(a -> typeMentionsAny(a, names));
            case TupleTypeExpr t -> t.elements().stream().anyMatch(e -> typeMentionsAny(e, names));
            case FunctionTypeExpr f -> f.paramTypes().stream().anyMatch(p -> typeMentionsAny(p, names))
                || typeMentionsAny(f.returnType(), names);
            case SimpleTypeExpr _, UnitTypeExpr _, CaptureSetTypeExpr _ -> false;
        };
    }

    private boolean exprMentionsAny(Expr expr, Set<String> names) {
        if (expr == null || names.isEmpty()) return false;
        return switch (expr) {
            case IdentExpr id -> names.contains(id.name());
            case BinaryExpr b -> exprMentionsAny(b.left(), names) || exprMentionsAny(b.right(), names);
            case UnaryExpr u -> exprMentionsAny(u.operand(), names);
            case ParenExpr p -> exprMentionsAny(p.inner(), names);
            case PropagateExpr p -> exprMentionsAny(p.inner(), names);
            case ConsumeExpr c -> exprMentionsAny(c.target(), names);
            case FieldAccessExpr fa -> exprMentionsAny(fa.object(), names);
            case CallExpr c -> exprMentionsAny(c.callee(), names)
                || c.args().stream().anyMatch(a -> exprMentionsAny(a, names));
            case ConstructorExpr c -> c.fields().stream().anyMatch(f -> exprMentionsAny(f.value(), names));
            case TupleExpr t -> t.elements().stream().anyMatch(e -> exprMentionsAny(e, names));
            case IfExpr i -> exprMentionsAny(i.condition(), names)
                || exprMentionsAny(i.thenBranch(), names)
                || exprMentionsAny(i.elseBranch(), names);
            case MatchExpr m -> exprMentionsAny(m.scrutinee(), names)
                || m.arms().stream().anyMatch(arm -> exprMentionsAny(arm.body(), names));
            case BlockExpr b -> exprMentionsAny(b.tailExpr(), names);
            case ScopeExpr s -> exprMentionsAny(s.body(), names);
            case ForkExpr f -> exprMentionsAny(f.body(), names);
            case ForExpr f -> exprMentionsAny(f.iterable(), names) || exprMentionsAny(f.body(), names);
            case WhileExpr w -> exprMentionsAny(w.condition(), names) || exprMentionsAny(w.body(), names);
            case LambdaExpr l -> exprMentionsAny(l.body(), names);
            case LiteralExpr _, HoleExpr _ -> false;
        };
    }

    private boolean isIntervalRepresentable(String binder, Expr pred) {
        if (pred == null) return true;
        return switch (pred) {
            case ParenExpr p -> isIntervalRepresentable(binder, p.inner());
            case BinaryExpr b -> switch (b.op()) {
                case AND -> isIntervalRepresentable(binder, b.left()) && isIntervalRepresentable(binder, b.right());
                case LT, LE, GT, GE, EQ -> {
                    if (b.left() instanceof IdentExpr id && id.name().equals(binder)) {
                        yield isConstantNumberExpr(b.right());
                    }
                    if (b.right() instanceof IdentExpr id && id.name().equals(binder)) {
                        yield isConstantNumberExpr(b.left());
                    }
                    yield false;
                }
                default -> false;
            };
            case LiteralExpr _, IdentExpr _, HoleExpr _, UnaryExpr _, CallExpr _,
                 FieldAccessExpr _, ConstructorExpr _, IfExpr _, MatchExpr _, BlockExpr _,
                 PropagateExpr _, ForExpr _, WhileExpr _, LambdaExpr _, ScopeExpr _,
                 ForkExpr _, ConsumeExpr _, TupleExpr _ -> false;
        };
    }

    private boolean isConstantNumberExpr(Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case LiteralExpr lit -> lit.kind() == LiteralExpr.LiteralKind.INT
                || lit.kind() == LiteralExpr.LiteralKind.LONG;
            case UnaryExpr u -> u.op() == UnaryExpr.UnaryOp.NEG && isConstantNumberExpr(u.operand());
            case ParenExpr p -> isConstantNumberExpr(p.inner());
            case IdentExpr _, HoleExpr _, BinaryExpr _, CallExpr _, FieldAccessExpr _,
                 ConstructorExpr _, IfExpr _, MatchExpr _, BlockExpr _, PropagateExpr _,
                 ForExpr _, WhileExpr _, LambdaExpr _, ScopeExpr _, ForkExpr _,
                 ConsumeExpr _, TupleExpr _ -> false;
        };
    }

    private boolean hasMatchingRefinedType(Expr valueExpr, RefinedTypeExpr targetRef, RefinementEnv env) {
        Expr unwrapped = unwrapParen(valueExpr);
        if (!(unwrapped instanceof IdentExpr id)) return false;
        return hasMatchingRefinedType(env.types.get(id.name()), targetRef, valueExpr.span());
    }

    private boolean hasMatchingRefinedType(TypeExpr actualType, RefinedTypeExpr targetRef, SourceSpan span) {
        if (actualType == null) return false;
        TypeExpr expandedActual = unwrapCapability(actualType);
        if (!(expandedActual instanceof RefinedTypeExpr actualRef)) return false;
        if (actualRef.predicate() == null || targetRef.predicate() == null) return false;
        Expr actualNorm = substituteExpr(actualRef.predicate(),
            Map.of(actualRef.binderName(), new IdentExpr(targetRef.binderName(), null)));
        return actualNorm.toString().equals(targetRef.predicate().toString());
    }

    private Boolean evalPredicateHolds(String binder, Expr valueExpr, Expr pred, RefinementEnv env) {
        if (pred == null) return Boolean.TRUE;
        return switch (pred) {
            case ParenExpr p -> evalPredicateHolds(binder, valueExpr, p.inner(), env);
            case UnaryExpr u -> {
                if (u.op() == UnaryExpr.UnaryOp.NOT) {
                    Boolean inner = evalPredicateHolds(binder, valueExpr, u.operand(), env);
                    yield inner != null ? !inner : null;
                }
                yield null;
            }
            case BinaryExpr b -> switch (b.op()) {
                case AND -> {
                    Boolean l = evalPredicateHolds(binder, valueExpr, b.left(), env);
                    Boolean r = evalPredicateHolds(binder, valueExpr, b.right(), env);
                    if (Boolean.FALSE.equals(l) || Boolean.FALSE.equals(r)) yield Boolean.FALSE;
                    if (Boolean.TRUE.equals(l) && Boolean.TRUE.equals(r)) yield Boolean.TRUE;
                    yield null;
                }
                case OR -> {
                    Boolean l = evalPredicateHolds(binder, valueExpr, b.left(), env);
                    Boolean r = evalPredicateHolds(binder, valueExpr, b.right(), env);
                    if (Boolean.TRUE.equals(l) || Boolean.TRUE.equals(r)) yield Boolean.TRUE;
                    if (Boolean.FALSE.equals(l) && Boolean.FALSE.equals(r)) yield Boolean.FALSE;
                    yield null;
                }
                case EQ, NE, LT, LE, GT, GE -> {
                    Expr lhsExpr = substituteExpr(b.left(), Map.of(binder, valueExpr));
                    Expr rhsExpr = substituteExpr(b.right(), Map.of(binder, valueExpr));
                    if (isUnsupportedSmtExpr(lhsExpr, env) || isUnsupportedSmtExpr(rhsExpr, env)) {
                        yield null;
                    }
                    if (b.op() == BinaryExpr.BinaryOp.EQ) {
                        Integer lc = env.toEClass(lhsExpr);
                        Integer rc = env.toEClass(rhsExpr);
                        if (lc != null && rc != null && env.egraph.areEqual(lc, rc)) {
                            yield Boolean.TRUE;
                        }
                    }
                    Interval lv = evalInterval(lhsExpr, env);
                    Interval rv = evalInterval(rhsExpr, env);
                    if (lv.isEmpty() || rv.isEmpty()) yield null;
                    yield switch (b.op()) {
                        case EQ -> {
                            if (lv.isSingleton() && rv.isSingleton()) {
                                yield lv.lower().equals(rv.lower());
                            }
                            yield !lv.intersects(rv) ? Boolean.FALSE : null;
                        }
                        case NE -> {
                            if (!lv.intersects(rv)) yield Boolean.TRUE;
                            if (lv.isSingleton() && rv.isSingleton() && lv.lower().equals(rv.lower())) {
                                yield Boolean.FALSE;
                            }
                            yield null;
                        }
                        case LT -> {
                            if (lv.upper() != null && rv.lower() != null && lv.upper().compareTo(rv.lower()) < 0) {
                                yield Boolean.TRUE;
                            }
                            if (lv.lower() != null && rv.upper() != null && lv.lower().compareTo(rv.upper()) >= 0) {
                                yield Boolean.FALSE;
                            }
                            yield null;
                        }
                        case LE -> {
                            if (lv.upper() != null && rv.lower() != null && lv.upper().compareTo(rv.lower()) <= 0) {
                                yield Boolean.TRUE;
                            }
                            if (lv.lower() != null && rv.upper() != null && lv.lower().compareTo(rv.upper()) > 0) {
                                yield Boolean.FALSE;
                            }
                            yield null;
                        }
                        case GT -> {
                            if (lv.lower() != null && rv.upper() != null && lv.lower().compareTo(rv.upper()) > 0) {
                                yield Boolean.TRUE;
                            }
                            if (lv.upper() != null && rv.lower() != null && lv.upper().compareTo(rv.lower()) <= 0) {
                                yield Boolean.FALSE;
                            }
                            yield null;
                        }
                        case GE -> {
                            if (lv.lower() != null && rv.upper() != null && lv.lower().compareTo(rv.upper()) >= 0) {
                                yield Boolean.TRUE;
                            }
                            if (lv.upper() != null && rv.lower() != null && lv.upper().compareTo(rv.lower()) < 0) {
                                yield Boolean.FALSE;
                            }
                            yield null;
                        }
                        default -> null;
                    };
                }
                default -> null;
            };
            case LiteralExpr _, IdentExpr _, HoleExpr _, CallExpr _, FieldAccessExpr _,
                 ConstructorExpr _, IfExpr _, MatchExpr _, BlockExpr _, PropagateExpr _,
                 ForExpr _, WhileExpr _, LambdaExpr _, ScopeExpr _, ForkExpr _,
                 ConsumeExpr _, TupleExpr _ -> null;
        };
    }

    private TypeExpr substituteExprParams(TypeExpr type, Map<String, Expr> subst) {
        if (type == null || subst.isEmpty()) return type;
        return switch (type) {
            case RangeTypeExpr r -> new RangeTypeExpr(
                r.baseType(),
                substituteExpr(r.lowerBound(), subst),
                substituteExpr(r.upperBound(), subst),
                r.upperInclusive(),
                r.span()
            );
            case RefinedTypeExpr r -> new RefinedTypeExpr(
                r.binderName(), r.baseType(), substituteExpr(r.predicate(), subst), r.span());
            case TupleTypeExpr t -> new TupleTypeExpr(
                t.elements().stream().map(e -> substituteExprParams(e, subst)).toList(), t.span());
            case CapabilityTypeExpr c -> new CapabilityTypeExpr(
                c.mode(), substituteExprParams(c.inner(), subst), c.span());
            case GenericTypeExpr g -> new GenericTypeExpr(
                g.name(),
                g.typeArgs().stream().map(a -> substituteExprParams(a, subst)).toList(),
                g.span());
            case SimpleTypeExpr _, UnitTypeExpr _, CaptureSetTypeExpr _, FunctionTypeExpr _ -> type;
        };
    }

    private Expr substituteExpr(Expr expr, Map<String, Expr> subst) {
        if (expr == null) return null;
        return switch (expr) {
            case IdentExpr id -> subst.getOrDefault(id.name(), id);
            case BinaryExpr b -> new BinaryExpr(
                substituteExpr(b.left(), subst), b.op(), substituteExpr(b.right(), subst), b.span());
            case UnaryExpr u -> new UnaryExpr(u.op(), substituteExpr(u.operand(), subst), u.span());
            case ParenExpr p -> new ParenExpr(substituteExpr(p.inner(), subst), p.span());
            case CallExpr c -> new CallExpr(
                substituteExpr(c.callee(), subst),
                c.typeArgs(),
                c.args().stream().map(a -> substituteExpr(a, subst)).toList(),
                c.span());
            case FieldAccessExpr fa -> new FieldAccessExpr(
                substituteExpr(fa.object(), subst), fa.fieldName(), fa.span());
            case LiteralExpr _, HoleExpr _, ConstructorExpr _, IfExpr _, MatchExpr _,
                 BlockExpr _, PropagateExpr _, ForExpr _, WhileExpr _, LambdaExpr _,
                 ScopeExpr _, ForkExpr _, ConsumeExpr _, TupleExpr _ -> expr;
        };
    }

    private enum Monotonicity { NON_DECREASING, NON_INCREASING, ARBITRARY }

    private record LoopUpdate(Monotonicity monotonicity, BigInteger maxStep) {
        static final LoopUpdate ARBITRARY = new LoopUpdate(Monotonicity.ARBITRARY, null);

        static LoopUpdate inc(BigInteger step) {
            return new LoopUpdate(Monotonicity.NON_DECREASING, step);
        }

        static LoopUpdate dec(BigInteger step) {
            return new LoopUpdate(Monotonicity.NON_INCREASING, step);
        }

        static LoopUpdate sequence(LoopUpdate first, LoopUpdate second) {
            if (first == null) return second;
            if (second == null) return first;
            if (first.monotonicity == second.monotonicity && first.monotonicity != Monotonicity.ARBITRARY) {
                BigInteger summed = (first.maxStep != null && second.maxStep != null)
                    ? first.maxStep.add(second.maxStep)
                    : null;
                return new LoopUpdate(first.monotonicity, summed);
            }
            return ARBITRARY;
        }

        static LoopUpdate branchJoin(LoopUpdate a, LoopUpdate b) {
            if (a == null && b == null) return null;
            if (a == null) {
                return b.monotonicity == Monotonicity.ARBITRARY ? ARBITRARY : b;
            }
            if (b == null) {
                return a.monotonicity == Monotonicity.ARBITRARY ? ARBITRARY : a;
            }
            if (a.monotonicity == b.monotonicity && a.monotonicity != Monotonicity.ARBITRARY) {
                BigInteger max = (a.maxStep != null && b.maxStep != null)
                    ? a.maxStep.max(b.maxStep)
                    : null;
                return new LoopUpdate(a.monotonicity, max);
            }
            return ARBITRARY;
        }

        LoopUpdate unboundedStep() {
            return monotonicity == Monotonicity.ARBITRARY ? ARBITRARY : new LoopUpdate(monotonicity, null);
        }
    }

    private Map<String, LoopUpdate> analyzeLoopUpdates(BlockExpr body) {
        if (body == null) return Map.of();
        return analyzeBlockLoopUpdates(body, new LinkedHashMap<>(), new LinkedHashSet<>());
    }

    private void mergeSeq(Map<String, LoopUpdate> target, Map<String, LoopUpdate> delta) {
        for (var e : delta.entrySet()) {
            target.merge(e.getKey(), e.getValue(), LoopUpdate::sequence);
        }
    }

    private Map<String, LoopUpdate> joinBranchUpdates(List<Map<String, LoopUpdate>> branches) {
        Map<String, LoopUpdate> joined = new LinkedHashMap<>();
        if (branches.isEmpty()) return joined;
        Set<String> allKeys = new LinkedHashSet<>();
        for (var br : branches) {
            allKeys.addAll(br.keySet());
        }
        for (String key : allKeys) {
            LoopUpdate acc = branches.get(0).get(key);
            for (int i = 1; i < branches.size(); i++) {
                acc = LoopUpdate.branchJoin(acc, branches.get(i).get(key));
            }
            if (acc != null) {
                joined.put(key, acc);
            }
        }
        return joined;
    }

    private void invalidateAliasesFor(String writtenVar, Map<String, String> aliases) {
        aliases.remove(writtenVar);
        aliases.entrySet().removeIf(e -> writtenVar.equals(e.getValue()));
    }

    private void mergeExprUpdatesAndInvalidate(
        Map<String, LoopUpdate> target,
        Map<String, LoopUpdate> delta,
        Map<String, String> aliases
    ) {
        mergeSeq(target, delta);
        for (String written : delta.keySet()) {
            invalidateAliasesFor(written, aliases);
        }
    }

    private Map<String, LoopUpdate> analyzeBlockLoopUpdates(
        BlockExpr block,
        Map<String, String> incomingAliases,
        Set<String> outerLocals
    ) {
        Map<String, LoopUpdate> updates = new LinkedHashMap<>();
        if (block == null) return updates;
        Map<String, String> aliases = new LinkedHashMap<>(incomingAliases);
        Set<String> locals = new LinkedHashSet<>(outerLocals);
        for (var stmt : block.statements()) {
            switch (stmt) {
                case ValStmt v -> {
                    mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(v.initializer(), aliases, locals), aliases);
                    Expr unwrapped = unwrapParen(v.initializer());
                    if (unwrapped instanceof IdentExpr id && !locals.contains(id.name())) {
                        aliases.put(v.name(), aliases.getOrDefault(id.name(), id.name()));
                    } else if (unwrapped instanceof IdentExpr id && aliases.containsKey(id.name())) {
                        aliases.put(v.name(), aliases.get(id.name()));
                    } else {
                        aliases.remove(v.name());
                    }
                    locals.add(v.name());
                }
                case LetStmt l -> {
                    mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(l.initializer(), aliases, locals), aliases);
                    Expr unwrapped = unwrapParen(l.initializer());
                    if (unwrapped instanceof IdentExpr id && !locals.contains(id.name())) {
                        aliases.put(l.name(), aliases.getOrDefault(id.name(), id.name()));
                    } else if (unwrapped instanceof IdentExpr id && aliases.containsKey(id.name())) {
                        aliases.put(l.name(), aliases.get(id.name()));
                    } else {
                        aliases.remove(l.name());
                    }
                    locals.add(l.name());
                }
                case VarStmt v -> {
                    mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(v.initializer(), aliases, locals), aliases);
                    locals.add(v.name());
                    aliases.remove(v.name());
                }
                case TupleDestructureStmt td -> {
                    mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(td.initializer(), aliases, locals), aliases);
                    for (String n : td.names()) {
                        locals.add(n);
                        aliases.remove(n);
                    }
                }
                case AssignStmt assign -> {
                    mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(assign.value(), aliases, locals), aliases);
                    if (!locals.contains(assign.name())) {
                        LoopUpdate u = classifyUpdate(assign.name(), assign.value(), aliases);
                        updates.merge(assign.name(), u, LoopUpdate::sequence);
                    }
                    invalidateAliasesFor(assign.name(), aliases);
                }
                case ReturnStmt r -> {
                    if (r.value() != null) {
                        mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(r.value(), aliases, locals), aliases);
                    }
                }
                case ExprStmt es -> mergeExprUpdatesAndInvalidate(
                    updates, analyzeExprLoopUpdates(es.expr(), aliases, locals), aliases);
                case InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
            }
        }
        if (block.tailExpr() != null) {
            mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(block.tailExpr(), aliases, locals), aliases);
        }
        return updates;
    }

    private Map<String, LoopUpdate> analyzeExprLoopUpdates(
        Expr expr,
        Map<String, String> aliases,
        Set<String> locals
    ) {
        Map<String, LoopUpdate> updates = new LinkedHashMap<>();
        if (expr == null) return updates;
        Map<String, String> curAliases = new LinkedHashMap<>(aliases);
        switch (expr) {
            case IfExpr ifE -> {
                mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(ifE.condition(), curAliases, locals), curAliases);
                Map<String, LoopUpdate> thenUp = analyzeBlockLoopUpdates(ifE.thenBranch(), curAliases, locals);
                Map<String, LoopUpdate> elseUp = ifE.elseBranch() instanceof BlockExpr eb
                    ? analyzeBlockLoopUpdates(eb, curAliases, locals)
                    : (ifE.elseBranch() != null
                        ? analyzeExprLoopUpdates(ifE.elseBranch(), curAliases, locals)
                        : Map.of());
                mergeSeq(updates, joinBranchUpdates(List.of(thenUp, elseUp)));
            }
            case MatchExpr m -> {
                mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(m.scrutinee(), curAliases, locals), curAliases);
                List<Map<String, LoopUpdate>> armUpdates = new ArrayList<>();
                for (var arm : m.arms()) {
                    Set<String> patLocals = new LinkedHashSet<>();
                    collectPatternLocals(arm.pattern(), patLocals);
                    Set<String> armLocals = new LinkedHashSet<>(locals);
                    armLocals.addAll(patLocals);
                    Map<String, String> armAliases = new LinkedHashMap<>(curAliases);
                    for (String patVar : patLocals) {
                        armAliases.remove(patVar);
                    }
                    Map<String, LoopUpdate> armUp = arm.body() instanceof BlockExpr eb
                        ? analyzeBlockLoopUpdates(eb, armAliases, armLocals)
                        : analyzeExprLoopUpdates(arm.body(), armAliases, armLocals);
                    armUpdates.add(armUp);
                }
                mergeSeq(updates, joinBranchUpdates(armUpdates));
            }
            case WhileExpr w -> {
                // Nested loop may run arbitrarily many times per outer iteration: pre-loop aliases are invalid and step is unbounded
                Map<String, LoopUpdate> inner = analyzeExprLoopUpdates(w.condition(), Map.of(), locals);
                mergeSeq(inner, analyzeBlockLoopUpdates(w.body(), Map.of(), locals));
                for (var e : inner.entrySet()) {
                    updates.merge(e.getKey(), e.getValue().unboundedStep(), LoopUpdate::sequence);
                }
            }
            case ForExpr f -> {
                mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(f.iterable(), curAliases, locals), curAliases);
                Set<String> loopLocals = new LinkedHashSet<>(locals);
                loopLocals.add(f.varName());
                Map<String, LoopUpdate> inner = analyzeBlockLoopUpdates(f.body(), Map.of(), loopLocals);
                for (var e : inner.entrySet()) {
                    updates.merge(e.getKey(), e.getValue().unboundedStep(), LoopUpdate::sequence);
                }
            }
            case BlockExpr b -> mergeSeq(updates, analyzeBlockLoopUpdates(b, curAliases, locals));
            case ScopeExpr s -> mergeSeq(updates, analyzeBlockLoopUpdates(s.body(), curAliases, locals));
            case ForkExpr f -> {
                Map<String, LoopUpdate> inner = analyzeBlockLoopUpdates(f.body(), Map.of(), locals);
                for (String k : inner.keySet()) {
                    updates.put(k, LoopUpdate.ARBITRARY);
                }
            }
            case BinaryExpr b -> {
                mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(b.left(), curAliases, locals), curAliases);
                Map<String, LoopUpdate> rhsUp = analyzeExprLoopUpdates(b.right(), curAliases, locals);
                if (b.op() == BinaryExpr.BinaryOp.AND || b.op() == BinaryExpr.BinaryOp.OR) {
                    mergeSeq(updates, joinBranchUpdates(List.of(rhsUp, Map.of())));
                } else {
                    mergeSeq(updates, rhsUp);
                }
            }
            case UnaryExpr u -> mergeSeq(updates, analyzeExprLoopUpdates(u.operand(), curAliases, locals));
            case ParenExpr p -> mergeSeq(updates, analyzeExprLoopUpdates(p.inner(), curAliases, locals));
            case PropagateExpr p -> mergeSeq(updates, analyzeExprLoopUpdates(p.inner(), curAliases, locals));
            case ConsumeExpr c -> mergeSeq(updates, analyzeExprLoopUpdates(c.target(), curAliases, locals));
            case FieldAccessExpr fa -> mergeSeq(updates, analyzeExprLoopUpdates(fa.object(), curAliases, locals));
            case CallExpr c -> {
                mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(c.callee(), curAliases, locals), curAliases);
                for (var a : c.args()) {
                    mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(a, curAliases, locals), curAliases);
                }
            }
            case TupleExpr t -> {
                for (var e : t.elements()) {
                    mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(e, curAliases, locals), curAliases);
                }
            }
            case ConstructorExpr c -> {
                for (var f : c.fields()) {
                    mergeExprUpdatesAndInvalidate(updates, analyzeExprLoopUpdates(f.value(), curAliases, locals), curAliases);
                }
            }
            case LambdaExpr l -> {
                Set<String> lambdaLocals = new LinkedHashSet<>(locals);
                for (var p : l.params()) {
                    lambdaLocals.add(p.name());
                }
                Map<String, LoopUpdate> inner = analyzeBlockLoopUpdates(l.body(), Map.of(), lambdaLocals);
                for (String k : inner.keySet()) {
                    updates.put(k, LoopUpdate.ARBITRARY);
                }
            }
            case LiteralExpr _, IdentExpr _, HoleExpr _ -> {}
        }
        return updates;
    }

    private void collectPatternLocals(Pattern pattern, Set<String> out) {
        if (pattern == null) return;
        switch (pattern) {
            case BindingPattern bp -> out.add(bp.name());
            case ConstructorPattern cp -> {
                for (var f : cp.fields()) {
                    if (f.pattern() != null) {
                        collectPatternLocals(f.pattern(), out);
                    } else if (f.name() != null) {
                        out.add(f.name());
                    }
                }
            }
            case WildcardPattern _, LiteralPattern _ -> {}
        }
    }

    private LoopUpdate classifyUpdate(String varName, Expr rhs, Map<String, String> aliases) {
        Expr unwrapped = rhs;
        while (unwrapped instanceof ParenExpr p) unwrapped = p.inner();
        if (unwrapped instanceof BinaryExpr b) {
            Expr left = b.left();
            Expr right = b.right();
            while (left instanceof ParenExpr p) left = p.inner();
            while (right instanceof ParenExpr p) right = p.inner();
            if (left instanceof IdentExpr id && right instanceof LiteralExpr lit && lit.value() instanceof Number n) {
                String lhsRoot = aliases.getOrDefault(id.name(), id.name());
                if (lhsRoot.equals(varName)) {
                    BigInteger delta = BigInteger.valueOf(n.longValue());
                    if (b.op() == BinaryExpr.BinaryOp.ADD && delta.signum() >= 0) {
                        return LoopUpdate.inc(delta);
                    }
                    if (b.op() == BinaryExpr.BinaryOp.SUB && delta.signum() >= 0) {
                        return LoopUpdate.dec(delta);
                    }
                }
            } else if (b.op() == BinaryExpr.BinaryOp.ADD
                && right instanceof IdentExpr id && left instanceof LiteralExpr lit && lit.value() instanceof Number n) {
                String rhsRoot = aliases.getOrDefault(id.name(), id.name());
                if (rhsRoot.equals(varName)) {
                    BigInteger delta = BigInteger.valueOf(n.longValue());
                    if (delta.signum() >= 0) {
                        return LoopUpdate.inc(delta);
                    }
                }
            }
        }
        return LoopUpdate.ARBITRARY;
    }

    private String baseTypeName(TypeExpr t) {
        if (t == null) return "";
        return switch (t) {
            case SimpleTypeExpr s -> s.name();
            case GenericTypeExpr g -> g.name();
            case RangeTypeExpr r -> baseTypeName(r.baseType());
            case RefinedTypeExpr r -> baseTypeName(r.baseType());
            case CapabilityTypeExpr c -> baseTypeName(c.inner());
            case UnitTypeExpr _ -> "Unit";
            case CaptureSetTypeExpr _, FunctionTypeExpr _, TupleTypeExpr _ -> t.toString();
        };
    }

    private TypeExpr inferTypeExprForRefinement(Expr expr, RefinementEnv env) {
        if (expr == null) return null;
        TypeExpr recorded = typedProgram.typeOf(expr);
        if (recorded != null) {
            TypeExpr unwrapped = typedProgram.normalizer().unwrapToCarrier(recorded);
            String base = baseTypeName(unwrapped);
            if (!base.isEmpty() && !base.equals("_")) {
                return unwrapped;
            }
        }
        return switch (expr) {
            case IdentExpr id -> env != null && env.types.containsKey(id.name())
                ? typedProgram.normalizer().unwrapToCarrier(env.types.get(id.name()))
                : null;
            case ParenExpr p -> inferTypeExprForRefinement(p.inner(), env);
            case ConsumeExpr c -> inferTypeExprForRefinement(c.target(), env);
            case FieldAccessExpr fa -> {
                TypeExpr owner = inferTypeExprForRefinement(fa.object(), env);
                TypeExpr ft = owner != null ? typedProgram.resolveFieldType(owner, fa.fieldName()) : null;
                yield ft != null ? typedProgram.normalizer().unwrapToCarrier(ft) : null;
            }
            case LiteralExpr lit -> switch (lit.kind()) {
                case INT -> new SimpleTypeExpr("Int", lit.span());
                case LONG -> new SimpleTypeExpr("Long", lit.span());
                case FLOAT -> new SimpleTypeExpr("Float", lit.span());
                case DOUBLE -> new SimpleTypeExpr("Double", lit.span());
                case BOOL -> new SimpleTypeExpr("Bool", lit.span());
                case STRING -> new SimpleTypeExpr("String", lit.span());
                case UNIT -> new UnitTypeExpr(lit.span());
            };
            case HoleExpr _, UnaryExpr _, BinaryExpr _, CallExpr _, ConstructorExpr _, IfExpr _,
                 MatchExpr _, BlockExpr _, PropagateExpr _, ForExpr _, WhileExpr _,
                 LambdaExpr _, ScopeExpr _, ForkExpr _, TupleExpr _ -> null;
        };
    }

    private String inferBaseTypeName(Expr expr, RefinementEnv env) {
        if (expr == null) return null;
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
            case IdentExpr id -> {
                if (env != null && env.types.containsKey(id.name())) {
                    TypeExpr unwrapped = typedProgram.normalizer().unwrapToCarrier(env.types.get(id.name()));
                    String base = baseTypeName(unwrapped);
                    yield (!base.isEmpty() && !base.equals("_")) ? base : null;
                }
                TypeExpr t = typedProgram.typeOf(id);
                if (t == null) yield null;
                String base = baseTypeName(typedProgram.normalizer().unwrapToCarrier(t));
                yield (!base.isEmpty() && !base.equals("_")) ? base : null;
            }
            case ParenExpr p -> inferBaseTypeName(p.inner(), env);
            case ConsumeExpr c -> inferBaseTypeName(c.target(), env);
            case UnaryExpr u -> u.op() == UnaryExpr.UnaryOp.NOT ? "Bool" : inferBaseTypeName(u.operand(), env);
            case BinaryExpr b -> switch (b.op()) {
                case EQ, NE, LT, LE, GT, GE, AND, OR -> "Bool";
                default -> inferBaseTypeName(b.left(), env);
            };
            case FieldAccessExpr fa -> {
                TypeExpr t = typedProgram.typeOf(fa);
                if (t != null) {
                    String base = baseTypeName(typedProgram.normalizer().unwrapToCarrier(t));
                    if (!base.isEmpty() && !base.equals("_")) yield base;
                }
                TypeExpr owner = inferTypeExprForRefinement(fa.object(), env);
                TypeExpr ft = owner != null ? typedProgram.resolveFieldType(owner, fa.fieldName()) : null;
                if (ft == null) yield null;
                String base = baseTypeName(typedProgram.normalizer().unwrapToCarrier(ft));
                yield (!base.isEmpty() && !base.equals("_")) ? base : null;
            }
            case CallExpr c -> {
                TypeExpr t = typedProgram.typeOf(c);
                if (t != null) {
                    String base = baseTypeName(typedProgram.normalizer().unwrapToCarrier(t));
                    if (!base.isEmpty() && !base.equals("_")) yield base;
                }
                Expr rawCallee = c.callee();
                while (rawCallee instanceof ParenExpr p) rawCallee = p.inner();
                boolean localIdent = rawCallee instanceof IdentExpr id && env != null && env.types.containsKey(id.name());
                FnDecl resolved = !localIdent ? typedProgram.resolveCallTarget(c) : null;
                if (resolved == null && !localIdent) {
                    if (rawCallee instanceof IdentExpr id) {
                        if (activeRefinementModule != null && !activeRefinementModule.isEmpty()) {
                            resolved = typedProgram.qualifiedFnDecls().get(activeRefinementModule + "." + id.name());
                        }
                        if (resolved == null) {
                            resolved = fnDecls.get(id.name());
                        }
                    } else if (rawCallee instanceof FieldAccessExpr fa) {
                        String qPath = extractQualifiedPath(fa);
                        if (qPath != null) {
                            resolved = typedProgram.qualifiedFnDecls().get(qPath);
                        }
                    }
                }
                if (resolved != null) {
                    String base = baseTypeName(typedProgram.normalizer().unwrapToCarrier(resolved.returnType()));
                    yield (!base.isEmpty() && !base.equals("_")) ? base : null;
                }
                if (rawCallee instanceof IdentExpr id && localIdent) {
                    TypeExpr calleeT = typedProgram.normalizer().unwrapToCarrier(env.types.get(id.name()));
                    if (calleeT instanceof FunctionTypeExpr fnType) {
                        String base = baseTypeName(typedProgram.normalizer().unwrapToCarrier(fnType.returnType()));
                        yield (!base.isEmpty() && !base.equals("_")) ? base : null;
                    }
                }
                if (rawCallee instanceof FieldAccessExpr fa) {
                    String method = fa.fieldName();
                    if (fa.object() instanceof IdentExpr objId
                        && "String".equals(objId.name())
                        && (env == null || !env.types.containsKey(objId.name()))) {
                        yield switch (method) {
                            case "join" -> "String";
                            case "parseInt", "parseLong", "parseDouble" -> "Option";
                            default -> null;
                        };
                    }
                    if (fa.object() instanceof IdentExpr objId
                        && "List".equals(objId.name())
                        && (env == null || !env.types.containsKey(objId.name()))) {
                        yield switch (method) {
                            case "map", "filter", "append", "concat", "reverse" -> "List";
                            default -> null;
                        };
                    }
                    yield switch (method) {
                        case "toInt" -> "Int";
                        case "toLong" -> "Long";
                        case "toFloat" -> "Float";
                        case "toDouble" -> "Double";
                        case "toString", "toJson" -> "String";
                        case "isNaN", "isInfinite" -> "Bool";
                        default -> {
                            String recvBase = inferBaseTypeName(fa.object(), env);
                            if ("String".equals(recvBase)) {
                                yield switch (method) {
                                    case "length" -> "Int";
                                    case "isEmpty", "contains", "startsWith", "endsWith" -> "Bool";
                                    case "trim", "toUpperCase", "toLowerCase", "replace", "toString" -> "String";
                                    case "split" -> "List";
                                    case "substring", "indexOf" -> "Option";
                                    default -> null;
                                };
                            }
                            if ("List".equals(recvBase)) {
                                yield switch (method) {
                                    case "length" -> "Int";
                                    case "isEmpty", "contains" -> "Bool";
                                    case "get", "head" -> "Option";
                                    case "append", "concat", "reverse", "filter" -> "List";
                                    default -> null;
                                };
                            }
                            TypeExpr owner = inferTypeExprForRefinement(fa.object(), env);
                            TypeExpr ft = owner != null ? typedProgram.resolveFieldType(owner, method) : null;
                            if (ft != null) {
                                TypeExpr unwrappedFt = typedProgram.normalizer().unwrapToCarrier(ft);
                                if (unwrappedFt instanceof FunctionTypeExpr fnType) {
                                    String base = baseTypeName(typedProgram.normalizer().unwrapToCarrier(fnType.returnType()));
                                    yield (!base.isEmpty() && !base.equals("_")) ? base : null;
                                }
                            }
                            yield null;
                        }
                    };
                }
                yield null;
            }
            case HoleExpr _, ConstructorExpr _, IfExpr _,
                 MatchExpr _, BlockExpr _, PropagateExpr _, ForExpr _, WhileExpr _,
                 LambdaExpr _, ScopeExpr _, ForkExpr _, TupleExpr _ -> {
                TypeExpr t = typedProgram.typeOf(expr);
                if (t == null) yield null;
                String base = baseTypeName(typedProgram.normalizer().unwrapToCarrier(t));
                yield (!base.isEmpty() && !base.equals("_")) ? base : null;
            }
        };
    }

    private boolean isUnsupportedSmtCarrier(TypeExpr type) {
        if (type == null) return false;
        TypeExpr carrier = typedProgram.normalizer().unwrapToCarrier(type);
        return carrier instanceof SimpleTypeExpr s
            && (s.name().equals("Float") || s.name().equals("Double") || s.name().equals("String"));
    }

    private boolean isUnsupportedSmtExpr(Expr expr, RefinementEnv env) {
        if (expr == null) return false;
        if (isUnsupportedSmtCarrier(typedProgram.typeOf(expr))) return true;
        return switch (expr) {
            case LiteralExpr lit -> lit.kind() == LiteralExpr.LiteralKind.FLOAT
                || lit.kind() == LiteralExpr.LiteralKind.DOUBLE
                || lit.kind() == LiteralExpr.LiteralKind.STRING;
            case IdentExpr id -> env != null && isUnsupportedSmtCarrier(env.types.get(id.name()));
            case ParenExpr p -> isUnsupportedSmtExpr(p.inner(), env);
            case UnaryExpr u -> u.op() == UnaryExpr.UnaryOp.NEG && isUnsupportedSmtExpr(u.operand(), env);
            case BinaryExpr b -> switch (b.op()) {
                case ADD, SUB, MUL, DIV, MOD, EQ, NE, LT, LE, GT, GE ->
                    isUnsupportedSmtExpr(b.left(), env) || isUnsupportedSmtExpr(b.right(), env);
                case AND, OR -> false;
            };
            case HoleExpr _, CallExpr _, FieldAccessExpr _, ConstructorExpr _, IfExpr _,
                 MatchExpr _, BlockExpr _, PropagateExpr _, ForExpr _, WhileExpr _,
                 LambdaExpr _, ScopeExpr _, ForkExpr _, ConsumeExpr _, TupleExpr _ -> {
                String base = env != null ? inferBaseTypeName(expr, env) : null;
                yield "Float".equals(base) || "Double".equals(base) || "String".equals(base);
            }
        };
    }

    private BitWidth bitWidthOf(TypeExpr t) {
        String base = baseTypeName(t);
        if (base.equals("Int")) return BitWidth.INT32;
        if (base.equals("Long")) return BitWidth.LONG64;
        return BitWidth.UNBOUNDED;
    }

    private void recordSecretIfApplicable(String name, TypeExpr t) {
        if (SecretRedactor.isSecretVariableName(name)) {
            secretVars.add(name);
        }
        if (t != null && baseTypeName(t).equals("Secret")) {
            secretVars.add(name);
        }
    }

    private boolean blockAlwaysReturns(BlockExpr block) {
        if (block == null) return false;
        for (var st : block.statements()) {
            if (st instanceof ReturnStmt) return true;
            if (st instanceof ExprStmt es && exprAlwaysReturns(es.expr())) return true;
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

    private record EvalValue(
        Interval interval,
        TypeExpr type,
        List<TupleElementInfo> tupleElements,
        Integer eclass
    ) {
        static final EvalValue TOP = new EvalValue(Interval.top(), null, null, null);
        static final EvalValue EMPTY = new EvalValue(Interval.empty(), null, null, null);

        TupleElementInfo toElementInfo() {
            return new TupleElementInfo(
                interval != null ? interval : Interval.top(),
                type,
                tupleElements
            );
        }
    }

    private record TupleElementInfo(
        Interval interval,
        TypeExpr type,
        List<TupleElementInfo> nestedElements
    ) {}

    private record SavedBinding(
        TypeExpr type,
        Interval interval,
        boolean mutable,
        Integer varClass,
        List<TupleElementInfo> tupleElements
    ) {}

    private int egraphVersionCounter = 0;

    private final class RefinementEnv {
        final Map<String, TypeExpr> types = new LinkedHashMap<>();
        final Map<String, Interval> intervals = new LinkedHashMap<>();
        final Set<String> mutableVars = new LinkedHashSet<>();
        EGraph egraph = new EGraph();
        final Map<String, Integer> varClasses = new LinkedHashMap<>();
        final Map<String, List<TupleElementInfo>> tupleElements = new LinkedHashMap<>();
        IntervalDomain diff = new IntervalDomain();

        RefinementEnv copy() {
            RefinementEnv c = new RefinementEnv();
            c.types.putAll(this.types);
            c.intervals.putAll(this.intervals);
            c.mutableVars.addAll(this.mutableVars);
            c.egraph = this.egraph.copy();
            c.varClasses.putAll(this.varClasses);
            c.tupleElements.putAll(this.tupleElements);
            c.diff = this.diff.copy();
            return c;
        }

        void copyFrom(RefinementEnv other) {
            this.types.clear();
            this.types.putAll(other.types);
            this.intervals.clear();
            this.intervals.putAll(other.intervals);
            this.mutableVars.clear();
            this.mutableVars.addAll(other.mutableVars);
            this.egraph = other.egraph.copy();
            this.varClasses.clear();
            this.varClasses.putAll(other.varClasses);
            this.tupleElements.clear();
            this.tupleElements.putAll(other.tupleElements);
            this.diff = other.diff.copy();
        }

        boolean hasBinding(String name) {
            return types.containsKey(name)
                || intervals.containsKey(name)
                || varClasses.containsKey(name)
                || tupleElements.containsKey(name);
        }

        SavedBinding snapshotBinding(String name) {
            return new SavedBinding(
                types.get(name),
                intervals.get(name),
                mutableVars.contains(name),
                varClasses.get(name),
                tupleElements.get(name)
            );
        }

        void restoreBinding(String name, SavedBinding saved) {
            if (saved.type() != null) {
                types.put(name, saved.type());
            } else {
                types.remove(name);
            }
            if (saved.interval() != null) {
                intervals.put(name, saved.interval());
                diff.assignInterval(name, saved.interval());
            } else {
                intervals.remove(name);
            }
            if (saved.mutable()) {
                mutableVars.add(name);
            } else {
                mutableVars.remove(name);
            }
            if (saved.varClass() != null) {
                varClasses.put(name, saved.varClass());
            } else {
                varClasses.remove(name);
            }
            if (saved.tupleElements() != null) {
                tupleElements.put(name, saved.tupleElements());
            } else {
                tupleElements.remove(name);
            }
        }

        void removeLocalBinding(String name) {
            types.remove(name);
            intervals.remove(name);
            mutableVars.remove(name);
            varClasses.remove(name);
            tupleElements.remove(name);
        }

        void setTupleElements(String name, List<TupleElementInfo> elems) {
            if (elems != null) {
                tupleElements.put(name, elems);
            } else {
                tupleElements.remove(name);
            }
        }

        void resetTupleElementsOnWidening(String name) {
            TypeExpr t = types.get(name);
            if (t != null) {
                TypeExpr exp = unwrapCapability(t);
                if (exp instanceof TupleTypeExpr tt) {
                    tupleElements.put(name, tupleElementsFromType(tt, this));
                    return;
                }
            }
            tupleElements.remove(name);
        }

        void invalidateEClass(String name) {
            varClasses.put(name, egraph.addVar(name + "$v" + (++egraphVersionCounter)));
        }

        void joinFrom(RefinementEnv a, RefinementEnv b) {
            joinAll(List.of(a, b));
        }

        void joinAll(List<RefinementEnv> branches) {
            if (branches == null || branches.isEmpty()) return;
            for (var key : new LinkedHashSet<>(this.intervals.keySet())) {
                Interval prevInterval = this.intervals.get(key);
                Integer prevClass = this.varClasses.get(key);
                Interval joined = Interval.empty();
                boolean mutated = false;
                for (RefinementEnv br : branches) {
                    Interval bi = br.intervals.getOrDefault(key, Interval.top());
                    joined = joined.join(bi);
                    if (!Objects.equals(prevInterval, bi) || !Objects.equals(prevClass, br.varClasses.get(key))) {
                        mutated = true;
                    }
                }
                this.intervals.put(key, joined);
                if (mutated) {
                    invalidateEClass(key);
                }
            }
            for (var key : new LinkedHashSet<>(this.tupleElements.keySet())) {
                List<TupleElementInfo> joinedTuple = branches.get(0).tupleElements.get(key);
                for (int i = 1; i < branches.size(); i++) {
                    joinedTuple = joinTupleElements(joinedTuple, branches.get(i).tupleElements.get(key));
                }
                if (joinedTuple != null) {
                    this.tupleElements.put(key, joinedTuple);
                } else {
                    this.tupleElements.remove(key);
                }
            }
            IntervalDomain joinedDiff = branches.get(0).diff.copy();
            for (int i = 1; i < branches.size(); i++) {
                joinedDiff = joinedDiff.join(branches.get(i).diff);
            }
            this.diff = joinedDiff;
        }

        void bind(String name, TypeExpr type, Interval interval, boolean isMutable) {
            TypeExpr resolved = type != null ? typedProgram.resolveAlias(type) : null;
            TypeExpr unwrapped = unwrapCapability(resolved);
            Interval effective = interval != null ? interval : Interval.top();
            if (unwrapped instanceof RangeTypeExpr || unwrapped instanceof RefinedTypeExpr) {
                Interval typeInterval = intervalForType(unwrapped, this);
                if (!typeInterval.isUnbounded()) {
                    effective = effective.meet(typeInterval);
                }
            } else if (unwrapped != null && effective.isUnbounded()) {
                Interval typeInterval = intervalForType(unwrapped, this);
                if (!typeInterval.isUnbounded()) {
                    effective = typeInterval;
                }
            }
            if (resolved != null) types.put(name, resolved);
            else types.remove(name);
            intervals.put(name, effective);
            if (isMutable) mutableVars.add(name);
            else mutableVars.remove(name);
            varClasses.put(name, egraph.addVar(name + "$b" + (++egraphVersionCounter)));
            tupleElements.remove(name);
            diff.assignInterval(name, effective);
            if (unwrapped instanceof RangeTypeExpr range) {
                Expr loExpr = unwrapParen(range.lowerBound());
                Expr hiExpr = unwrapParen(range.upperBound());
                if (loExpr instanceof IdentExpr loId && !loId.name().equals(name)) {
                    diff.addSymbolicLowerBound(name, loId.name(), BigInteger.ZERO);
                }
                if (hiExpr instanceof IdentExpr hiId && !hiId.name().equals(name)) {
                    diff.addSymbolicUpperBound(name, hiId.name(),
                        range.upperInclusive() ? BigInteger.ZERO : BigInteger.ONE.negate());
                }
            }
        }

        void equate(String varName, Expr expr) {
            if (isUnsupportedSmtCarrier(types.get(varName)) || isUnsupportedSmtExpr(expr, this)) {
                return;
            }
            Integer lhs = varClasses.get(varName);
            Integer rhs = toEClass(expr);
            if (lhs != null && rhs != null) {
                egraph.union(lhs, rhs);
            }
            if (expr instanceof IdentExpr rhsId) {
                diff.addDifferenceBound(varName, rhsId.name(), BigInteger.ZERO);
                diff.addDifferenceBound(rhsId.name(), varName, BigInteger.ZERO);
            }
        }

        private Integer toEClass(Expr expr) {
            if (expr == null || isUnsupportedSmtExpr(expr, this)) return null;
            return switch (expr) {
                case IdentExpr id -> varClasses.computeIfAbsent(id.name(), egraph::addVar);
                case LiteralExpr lit -> {
                    if (lit.value() instanceof Number n) yield egraph.addConst(n.longValue());
                    if (lit.value() instanceof Boolean b) yield egraph.addConst(b);
                    yield null;
                }
                case ParenExpr p -> toEClass(p.inner());
                case BinaryExpr b -> {
                    Integer l = toEClass(b.left());
                    Integer r = toEClass(b.right());
                    if (l != null && r != null) {
                        if (b.op() == BinaryExpr.BinaryOp.ADD || b.op() == BinaryExpr.BinaryOp.MUL) {
                            yield egraph.addCommutativeApp(b.op().name(), l, r);
                        }
                        yield egraph.addApp(b.op().name(), l, r);
                    }
                    yield null;
                }
                case CallExpr c -> {
                    String retBase = inferBaseTypeName(c, this);
                    if ("Float".equals(retBase) || "Double".equals(retBase) || "String".equals(retBase)) {
                        yield null;
                    }
                    FnDecl resolved = typedProgram.resolveCallTarget(c);
                    if (resolved == null && c.callee() instanceof IdentExpr id) {
                        if (activeRefinementModule != null && !activeRefinementModule.isEmpty()) {
                            resolved = typedProgram.qualifiedFnDecls().get(activeRefinementModule + "." + id.name());
                        }
                        if (resolved == null) {
                            resolved = fnDecls.get(id.name());
                        }
                    } else if (resolved == null && c.callee() instanceof FieldAccessExpr fa) {
                        String qPath = extractQualifiedPath(fa);
                        if (qPath != null) {
                            resolved = typedProgram.qualifiedFnDecls().get(qPath);
                        }
                    }
                    if (resolved != null && isUnsupportedSmtCarrier(resolved.returnType())) {
                        yield null;
                    }
                    if (resolved != null || c.callee() instanceof IdentExpr) {
                        int[] argClasses = new int[c.args().size()];
                        for (int i = 0; i < c.args().size(); i++) {
                            Integer ac = toEClass(c.args().get(i));
                            if (ac == null) yield null;
                            argClasses[i] = ac;
                        }
                        String fnSym = resolved != null
                            ? typedProgram.qualifiedName(resolved)
                            : ((IdentExpr) c.callee()).name();
                        yield egraph.addApp(fnSym, argClasses);
                    }
                    yield null;
                }
                case HoleExpr _, UnaryExpr _, FieldAccessExpr _, ConstructorExpr _, IfExpr _,
                     MatchExpr _, BlockExpr _, PropagateExpr _, ForExpr _, WhileExpr _,
                     LambdaExpr _, ScopeExpr _, ForkExpr _, ConsumeExpr _, TupleExpr _ -> null;
            };
        }

        void narrow(Expr cond, boolean truth) {
            if (cond == null) return;
            switch (cond) {
                case ParenExpr p -> narrow(p.inner(), truth);
                case UnaryExpr u -> {
                    if (u.op() == UnaryExpr.UnaryOp.NOT) {
                        narrow(u.operand(), !truth);
                    }
                }
                case BinaryExpr b -> {
                    if (truth && b.op() == BinaryExpr.BinaryOp.AND) {
                        narrow(b.left(), true);
                        narrow(b.right(), true);
                        return;
                    }
                    if (!truth && b.op() == BinaryExpr.BinaryOp.OR) {
                        narrow(b.left(), false);
                        narrow(b.right(), false);
                        return;
                    }
                    BinaryExpr.BinaryOp effOp = truth ? b.op() : negateOp(b.op());
                    if (effOp == null) return;
                    if (isUnsupportedSmtExpr(b.left(), this) || isUnsupportedSmtExpr(b.right(), this)) {
                        return;
                    }
                    if (effOp == BinaryExpr.BinaryOp.EQ) {
                        Integer lc = toEClass(b.left());
                        Integer rc = toEClass(b.right());
                        if (lc != null && rc != null) {
                            egraph.union(lc, rc);
                        }
                    }
                    Expr lhsExpr = unwrapParen(b.left());
                    Expr rhsExpr = unwrapParen(b.right());
                    if (lhsExpr instanceof IdentExpr lx && rhsExpr instanceof IdentExpr rx) {
                        switch (effOp) {
                            case LT -> diff.addDifferenceBound(lx.name(), rx.name(), BigInteger.ONE.negate());
                            case LE -> diff.addDifferenceBound(lx.name(), rx.name(), BigInteger.ZERO);
                            case GT -> diff.addDifferenceBound(rx.name(), lx.name(), BigInteger.ONE.negate());
                            case GE -> diff.addDifferenceBound(rx.name(), lx.name(), BigInteger.ZERO);
                            case EQ -> {
                                diff.addDifferenceBound(lx.name(), rx.name(), BigInteger.ZERO);
                                diff.addDifferenceBound(rx.name(), lx.name(), BigInteger.ZERO);
                            }
                            default -> {}
                        }
                    }
                    Interval preRhs = lhsExpr instanceof IdentExpr ? evalInterval(rhsExpr, this) : null;
                    Interval preLhs = rhsExpr instanceof IdentExpr ? evalInterval(lhsExpr, this) : null;
                    if (lhsExpr instanceof IdentExpr id) {
                        Interval cur = intervals.getOrDefault(id.name(), Interval.top());
                        intervals.put(id.name(), cur.meet(constraintInterval(effOp, preRhs)));
                    }
                    if (rhsExpr instanceof IdentExpr id) {
                        Interval cur = intervals.getOrDefault(id.name(), Interval.top());
                        BinaryExpr.BinaryOp flipped = flipOp(effOp);
                        if (flipped != null) {
                            intervals.put(id.name(), cur.meet(constraintInterval(flipped, preLhs)));
                        }
                    }
                }
                case LiteralExpr _, IdentExpr _, HoleExpr _, CallExpr _, FieldAccessExpr _,
                     ConstructorExpr _, IfExpr _, MatchExpr _, BlockExpr _, PropagateExpr _,
                     ForExpr _, WhileExpr _, LambdaExpr _, ScopeExpr _, ForkExpr _,
                     ConsumeExpr _, TupleExpr _ -> {}
            }
        }

        private BinaryExpr.BinaryOp negateOp(BinaryExpr.BinaryOp op) {
            return switch (op) {
                case EQ -> BinaryExpr.BinaryOp.NE;
                case NE -> BinaryExpr.BinaryOp.EQ;
                case LT -> BinaryExpr.BinaryOp.GE;
                case LE -> BinaryExpr.BinaryOp.GT;
                case GT -> BinaryExpr.BinaryOp.LE;
                case GE -> BinaryExpr.BinaryOp.LT;
                default -> null;
            };
        }

        private BinaryExpr.BinaryOp flipOp(BinaryExpr.BinaryOp op) {
            return switch (op) {
                case LT -> BinaryExpr.BinaryOp.GT;
                case LE -> BinaryExpr.BinaryOp.GE;
                case GT -> BinaryExpr.BinaryOp.LT;
                case GE -> BinaryExpr.BinaryOp.LE;
                case EQ -> BinaryExpr.BinaryOp.EQ;
                case NE -> BinaryExpr.BinaryOp.NE;
                default -> null;
            };
        }

        private Interval constraintInterval(BinaryExpr.BinaryOp op, Interval rhs) {
            if (rhs.isUnbounded()) return Interval.top();
            return switch (op) {
                case EQ -> rhs;
                case LT -> rhs.upper() != null ? Interval.lessThan(rhs.upper()) : Interval.top();
                case LE -> rhs.upper() != null ? Interval.atMost(rhs.upper()) : Interval.top();
                case GT -> rhs.lower() != null ? Interval.atLeast(rhs.lower().add(BigInteger.ONE)) : Interval.top();
                case GE -> rhs.lower() != null ? Interval.atLeast(rhs.lower()) : Interval.top();
                case NE -> {
                    if (rhs.isSingleton()) {
                        // Cannot represent hole in single interval unless at boundary
                        yield Interval.top();
                    }
                    yield Interval.top();
                }
                default -> Interval.top();
            };
        }
    }
}
