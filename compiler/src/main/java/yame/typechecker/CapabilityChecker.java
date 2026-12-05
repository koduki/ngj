package yame.typechecker;

import yame.ast.*;
import yame.diagnostic.*;

import java.util.*;

/**
 * Phase 2 & 3 Capability, Effect, Separation & Budget Checker (CAP-02, SEP-01, BUDGET-01):
 * - Effect subtyping & exceedance (YAME-EFFECT-001)
 * - Capture & lifetime escape (YAME-CAP-001)
 * - Flow-sensitive consume revocation (YAME-CAP-002)
 * - Secret.map / List.map / filter local purity & Secret exposure (YAME-CAP-003)
 * - Safe Mode (YAME-SAFE-001) & @trusted_pure allowlist (YAME-CAP-004)
 * - scope/fork separation & Arena.close live-view/unjoined-fork checks (YAME-SEP-001, YAME-SEP-002)
 * - Linear Budget<Kind> split/spend bounds & minting (YAME-BUDGET-001, YAME-BUDGET-002)
 */
public final class CapabilityChecker {
    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private final Map<String, FnDecl> fnDecls = new HashMap<>();
    private final Map<String, ProtocolDecl> protocols = new HashMap<>();
    private final Map<String, ProtocolDecl> qualifiedProtocols = new LinkedHashMap<>();
    private final IdentityHashMap<ProtocolDecl, CompilationUnit> protocolUnits = new IdentityHashMap<>();
    private final Map<String, TopLevelDecl> typeDecls = new HashMap<>();
    private final Map<String, Set<String>> fnConsumedParamPaths = new HashMap<>();
    private final Set<String> computingConsumedParams = new LinkedHashSet<>();
    private final String profile;
    private final Set<String> trustedAllowlist;
    private TypedProgram typedProgram = TypedProgram.empty();
    private CompilationUnit currentUnit = null;

    public CapabilityChecker() {
        this("standard", Set.of());
    }

    public CapabilityChecker(String profile, Set<String> trustedAllowlist) {
        this.profile = profile != null ? profile : "standard";
        this.trustedAllowlist = trustedAllowlist != null ? trustedAllowlist : Set.of();
    }

    public List<Diagnostic> getDiagnostics() {
        return diagnostics;
    }

    public void checkAll(List<CompilationUnit> units) {
        checkAll(units, TypedProgram.fromUnits(units));
    }

    public void checkAll(List<CompilationUnit> units, TypedProgram typedProgram) {
        this.typedProgram = typedProgram != null ? typedProgram : TypedProgram.fromUnits(units);
        fnDecls.clear();
        protocols.clear();
        qualifiedProtocols.clear();
        protocolUnits.clear();
        typeDecls.clear();
        fnConsumedParamPaths.clear();
        computingConsumedParams.clear();
        currentUnit = null;

        for (var unit : units) {
            String mod = unit.modulePath() != null ? unit.modulePath() : "";
            for (var decl : unit.declarations()) {
                if (decl instanceof FnDecl fn) {
                    fnDecls.put(fn.name(), fn);
                } else if (decl instanceof ProtocolDecl proto) {
                    protocols.putIfAbsent(proto.name(), proto);
                    qualifiedProtocols.put(qualify(mod, proto.name()), proto);
                    protocolUnits.put(proto, unit);
                } else if (decl instanceof RecordDecl r) {
                    typeDecls.put(r.name(), r);
                } else if (decl instanceof DataDecl d) {
                    typeDecls.put(d.name(), d);
                } else if (decl instanceof EnumDecl e) {
                    typeDecls.put(e.name(), e);
                }
            }
        }

        for (var unit : units) {
            currentUnit = unit;
            String mod = unit.modulePath() != null ? unit.modulePath() : "";
            for (var decl : unit.declarations()) {
                switch (decl) {
                    case FnDecl fn -> checkFn(fn, mod);
                    case RecordDecl rec -> checkAnnotationsSafeMode(rec.annotations(), rec.span());
                    case EnumDecl en -> checkAnnotationsSafeMode(en.annotations(), en.span());
                    case DataDecl _, TypeAliasDecl _, ProtocolDecl _, SpecFnDecl _, LemmaDecl _ -> {}
                }
            }
        }
        currentUnit = null;
    }

    private void checkAnnotationsSafeMode(List<Annotation> annotations, SourceSpan span) {
        for (var ann : annotations) {
            String n = ann.name();
            if (n.equals("unchecked") || n.equals("unsafe") || n.equals("jni") || n.equals("reflect")) {
                diagnostics.add(Diagnostic.error(
                    "YAME-SAFE-001",
                    "Unsafe feature '@" + n + "' is forbidden in YAME Safe Mode",
                    ann.span() != null ? ann.span() : span
                ));
            }
        }
    }

    private boolean isAllowlisted(FnDecl fn, String modulePath) {
        if (trustedAllowlist.contains(fn.name())) {
            return true;
        }
        if (modulePath != null && !modulePath.isEmpty() && trustedAllowlist.contains(modulePath + "." + fn.name())) {
            return true;
        }
        for (var ann : fn.annotations()) {
            if ("java_adapter".equals(ann.name()) && !ann.args().isEmpty() && ann.args().get(0) != null) {
                if (trustedAllowlist.contains(ann.args().get(0).trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    private void checkFn(FnDecl fn, String modulePath) {
        checkAnnotationsSafeMode(fn.annotations(), fn.span());

        boolean hasTrustedPure = false;
        boolean allowlisted = isAllowlisted(fn, modulePath);
        for (var ann : fn.annotations()) {
            if (ann.name().equals("trusted_pure")) {
                hasTrustedPure = true;
                if (!allowlisted) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-CAP-004",
                        "@trusted_pure on '" + fn.name() + "' is not allowlisted",
                        ann.span() != null ? ann.span() : fn.span()
                    ));
                }
            }
        }

        if (fn.isExtern() && fn.effects().isEmpty()) {
            if (!hasTrustedPure || !allowlisted) {
                diagnostics.add(Diagnostic.error(
                    "YAME-INTEROP-002",
                    "extern fn '" + fn.name() + "' with empty effects() requires @trusted_pure and --trusted-allowlist entry",
                    fn.span()
                ));
            }
            if ("restricted".equals(profile) && !allowlisted) {
                diagnostics.add(Diagnostic.error(
                    "YAME-SAFE-001",
                    "Unallowlisted pure extern fn '" + fn.name() + "' is forbidden under restricted profile",
                    fn.span()
                ));
            }
        }

        CapEnv env = createFnEnv(fn);
        if (fn.body() != null) {
            checkBlock(fn.body(), env, true);
            fnConsumedParamPaths.put(typedProgram.qualifiedName(fn), extractConsumedParamPaths(fn, env));
        }
    }

    private CapEnv createFnEnv(FnDecl fn) {
        CapEnv env = new CapEnv(fn.effects(), fn.captureBounds());
        for (var param : fn.params()) {
            TypeExpr resolvedParamType = typedProgram.resolveAlias(param.type());
            VarMode mode = modeFromType(resolvedParamType, param.isConsume());
            boolean isSecret = isSecretType(resolvedParamType);
            boolean isLinear = isLinearType(resolvedParamType) || param.isConsume();
            env.declare(param.name(), resolvedParamType, mode, isLinear, isSecret, 0);
            if (param.isConsume()) {
                env.consumeParams.add(param.name());
            }
            linkCaptureTargets(param.name(), resolvedParamType, env);
        }
        return env;
    }

    private Set<String> getConsumedParamPaths(FnDecl fn) {
        if (fn == null || fn.body() == null) return Set.of();
        String key = typedProgram.qualifiedName(fn);
        Set<String> cached = fnConsumedParamPaths.get(key);
        if (cached != null) return cached;
        if (!computingConsumedParams.add(key)) return Set.of();
        int diagBaseline = diagnostics.size();
        try {
            CapEnv summaryEnv = createFnEnv(fn);
            checkBlock(fn.body(), summaryEnv, false);
            Set<String> consumed = extractConsumedParamPaths(fn, summaryEnv);
            fnConsumedParamPaths.put(key, consumed);
            return consumed;
        } finally {
            computingConsumedParams.remove(key);
            while (diagnostics.size() > diagBaseline) {
                diagnostics.remove(diagnostics.size() - 1);
            }
        }
    }

    private Set<String> extractConsumedParamPaths(FnDecl fn, CapEnv env) {
        Set<String> consumed = new LinkedHashSet<>();
        for (var param : fn.params()) {
            String pName = param.name();
            CapState ps = env.states.get(pName);
            if (ps == CapState.CONSUMED || ps == CapState.MAYBE_CONSUMED) {
                consumed.add(pName);
            }
            String prefix = pName + ".";
            for (var entry : env.states.entrySet()) {
                if (entry.getKey().startsWith(prefix)
                    && (entry.getValue() == CapState.CONSUMED || entry.getValue() == CapState.MAYBE_CONSUMED)) {
                    consumed.add(entry.getKey());
                }
            }
        }
        return consumed;
    }

    private void checkBlock(BlockExpr block, CapEnv env, boolean isFunctionBody) {
        if (block == null) return;
        env.depth++;
        for (var stmt : block.statements()) {
            checkStmt(stmt, env);
        }
        if (block.tailExpr() != null) {
            checkExpr(block.tailExpr(), env);
            if (isFunctionBody) {
                checkEscape(block.tailExpr(), env, block.tailExpr().span());
            }
        }
        env.depth--;
    }

    private void checkStmt(Statement stmt, CapEnv env) {
        switch (stmt) {
            case ValStmt val -> {
                checkExpr(val.initializer(), env);
                TypeExpr effectiveType = val.explicitType() != null
                    ? typedProgram.resolveAlias(val.explicitType())
                    : inferResourceType(val.initializer(), env);
                VarMode mode = modeFromType(effectiveType, false);
                boolean isSecret = isSecretType(effectiveType) || isSecretExpr(val.initializer(), env);
                boolean isLinear = isLinearType(effectiveType) || isLinearExpr(val.initializer(), env);
                rebindVarWithAliasOrView(val.name(), effectiveType, mode, isLinear, isSecret, val.initializer(), env);
                checkBudgetLiteralInit(val.name(), val.initializer(), env);
            }
            case LetStmt let -> {
                checkExpr(let.initializer(), env);
                TypeExpr effectiveType = let.explicitType() != null
                    ? typedProgram.resolveAlias(let.explicitType())
                    : inferResourceType(let.initializer(), env);
                VarMode mode = modeFromType(effectiveType, false);
                boolean isSecret = isSecretType(effectiveType) || isSecretExpr(let.initializer(), env);
                boolean isLinear = isLinearType(effectiveType) || isLinearExpr(let.initializer(), env);
                rebindVarWithAliasOrView(let.name(), effectiveType, mode, isLinear, isSecret, let.initializer(), env);
            }
            case VarStmt varStmt -> {
                checkExpr(varStmt.initializer(), env);
                TypeExpr effectiveType = varStmt.explicitType() != null
                    ? typedProgram.resolveAlias(varStmt.explicitType())
                    : inferResourceType(varStmt.initializer(), env);
                VarMode mode = VarMode.UPDATE;
                boolean isSecret = isSecretType(effectiveType) || isSecretExpr(varStmt.initializer(), env);
                boolean isLinear = isLinearType(effectiveType) || isLinearExpr(varStmt.initializer(), env);
                rebindVarWithAliasOrView(varStmt.name(), effectiveType, mode, isLinear, isSecret, varStmt.initializer(), env);
            }
            case AssignStmt assign -> {
                checkExpr(assign.value(), env);
                recordAccess(assign.name(), VarMode.UPDATE, env, assign.span());
                AliasGraph newGraph = computeAliasGraph(assign.value(), env, Map.of());
                Set<String> newViewOwners = new LinkedHashSet<>();
                collectViewOwners(assign.value(), env, new LinkedHashMap<>(), newViewOwners);
                env.clearOwnershipLinks(assign.name());
                env.budgetLimits.remove(assign.name());
                if (env.states.containsKey(assign.name())) {
                    env.states.put(assign.name(), CapState.ALIVE);
                    if (env.declDepths.getOrDefault(assign.name(), 0) > 0
                        && env.modes.get(assign.name()) == VarMode.READ) {
                        env.modes.put(assign.name(), VarMode.UPDATE);
                    }
                }
                bindAliasGraphAndViews(assign.name(), newGraph, newViewOwners, env);
                checkBudgetLiteralInit(assign.name(), assign.value(), env);
            }
            case ReturnStmt ret -> {
                if (ret.value() != null) {
                    checkExpr(ret.value(), env);
                    checkEscape(ret.value(), env, ret.span());
                }
            }
            case ExprStmt es -> checkExpr(es.expr(), env);
            case TupleDestructureStmt td -> {
                checkExpr(td.initializer(), env);
                boolean isBudgetSplit = isBudgetSplitCall(td.initializer(), env);
                Expr unwrappedInit = td.initializer();
                while (unwrappedInit instanceof ParenExpr p) unwrappedInit = p.inner();
                TupleExpr tupleInit = unwrappedInit instanceof TupleExpr te ? te : null;
                AliasGraph initGraph = !isBudgetSplit ? computeAliasGraph(td.initializer(), env, Map.of()) : AliasGraph.EMPTY;
                int count = td.names().size();
                List<TypeExpr> elemTypes = new ArrayList<>(count);
                List<Boolean> elemLinears = new ArrayList<>(count);
                List<Boolean> elemSecrets = new ArrayList<>(count);
                List<AliasGraph> elemGraphs = new ArrayList<>(count);
                List<Set<String>> elemViews = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    Expr compInit = (tupleInit != null && i < tupleInit.elements().size()) ? tupleInit.elements().get(i) : null;
                    TypeExpr t = i < td.explicitTypes().size() ? typedProgram.resolveAlias(td.explicitTypes().get(i)) : null;
                    if (t == null && isBudgetSplit) {
                        t = new SimpleTypeExpr("Budget", td.span());
                    } else if (t == null && compInit != null) {
                        t = inferResourceType(compInit, env);
                    }
                    AliasGraph elemGraph = !isBudgetSplit
                        ? (compInit != null ? computeAliasGraph(compInit, env, Map.of()) : initGraph.elementAt(i))
                        : AliasGraph.EMPTY;
                    Set<String> views = new LinkedHashSet<>();
                    if (!isBudgetSplit && compInit != null) {
                        collectViewOwners(compInit, env, new LinkedHashMap<>(), views);
                    }
                    boolean isLin = isLinearType(t)
                        || (!isBudgetSplit && compInit != null && isLinearExpr(compInit, env))
                        || (!isBudgetSplit && elemGraph.directRoots().stream().anyMatch(env::isLinear));
                    boolean isSec = isSecretType(t)
                        || (compInit != null && isSecretExpr(compInit, env))
                        || elemGraph.directRoots().stream().anyMatch(env::isSecret);
                    elemTypes.add(t);
                    elemLinears.add(isLin);
                    elemSecrets.add(isSec);
                    elemGraphs.add(elemGraph);
                    elemViews.add(views);
                }
                for (int i = 0; i < count; i++) {
                    String elemName = td.names().get(i);
                    TypeExpr t = elemTypes.get(i);
                    boolean isLin = elemLinears.get(i);
                    boolean isSec = elemSecrets.get(i);
                    AliasGraph elemGraph = elemGraphs.get(i);
                    Set<String> views = elemViews.get(i);
                    env.clearOwnershipLinks(elemName);
                    env.declare(elemName, t, modeFromType(t, false), isLin, isSec, env.depth);
                    if (!isBudgetSplit) {
                        if (!elemGraph.isEmpty() || !views.isEmpty()) {
                            bindAliasGraphAndViews(elemName, elemGraph, views, env);
                        } else if (!initGraph.directRoots().isEmpty()
                            && (isLin || isSec || env.isCapabilityOrBorrowed(elemName, typedProgram.normalizer()))) {
                            bindAliasGraph(elemName, new AliasGraph(initGraph.directRoots(), Map.of(), Map.of()), env);
                        }
                    }
                }
            }
            case InvariantStmt inv -> checkExpr(inv.condition(), env);
            case ProofStmt _ -> {} // Ghost proof blocks have no runtime capabilities
            case AssumeStmt _ -> {}
        }
    }

    private void checkExpr(Expr expr, CapEnv env) {
        if (expr == null) return;
        switch (expr) {
            case IdentExpr id -> {
                useVariable(id.name(), VarMode.READ, env, id.span());
                if (env.isSecret(id.name()) && !env.inSecretMap) {
                    // Direct Secret<T> value used in non-Secret.map context (e.g. expression/branch)
                }
            }
            case ConsumeExpr consume -> {
                if (consume.target() instanceof IdentExpr id) {
                    consumeVariable(id.name(), env, consume.span());
                } else {
                    checkExpr(consume.target(), env);
                    consumeExprTargets(consume.target(), env, consume.span());
                }
            }
            case CallExpr call -> checkCall(call, env);
            case FieldAccessExpr fa -> {
                checkExpr(fa.object(), env);
                if (fa.object() instanceof IdentExpr id) {
                    // Check reflection/Unsafe access
                    if (id.name().equals("Unsafe") || id.name().equals("Class")) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-SAFE-001",
                            "Unsafe/reflection access '" + id.name() + "." + fa.fieldName() + "' is forbidden in Safe Mode",
                            fa.span()
                        ));
                    }
                }
                checkFieldAccessOwnership(fa, env);
            }
            case BinaryExpr bin -> {
                checkExpr(bin.left(), env);
                checkExpr(bin.right(), env);
                if (isSecretExpr(bin.left(), env) || isSecretExpr(bin.right(), env)) {
                    if (!env.inSecretMap) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-CAP-003",
                            "Cannot operate directly on Secret<T> outside Secret.map",
                            bin.span()
                        ));
                    }
                }
            }
            case UnaryExpr un -> checkExpr(un.operand(), env);
            case ParenExpr par -> checkExpr(par.inner(), env);
            case PropagateExpr prop -> {
                checkExpr(prop.inner(), env);
                checkPropagateOwnership(prop, env);
            }
            case TupleExpr tup -> {
                for (var e : tup.elements()) checkExpr(e, env);
            }
            case ConstructorExpr ctor -> {
                for (var f : ctor.fields()) checkExpr(f.value(), env);
            }
            case BlockExpr block -> checkBlock(block, env, false);
            case IfExpr ifExpr -> {
                checkExpr(ifExpr.condition(), env);
                if (isSecretExpr(ifExpr.condition(), env) && !env.inSecretMap) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-CAP-003",
                        "Cannot branch directly on Secret<T> outside Secret.map",
                        ifExpr.condition().span()
                    ));
                }
                CapEnv thenEnv = env.copy();
                checkBlock(ifExpr.thenBranch(), thenEnv, false);
                CapEnv elseEnv = env.copy();
                if (ifExpr.elseBranch() != null) {
                    if (ifExpr.elseBranch() instanceof BlockExpr eb) {
                        checkBlock(eb, elseEnv, false);
                    } else {
                        checkExpr(ifExpr.elseBranch(), elseEnv);
                    }
                }
                boolean thenReturns = blockAlwaysReturns(ifExpr.thenBranch());
                boolean elseReturns = ifExpr.elseBranch() != null && exprAlwaysReturns(ifExpr.elseBranch());
                if (thenReturns && !elseReturns) {
                    env.copyStatesFrom(elseEnv);
                } else if (!thenReturns && elseReturns) {
                    env.copyStatesFrom(thenEnv);
                } else if (!thenReturns && !elseReturns) {
                    env.mergeStates(thenEnv, elseEnv);
                }
            }
            case MatchExpr matchExpr -> {
                checkExpr(matchExpr.scrutinee(), env);
                AliasGraph scrutGraph = computeAliasGraph(matchExpr.scrutinee(), env, Map.of());
                TypeExpr scrutType = typedProgram.resolveAlias(inferExprType(matchExpr.scrutinee(), env));
                List<CapEnv> armEnvs = new ArrayList<>();
                for (var arm : matchExpr.arms()) {
                    CapEnv armEnv = env.copy();
                    bindMatchPattern(arm.pattern(), scrutGraph, scrutType, armEnv);
                    checkExpr(arm.body(), armEnv);
                    if (!exprAlwaysReturns(arm.body())) {
                        armEnvs.add(armEnv);
                    }
                }
                if (!armEnvs.isEmpty()) {
                    CapEnv merged = armEnvs.get(0);
                    for (int i = 1; i < armEnvs.size(); i++) {
                        merged.mergeStates(merged, armEnvs.get(i));
                    }
                    env.copyStatesFrom(merged);
                }
            }
            case WhileExpr whileExpr -> {
                checkExpr(whileExpr.condition(), env);
                env.loopDepth++;
                env.loopEntryDepths.addLast(env.depth);
                checkBlock(whileExpr.body(), env, false);
                env.loopEntryDepths.removeLast();
                env.loopDepth--;
            }
            case ForExpr forExpr -> {
                checkExpr(forExpr.iterable(), env);
                env.loopDepth++;
                env.loopEntryDepths.addLast(env.depth);
                checkBlock(forExpr.body(), env, false);
                env.loopEntryDepths.removeLast();
                env.loopDepth--;
            }
            case LambdaExpr lambda -> checkLambda(lambda, env, false);
            case ScopeExpr scope -> checkScope(scope, env);
            case ForkExpr fork -> {
                if (env.activeScope == null) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-SEP-002",
                        "Orphan 'fork' is only allowed inside a 'scope { ... }' block",
                        fork.span()
                    ));
                    checkBlock(fork.body(), env.copy(), false);
                } else {
                    checkFork(fork, env);
                }
            }
            case LiteralExpr _, HoleExpr _ -> {}
        }
    }

    private void checkCall(CallExpr call, CapEnv env) {
        if (call.callee() instanceof FieldAccessExpr fa) {
            String method = fa.fieldName();
            if (fa.object() instanceof IdentExpr objId) {
                String target = objId.name();
                if (target.equals("Arena") && method.equals("close")) {
                    if (call.args().size() == 1 && call.args().get(0) instanceof ConsumeExpr ce
                        && ce.target() instanceof IdentExpr arenaId) {
                        // Check if live views or unjoined forks exist on arenaId
                        if (env.hasLiveViews(arenaId.name())) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-SEP-001",
                                "Cannot close Arena '" + arenaId.name() + "' while live views/slices exist",
                                call.span()
                            ));
                        }
                        if (env.activeScope != null && env.activeScope.hasUnjoinedForkUsing(arenaId.name())) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-SEP-001",
                                "Cannot close Arena '" + arenaId.name() + "' while unjoined fork tasks may use it",
                                call.span()
                            ));
                        }
                    }
                } else if (target.equals("Budget")) {
                    if (method.equals("mint") || method.equals("new") || method.equals("create")) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-BUDGET-002",
                            "Unauthorized Budget minting via Budget." + method,
                            call.span()
                        ));
                    }
                } else if (!env.types.containsKey(target)
                    && ((target.equals("Secret") && method.equals("map"))
                        || (target.equals("List") && (method.equals("map") || method.equals("filter"))))) {
                    checkHigherOrderPurity(call, env, target.equals("Secret"), true);
                    return;
                } else if (target.equals("Secret") && method.equals("expose")) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-CAP-003",
                        "Direct Secret.expose() is forbidden; use Secret.map or Declassify",
                        call.span()
                    ));
                } else if (target.equals("Declassify") && method.equals("declassify")) {
                    requireEffect("Declassify", env, call.span());
                } else if (target.equals("Unsafe") || target.equals("System")) {
                    if (target.equals("Unsafe")) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-SAFE-001",
                            "Unsafe call is forbidden in Safe Mode",
                            call.span()
                        ));
                    }
                }
            }
            String qObjPath = extractQualifiedPath(fa.object());
            String rootIdent = rootIdentName(fa.object());
            if (qObjPath != null && (rootIdent == null || !env.types.containsKey(rootIdent))) {
                ProtocolDecl staticProto = resolveProtocolByName(qObjPath, currentUnit);
                if (staticProto != null) {
                    boolean isFactory = method.equals("start") || method.equals("init")
                        || method.equals("open") || method.equals("new");
                    if (!(isFactory && call.args().isEmpty())) {
                        checkProtocolTransitionEffects(staticProto, method, null, call.args(), env, call.span());
                    }
                    checkExpr(fa.object(), env);
                    for (var arg : call.args()) checkExpr(arg, env);
                    if (!call.args().isEmpty()) {
                        Expr firstArg = call.args().get(0);
                        Expr unwrapped = firstArg;
                        while (unwrapped instanceof ParenExpr p) unwrapped = p.inner();
                        consumeExprTargets(unwrapped, env, firstArg.span());
                    }
                    return;
                }
            }
            FnDecl qualifiedTarget = typedProgram.resolveCallTarget(call);
            if (qualifiedTarget != null) {
                for (var eff : qualifiedTarget.effects()) {
                    requireEffect(eff, env, call.span());
                }
                checkFnCallArgs(qualifiedTarget, call, env);
                return;
            }
            TypeExpr receiverType = inferExprType(fa.object(), env);
            if (receiverType == null) {
                receiverType = typedProgram.typeOf(fa.object());
            }
            ProtocolDecl instProto = resolveProtocolFromType(receiverType);
            if (instProto != null) {
                List<ProtocolDecl.Transition> candidates = collectProtocolTransitions(instProto, method);
                if (!(method.equals("state") && candidates.isEmpty())) {
                    String knownFromState = extractKnownFromState(
                        typedProgram.normalizer().unwrapToCarrier(receiverType));
                    checkProtocolTransitionEffects(instProto, method, knownFromState, List.of(), env, call.span());
                }
                checkExpr(fa.object(), env);
                for (var arg : call.args()) checkExpr(arg, env);
                return;
            }
            // Instance method calls like xs.map(...), xs.filter(...), b.split(...)
            if (method.equals("map") || method.equals("filter")) {
                checkHigherOrderPurity(call, env, isSecretExpr(fa.object(), env), false);
                return;
            }
            if (method.equals("spend") || (method.equals("split") && isBudgetSplitCall(call, env))) {
                checkExpr(fa.object(), env);
                checkBudgetOp(call, env);
                if (fa.object() instanceof IdentExpr objId && objId.name().equals("Budget")) {
                    if (!call.args().isEmpty()) {
                        Expr firstArg = call.args().get(0);
                        Expr unwrapped = firstArg;
                        while (unwrapped instanceof ParenExpr p) unwrapped = p.inner();
                        consumeExprTargets(unwrapped, env, firstArg.span());
                    }
                } else {
                    Expr unwrappedObj = fa.object();
                    while (unwrappedObj instanceof ParenExpr p) unwrappedObj = p.inner();
                    if (method.equals("spend") || isBudgetExpr(unwrappedObj, env)) {
                        consumeExprTargets(unwrappedObj, env, fa.object().span());
                    }
                }
                return;
            }
            TypeExpr fieldCalleeType = typedProgram.normalizer().unwrapToCarrier(inferExprType(fa, env));
            if (fieldCalleeType instanceof FunctionTypeExpr fnType) {
                for (var eff : fnType.effects()) {
                    requireEffect(eff, env, call.span());
                }
                checkExpr(fa, env);
                checkFunctionTypeCallArgs(fnType, call.args(), env, call.span());
                return;
            }
            checkExpr(fa.object(), env);
            for (var arg : call.args()) checkExpr(arg, env);
            return;
        }

        if (call.callee() instanceof IdentExpr fnId) {
            String name = fnId.name();
            if (name.equals("declassify")) {
                requireEffect("Declassify", env, call.span());
            }
            TypeExpr localCalleeType = env.types.containsKey(name)
                ? typedProgram.normalizer().unwrapToCarrier(env.types.get(name))
                : null;
            FnDecl resolved = typedProgram.resolveCallTarget(call);
            var fn = localCalleeType instanceof FunctionTypeExpr ? null : (resolved != null ? resolved : fnDecls.get(name));
            if (fn != null) {
                for (var eff : fn.effects()) {
                    requireEffect(eff, env, call.span());
                }
                checkFnCallArgs(fn, call, env);
                return;
            }
        }

        TypeExpr calleeType = typedProgram.normalizer().unwrapToCarrier(inferExprType(call.callee(), env));
        checkExpr(call.callee(), env);
        if (calleeType instanceof FunctionTypeExpr fnType) {
            for (var eff : fnType.effects()) {
                requireEffect(eff, env, call.span());
            }
            checkFunctionTypeCallArgs(fnType, call.args(), env, call.span());
            return;
        }
        for (var arg : call.args()) checkExpr(arg, env);
    }

    private void checkFnCallArgs(FnDecl fn, CallExpr call, CapEnv env) {
        Set<String> calleeConsumed = getConsumedParamPaths(fn);
        for (int i = 0; i < Math.min(fn.params().size(), call.args().size()); i++) {
            Param p = fn.params().get(i);
            Expr arg = call.args().get(i);
            if (p.isConsume()) {
                if (arg instanceof ConsumeExpr) {
                    checkExpr(arg, env);
                } else if (arg instanceof IdentExpr argId) {
                    consumeVariable(argId.name(), env, arg.span());
                } else {
                    checkExpr(arg, env);
                    consumeExprTargets(arg, env, arg.span());
                }
            } else {
                checkExpr(arg, env);
                if (typedProgram.resolveAlias(p.type()) instanceof CapabilityTypeExpr cap
                    && cap.mode() == CapabilityTypeExpr.CapabilityMode.UPDATE) {
                    checkUpdateCapabilityArg(arg, p.name(), env, arg.span() != null ? arg.span() : call.span());
                }
                if (!calleeConsumed.isEmpty()) {
                    if (calleeConsumed.contains(p.name())) {
                        consumeExprTargets(arg, env, arg.span() != null ? arg.span() : call.span());
                    } else {
                        String prefix = p.name() + ".";
                        for (String consumedPath : calleeConsumed) {
                            if (consumedPath.startsWith(prefix)) {
                                String suffix = consumedPath.substring(prefix.length());
                                consumeExprFieldPath(arg, suffix, env, arg.span() != null ? arg.span() : call.span());
                            }
                        }
                    }
                }
            }
        }
    }

    private void checkUpdateCapabilityArg(Expr arg, String paramLabel, CapEnv env, SourceSpan argSpan) {
        Expr unwrapped = arg;
        while (unwrapped instanceof ParenExpr pe) unwrapped = pe.inner();
        Set<String> targets = resolveOwnershipTargets(unwrapped, env);
        for (String target : targets) {
            boolean hasReadRoot = env.modes.get(target) == VarMode.READ;
            for (String root : env.resolveAllRoots(target)) {
                if (env.modes.get(root) == VarMode.READ) {
                    hasReadRoot = true;
                    break;
                }
            }
            if (hasReadRoot) {
                diagnostics.add(Diagnostic.error(
                    "YAME-SEP-001",
                    "Cannot pass 'read' capability '" + target + "' to 'update' parameter '" + paramLabel + "'",
                    argSpan
                ));
            }
            recordAccess(target, VarMode.UPDATE, env, argSpan);
        }
    }

    private void checkFunctionTypeCallArgs(
        FunctionTypeExpr fnType,
        List<Expr> args,
        CapEnv env,
        SourceSpan callSpan
    ) {
        List<TypeExpr> paramTypes = fnType.paramTypes();
        for (int i = 0; i < args.size(); i++) {
            Expr arg = args.get(i);
            SourceSpan argSpan = arg.span() != null ? arg.span() : callSpan;
            TypeExpr resolvedParam = i < paramTypes.size()
                ? typedProgram.resolveAlias(paramTypes.get(i))
                : null;
            checkFunctionTypeCallArg(resolvedParam, arg, "#" + (i + 1), env, argSpan);
        }
    }

    private void checkFunctionTypeCallArg(
        TypeExpr resolvedParam,
        Expr arg,
        String paramLabel,
        CapEnv env,
        SourceSpan argSpan
    ) {
        Expr unwrappedArg = arg;
        while (unwrappedArg instanceof ParenExpr pe) unwrappedArg = pe.inner();
        if (resolvedParam instanceof CapabilityTypeExpr cap) {
            checkExpr(arg, env);
            if (cap.mode() == CapabilityTypeExpr.CapabilityMode.UPDATE) {
                checkUpdateCapabilityArg(arg, paramLabel, env, argSpan);
            }
            return;
        }
        if (resolvedParam instanceof TupleTypeExpr tt && unwrappedArg instanceof TupleExpr te) {
            for (int j = 0; j < te.elements().size(); j++) {
                Expr elemExpr = te.elements().get(j);
                TypeExpr elemParam = j < tt.elements().size()
                    ? typedProgram.resolveAlias(tt.elements().get(j))
                    : null;
                checkFunctionTypeCallArg(elemParam, elemExpr, paramLabel + "." + j, env,
                    elemExpr.span() != null ? elemExpr.span() : argSpan);
            }
            return;
        }
        if (unwrappedArg instanceof CallExpr wrapperCall) {
            String wrapper = resolveWrapperConstructorName(wrapperCall, env, Map.of());
            if (wrapper != null) {
                TypeExpr carrier = resolvedParam != null ? typedProgram.normalizer().unwrapToCarrier(resolvedParam) : null;
                GenericTypeExpr gen = carrier instanceof GenericTypeExpr g ? g : null;
                if (wrapper.equals("Some") && wrapperCall.args().size() == 1) {
                    TypeExpr innerParam = (gen != null && gen.name().equals("Option") && !gen.typeArgs().isEmpty())
                        ? typedProgram.resolveAlias(gen.typeArgs().get(0))
                        : null;
                    Expr a0 = wrapperCall.args().get(0);
                    checkFunctionTypeCallArg(innerParam, a0, paramLabel + ".value", env,
                        a0.span() != null ? a0.span() : argSpan);
                    return;
                }
                if (wrapper.equals("Ok") && wrapperCall.args().size() == 1) {
                    TypeExpr innerParam = (gen != null && gen.name().equals("Result") && !gen.typeArgs().isEmpty())
                        ? typedProgram.resolveAlias(gen.typeArgs().get(0))
                        : null;
                    Expr a0 = wrapperCall.args().get(0);
                    checkFunctionTypeCallArg(innerParam, a0, paramLabel + ".value", env,
                        a0.span() != null ? a0.span() : argSpan);
                    return;
                }
                if (wrapper.equals("Err") && wrapperCall.args().size() == 1) {
                    TypeExpr innerParam = (gen != null && gen.name().equals("Result") && gen.typeArgs().size() >= 2)
                        ? typedProgram.resolveAlias(gen.typeArgs().get(1))
                        : null;
                    Expr a0 = wrapperCall.args().get(0);
                    checkFunctionTypeCallArg(innerParam, a0, paramLabel + ".error", env,
                        a0.span() != null ? a0.span() : argSpan);
                    return;
                }
                if (wrapper.equals("Pair") && wrapperCall.args().size() == 2) {
                    TypeExpr firstParam = (gen != null && gen.name().equals("Pair") && gen.typeArgs().size() >= 1)
                        ? typedProgram.resolveAlias(gen.typeArgs().get(0))
                        : null;
                    TypeExpr secondParam = (gen != null && gen.name().equals("Pair") && gen.typeArgs().size() >= 2)
                        ? typedProgram.resolveAlias(gen.typeArgs().get(1))
                        : null;
                    Expr a0 = wrapperCall.args().get(0);
                    Expr a1 = wrapperCall.args().get(1);
                    checkFunctionTypeCallArg(firstParam, a0, paramLabel + ".0", env,
                        a0.span() != null ? a0.span() : argSpan);
                    checkFunctionTypeCallArg(secondParam, a1, paramLabel + ".1", env,
                        a1.span() != null ? a1.span() : argSpan);
                    return;
                }
            }
        }
        if (resolvedParam != null && typeContainsOwnedLinear(resolvedParam, new LinkedHashSet<>())) {
            if (unwrappedArg instanceof ConsumeExpr) {
                checkExpr(arg, env);
            } else if (unwrappedArg instanceof IdentExpr argId) {
                consumeVariable(argId.name(), env, argSpan);
            } else if (unwrappedArg instanceof ConstructorExpr ctor) {
                Map<String, TypeExpr> fieldTypes = resolveRecordOrDataFieldTypes(resolvedParam);
                for (var f : ctor.fields()) {
                    TypeExpr ft = fieldTypes.get(f.name());
                    checkFunctionTypeCallArg(ft != null ? typedProgram.resolveAlias(ft) : null,
                        f.value(), paramLabel + "." + f.name(), env,
                        f.span() != null ? f.span() : argSpan);
                }
            } else if (unwrappedArg instanceof CallExpr ctorCall
                && (typedProgram.resolveCallConstructorTarget(ctorCall) instanceof RecordDecl
                    || typedProgram.resolveCallConstructorTarget(ctorCall) instanceof DataDecl
                    || (ctorCall.callee() instanceof IdentExpr ctorId
                        && (typeDecls.get(ctorId.name()) instanceof RecordDecl || typeDecls.get(ctorId.name()) instanceof DataDecl)))) {
                TopLevelDecl ctorDecl = typedProgram.resolveCallConstructorTarget(ctorCall);
                if (ctorDecl == null && ctorCall.callee() instanceof IdentExpr ctorId) {
                    ctorDecl = typeDecls.get(ctorId.name());
                }
                List<TypeExpr> fieldTypes = resolveRecordOrDataFieldList(ctorDecl);
                for (int j = 0; j < ctorCall.args().size(); j++) {
                    Expr fArg = ctorCall.args().get(j);
                    TypeExpr ft = j < fieldTypes.size() ? typedProgram.resolveAlias(fieldTypes.get(j)) : null;
                    checkFunctionTypeCallArg(ft, fArg, paramLabel + "." + j, env,
                        fArg.span() != null ? fArg.span() : argSpan);
                }
            } else {
                checkExpr(arg, env);
                consumeExprTargets(unwrappedArg, env, argSpan);
            }
            return;
        }
        checkExpr(arg, env);
    }

    private Map<String, TypeExpr> resolveRecordOrDataFieldTypes(TypeExpr type) {
        TypeExpr carrier = typedProgram.normalizer().unwrapToCarrier(type);
        TopLevelDecl td = carrier != null ? typedProgram.resolveTypeTarget(carrier) : null;
        if (td == null) {
            String name = carrier instanceof SimpleTypeExpr s ? s.name()
                : carrier instanceof GenericTypeExpr g ? g.name() : null;
            if (name == null) return Map.of();
            td = typeDecls.get(name);
        }
        Map<String, TypeExpr> map = new LinkedHashMap<>();
        if (td instanceof RecordDecl r) {
            for (Param p : r.params()) map.put(p.name(), p.type());
        } else if (td instanceof DataDecl d) {
            for (FieldDecl f : d.fields()) map.put(f.name(), f.type());
        }
        return map;
    }

    private List<TypeExpr> resolveRecordOrDataFieldList(TopLevelDecl td) {
        if (td instanceof RecordDecl r) {
            return r.params().stream().map(Param::type).toList();
        }
        if (td instanceof DataDecl d) {
            return d.fields().stream().map(FieldDecl::type).toList();
        }
        return List.of();
    }

    private boolean typeContainsOwnedLinear(TypeExpr type, Set<String> visiting) {
        TypeExpr resolved = typedProgram.resolveAlias(type);
        if (resolved == null) return false;
        return switch (resolved) {
            case CapabilityTypeExpr _ -> false;
            case SimpleTypeExpr s -> isOwnedLinearNamedType(s, s.name(), List.of(), visiting);
            case GenericTypeExpr g -> {
                if (isOwnedLinearNamedType(g, g.name(), g.typeArgs(), visiting)) yield true;
                if (g.name().equals("Option") || g.name().equals("Result") || g.name().equals("Pair")) {
                    yield g.typeArgs().stream().anyMatch(a -> typeContainsOwnedLinear(a, visiting));
                }
                yield false;
            }
            case TupleTypeExpr tt -> tt.elements().stream().anyMatch(e -> typeContainsOwnedLinear(e, visiting));
            case RefinedTypeExpr r -> typeContainsOwnedLinear(r.baseType(), visiting);
            case RangeTypeExpr r -> typeContainsOwnedLinear(r.baseType(), visiting);
            case UnitTypeExpr _, CaptureSetTypeExpr _, FunctionTypeExpr _ -> false;
        };
    }

    private boolean isOwnedLinearNamedType(TypeExpr typeNode, String name, List<TypeExpr> typeArgs, Set<String> visiting) {
        if (name.equals("Arena") || name.equals("OwnedBytes") || name.equals("Budget")) {
            return true;
        }
        TopLevelDecl td = typedProgram.resolveTypeTarget(typeNode);
        if (td == null) {
            td = typeDecls.get(name);
        }
        String visitKey = td != null && typedProgram.qualifiedName(td) != null ? typedProgram.qualifiedName(td) : name;
        if (td instanceof RecordDecl r && visiting.add(visitKey)) {
            boolean found = r.params().stream().anyMatch(p -> typeContainsOwnedLinear(p.type(), visiting));
            visiting.remove(visitKey);
            return found;
        }
        if (td instanceof DataDecl d && visiting.add(visitKey)) {
            boolean found = d.fields().stream().anyMatch(f -> typeContainsOwnedLinear(f.type(), visiting));
            visiting.remove(visitKey);
            return found;
        }
        if (td instanceof EnumDecl e && visiting.add(visitKey)) {
            Map<String, TypeExpr> subst = new LinkedHashMap<>();
            for (int i = 0; i < Math.min(e.typeParams().size(), typeArgs.size()); i++) {
                subst.put(e.typeParams().get(i), typeArgs.get(i));
            }
            boolean found = e.variants().stream().anyMatch(v -> v.fields().stream().anyMatch(
                f -> typeContainsOwnedLinear(TypeNormalizer.substituteTypeParams(f.type(), subst), visiting)));
            visiting.remove(visitKey);
            return found;
        }
        return false;
    }

    private void checkBudgetOp(CallExpr call, CapEnv env) {
        for (var arg : call.args()) {
            checkExpr(arg, env);
            if (arg instanceof LiteralExpr lit && lit.value() instanceof Number n) {
                long amount = n.longValue();
                if (amount < 0) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-BUDGET-001",
                        "Budget amount cannot be negative: " + amount,
                        arg.span()
                    ));
                }
            } else if (arg instanceof UnaryExpr u && u.op() == UnaryExpr.UnaryOp.NEG) {
                diagnostics.add(Diagnostic.error(
                    "YAME-BUDGET-001",
                    "Budget amount cannot be negative",
                    arg.span()
                ));
            } else if (arg instanceof BinaryExpr b && b.op() == BinaryExpr.BinaryOp.ADD
                && b.left() instanceof CallExpr remCall
                && remCall.callee() instanceof FieldAccessExpr fa && fa.fieldName().equals("remaining")
                && b.right() instanceof LiteralExpr lit && lit.value() instanceof Number n
                && n.longValue() > 0) {
                diagnostics.add(Diagnostic.error(
                    "YAME-BUDGET-001",
                    "Budget amount exceeds remaining budget by " + n.longValue(),
                    arg.span()
                ));
            }
        }
        // Check over-limit if budget variable has a statically known limit
        if (call.args().size() >= 2 && call.args().get(0) instanceof IdentExpr bId
            && call.args().get(1) instanceof LiteralExpr lit && lit.value() instanceof Number n) {
            Long known = env.budgetLimits.get(bId.name());
            long req = n.longValue();
            if (known != null && req > known) {
                diagnostics.add(Diagnostic.error(
                    "YAME-BUDGET-001",
                    "Budget amount " + req + " exceeds available budget " + known + " on '" + bId.name() + "'",
                    call.span()
                ));
            } else if (known != null && req >= 0) {
                env.budgetLimits.put(bId.name(), known - req);
            }
        } else if (call.args().size() >= 2 && call.args().get(0) instanceof ConsumeExpr ce
            && ce.target() instanceof IdentExpr bId
            && call.args().get(1) instanceof LiteralExpr lit && lit.value() instanceof Number n) {
            Long known = env.budgetLimits.get(bId.name());
            long req = n.longValue();
            if (known != null && req > known) {
                diagnostics.add(Diagnostic.error(
                    "YAME-BUDGET-001",
                    "Budget amount " + req + " exceeds available budget " + known + " on '" + bId.name() + "'",
                    call.span()
                ));
            }
        }
    }

    private void checkHigherOrderPurity(CallExpr call, CapEnv env, boolean isSecretMap, boolean isStaticCall) {
        if (call.callee() instanceof FieldAccessExpr fa) {
            checkExpr(fa.object(), env);
        }
        int callbackIdx = isStaticCall ? 1 : 0;
        for (int i = 0; i < Math.min(callbackIdx, call.args().size()); i++) {
            checkExpr(call.args().get(i), env);
        }
        if (callbackIdx < call.args().size()) {
            boolean prevInSecret = env.inSecretMap;
            if (isSecretMap) {
                env.inSecretMap = true;
            }
            checkPureCallbackArg(call.args().get(callbackIdx), env);
            env.inSecretMap = prevInSecret;
        }
        for (int i = callbackIdx + 1; i < call.args().size(); i++) {
            checkExpr(call.args().get(i), env);
        }
    }

    private void checkPureCallbackArg(Expr arg, CapEnv env) {
        if (arg == null) return;
        Expr unwrappedArg = arg;
        while (unwrappedArg instanceof ParenExpr p) unwrappedArg = p.inner();
        if (unwrappedArg instanceof LambdaExpr lambda) {
            checkLambda(lambda, env, true);
            return;
        }
        if (unwrappedArg instanceof BlockExpr block) {
            env.depth++;
            for (var stmt : block.statements()) {
                if (stmt instanceof ReturnStmt ret && ret.value() != null) {
                    checkPureCallbackArg(ret.value(), env);
                } else {
                    checkStmt(stmt, env);
                }
            }
            if (block.tailExpr() != null) {
                checkPureCallbackArg(block.tailExpr(), env);
            }
            env.depth--;
            return;
        }
        if (unwrappedArg instanceof IfExpr ifExpr) {
            checkExpr(ifExpr.condition(), env);
            CapEnv thenEnv = env.copy();
            CapEnv elseEnv = env.copy();
            checkPureCallbackArg(ifExpr.thenBranch(), thenEnv);
            if (ifExpr.elseBranch() != null) {
                checkPureCallbackArg(ifExpr.elseBranch(), elseEnv);
            }
            boolean thenReturns = blockAlwaysReturns(ifExpr.thenBranch());
            boolean elseReturns = ifExpr.elseBranch() != null && exprAlwaysReturns(ifExpr.elseBranch());
            if (thenReturns && !elseReturns) {
                env.copyStatesFrom(elseEnv);
            } else if (!thenReturns && elseReturns) {
                env.copyStatesFrom(thenEnv);
            } else if (!thenReturns && !elseReturns) {
                env.mergeStates(thenEnv, elseEnv);
            }
            return;
        }
        if (unwrappedArg instanceof MatchExpr matchExpr) {
            checkExpr(matchExpr.scrutinee(), env);
            AliasGraph scrutGraph = computeAliasGraph(matchExpr.scrutinee(), env, Map.of());
            TypeExpr scrutType = typedProgram.resolveAlias(inferExprType(matchExpr.scrutinee(), env));
            List<CapEnv> armEnvs = new ArrayList<>();
            for (var arm : matchExpr.arms()) {
                CapEnv armEnv = env.copy();
                bindMatchPattern(arm.pattern(), scrutGraph, scrutType, armEnv);
                checkPureCallbackArg(arm.body(), armEnv);
                if (!exprAlwaysReturns(arm.body())) {
                    armEnvs.add(armEnv);
                }
            }
            if (!armEnvs.isEmpty()) {
                CapEnv merged = armEnvs.get(0);
                for (int i = 1; i < armEnvs.size(); i++) {
                    merged.mergeStates(merged, armEnvs.get(i));
                }
                env.copyStatesFrom(merged);
            }
            return;
        }
        checkExpr(arg, env);
        TypeExpr argType = inferExprType(unwrappedArg, env);
        TypeExpr carrier = argType != null ? typedProgram.normalizer().unwrapToCarrier(argType) : null;
        if (carrier instanceof FunctionTypeExpr fnType
            && (!fnType.effects().isEmpty() || !fnType.captureBounds().isEmpty())) {
            diagnostics.add(Diagnostic.error(
                "YAME-CAP-003",
                "Pure callback cannot have effects or capability captures",
                arg.span()
            ));
        }
    }

    private void checkLambda(LambdaExpr lambda, CapEnv env, boolean requireLocalPure) {
        CapEnv lambdaEnv = env.copy();
        lambdaEnv.depth++;
        Set<String> outerVars = new LinkedHashSet<>(env.declaredVarsSnapshot());
        for (var p : lambda.params()) {
            outerVars.remove(p.name());
            TypeExpr resolvedParamType = typedProgram.resolveAlias(p.type());
            VarMode mode = modeFromType(resolvedParamType, p.isConsume());
            boolean isLinear = isLinearType(resolvedParamType) || p.isConsume();
            boolean isSecret = isSecretType(resolvedParamType);
            lambdaEnv.clearOwnershipLinks(p.name());
            lambdaEnv.declare(p.name(), resolvedParamType, mode, isLinear, isSecret, lambdaEnv.depth);
            if (p.isConsume()) {
                lambdaEnv.consumeParams.add(p.name());
            } else {
                lambdaEnv.consumeParams.remove(p.name());
            }
            linkCaptureTargets(p.name(), resolvedParamType, lambdaEnv);
        }
        if (requireLocalPure) {
            checkLocalPurity(lambda.body(), outerVars, lambdaEnv, lambda.span());
        }
        checkBlock(lambda.body(), lambdaEnv, false);
    }

    private void checkLocalPurity(BlockExpr block, Set<String> outerVars, CapEnv env, SourceSpan contextSpan) {
        if (block == null) return;
        for (var stmt : block.statements()) {
            switch (stmt) {
                case AssignStmt assign -> {
                    if (outerVars.contains(assign.name())) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-CAP-003",
                            "Pure callback cannot mutate outer variable '" + assign.name() + "'",
                            assign.span()
                        ));
                    }
                    checkExprLocalPurity(assign.value(), outerVars, env, contextSpan);
                }
                case ExprStmt es -> checkExprLocalPurity(es.expr(), outerVars, env, contextSpan);
                case ReturnStmt ret -> {
                    if (ret.value() != null) checkExprLocalPurity(ret.value(), outerVars, env, contextSpan);
                }
                case ValStmt v -> checkExprLocalPurity(v.initializer(), outerVars, env, contextSpan);
                case LetStmt l -> checkExprLocalPurity(l.initializer(), outerVars, env, contextSpan);
                case VarStmt v -> checkExprLocalPurity(v.initializer(), outerVars, env, contextSpan);
                case TupleDestructureStmt td -> checkExprLocalPurity(td.initializer(), outerVars, env, contextSpan);
                case InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
            }
        }
        if (block.tailExpr() != null) {
            checkExprLocalPurity(block.tailExpr(), outerVars, env, contextSpan);
        }
    }

    private void checkExprLocalPurity(Expr expr, Set<String> outerVars, CapEnv env, SourceSpan contextSpan) {
        if (expr == null) return;
        switch (expr) {
            case IdentExpr id -> {
                if (outerVars.contains(id.name()) && env.isCapabilityOrBorrowed(id.name(), typedProgram.normalizer())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-CAP-003",
                        "Pure callback cannot capture capability-bearing variable '" + id.name() + "'",
                        id.span() != null ? id.span() : contextSpan
                    ));
                }
            }
            case ConsumeExpr c -> {
                if (c.target() instanceof IdentExpr id && outerVars.contains(id.name())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-CAP-003",
                        "Pure callback cannot consume outer resource '" + id.name() + "'",
                        c.span()
                    ));
                }
            }
            case CallExpr call -> {
                FnDecl resolved = typedProgram.resolveCallTarget(call);
                if (resolved == null && call.callee() instanceof IdentExpr id && !env.types.containsKey(id.name())) {
                    resolved = fnDecls.get(id.name());
                }
                if (resolved != null && !resolved.effects().isEmpty()) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-CAP-003",
                        "Pure callback cannot invoke effectful function '" + resolved.name() + "'",
                        call.span()
                    ));
                } else {
                    boolean flaggedCall = false;
                    if (call.callee() instanceof IdentExpr id
                        && !env.types.containsKey(id.name())
                        && id.name().equals("declassify")) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-CAP-003",
                            "Pure callback cannot invoke declassify",
                            call.span()
                        ));
                        flaggedCall = true;
                    }
                    if (!flaggedCall) {
                        TypeExpr calleeType = inferExprType(call.callee(), env);
                        if (calleeType == null) {
                            calleeType = typedProgram.typeOf(call.callee());
                        }
                        TypeExpr calleeCarrier = calleeType != null ? typedProgram.normalizer().unwrapToCarrier(calleeType) : null;
                        if (calleeCarrier instanceof FunctionTypeExpr ft
                            && (!ft.effects().isEmpty() || !ft.captureBounds().isEmpty())) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-CAP-003",
                                "Pure callback cannot invoke effectful or capability-capturing function value",
                                call.span()
                            ));
                            flaggedCall = true;
                        }
                    }
                    if (!flaggedCall && call.callee() instanceof FieldAccessExpr fa) {
                        if (fa.object() instanceof IdentExpr objId
                            && !env.types.containsKey(objId.name())
                            && objId.name().equals("Declassify")
                            && fa.fieldName().equals("declassify")) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-CAP-003",
                                "Pure callback cannot invoke Declassify.declassify",
                                call.span()
                            ));
                            flaggedCall = true;
                        }
                        if (!flaggedCall) {
                            ProtocolDecl proto = null;
                            String protoLabel = null;
                            String knownFromState = null;
                            String qObjPath = extractQualifiedPath(fa.object());
                            String rootIdent = rootIdentName(fa.object());
                            if (qObjPath != null && (rootIdent == null || !env.types.containsKey(rootIdent))) {
                                proto = resolveProtocolByName(qObjPath, currentUnit);
                                if (proto != null) {
                                    protoLabel = qObjPath;
                                    boolean isFactory = fa.fieldName().equals("start") || fa.fieldName().equals("init")
                                        || fa.fieldName().equals("open") || fa.fieldName().equals("new");
                                    if (isFactory && call.args().isEmpty()) {
                                        proto = null;
                                    } else {
                                        knownFromState = extractArgProtocolState(call.args(), env);
                                    }
                                }
                            }
                            if (proto == null) {
                                TypeExpr objType = inferExprType(fa.object(), env);
                                if (objType == null) {
                                    objType = typedProgram.typeOf(fa.object());
                                }
                                proto = resolveProtocolFromType(objType);
                                if (proto != null) {
                                    protoLabel = proto.name();
                                    knownFromState = extractKnownFromState(
                                        typedProgram.normalizer().unwrapToCarrier(objType));
                                }
                            }
                            if (proto != null) {
                                List<ProtocolDecl.Transition> candidates = collectProtocolTransitions(proto, fa.fieldName());
                                if (!(fa.fieldName().equals("state") && candidates.isEmpty())) {
                                    boolean hasEffects = false;
                                    if (knownFromState != null) {
                                        ProtocolDecl.Transition matched = matchProtocolTransition(proto, fa.fieldName(), knownFromState);
                                        if (matched != null && !matched.effects().isEmpty()) {
                                            hasEffects = true;
                                        }
                                    } else {
                                        for (var t : candidates) {
                                            if (!t.effects().isEmpty()) {
                                                hasEffects = true;
                                                break;
                                            }
                                        }
                                    }
                                    if (hasEffects) {
                                        diagnostics.add(Diagnostic.error(
                                            "YAME-CAP-003",
                                            "Pure callback cannot invoke effectful protocol transition '" + protoLabel + "." + fa.fieldName() + "'",
                                            call.span()
                                        ));
                                    }
                                }
                            }
                        }
                    }
                }
                checkExprLocalPurity(call.callee(), outerVars, env, contextSpan);
                for (var a : call.args()) checkExprLocalPurity(a, outerVars, env, contextSpan);
            }
            case FieldAccessExpr fa -> checkExprLocalPurity(fa.object(), outerVars, env, contextSpan);
            case BinaryExpr b -> {
                checkExprLocalPurity(b.left(), outerVars, env, contextSpan);
                checkExprLocalPurity(b.right(), outerVars, env, contextSpan);
            }
            case UnaryExpr u -> checkExprLocalPurity(u.operand(), outerVars, env, contextSpan);
            case ParenExpr p -> checkExprLocalPurity(p.inner(), outerVars, env, contextSpan);
            case PropagateExpr p -> checkExprLocalPurity(p.inner(), outerVars, env, contextSpan);
            case TupleExpr t -> {
                for (var e : t.elements()) checkExprLocalPurity(e, outerVars, env, contextSpan);
            }
            case ConstructorExpr c -> {
                for (var f : c.fields()) checkExprLocalPurity(f.value(), outerVars, env, contextSpan);
            }
            case BlockExpr b -> checkLocalPurity(b, outerVars, env, contextSpan);
            case IfExpr i -> {
                checkExprLocalPurity(i.condition(), outerVars, env, contextSpan);
                checkLocalPurity(i.thenBranch(), outerVars, env, contextSpan);
                if (i.elseBranch() != null) checkExprLocalPurity(i.elseBranch(), outerVars, env, contextSpan);
            }
            case MatchExpr m -> {
                checkExprLocalPurity(m.scrutinee(), outerVars, env, contextSpan);
                for (var arm : m.arms()) {
                    Set<String> armOuter = new LinkedHashSet<>(outerVars);
                    removePatternBindings(arm.pattern(), armOuter);
                    checkExprLocalPurity(arm.body(), armOuter, env, contextSpan);
                }
            }
            case WhileExpr w -> {
                checkExprLocalPurity(w.condition(), outerVars, env, contextSpan);
                checkLocalPurity(w.body(), outerVars, env, contextSpan);
            }
            case ForExpr f -> {
                checkExprLocalPurity(f.iterable(), outerVars, env, contextSpan);
                Set<String> loopOuter = new LinkedHashSet<>(outerVars);
                loopOuter.remove(f.varName());
                checkLocalPurity(f.body(), loopOuter, env, contextSpan);
            }
            case LambdaExpr l -> {
                Set<String> innerOuter = new LinkedHashSet<>(outerVars);
                for (var p : l.params()) innerOuter.remove(p.name());
                checkLocalPurity(l.body(), innerOuter, env, contextSpan);
            }
            case ScopeExpr s -> checkLocalPurity(s.body(), outerVars, env, contextSpan);
            case ForkExpr f -> checkLocalPurity(f.body(), outerVars, env, contextSpan);
            case LiteralExpr _, HoleExpr _ -> {}
        }
    }

    private void removePatternBindings(Pattern pattern, Set<String> names) {
        if (pattern == null) return;
        switch (pattern) {
            case BindingPattern bp -> names.remove(bp.name());
            case ConstructorPattern cp -> {
                for (var f : cp.fields()) {
                    removePatternBindings(f.pattern(), names);
                }
            }
            case WildcardPattern _, LiteralPattern _ -> {}
        }
    }

    private void checkScope(ScopeExpr scope, CapEnv env) {
        ScopeContext prevScope = env.activeScope;
        ScopeContext ctx = new ScopeContext(env.depth);
        env.activeScope = ctx;
        checkBlock(scope.body(), env, false);
        env.activeScope = prevScope;
    }

    private void checkFork(ForkExpr fork, CapEnv env) {
        ScopeContext scope = env.activeScope;
        ForkRecord record = new ForkRecord();
        scope.forks.add(record);
        CapEnv forkEnv = env.copy();
        forkEnv.currentFork = record;
        checkBlock(fork.body(), forkEnv, false);

        // Check separation against all previous forks in the same scope
        for (int i = 0; i < scope.forks.size() - 1; i++) {
            ForkRecord prev = scope.forks.get(i);
            for (var entry : record.accesses.entrySet()) {
                String varName = entry.getKey();
                VarMode mode = entry.getValue();
                VarMode prevMode = prev.accesses.get(varName);
                if (prevMode != null) {
                    if (mode == VarMode.UPDATE || prevMode == VarMode.UPDATE || env.isLinear(varName)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-SEP-001",
                            "Parallel fork conflict on '" + varName + "': conflicting update or unsplit linear resource",
                            fork.span()
                        ));
                    }
                }
            }
        }
    }

    private void requireEffect(String effect, CapEnv env, SourceSpan span) {
        if (!env.allowedEffects.contains(effect)) {
            diagnostics.add(Diagnostic.error(
                "YAME-EFFECT-001",
                "Effect '" + effect + "' is not permitted by enclosing function's effects("
                    + String.join(", ", env.allowedEffects) + ")",
                span
            ));
        }
    }

    private void useVariable(String name, VarMode accessMode, CapEnv env, SourceSpan span) {
        CapState state = env.states.get(name);
        if (state == null) return;
        if (state == CapState.CONSUMED || state == CapState.MAYBE_CONSUMED) {
            diagnostics.add(Diagnostic.error(
                "YAME-CAP-002",
                "Use of consumed or potentially consumed binding '" + name + "'",
                span
            ));
            return;
        }
        recordAccess(name, accessMode, env, span);
    }

    private void consumeVariable(String name, CapEnv env, SourceSpan span) {
        CapState state = env.states.get(name);
        if (state == null) return;
        Set<String> directTargets = new LinkedHashSet<>();
        directTargets.add(name);
        directTargets.addAll(env.resolveAllRoots(name));

        Set<String> nestedOwnedTargets = new LinkedHashSet<>();
        for (String dt : directTargets) {
            AliasGraph stored = env.aliasGraphs.get(dt);
            if (stored != null && !stored.isEmpty()) {
                for (String nested : stored.nestedRoots()) {
                    for (String root : env.resolveAllRoots(nested)) {
                        if (!directTargets.contains(root)
                            && env.states.containsKey(root)
                            && isOwnedOrCapRoot(root, env)) {
                            nestedOwnedTargets.add(root);
                        }
                    }
                }
            }
        }

        Set<String> targets = new LinkedHashSet<>(directTargets);
        targets.addAll(nestedOwnedTargets);

        for (String target : targets) {
            if (env.modes.get(target) == VarMode.READ) {
                diagnostics.add(Diagnostic.error(
                    "YAME-CAP-002",
                    "Cannot consume 'read'-borrowed binding '" + name + "'",
                    span
                ));
                return;
            }
        }
        for (String target : targets) {
            CapState tState = env.states.get(target);
            if (tState == CapState.CONSUMED || tState == CapState.MAYBE_CONSUMED) {
                diagnostics.add(Diagnostic.error(
                    "YAME-CAP-002",
                    "Double or conditional consume of '" + name + "'",
                    span
                ));
                return;
            }
        }
        if (env.loopDepth > 0 && !env.loopEntryDepths.isEmpty()) {
            int loopEntryDepth = env.loopEntryDepths.peekLast();
            for (String target : targets) {
                Integer declDepth = env.declDepths.get(target);
                if (declDepth != null && declDepth <= loopEntryDepth) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-CAP-002",
                        "Cannot consume outer binding '" + name + "' inside a loop",
                        span
                    ));
                    return;
                }
            }
        }
        for (String target : targets) {
            if (env.hasConsumedSyntheticChild(target)) {
                diagnostics.add(Diagnostic.error(
                    "YAME-CAP-002",
                    "Cannot consume '" + name + "' because one or more of its resource fields were already consumed",
                    span
                ));
                return;
            }
        }
        for (String target : targets) {
            if (env.hasLiveViews(target)) {
                diagnostics.add(Diagnostic.error(
                    "YAME-CAP-002",
                    "Cannot consume '" + name + "' while live borrowed views exist",
                    span
                ));
                break;
            }
        }
        env.markConsumed(name);
        recordAccess(name, VarMode.UPDATE, env, span);
        for (String nt : nestedOwnedTargets) {
            env.markConsumed(nt);
            recordAccess(nt, VarMode.UPDATE, env, span);
        }
    }

    private boolean isOwnedOrCapRoot(String root, CapEnv env) {
        if (env.isLinear(root) || env.isCapabilityOrBorrowed(root, typedProgram.normalizer())) {
            return true;
        }
        TypeExpr t = env.types.get(root);
        if (t != null && typeContainsOwnedLinear(t, new LinkedHashSet<>())) {
            return true;
        }
        AliasGraph stored = env.aliasGraphs.get(root);
        return stored != null && containsResourceOwnership(stored, env);
    }

    private void checkFieldAccessOwnership(FieldAccessExpr fa, CapEnv env) {
        AliasGraph graph = computeAliasGraph(fa, env, Map.of());
        for (String root : graph.directRoots()) {
            CapState state = env.states.get(root);
            if (state == CapState.CONSUMED || state == CapState.MAYBE_CONSUMED) {
                diagnostics.add(Diagnostic.error(
                    "YAME-CAP-002",
                    "Use of consumed or potentially consumed resource field '" + root + "'",
                    fa.span()
                ));
                return;
            }
        }
    }

    private void checkPropagateOwnership(PropagateExpr prop, CapEnv env) {
        Expr unwrappedInner = prop.inner();
        while (unwrappedInner instanceof ParenExpr p) unwrappedInner = p.inner();
        if (unwrappedInner instanceof IdentExpr id) {
            CapState innerState = env.states.get(id.name());
            if (innerState == CapState.CONSUMED || innerState == CapState.MAYBE_CONSUMED) {
                return; // Already reported by checkExpr(prop.inner())
            }
        }
        AliasGraph graph = computeAliasGraph(prop, env, Map.of());
        for (String root : graph.directRoots()) {
            CapState state = env.states.get(root);
            if (state == CapState.CONSUMED || state == CapState.MAYBE_CONSUMED) {
                diagnostics.add(Diagnostic.error(
                    "YAME-CAP-002",
                    "Use of consumed or potentially consumed resource '" + root + "'",
                    prop.span()
                ));
                return;
            }
        }
    }

    private Set<String> resolveOwnershipTargets(Expr expr, CapEnv env) {
        if (expr == null) return Set.of();
        Expr unwrapped = expr;
        while (unwrapped instanceof ParenExpr p) unwrapped = p.inner();
        if (unwrapped instanceof IdentExpr id) {
            return env.states.containsKey(id.name()) ? Set.of(id.name()) : Set.of();
        }
        AliasGraph graph = computeAliasGraph(unwrapped, env, Map.of());
        Set<String> existing = new LinkedHashSet<>();
        if (!graph.directRoots().isEmpty()) {
            for (String root : graph.directRoots()) {
                if (env.states.containsKey(root)) {
                    existing.add(root);
                }
            }
            if (!existing.isEmpty()) {
                return existing;
            }
        }
        for (String nested : graph.nestedRoots()) {
            for (String root : env.resolveAllRoots(nested)) {
                if (env.states.containsKey(root) && isOwnedOrCapRoot(root, env)) {
                    existing.add(root);
                }
            }
        }
        return existing;
    }

    private void consumeExprTargets(Expr target, CapEnv env, SourceSpan span) {
        Set<String> targets = resolveOwnershipTargets(target, env);
        for (String name : targets) {
            if (env.states.get(name) == CapState.ALIVE) {
                consumeVariable(name, env, span);
            }
        }
    }

    private void consumeExprFieldPath(Expr baseArg, String fieldPath, CapEnv env, SourceSpan span) {
        if (baseArg == null || fieldPath == null || fieldPath.isEmpty()) return;
        Expr cur = baseArg;
        while (cur instanceof ParenExpr p) cur = p.inner();
        for (String seg : fieldPath.split("\\.")) {
            if (!seg.isEmpty()) {
                cur = new FieldAccessExpr(cur, seg, span);
            }
        }
        if (cur instanceof FieldAccessExpr fa) {
            checkFieldAccessOwnership(fa, env);
        }
        consumeExprTargets(cur, env, span);
    }

    private String registerSyntheticField(String owner, String fieldName, TypeExpr fieldType, CapEnv env) {
        String key = owner + "." + fieldName;
        env.syntheticChildren.computeIfAbsent(owner, k -> new LinkedHashSet<>()).add(key);
        env.aliases.computeIfAbsent(owner, k -> new LinkedHashSet<>()).add(key);
        if (!env.states.containsKey(key)) {
            CapState ownerState = env.states.getOrDefault(owner, CapState.ALIVE);
            VarMode ownerMode = env.modes.getOrDefault(owner, VarMode.OWNED);
            int ownerDepth = env.declDepths.getOrDefault(owner, 0);
            env.states.put(key, ownerState);
            env.modes.put(key, ownerMode);
            env.declDepths.put(key, ownerDepth);
            if (fieldType != null) {
                env.types.put(key, fieldType);
            }
            if (isLinearType(fieldType)) {
                env.linearVars.add(key);
            }
            if (isSecretType(fieldType)) {
                env.secretVars.add(key);
            }
        }
        return key;
    }

    private boolean isPrimitiveValueType(TypeExpr t) {
        if (t == null) return false;
        String n = typeName(t);
        return n.equals("Int") || n.equals("Long") || n.equals("Float") || n.equals("Double")
            || n.equals("Bool") || n.equals("String") || n.equals("Char") || n.equals("Unit");
    }

    private void recordAccess(String name, VarMode mode, CapEnv env, SourceSpan span) {
        Set<String> roots = env.resolveAllRoots(name);
        if (env.currentFork != null) {
            for (String root : roots) {
                env.currentFork.accesses.merge(root, mode, (a, b) -> a == VarMode.UPDATE || b == VarMode.UPDATE ? VarMode.UPDATE : VarMode.READ);
            }
        } else if (env.activeScope != null) {
            // Parent access while forks exist in current scope
            for (String root : roots) {
                for (var f : env.activeScope.forks) {
                    VarMode forkMode = f.accesses.get(root);
                    if (forkMode == VarMode.UPDATE || (forkMode != null && mode == VarMode.UPDATE)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-SEP-001",
                            "Parent cannot access '" + name + "' before scope join while forked task updates it",
                            span
                        ));
                    }
                }
            }
        }
    }

    private void checkEscape(Expr expr, CapEnv env, SourceSpan span) {
        if (expr instanceof IdentExpr id) {
            String root = env.viewOf.getOrDefault(id.name(), id.name());
            Integer depth = env.declDepths.get(root);
            if (env.viewOf.containsKey(id.name())
                && ((depth != null && depth > 0) || env.consumeParams.contains(root))) {
                diagnostics.add(Diagnostic.error(
                    "YAME-CAP-001",
                    "Borrowed view '" + id.name() + "' cannot escape owner '" + root + "'",
                    span
                ));
            }
        }
    }

    private void linkCaptureTargets(String varName, TypeExpr type, CapEnv env) {
        TypeExpr carrier = typedProgram.normalizer().unwrapToCarrier(type);
        if (carrier instanceof GenericTypeExpr gen) {
            for (var arg : gen.typeArgs()) {
                if (arg instanceof CaptureSetTypeExpr caps) {
                    for (String target : caps.targets()) {
                        env.viewOf.put(varName, target);
                        env.views.computeIfAbsent(target, k -> new LinkedHashSet<>()).add(varName);
                    }
                }
            }
        }
    }

    private void rebindVarWithAliasOrView(
        String varName,
        TypeExpr effectiveType,
        VarMode mode,
        boolean isLinear,
        boolean isSecret,
        Expr init,
        CapEnv env
    ) {
        AliasGraph initGraph = computeAliasGraph(init, env, Map.of());
        Set<String> initViewOwners = new LinkedHashSet<>();
        collectViewOwners(init, env, new LinkedHashMap<>(), initViewOwners);
        env.clearOwnershipLinks(varName);
        env.declare(varName, effectiveType, mode, isLinear, isSecret, env.depth);
        bindAliasGraphAndViews(varName, initGraph, initViewOwners, env);
    }

    private void bindAliasGraphAndViews(String varName, AliasGraph graph, Set<String> viewOwners, CapEnv env) {
        if (graph != null && !graph.isEmpty()) {
            bindAliasGraph(varName, graph, env);
        }
        if (viewOwners != null) {
            for (String ownerRoot : viewOwners) {
                if (!ownerRoot.equals(varName)) {
                    env.viewOf.put(varName, ownerRoot);
                    env.views.computeIfAbsent(ownerRoot, k -> new LinkedHashSet<>()).add(varName);
                }
            }
        }
    }

    private String resolveWrapperConstructorName(CallExpr call, CapEnv env, Map<String, AliasGraph> localGraphs) {
        Expr rawCallee = call.callee();
        while (rawCallee instanceof ParenExpr p) rawCallee = p.inner();
        if (rawCallee instanceof IdentExpr id) {
            String n = id.name();
            if (!localGraphs.containsKey(n) && !env.states.containsKey(n)
                && !fnDecls.containsKey(n) && !typeDecls.containsKey(n)
                && (n.equals("Some") || n.equals("Ok") || n.equals("Err") || n.equals("Pair"))) {
                return n;
            }
            return null;
        }
        if (rawCallee instanceof FieldAccessExpr fa) {
            Expr obj = fa.object();
            while (obj instanceof ParenExpr p) obj = p.inner();
            if (obj instanceof IdentExpr objId
                && !localGraphs.containsKey(objId.name())
                && !env.states.containsKey(objId.name())) {
                if (objId.name().equals("Option") && fa.fieldName().equals("Some")) return "Some";
                if (objId.name().equals("Result")
                    && (fa.fieldName().equals("Ok") || fa.fieldName().equals("Err"))) {
                    return fa.fieldName();
                }
            }
        }
        return null;
    }

    private void bindMatchPattern(Pattern pattern, AliasGraph scrutGraph, TypeExpr scrutType, CapEnv armEnv) {
        if (pattern == null) return;
        TypeExpr resolvedScrut = typedProgram.resolveAlias(scrutType);
        switch (pattern) {
            case BindingPattern bp -> {
                boolean isLin = isLinearType(resolvedScrut)
                    || scrutGraph.directRoots().stream().anyMatch(armEnv::isLinear);
                boolean isSec = isSecretType(resolvedScrut)
                    || scrutGraph.directRoots().stream().anyMatch(armEnv::isSecret);
                armEnv.clearOwnershipLinks(bp.name());
                armEnv.declare(bp.name(), resolvedScrut, modeFromType(resolvedScrut, false), isLin, isSec, armEnv.depth);
                if (!scrutGraph.isEmpty()) {
                    bindAliasGraph(bp.name(), scrutGraph, armEnv);
                }
            }
            case ConstructorPattern cp -> {
                String path = cp.typePath();
                String shortCtor = path.contains(".") ? path.substring(path.lastIndexOf('.') + 1) : path;
                for (int i = 0; i < cp.fields().size(); i++) {
                    var pf = cp.fields().get(i);
                    TypeExpr fieldType = resolvePatternFieldType(shortCtor, resolvedScrut, pf.name(), i);
                    AliasGraph fieldGraph = resolvePatternFieldGraph(shortCtor, scrutGraph, pf.name(), i, fieldType, armEnv);
                    if (pf.pattern() != null) {
                        bindMatchPattern(pf.pattern(), fieldGraph, fieldType, armEnv);
                    } else if (pf.name() != null) {
                        boolean isLin = isLinearType(fieldType)
                            || fieldGraph.directRoots().stream().anyMatch(armEnv::isLinear);
                        boolean isSec = isSecretType(fieldType)
                            || fieldGraph.directRoots().stream().anyMatch(armEnv::isSecret);
                        armEnv.clearOwnershipLinks(pf.name());
                        armEnv.declare(pf.name(), fieldType, modeFromType(fieldType, false), isLin, isSec, armEnv.depth);
                        if (!fieldGraph.isEmpty()) {
                            bindAliasGraph(pf.name(), fieldGraph, armEnv);
                        }
                    }
                }
            }
            case WildcardPattern _, LiteralPattern _ -> {}
        }
    }

    private void bindMatchPatternLocal(
        Pattern pattern,
        AliasGraph scrutGraph,
        TypeExpr scrutType,
        Map<String, AliasGraph> localGraphs,
        Map<String, TypeExpr> localTypes,
        CapEnv env
    ) {
        if (pattern == null) return;
        TypeExpr resolvedScrut = typedProgram.resolveAlias(scrutType);
        switch (pattern) {
            case BindingPattern bp -> {
                localGraphs.put(bp.name(), scrutGraph);
                if (resolvedScrut != null) {
                    localTypes.put(bp.name(), resolvedScrut);
                }
            }
            case ConstructorPattern cp -> {
                String path = cp.typePath();
                String shortCtor = path.contains(".") ? path.substring(path.lastIndexOf('.') + 1) : path;
                for (int i = 0; i < cp.fields().size(); i++) {
                    var pf = cp.fields().get(i);
                    TypeExpr fieldType = resolvePatternFieldType(shortCtor, resolvedScrut, pf.name(), i);
                    AliasGraph fieldGraph = resolvePatternFieldGraph(shortCtor, scrutGraph, pf.name(), i, fieldType, env);
                    if (pf.pattern() != null) {
                        bindMatchPatternLocal(pf.pattern(), fieldGraph, fieldType, localGraphs, localTypes, env);
                    } else if (pf.name() != null) {
                        localGraphs.put(pf.name(), fieldGraph);
                        if (fieldType != null) {
                            localTypes.put(pf.name(), fieldType);
                        }
                    }
                }
            }
            case WildcardPattern _, LiteralPattern _ -> {}
        }
    }

    private TypeExpr resolvePatternFieldType(String shortCtor, TypeExpr scrutType, String fieldName, int index) {
        TypeExpr carrier = scrutType != null ? typedProgram.normalizer().unwrapToCarrier(scrutType) : null;
        if (shortCtor.equals("Some") && carrier instanceof GenericTypeExpr g
            && g.name().equals("Option") && !g.typeArgs().isEmpty()) {
            return typedProgram.resolveAlias(g.typeArgs().get(0));
        }
        if (shortCtor.equals("Ok") && carrier instanceof GenericTypeExpr g
            && g.name().equals("Result") && !g.typeArgs().isEmpty()) {
            return typedProgram.resolveAlias(g.typeArgs().get(0));
        }
        if (shortCtor.equals("Err") && carrier instanceof GenericTypeExpr g
            && g.name().equals("Result") && g.typeArgs().size() >= 2) {
            return typedProgram.resolveAlias(g.typeArgs().get(1));
        }
        if (shortCtor.equals("Pair") && carrier instanceof GenericTypeExpr g
            && g.name().equals("Pair") && index < g.typeArgs().size()) {
            return typedProgram.resolveAlias(g.typeArgs().get(index));
        }
        TopLevelDecl td = carrier != null ? typedProgram.resolveTypeTarget(carrier) : null;
        if (td == null) {
            td = typeDecls.get(shortCtor);
        }
        if (td instanceof RecordDecl r) {
            if (fieldName != null) {
                for (Param p : r.params()) {
                    if (p.name().equals(fieldName)) return typedProgram.resolveAlias(p.type());
                }
            }
            if (index < r.params().size()) return typedProgram.resolveAlias(r.params().get(index).type());
        } else if (td instanceof DataDecl d) {
            if (fieldName != null) {
                for (FieldDecl f : d.fields()) {
                    if (f.name().equals(fieldName)) return typedProgram.resolveAlias(f.type());
                }
            }
            if (index < d.fields().size()) return typedProgram.resolveAlias(d.fields().get(index).type());
        }
        return null;
    }

    private AliasGraph resolvePatternFieldGraph(
        String shortCtor,
        AliasGraph scrutGraph,
        String fieldName,
        int index,
        TypeExpr fieldType,
        CapEnv env
    ) {
        if (scrutGraph == null || scrutGraph.isEmpty()) return AliasGraph.EMPTY;
        if (shortCtor.equals("Some") || shortCtor.equals("Ok")) {
            AliasGraph fg = scrutGraph.fieldAt("value");
            if (!fg.isEmpty()) return fg;
            AliasGraph eg = scrutGraph.elementAt(index);
            if (!eg.isEmpty()) return eg;
        } else if (shortCtor.equals("Err")) {
            AliasGraph fg = scrutGraph.fieldAt("error");
            if (!fg.isEmpty()) return fg;
            AliasGraph eg = scrutGraph.elementAt(index);
            if (!eg.isEmpty()) return eg;
        } else if (shortCtor.equals("Pair")) {
            String pField = index == 0 ? "first" : (index == 1 ? "second" : null);
            if (pField != null) {
                AliasGraph fg = scrutGraph.fieldAt(pField);
                if (!fg.isEmpty()) return fg;
            }
            AliasGraph eg = scrutGraph.elementAt(index);
            if (!eg.isEmpty()) return eg;
        } else {
            String declaredName = fieldName;
            TopLevelDecl td = typeDecls.get(shortCtor);
            if (td instanceof RecordDecl r && index < r.params().size()) {
                boolean matchesParam = fieldName != null && r.params().stream().anyMatch(p -> p.name().equals(fieldName));
                if (!matchesParam) declaredName = r.params().get(index).name();
            } else if (td instanceof DataDecl d && index < d.fields().size()) {
                boolean matchesField = fieldName != null && d.fields().stream().anyMatch(f -> f.name().equals(fieldName));
                if (!matchesField) declaredName = d.fields().get(index).name();
            }
            if (declaredName != null) {
                AliasGraph fg = scrutGraph.fieldAt(declaredName);
                if (!fg.isEmpty()) return fg;
            }
            AliasGraph eg = scrutGraph.elementAt(index);
            if (!eg.isEmpty()) return eg;
        }
        if (!scrutGraph.directRoots().isEmpty() && !isPrimitiveValueType(fieldType)) {
            String synthField = fieldName != null ? fieldName : String.valueOf(index);
            Set<String> synthRoots = new LinkedHashSet<>();
            for (String owner : scrutGraph.directRoots()) {
                if (env.states.containsKey(owner)) {
                    synthRoots.add(registerSyntheticField(owner, synthField, fieldType, env));
                }
            }
            if (!synthRoots.isEmpty()) {
                return new AliasGraph(synthRoots, Map.of(), Map.of());
            }
        }
        return AliasGraph.EMPTY;
    }

    private void bindAliasGraph(String varName, AliasGraph graph, CapEnv env) {
        if (graph == null || graph.isEmpty()) return;
        AliasGraph existing = env.aliasGraphs.get(varName);
        env.aliasGraphs.put(varName, existing == null ? graph : AliasGraph.merge(existing, graph));
        for (String root : graph.directRoots()) {
            if (root.equals(varName)) continue;
            env.aliasOf.putIfAbsent(varName, root);
            env.aliasRoots.computeIfAbsent(varName, k -> new LinkedHashSet<>()).add(root);
            env.aliases.computeIfAbsent(root, k -> new LinkedHashSet<>()).add(varName);
            if (env.isLinear(root)) {
                env.linearVars.add(varName);
            }
            if (env.isSecret(root)) {
                env.secretVars.add(varName);
            }
            if (env.modes.get(root) == VarMode.READ) {
                env.modes.put(varName, VarMode.READ);
            }
            if (env.viewOf.containsKey(root)) {
                String viewOwner = env.viewOf.get(root);
                env.viewOf.put(varName, viewOwner);
                env.views.computeIfAbsent(viewOwner, k -> new LinkedHashSet<>()).add(varName);
            }
            CapState rootState = env.states.get(root);
            if (rootState == CapState.CONSUMED) {
                env.states.put(varName, CapState.CONSUMED);
            } else if (rootState == CapState.MAYBE_CONSUMED && env.states.get(varName) != CapState.CONSUMED) {
                env.states.put(varName, CapState.MAYBE_CONSUMED);
            }
        }
    }

    private AliasGraph computeAliasGraph(Expr init, CapEnv env, Map<String, AliasGraph> localGraphs) {
        return computeAliasGraph(init, env, localGraphs, Map.of(), false, new LinkedHashSet<>());
    }

    private AliasGraph computeAliasGraph(
        Expr init,
        CapEnv env,
        Map<String, AliasGraph> localGraphs,
        Map<String, TypeExpr> localTypes,
        boolean inCalleeBody,
        Set<String> visitingFns
    ) {
        if (init == null) return AliasGraph.EMPTY;
        return switch (init) {
            case ConsumeExpr _ -> AliasGraph.EMPTY; // Ownership transferred; source already consumed
            case ParenExpr p -> computeAliasGraph(p.inner(), env, localGraphs, localTypes, inCalleeBody, visitingFns);
            case PropagateExpr p -> {
                AliasGraph inner = computeAliasGraph(p.inner(), env, localGraphs, localTypes, inCalleeBody, visitingFns);
                AliasGraph unwrapped = inner.fieldAt("value");
                if (!unwrapped.isEmpty()) {
                    yield unwrapped;
                }
                if (inner.fieldElems().containsKey("error") && !inner.fieldElems().containsKey("value")) {
                    yield AliasGraph.EMPTY;
                }
                AliasGraph elem0 = inner.elementAt(0);
                if (!elem0.isEmpty()) {
                    yield elem0;
                }
                yield inner;
            }
            case IdentExpr id -> {
                if (localGraphs.containsKey(id.name())) {
                    yield localGraphs.get(id.name());
                }
                if (inCalleeBody) {
                    yield AliasGraph.EMPTY;
                }
                Set<String> roots = env.resolveAllRoots(id.name());
                AliasGraph stored = env.aliasGraphs.get(id.name());
                if (stored != null && !stored.isEmpty()) {
                    Set<String> combined = new LinkedHashSet<>(stored.directRoots());
                    combined.addAll(roots);
                    yield new AliasGraph(combined, stored.tupleElems(), stored.fieldElems());
                }
                yield new AliasGraph(roots, Map.of(), Map.of());
            }
            case TupleExpr t -> {
                Map<Integer, AliasGraph> elems = new LinkedHashMap<>();
                for (int i = 0; i < t.elements().size(); i++) {
                    AliasGraph eg = computeAliasGraph(t.elements().get(i), env, localGraphs, localTypes, inCalleeBody, visitingFns);
                    if (!eg.isEmpty()) {
                        elems.put(i, eg);
                    }
                }
                yield elems.isEmpty() ? AliasGraph.EMPTY : new AliasGraph(Set.of(), elems, Map.of());
            }
            case ConstructorExpr c -> {
                Map<String, AliasGraph> fields = new LinkedHashMap<>();
                for (var f : c.fields()) {
                    AliasGraph fg = computeAliasGraph(f.value(), env, localGraphs, localTypes, inCalleeBody, visitingFns);
                    if (!fg.isEmpty()) {
                        fields.put(f.name(), fg);
                    }
                }
                yield fields.isEmpty() ? AliasGraph.EMPTY : new AliasGraph(Set.of(), Map.of(), fields);
            }
            case CallExpr c -> {
                Expr rawCallee = c.callee();
                while (rawCallee instanceof ParenExpr p) rawCallee = p.inner();
                String wrapper = resolveWrapperConstructorName(c, env, localGraphs);
                if (wrapper != null) {
                    if ((wrapper.equals("Some") || wrapper.equals("Ok")) && !c.args().isEmpty()) {
                        AliasGraph g0 = computeAliasGraph(c.args().get(0), env, localGraphs, localTypes, inCalleeBody, visitingFns);
                        yield g0.isEmpty() ? AliasGraph.EMPTY
                            : new AliasGraph(Set.of(), Map.of(0, g0), Map.of("value", g0));
                    }
                    if (wrapper.equals("Err") && !c.args().isEmpty()) {
                        AliasGraph g0 = computeAliasGraph(c.args().get(0), env, localGraphs, localTypes, inCalleeBody, visitingFns);
                        yield g0.isEmpty() ? AliasGraph.EMPTY
                            : new AliasGraph(Set.of(), Map.of(0, g0), Map.of("error", g0));
                    }
                    if (wrapper.equals("Pair") && !c.args().isEmpty()) {
                        Map<Integer, AliasGraph> elems = new LinkedHashMap<>();
                        Map<String, AliasGraph> fields = new LinkedHashMap<>();
                        for (int i = 0; i < c.args().size(); i++) {
                            AliasGraph gi = computeAliasGraph(c.args().get(i), env, localGraphs, localTypes, inCalleeBody, visitingFns);
                            if (!gi.isEmpty()) {
                                elems.put(i, gi);
                                if (i == 0) fields.put("first", gi);
                                else if (i == 1) fields.put("second", gi);
                            }
                        }
                        yield (elems.isEmpty() && fields.isEmpty())
                            ? AliasGraph.EMPTY
                            : new AliasGraph(Set.of(), elems, fields);
                    }
                    yield AliasGraph.EMPTY;
                }
                TopLevelDecl callCtorTarget = typedProgram.resolveCallConstructorTarget(c);
                FnDecl callFnTarget = typedProgram.resolveCallTarget(c);
                if (callCtorTarget instanceof RecordDecl r) {
                    Map<String, AliasGraph> fields = new LinkedHashMap<>();
                    for (int i = 0; i < Math.min(r.params().size(), c.args().size()); i++) {
                        AliasGraph fg = computeAliasGraph(c.args().get(i), env, localGraphs, localTypes, inCalleeBody, visitingFns);
                        if (!fg.isEmpty()) {
                            fields.put(r.params().get(i).name(), fg);
                        }
                    }
                    yield fields.isEmpty() ? AliasGraph.EMPTY : new AliasGraph(Set.of(), Map.of(), fields);
                }
                if (callCtorTarget instanceof DataDecl d) {
                    Map<String, AliasGraph> fields = new LinkedHashMap<>();
                    for (int i = 0; i < Math.min(d.fields().size(), c.args().size()); i++) {
                        AliasGraph fg = computeAliasGraph(c.args().get(i), env, localGraphs, localTypes, inCalleeBody, visitingFns);
                        if (!fg.isEmpty()) {
                            fields.put(d.fields().get(i).name(), fg);
                        }
                    }
                    yield fields.isEmpty() ? AliasGraph.EMPTY : new AliasGraph(Set.of(), Map.of(), fields);
                }
                if (callFnTarget == null && rawCallee instanceof IdentExpr id) {
                    TopLevelDecl td = typeDecls.get(id.name());
                    if (td instanceof RecordDecl r) {
                        Map<String, AliasGraph> fields = new LinkedHashMap<>();
                        for (int i = 0; i < Math.min(r.params().size(), c.args().size()); i++) {
                            AliasGraph fg = computeAliasGraph(c.args().get(i), env, localGraphs, localTypes, inCalleeBody, visitingFns);
                            if (!fg.isEmpty()) {
                                fields.put(r.params().get(i).name(), fg);
                            }
                        }
                        yield fields.isEmpty() ? AliasGraph.EMPTY : new AliasGraph(Set.of(), Map.of(), fields);
                    }
                    if (td instanceof DataDecl d) {
                        Map<String, AliasGraph> fields = new LinkedHashMap<>();
                        for (int i = 0; i < Math.min(d.fields().size(), c.args().size()); i++) {
                            AliasGraph fg = computeAliasGraph(c.args().get(i), env, localGraphs, localTypes, inCalleeBody, visitingFns);
                            if (!fg.isEmpty()) {
                                fields.put(d.fields().get(i).name(), fg);
                            }
                        }
                        yield fields.isEmpty() ? AliasGraph.EMPTY : new AliasGraph(Set.of(), Map.of(), fields);
                    }
                }
                FnDecl fn = callFnTarget != null ? callFnTarget
                    : (rawCallee instanceof IdentExpr id && !localTypes.containsKey(id.name()) && !env.types.containsKey(id.name())
                        ? fnDecls.get(id.name()) : null);
                if (fn != null) {
                    String fnKey = typedProgram.qualifiedName(fn) != null ? typedProgram.qualifiedName(fn) : fn.name();
                    if (fn.body() != null && visitingFns.add(fnKey)) {
                        try {
                            Map<String, AliasGraph> paramGraphs = new LinkedHashMap<>();
                            Map<String, TypeExpr> paramTypes = new LinkedHashMap<>();
                            Set<String> calleeConsumed = getConsumedParamPaths(fn);
                            for (int i = 0; i < fn.params().size(); i++) {
                                Param p = fn.params().get(i);
                                TypeExpr pt = typedProgram.resolveAlias(p.type());
                                if (pt != null) {
                                    paramTypes.put(p.name(), pt);
                                }
                                if (!p.isConsume() && !calleeConsumed.contains(p.name()) && i < c.args().size()) {
                                    paramGraphs.put(
                                        p.name(),
                                        computeAliasGraph(c.args().get(i), env, localGraphs, localTypes, inCalleeBody, visitingFns)
                                    );
                                } else {
                                    paramGraphs.put(p.name(), AliasGraph.EMPTY);
                                }
                            }
                            yield collectBlockReturnAliasGraph(fn.body(), env, paramGraphs, paramTypes, visitingFns);
                        } finally {
                            visitingFns.remove(fnKey);
                        }
                    }
                    // Recursive call fallback: conservatively preserve non-consumed resource args if returning non-primitive
                    TypeExpr retType = typedProgram.resolveAlias(fn.returnType());
                    if (!isPrimitiveValueType(retType)) {
                        AliasGraph merged = AliasGraph.EMPTY;
                        for (int i = 0; i < Math.min(fn.params().size(), c.args().size()); i++) {
                            if (!fn.params().get(i).isConsume()) {
                                AliasGraph ag = computeAliasGraph(c.args().get(i), env, localGraphs, localTypes, inCalleeBody, visitingFns);
                                if (containsResourceOwnership(ag, env)) {
                                    merged = AliasGraph.merge(merged, ag);
                                }
                            }
                        }
                        yield merged;
                    }
                    yield AliasGraph.EMPTY;
                }
                if (rawCallee instanceof FieldAccessExpr) {
                    yield AliasGraph.EMPTY;
                }
                // Higher-order callback or opaque function call returning a non-primitive value
                TypeExpr calleeType = typedProgram.resolveAlias(inferExprType(rawCallee, env, localTypes, inCalleeBody));
                TypeExpr retType = calleeType instanceof FunctionTypeExpr ft ? typedProgram.resolveAlias(ft.returnType()) : null;
                if (retType == null || !isPrimitiveValueType(retType)) {
                    AliasGraph merged = AliasGraph.EMPTY;
                    for (var arg : c.args()) {
                        AliasGraph ag = computeAliasGraph(arg, env, localGraphs, localTypes, inCalleeBody, visitingFns);
                        if (containsResourceOwnership(ag, env)) {
                            merged = AliasGraph.merge(merged, ag);
                        }
                    }
                    yield merged;
                }
                yield AliasGraph.EMPTY;
            }
            case FieldAccessExpr fa -> {
                AliasGraph objGraph = computeAliasGraph(fa.object(), env, localGraphs, localTypes, inCalleeBody, visitingFns);
                AliasGraph fieldGraph = objGraph.fieldAt(fa.fieldName());
                if (!fieldGraph.isEmpty()) {
                    yield fieldGraph;
                }
                try {
                    int idx = Integer.parseInt(fa.fieldName());
                    AliasGraph elemGraph = objGraph.elementAt(idx);
                    if (!elemGraph.isEmpty()) yield elemGraph;
                } catch (NumberFormatException ignored) {}
                TypeExpr fieldType = typedProgram.resolveFieldType(inferExprType(fa.object(), env, localTypes, inCalleeBody), fa.fieldName());
                if (!objGraph.directRoots().isEmpty() && !isPrimitiveValueType(fieldType)) {
                    Set<String> synthRoots = new LinkedHashSet<>();
                    for (String owner : objGraph.directRoots()) {
                        if (env.states.containsKey(owner)) {
                            synthRoots.add(registerSyntheticField(owner, fa.fieldName(), fieldType, env));
                        }
                    }
                    if (!synthRoots.isEmpty()) {
                        yield new AliasGraph(synthRoots, Map.of(), Map.of());
                    }
                }
                yield AliasGraph.EMPTY;
            }
            case IfExpr i -> {
                AliasGraph thenG = computeAliasGraph(i.thenBranch(), env, localGraphs, localTypes, inCalleeBody, visitingFns);
                AliasGraph elseG = i.elseBranch() != null
                    ? computeAliasGraph(i.elseBranch(), env, localGraphs, localTypes, inCalleeBody, visitingFns)
                    : AliasGraph.EMPTY;
                yield AliasGraph.merge(thenG, elseG);
            }
            case MatchExpr m -> {
                AliasGraph scrutG = computeAliasGraph(m.scrutinee(), env, localGraphs, localTypes, inCalleeBody, visitingFns);
                TypeExpr scrutT = inferExprType(m.scrutinee(), env, localTypes, inCalleeBody);
                AliasGraph acc = AliasGraph.EMPTY;
                for (var arm : m.arms()) {
                    Map<String, AliasGraph> armGraphs = new LinkedHashMap<>(localGraphs);
                    Map<String, TypeExpr> armTypes = new LinkedHashMap<>(localTypes);
                    bindMatchPatternLocal(arm.pattern(), scrutG, scrutT, armGraphs, armTypes, env);
                    acc = AliasGraph.merge(acc, computeAliasGraph(arm.body(), env, armGraphs, armTypes, inCalleeBody, visitingFns));
                }
                yield acc;
            }
            case BlockExpr b -> {
                Map<String, AliasGraph> inner = new LinkedHashMap<>(localGraphs);
                Map<String, TypeExpr> innerTypes = new LinkedHashMap<>(localTypes);
                for (var st : b.statements()) {
                    switch (st) {
                        case ValStmt v -> {
                            inner.put(v.name(), computeAliasGraph(v.initializer(), env, inner, innerTypes, inCalleeBody, visitingFns));
                            TypeExpr vt = v.explicitType() != null ? typedProgram.resolveAlias(v.explicitType()) : inferExprType(v.initializer(), env, innerTypes, inCalleeBody);
                            if (vt != null) innerTypes.put(v.name(), vt);
                        }
                        case LetStmt l -> {
                            inner.put(l.name(), computeAliasGraph(l.initializer(), env, inner, innerTypes, inCalleeBody, visitingFns));
                            TypeExpr lt = l.explicitType() != null ? typedProgram.resolveAlias(l.explicitType()) : inferExprType(l.initializer(), env, innerTypes, inCalleeBody);
                            if (lt != null) innerTypes.put(l.name(), lt);
                        }
                        case VarStmt v -> {
                            inner.put(v.name(), computeAliasGraph(v.initializer(), env, inner, innerTypes, inCalleeBody, visitingFns));
                            TypeExpr vt = v.explicitType() != null ? typedProgram.resolveAlias(v.explicitType()) : inferExprType(v.initializer(), env, innerTypes, inCalleeBody);
                            if (vt != null) innerTypes.put(v.name(), vt);
                        }
                        case AssignStmt a -> inner.put(a.name(), computeAliasGraph(a.value(), env, inner, innerTypes, inCalleeBody, visitingFns));
                        case TupleDestructureStmt td -> {
                            AliasGraph tg = computeAliasGraph(td.initializer(), env, inner, innerTypes, inCalleeBody, visitingFns);
                            for (int i = 0; i < td.names().size(); i++) {
                                inner.put(td.names().get(i), tg.elementAt(i));
                                TypeExpr et = i < td.explicitTypes().size() ? typedProgram.resolveAlias(td.explicitTypes().get(i)) : null;
                                if (et != null) innerTypes.put(td.names().get(i), et);
                            }
                        }
                        case ExprStmt _, ReturnStmt _, InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
                    }
                }
                yield b.tailExpr() != null ? computeAliasGraph(b.tailExpr(), env, inner, innerTypes, inCalleeBody, visitingFns) : AliasGraph.EMPTY;
            }
            case ScopeExpr s -> computeAliasGraph(s.body(), env, localGraphs, localTypes, inCalleeBody, visitingFns);
            case ForkExpr f -> computeAliasGraph(f.body(), env, localGraphs, localTypes, inCalleeBody, visitingFns);
            case LiteralExpr _, HoleExpr _, BinaryExpr _, UnaryExpr _, ForExpr _, WhileExpr _, LambdaExpr _ -> AliasGraph.EMPTY;
        };
    }

    private AliasGraph collectBlockReturnAliasGraph(
        BlockExpr block,
        CapEnv env,
        Map<String, AliasGraph> localGraphs,
        Map<String, TypeExpr> localTypes,
        Set<String> visitingFns
    ) {
        if (block == null) return AliasGraph.EMPTY;
        Map<String, AliasGraph> inner = new LinkedHashMap<>(localGraphs);
        Map<String, TypeExpr> innerTypes = new LinkedHashMap<>(localTypes);
        AliasGraph acc = AliasGraph.EMPTY;
        for (var st : block.statements()) {
            switch (st) {
                case ValStmt v -> {
                    acc = AliasGraph.merge(acc, collectExprReturnAliasGraph(v.initializer(), env, inner, innerTypes, visitingFns));
                    inner.put(v.name(), computeAliasGraph(v.initializer(), env, inner, innerTypes, true, visitingFns));
                    TypeExpr vt = v.explicitType() != null ? typedProgram.resolveAlias(v.explicitType()) : inferExprType(v.initializer(), env, innerTypes, true);
                    if (vt != null) innerTypes.put(v.name(), vt);
                }
                case LetStmt l -> {
                    acc = AliasGraph.merge(acc, collectExprReturnAliasGraph(l.initializer(), env, inner, innerTypes, visitingFns));
                    inner.put(l.name(), computeAliasGraph(l.initializer(), env, inner, innerTypes, true, visitingFns));
                    TypeExpr lt = l.explicitType() != null ? typedProgram.resolveAlias(l.explicitType()) : inferExprType(l.initializer(), env, innerTypes, true);
                    if (lt != null) innerTypes.put(l.name(), lt);
                }
                case VarStmt v -> {
                    acc = AliasGraph.merge(acc, collectExprReturnAliasGraph(v.initializer(), env, inner, innerTypes, visitingFns));
                    inner.put(v.name(), computeAliasGraph(v.initializer(), env, inner, innerTypes, true, visitingFns));
                    TypeExpr vt = v.explicitType() != null ? typedProgram.resolveAlias(v.explicitType()) : inferExprType(v.initializer(), env, innerTypes, true);
                    if (vt != null) innerTypes.put(v.name(), vt);
                }
                case AssignStmt a -> {
                    acc = AliasGraph.merge(acc, collectExprReturnAliasGraph(a.value(), env, inner, innerTypes, visitingFns));
                    inner.put(a.name(), computeAliasGraph(a.value(), env, inner, innerTypes, true, visitingFns));
                }
                case TupleDestructureStmt td -> {
                    acc = AliasGraph.merge(acc, collectExprReturnAliasGraph(td.initializer(), env, inner, innerTypes, visitingFns));
                    AliasGraph tg = computeAliasGraph(td.initializer(), env, inner, innerTypes, true, visitingFns);
                    for (int i = 0; i < td.names().size(); i++) {
                        inner.put(td.names().get(i), tg.elementAt(i));
                        TypeExpr et = i < td.explicitTypes().size() ? typedProgram.resolveAlias(td.explicitTypes().get(i)) : null;
                        if (et != null) innerTypes.put(td.names().get(i), et);
                    }
                }
                case ReturnStmt r -> {
                    if (r.value() != null) {
                        acc = AliasGraph.merge(acc, collectExprReturnAliasGraph(r.value(), env, inner, innerTypes, visitingFns));
                        acc = AliasGraph.merge(acc, computeAliasGraph(r.value(), env, inner, innerTypes, true, visitingFns));
                    }
                }
                case ExprStmt es -> acc = AliasGraph.merge(acc, collectExprReturnAliasGraph(es.expr(), env, inner, innerTypes, visitingFns));
                case InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
            }
        }
        if (block.tailExpr() != null) {
            acc = AliasGraph.merge(acc, collectExprReturnAliasGraph(block.tailExpr(), env, inner, innerTypes, visitingFns));
            acc = AliasGraph.merge(acc, computeAliasGraph(block.tailExpr(), env, inner, innerTypes, true, visitingFns));
        }
        return acc;
    }

    private AliasGraph collectExprReturnAliasGraph(
        Expr expr,
        CapEnv env,
        Map<String, AliasGraph> localGraphs,
        Map<String, TypeExpr> localTypes,
        Set<String> visitingFns
    ) {
        if (expr == null) return AliasGraph.EMPTY;
        return switch (expr) {
            case BlockExpr b -> collectBlockReturnAliasGraph(b, env, localGraphs, localTypes, visitingFns);
            case ScopeExpr s -> collectBlockReturnAliasGraph(s.body(), env, localGraphs, localTypes, visitingFns);
            case IfExpr i -> AliasGraph.merge(
                collectExprReturnAliasGraph(i.condition(), env, localGraphs, localTypes, visitingFns),
                AliasGraph.merge(
                    collectBlockReturnAliasGraph(i.thenBranch(), env, localGraphs, localTypes, visitingFns),
                    collectExprReturnAliasGraph(i.elseBranch(), env, localGraphs, localTypes, visitingFns)
                )
            );
            case MatchExpr m -> {
                AliasGraph acc = collectExprReturnAliasGraph(m.scrutinee(), env, localGraphs, localTypes, visitingFns);
                for (var arm : m.arms()) {
                    acc = AliasGraph.merge(acc, collectExprReturnAliasGraph(arm.body(), env, localGraphs, localTypes, visitingFns));
                }
                yield acc;
            }
            case WhileExpr w -> AliasGraph.merge(
                collectExprReturnAliasGraph(w.condition(), env, localGraphs, localTypes, visitingFns),
                collectBlockReturnAliasGraph(w.body(), env, localGraphs, localTypes, visitingFns)
            );
            case ForExpr f -> AliasGraph.merge(
                collectExprReturnAliasGraph(f.iterable(), env, localGraphs, localTypes, visitingFns),
                collectBlockReturnAliasGraph(f.body(), env, localGraphs, localTypes, visitingFns)
            );
            case ParenExpr p -> collectExprReturnAliasGraph(p.inner(), env, localGraphs, localTypes, visitingFns);
            case PropagateExpr p -> collectExprReturnAliasGraph(p.inner(), env, localGraphs, localTypes, visitingFns);
            case ConsumeExpr c -> collectExprReturnAliasGraph(c.target(), env, localGraphs, localTypes, visitingFns);
            case UnaryExpr u -> collectExprReturnAliasGraph(u.operand(), env, localGraphs, localTypes, visitingFns);
            case FieldAccessExpr fa -> collectExprReturnAliasGraph(fa.object(), env, localGraphs, localTypes, visitingFns);
            case BinaryExpr b -> AliasGraph.merge(
                collectExprReturnAliasGraph(b.left(), env, localGraphs, localTypes, visitingFns),
                collectExprReturnAliasGraph(b.right(), env, localGraphs, localTypes, visitingFns)
            );
            case CallExpr c -> {
                AliasGraph acc = collectExprReturnAliasGraph(c.callee(), env, localGraphs, localTypes, visitingFns);
                for (var a : c.args()) {
                    acc = AliasGraph.merge(acc, collectExprReturnAliasGraph(a, env, localGraphs, localTypes, visitingFns));
                }
                yield acc;
            }
            case TupleExpr t -> {
                AliasGraph acc = AliasGraph.EMPTY;
                for (var e : t.elements()) {
                    acc = AliasGraph.merge(acc, collectExprReturnAliasGraph(e, env, localGraphs, localTypes, visitingFns));
                }
                yield acc;
            }
            case ConstructorExpr c -> {
                AliasGraph acc = AliasGraph.EMPTY;
                for (var f : c.fields()) {
                    acc = AliasGraph.merge(acc, collectExprReturnAliasGraph(f.value(), env, localGraphs, localTypes, visitingFns));
                }
                yield acc;
            }
            case LambdaExpr _, ForkExpr _, LiteralExpr _, IdentExpr _, HoleExpr _ -> AliasGraph.EMPTY;
        };
    }

    private boolean containsResourceOwnership(AliasGraph graph, CapEnv env) {
        if (graph == null || graph.isEmpty()) return false;
        for (String r : graph.directRoots()) {
            if (env.isLinear(r) || env.isCapabilityOrBorrowed(r, typedProgram.normalizer())) {
                return true;
            }
        }
        for (var sub : graph.tupleElems().values()) {
            if (containsResourceOwnership(sub, env)) return true;
        }
        for (var sub : graph.fieldElems().values()) {
            if (containsResourceOwnership(sub, env)) return true;
        }
        return false;
    }

    private void collectViewOwners(Expr init, CapEnv env, Map<String, Expr> localBindings, Set<String> out) {
        if (init == null) return;
        switch (init) {
            case ParenExpr p -> collectViewOwners(p.inner(), env, localBindings, out);
            case PropagateExpr p -> collectViewOwners(p.inner(), env, localBindings, out);
            case IdentExpr id -> {
                if (localBindings.containsKey(id.name())) {
                    Expr target = localBindings.get(id.name());
                    Map<String, Expr> next = new LinkedHashMap<>(localBindings);
                    next.remove(id.name());
                    collectViewOwners(target, env, next, out);
                    return;
                }
                if (env.viewOf.containsKey(id.name())) {
                    out.add(env.viewOf.get(id.name()));
                }
            }
            case CallExpr c -> {
                if (c.callee() instanceof FieldAccessExpr fa) {
                    String m = fa.fieldName();
                    if ((m.equals("slice") || m.equals("sliceExact") || m.equals("alloc")
                        || m.equals("borrow") || m.equals("asBytes"))
                        && fa.object() instanceof IdentExpr ownerId) {
                        out.addAll(env.resolveAllRoots(ownerId.name()));
                    }
                }
            }
            case IfExpr i -> {
                collectViewOwners(i.thenBranch(), env, localBindings, out);
                if (i.elseBranch() != null) {
                    collectViewOwners(i.elseBranch(), env, localBindings, out);
                }
            }
            case MatchExpr m -> {
                for (var arm : m.arms()) {
                    collectViewOwners(arm.body(), env, localBindings, out);
                }
            }
            case BlockExpr b -> {
                Map<String, Expr> inner = new LinkedHashMap<>(localBindings);
                for (var st : b.statements()) {
                    switch (st) {
                        case ValStmt v -> inner.put(v.name(), v.initializer());
                        case LetStmt l -> inner.put(l.name(), l.initializer());
                        case VarStmt v -> inner.put(v.name(), v.initializer());
                        case AssignStmt a -> inner.put(a.name(), a.value());
                        case ExprStmt _, ReturnStmt _, TupleDestructureStmt _, InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
                    }
                }
                if (b.tailExpr() != null) {
                    collectViewOwners(b.tailExpr(), env, inner, out);
                }
            }
            case ScopeExpr s -> collectViewOwners(s.body(), env, localBindings, out);
            case ForkExpr f -> collectViewOwners(f.body(), env, localBindings, out);
            case LiteralExpr _, HoleExpr _, BinaryExpr _, UnaryExpr _,
                 FieldAccessExpr _, ConstructorExpr _, ForExpr _, WhileExpr _,
                 LambdaExpr _, ConsumeExpr _, TupleExpr _ -> {}
        }
    }

    private void checkBudgetLiteralInit(String varName, Expr init, CapEnv env) {
        if (init instanceof CallExpr c && !c.args().isEmpty()
            && c.args().get(0) instanceof LiteralExpr lit && lit.value() instanceof Number n) {
            TypeExpr t = env.types.get(varName);
            if (t != null && typeName(t).equals("Budget")) {
                env.budgetLimits.put(varName, n.longValue());
            }
        }
    }

    private VarMode modeFromType(TypeExpr t, boolean isConsume) {
        if (isConsume) return VarMode.OWNED;
        TypeExpr resolved = typedProgram.resolveAlias(t);
        if (resolved instanceof CapabilityTypeExpr cap) {
            return cap.mode() == CapabilityTypeExpr.CapabilityMode.READ ? VarMode.READ : VarMode.UPDATE;
        }
        return VarMode.OWNED;
    }

    private boolean isSecretType(TypeExpr t) {
        return t != null && typeName(t).equals("Secret");
    }

    private boolean isSecretExpr(Expr expr, CapEnv env) {
        if (expr == null) return false;
        return switch (expr) {
            case IdentExpr id -> env.isSecret(id.name());
            case FieldAccessExpr fa -> isSecretExpr(fa.object(), env)
                || isSecretType(typedProgram.resolveFieldType(inferExprType(fa.object(), env), fa.fieldName()));
            case CallExpr c -> {
                if (c.callee() instanceof FieldAccessExpr fa
                    && fa.object() instanceof IdentExpr obj
                    && obj.name().equals("Secret")
                    && (fa.fieldName().equals("of") || fa.fieldName().equals("map"))) {
                    yield true;
                }
                FnDecl resolvedSecretFn = typedProgram.resolveCallTarget(c);
                if (resolvedSecretFn != null && isSecretType(resolvedSecretFn.returnType())) {
                    yield true;
                }
                if (c.callee() instanceof IdentExpr id) {
                    FnDecl fn = fnDecls.get(id.name());
                    if (fn != null && isSecretType(fn.returnType())) {
                        yield true;
                    }
                }
                yield false;
            }
            case ParenExpr p -> isSecretExpr(p.inner(), env);
            case PropagateExpr p -> isSecretExpr(p.inner(), env);
            case IfExpr i -> isSecretExpr(i.thenBranch(), env) || isSecretExpr(i.elseBranch(), env);
            case BlockExpr b -> isSecretExpr(b.tailExpr(), env);
            case MatchExpr m -> m.arms().stream().anyMatch(a -> isSecretExpr(a.body(), env));
            case LiteralExpr _, HoleExpr _, BinaryExpr _, UnaryExpr _,
                 ConstructorExpr _, ForExpr _, WhileExpr _, LambdaExpr _,
                 ScopeExpr _, ForkExpr _, ConsumeExpr _, TupleExpr _ -> false;
        };
    }

    private TypeExpr inferExprType(Expr expr, CapEnv env) {
        return inferExprType(expr, env, Map.of(), false);
    }

    private TypeExpr inferExprType(Expr expr, CapEnv env, Map<String, TypeExpr> localTypes, boolean inCalleeBody) {
        if (expr == null) return null;
        Expr unwrapped = expr;
        while (unwrapped instanceof ParenExpr p) unwrapped = p.inner();
        if (unwrapped instanceof LambdaExpr l) {
            return new FunctionTypeExpr(
                l.params().stream().map(p -> typedProgram.resolveAlias(p.type())).toList(),
                typedProgram.typeOf(l),
                List.of(),
                List.of(),
                l.span()
            );
        }
        if (!inCalleeBody && unwrapped instanceof IdentExpr id && !localTypes.containsKey(id.name())) {
            TypeExpr envType = typedProgram.resolveAlias(env.types.get(id.name()));
            if (envType instanceof FunctionTypeExpr) {
                return envType;
            }
        }
        if (!inCalleeBody && !(expr instanceof IdentExpr id && localTypes.containsKey(id.name()))) {
            TypeExpr recorded = typedProgram.typeOf(expr);
            if (recorded != null) {
                return recorded;
            }
        }
        return switch (expr) {
            case IdentExpr id -> {
                if (localTypes.containsKey(id.name())) {
                    yield typedProgram.resolveAlias(localTypes.get(id.name()));
                }
                if (inCalleeBody) {
                    yield null;
                }
                TypeExpr vt = typedProgram.resolveAlias(env.types.get(id.name()));
                if (vt != null) {
                    yield vt;
                }
                FnDecl fn = fnDecls.get(id.name());
                if (fn != null) {
                    yield new FunctionTypeExpr(
                        fn.params().stream().map(p -> typedProgram.resolveAlias(p.type())).toList(),
                        typedProgram.resolveAlias(fn.returnType()),
                        fn.effects(),
                        fn.captureBounds(),
                        fn.span()
                    );
                }
                yield null;
            }
            case ParenExpr p -> inferExprType(p.inner(), env, localTypes, inCalleeBody);
            case ConsumeExpr c -> inferExprType(c.target(), env, localTypes, inCalleeBody);
            case FieldAccessExpr fa -> typedProgram.resolveFieldType(inferExprType(fa.object(), env, localTypes, inCalleeBody), fa.fieldName());
            case CallExpr c -> {
                FnDecl resolvedCallFn = typedProgram.resolveCallTarget(c);
                if (resolvedCallFn != null) {
                    yield typedProgram.resolveAlias(resolvedCallFn.returnType());
                }
                Expr rawCallee = c.callee();
                while (rawCallee instanceof ParenExpr p) rawCallee = p.inner();
                String wrapper = resolveWrapperConstructorName(c, env, Map.of());
                if (wrapper != null) {
                    if (wrapper.equals("Some") && c.args().size() == 1) {
                        TypeExpr a0 = inferExprType(c.args().get(0), env, localTypes, inCalleeBody);
                        yield new GenericTypeExpr("Option",
                            List.of(a0 != null ? a0 : new SimpleTypeExpr("_", c.span())), c.span());
                    }
                    if (wrapper.equals("Ok") && c.args().size() == 1) {
                        TypeExpr a0 = inferExprType(c.args().get(0), env, localTypes, inCalleeBody);
                        yield new GenericTypeExpr("Result",
                            List.of(a0 != null ? a0 : new SimpleTypeExpr("_", c.span()), new SimpleTypeExpr("_", c.span())), c.span());
                    }
                    if (wrapper.equals("Err") && c.args().size() == 1) {
                        TypeExpr a0 = inferExprType(c.args().get(0), env, localTypes, inCalleeBody);
                        yield new GenericTypeExpr("Result",
                            List.of(new SimpleTypeExpr("_", c.span()), a0 != null ? a0 : new SimpleTypeExpr("_", c.span())), c.span());
                    }
                    if (wrapper.equals("Pair") && c.args().size() == 2) {
                        TypeExpr a0 = inferExprType(c.args().get(0), env, localTypes, inCalleeBody);
                        TypeExpr a1 = inferExprType(c.args().get(1), env, localTypes, inCalleeBody);
                        yield new GenericTypeExpr("Pair",
                            List.of(a0 != null ? a0 : new SimpleTypeExpr("_", c.span()),
                                a1 != null ? a1 : new SimpleTypeExpr("_", c.span())), c.span());
                    }
                }
                if (rawCallee instanceof IdentExpr id) {
                    FnDecl fn = fnDecls.get(id.name());
                    if (fn != null) yield typedProgram.resolveAlias(fn.returnType());
                    if (typeDecls.containsKey(id.name())) yield new SimpleTypeExpr(id.name(), c.span());
                }
                TypeExpr calleeT = typedProgram.resolveAlias(inferExprType(rawCallee, env, localTypes, inCalleeBody));
                if (calleeT instanceof FunctionTypeExpr ft) {
                    yield typedProgram.resolveAlias(ft.returnType());
                }
                yield null;
            }
            case ConstructorExpr c -> {
                String shortName = c.typePath().contains(".")
                    ? c.typePath().substring(c.typePath().lastIndexOf('.') + 1)
                    : c.typePath();
                yield new SimpleTypeExpr(shortName, c.span());
            }
            case IfExpr i -> {
                TypeExpr thenT = inferExprType(i.thenBranch(), env, localTypes, inCalleeBody);
                yield thenT != null ? thenT : inferExprType(i.elseBranch(), env, localTypes, inCalleeBody);
            }
            case MatchExpr m -> {
                for (var arm : m.arms()) {
                    TypeExpr at = inferExprType(arm.body(), env, localTypes, inCalleeBody);
                    if (at != null) yield at;
                }
                yield null;
            }
            case BlockExpr b -> inferExprType(b.tailExpr(), env, localTypes, inCalleeBody);
            case LambdaExpr l -> new FunctionTypeExpr(
                l.params().stream().map(p -> typedProgram.resolveAlias(p.type())).toList(),
                typedProgram.typeOf(l),
                List.of(),
                List.of(),
                l.span()
            );
            case LiteralExpr _, HoleExpr _, BinaryExpr _, UnaryExpr _,
                 PropagateExpr _, ForExpr _, WhileExpr _,
                 ScopeExpr _, ForkExpr _, TupleExpr _ -> null;
        };
    }

    private boolean isLinearType(TypeExpr t) {
        if (t == null) return false;
        String n = typeName(t);
        return n.equals("Arena") || n.equals("OwnedBytes") || n.equals("Budget");
    }

    private boolean isLinearExpr(Expr expr, CapEnv env) {
        if (expr == null) return false;
        return switch (expr) {
            case IdentExpr id -> env.isLinear(id.name());
            case ParenExpr p -> isLinearExpr(p.inner(), env);
            case PropagateExpr p -> isLinearExpr(p.inner(), env);
            case IfExpr i -> isLinearExpr(i.thenBranch(), env) || isLinearExpr(i.elseBranch(), env);
            case BlockExpr b -> isLinearExpr(b.tailExpr(), env);
            case MatchExpr m -> m.arms().stream().anyMatch(a -> isLinearExpr(a.body(), env));
            case LiteralExpr _, HoleExpr _, BinaryExpr _, UnaryExpr _,
                 CallExpr _, FieldAccessExpr _, ConstructorExpr _, ForExpr _,
                 WhileExpr _, LambdaExpr _, ScopeExpr _, ForkExpr _,
                 ConsumeExpr _, TupleExpr _ -> false;
        };
    }

    private boolean isViewType(TypeExpr t) {
        if (t == null) return false;
        String n = typeName(t);
        return n.equals("Slice") || n.equals("Bytes");
    }

    private static String qualify(String modulePath, String name) {
        return (modulePath == null || modulePath.isEmpty()) ? name : modulePath + "." + name;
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
        ProtocolDecl q = qualifiedProtocols.get(name);
        if (q != null) return q;
        q = typedProgram.qualifiedProtocolDecls().get(name);
        if (q != null) return q;
        TypeAliasDecl qAlias = typedProgram.qualifiedTypeAliases().get(name);
        if (qAlias != null) {
            return resolveProtocolFromAlias(qAlias, new HashSet<>(List.of(name)));
        }
        if (name.contains(".")) {
            return null;
        }
        if (unit != null) {
            String mod = unit.modulePath() != null ? unit.modulePath() : "";
            ProtocolDecl sameMod = qualifiedProtocols.get(qualify(mod, name));
            if (sameMod != null) return sameMod;
            for (TopLevelDecl decl : unit.declarations()) {
                if (decl instanceof TypeAliasDecl ta && ta.name().equals(name)) {
                    return resolveProtocolFromAlias(ta, new HashSet<>(List.of(qualify(mod, name), name)));
                }
                if ((decl instanceof RecordDecl r && r.name().equals(name))
                    || (decl instanceof DataDecl d && d.name().equals(name))
                    || (decl instanceof EnumDecl e && e.name().equals(name))) {
                    return null;
                }
            }
            for (ImportDecl imp : unit.imports()) {
                if (imp.isWildcard() || imp.names().contains(name)) {
                    String impKey = qualify(imp.modulePath(), name);
                    ProtocolDecl impProto = qualifiedProtocols.get(impKey);
                    if (impProto != null) return impProto;
                    TypeAliasDecl impAlias = typedProgram.qualifiedTypeAliases().get(impKey);
                    if (impAlias != null) {
                        return resolveProtocolFromAlias(impAlias, new HashSet<>(List.of(impKey, name)));
                    }
                    if (typedProgram.qualifiedRecordDecls().containsKey(impKey)
                        || typedProgram.qualifiedDataDecls().containsKey(impKey)
                        || typedProgram.qualifiedEnumDecls().containsKey(impKey)) {
                        return null;
                    }
                }
            }
        }
        ProtocolDecl fallback = protocols.get(name);
        if (fallback != null) return fallback;
        TypeAliasDecl fallbackAlias = typedProgram.typeAliases().get(name);
        if (fallbackAlias != null) {
            return resolveProtocolFromAlias(fallbackAlias, new HashSet<>(List.of(name)));
        }
        return null;
    }

    private ProtocolDecl resolveProtocolFromAlias(TypeAliasDecl alias, Set<String> visited) {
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
        String targetName = typeName(carrier);
        if (targetName == null || targetName.isEmpty() || !visited.add(targetName)) {
            return null;
        }
        ProtocolDecl q = qualifiedProtocols.get(targetName);
        if (q != null) return q;
        q = typedProgram.qualifiedProtocolDecls().get(targetName);
        if (q != null) return q;
        return protocols.get(targetName);
    }

    private ProtocolDecl resolveParentProtocol(ProtocolDecl proto) {
        if (proto == null || proto.parentProtocol() == null || proto.parentProtocol().isEmpty()) {
            return null;
        }
        return resolveProtocolByName(proto.parentProtocol(), protocolUnits.get(proto));
    }

    private ProtocolDecl resolveProtocolFromType(TypeExpr type) {
        if (type == null) return null;
        TopLevelDecl rawTarget = typedProgram.resolveTypeTarget(type);
        if (rawTarget instanceof ProtocolDecl tp) {
            return tp;
        }
        if (rawTarget != null && !(rawTarget instanceof TypeAliasDecl)) {
            return null;
        }
        TypeExpr carrier = typedProgram.normalizer().unwrapToCarrier(type);
        if (carrier == null) return null;
        TopLevelDecl target = typedProgram.resolveTypeTarget(carrier);
        if (target instanceof ProtocolDecl tp) {
            return tp;
        }
        if (target != null) {
            return null;
        }
        String name = typeName(carrier);
        if (name == null || name.isEmpty()) return null;
        return resolveProtocolByName(name, currentUnit);
    }

    private List<ProtocolDecl.Transition> collectProtocolTransitions(ProtocolDecl proto, String action) {
        if (proto == null || action == null) return List.of();
        Set<String> allowedStates = new LinkedHashSet<>(proto.states());
        Set<String> finalStates = new LinkedHashSet<>(proto.finalStates());
        List<ProtocolDecl.Transition> result = new ArrayList<>();
        Set<String> seenPairs = new HashSet<>();
        for (var t : proto.transitions()) {
            if (t.name().equals(action) && seenPairs.add(t.fromState() + "\0" + t.name())) {
                result.add(t);
            }
        }
        Set<ProtocolDecl> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        visited.add(proto);
        ProtocolDecl cur = resolveParentProtocol(proto);
        while (cur != null && visited.add(cur)) {
            for (var t : cur.transitions()) {
                if (t.name().equals(action)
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

    private static String extractKnownFromState(TypeExpr carrier) {
        if (carrier instanceof GenericTypeExpr g && !g.typeArgs().isEmpty()
            && g.typeArgs().get(0) instanceof SimpleTypeExpr st
            && !"_".equals(st.name())) {
            return st.name();
        }
        return null;
    }

    private String extractArgProtocolState(List<Expr> args, CapEnv env) {
        if (args.isEmpty()) return null;
        Expr first = args.get(0);
        while (first instanceof ConsumeExpr || first instanceof ParenExpr) {
            if (first instanceof ConsumeExpr ce) first = ce.target();
            else if (first instanceof ParenExpr pe) first = pe.inner();
        }
        TypeExpr argType = inferExprType(first, env);
        if (argType == null) {
            argType = typedProgram.typeOf(first);
        }
        return extractKnownFromState(typedProgram.normalizer().unwrapToCarrier(argType));
    }

    private List<ProtocolDecl.Transition> matchProtocolTransitions(ProtocolDecl proto, String action, String knownFromState) {
        List<ProtocolDecl.Transition> candidates = collectProtocolTransitions(proto, action);
        if (knownFromState != null) {
            List<ProtocolDecl.Transition> exact = new ArrayList<>();
            for (var t : candidates) {
                if (t.fromState().equals(knownFromState)) {
                    exact.add(t);
                }
            }
            if (!exact.isEmpty()) {
                return exact;
            }
        }
        return candidates;
    }

    private ProtocolDecl.Transition matchProtocolTransition(ProtocolDecl proto, String action, String knownFromState) {
        List<ProtocolDecl.Transition> matched = matchProtocolTransitions(proto, action, knownFromState);
        if (matched.size() == 1) {
            return matched.get(0);
        }
        if (knownFromState != null) {
            for (var t : matched) {
                if (t.fromState().equals(knownFromState)) {
                    return t;
                }
            }
        }
        return null;
    }

    private String qualifiedProtocolLabel(ProtocolDecl proto) {
        String q = typedProgram.qualifiedName(proto);
        return (q != null && !q.isEmpty()) ? q : proto.name();
    }

    private void checkProtocolTransitionEffects(
        ProtocolDecl proto,
        String action,
        String receiverKnownFromState,
        List<Expr> args,
        CapEnv env,
        SourceSpan span
    ) {
        if (proto == null) return;
        String knownFromState = receiverKnownFromState != null
            ? receiverKnownFromState
            : extractArgProtocolState(args, env);
        Set<String> requiredEffects = new LinkedHashSet<>();
        for (var matched : matchProtocolTransitions(proto, action, knownFromState)) {
            requiredEffects.addAll(matched.effects());
        }
        for (var eff : requiredEffects) {
            requireEffect(eff, env, span);
        }
    }

    private TypeExpr inferResourceType(Expr init, CapEnv env) {
        if (init == null) return null;
        if (init instanceof IdentExpr id) {
            return env.types.get(id.name());
        }
        if (init instanceof ConsumeExpr ce) {
            return inferResourceType(ce.target(), env);
        }
        if (init instanceof ParenExpr pe) {
            return inferResourceType(pe.inner(), env);
        }
        if (init instanceof CallExpr c && c.callee() instanceof FieldAccessExpr fa) {
            if (fa.object() instanceof IdentExpr objId && objId.name().equals("Budget") && fa.fieldName().equals("mint")) {
                return new SimpleTypeExpr("Budget", c.span());
            }
            String qObjPath = extractQualifiedPath(fa.object());
            String rootIdent = rootIdentName(fa.object());
            if (qObjPath != null && (rootIdent == null || !env.types.containsKey(rootIdent))) {
                ProtocolDecl staticProto = resolveProtocolByName(qObjPath, currentUnit);
                if (staticProto != null) {
                    String protoLabel = qualifiedProtocolLabel(staticProto);
                    boolean isFactory = fa.fieldName().equals("start") || fa.fieldName().equals("init")
                        || fa.fieldName().equals("open") || fa.fieldName().equals("new");
                    if (isFactory && c.args().isEmpty()
                        && staticProto.initialState() != null && !staticProto.initialState().isEmpty()) {
                        return new GenericTypeExpr(protoLabel,
                            List.of(new SimpleTypeExpr(staticProto.initialState(), c.span())),
                            c.span());
                    }
                    String knownFromState = extractArgProtocolState(c.args(), env);
                    List<ProtocolDecl.Transition> matched = matchProtocolTransitions(staticProto, fa.fieldName(), knownFromState);
                    String agreedToState = agreedToState(matched);
                    if (agreedToState != null) {
                        return new GenericTypeExpr(protoLabel,
                            List.of(new SimpleTypeExpr(agreedToState, c.span())),
                            c.span());
                    }
                    return new SimpleTypeExpr(protoLabel, c.span());
                }
            }
            TypeExpr objType = inferExprType(fa.object(), env);
            if (objType == null) {
                objType = typedProgram.typeOf(fa.object());
            }
            ProtocolDecl instProto = resolveProtocolFromType(objType);
            if (instProto != null) {
                List<ProtocolDecl.Transition> candidates = collectProtocolTransitions(instProto, fa.fieldName());
                if (fa.fieldName().equals("state") && candidates.isEmpty()) {
                    return new SimpleTypeExpr("String", c.span());
                }
                String protoLabel = qualifiedProtocolLabel(instProto);
                String knownFromState = extractKnownFromState(typedProgram.normalizer().unwrapToCarrier(objType));
                List<ProtocolDecl.Transition> matched = matchProtocolTransitions(instProto, fa.fieldName(), knownFromState);
                String agreedToState = agreedToState(matched);
                if (agreedToState != null) {
                    return new GenericTypeExpr(protoLabel,
                        List.of(new SimpleTypeExpr(agreedToState, c.span())),
                        c.span());
                }
                return new SimpleTypeExpr(protoLabel, c.span());
            }
        }
        return inferExprType(init, env);
    }

    private static String agreedToState(List<ProtocolDecl.Transition> matched) {
        if (matched == null || matched.isEmpty()) return null;
        String toState = null;
        for (var t : matched) {
            if (toState == null) {
                toState = t.toState();
            } else if (!toState.equals(t.toState())) {
                return null;
            }
        }
        return toState;
    }

    private boolean isBudgetSplitCall(Expr init, CapEnv env) {
        if (init instanceof ParenExpr pe) return isBudgetSplitCall(pe.inner(), env);
        if (init instanceof CallExpr c && c.callee() instanceof FieldAccessExpr fa
            && fa.fieldName().equals("split")) {
            if (fa.object() instanceof IdentExpr objId && objId.name().equals("Budget")) {
                return true;
            }
            return isBudgetExpr(fa.object(), env);
        }
        return false;
    }

    private boolean isBudgetExpr(Expr expr, CapEnv env) {
        if (expr == null) return false;
        Expr unwrapped = expr;
        while (unwrapped instanceof ParenExpr pe) unwrapped = pe.inner();
        if (unwrapped instanceof ConsumeExpr ce) return isBudgetExpr(ce.target(), env);
        if (unwrapped instanceof IdentExpr id) return isBudgetBinding(id.name(), env);
        TypeExpr t = inferExprType(unwrapped, env);
        return t != null && typeName(t).equals("Budget");
    }

    private boolean isBudgetBinding(String name, CapEnv env) {
        if (env.budgetLimits.containsKey(name)) return true;
        TypeExpr t = env.types.get(name);
        return t != null && typeName(t).equals("Budget");
    }

    private String typeName(TypeExpr t) {
        TypeExpr resolved = typedProgram.resolveAlias(t);
        if (resolved == null) return "";
        return switch (resolved) {
            case SimpleTypeExpr s -> s.name();
            case GenericTypeExpr g -> g.name();
            case CapabilityTypeExpr c -> typeName(c.inner());
            case RefinedTypeExpr r -> typeName(r.baseType());
            case RangeTypeExpr r -> typeName(r.baseType());
            case UnitTypeExpr _, CaptureSetTypeExpr _, FunctionTypeExpr _, TupleTypeExpr _ -> "";
        };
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
                 ForExpr _, WhileExpr _, LambdaExpr _, ForkExpr _, ConsumeExpr _,
                 TupleExpr _ -> false;
        };
    }

    private enum VarMode { READ, UPDATE, OWNED }
    private enum CapState { ALIVE, CONSUMED, MAYBE_CONSUMED }

    private static final class ForkRecord {
        final Map<String, VarMode> accesses = new LinkedHashMap<>();
    }

    private static final class ScopeContext {
        final int depth;
        final List<ForkRecord> forks = new ArrayList<>();
        ScopeContext(int depth) { this.depth = depth; }
        boolean hasUnjoinedForkUsing(String varName) {
            for (var f : forks) {
                if (f.accesses.containsKey(varName)) return true;
            }
            return false;
        }
    }

    private record AliasGraph(
        Set<String> directRoots,
        Map<Integer, AliasGraph> tupleElems,
        Map<String, AliasGraph> fieldElems
    ) {
        static final AliasGraph EMPTY = new AliasGraph(Set.of(), Map.of(), Map.of());

        boolean isEmpty() {
            return directRoots.isEmpty() && tupleElems.isEmpty() && fieldElems.isEmpty();
        }

        AliasGraph elementAt(int idx) {
            return tupleElems.getOrDefault(idx, EMPTY);
        }

        AliasGraph fieldAt(String field) {
            return fieldElems.getOrDefault(field, EMPTY);
        }

        Set<String> nestedRoots() {
            Set<String> out = new LinkedHashSet<>();
            for (AliasGraph sub : tupleElems.values()) {
                sub.collectAllRoots(out);
            }
            for (AliasGraph sub : fieldElems.values()) {
                sub.collectAllRoots(out);
            }
            return out;
        }

        private void collectAllRoots(Set<String> out) {
            out.addAll(directRoots);
            for (AliasGraph sub : tupleElems.values()) {
                sub.collectAllRoots(out);
            }
            for (AliasGraph sub : fieldElems.values()) {
                sub.collectAllRoots(out);
            }
        }

        AliasGraph filterOuter(Set<String> outerVars) {
            Set<String> filteredRoots = new LinkedHashSet<>();
            for (String r : directRoots) {
                if (outerVars.contains(r)) filteredRoots.add(r);
            }
            Map<Integer, AliasGraph> filteredTuple = new LinkedHashMap<>();
            for (var e : tupleElems.entrySet()) {
                AliasGraph sub = e.getValue().filterOuter(outerVars);
                if (!sub.isEmpty()) filteredTuple.put(e.getKey(), sub);
            }
            Map<String, AliasGraph> filteredFields = new LinkedHashMap<>();
            for (var e : fieldElems.entrySet()) {
                AliasGraph sub = e.getValue().filterOuter(outerVars);
                if (!sub.isEmpty()) filteredFields.put(e.getKey(), sub);
            }
            if (filteredRoots.isEmpty() && filteredTuple.isEmpty() && filteredFields.isEmpty()) {
                return EMPTY;
            }
            return new AliasGraph(filteredRoots, filteredTuple, filteredFields);
        }

        static AliasGraph merge(AliasGraph a, AliasGraph b) {
            if (a == null || a.isEmpty()) return b != null ? b : EMPTY;
            if (b == null || b.isEmpty()) return a;
            Set<String> roots = new LinkedHashSet<>(a.directRoots);
            roots.addAll(b.directRoots);
            Map<Integer, AliasGraph> tuple = new LinkedHashMap<>(a.tupleElems);
            for (var e : b.tupleElems.entrySet()) {
                tuple.merge(e.getKey(), e.getValue(), AliasGraph::merge);
            }
            Map<String, AliasGraph> fields = new LinkedHashMap<>(a.fieldElems);
            for (var e : b.fieldElems.entrySet()) {
                fields.merge(e.getKey(), e.getValue(), AliasGraph::merge);
            }
            return new AliasGraph(roots, tuple, fields);
        }
    }

    private static final class CapEnv {
        final Set<String> allowedEffects;
        final Set<String> captureBounds;
        final Map<String, TypeExpr> types = new LinkedHashMap<>();
        final Map<String, VarMode> modes = new LinkedHashMap<>();
        final Map<String, CapState> states = new LinkedHashMap<>();
        final Map<String, Integer> declDepths = new LinkedHashMap<>();
        final Set<String> linearVars = new LinkedHashSet<>();
        final Set<String> secretVars = new LinkedHashSet<>();
        final Set<String> consumeParams = new LinkedHashSet<>();
        final Map<String, String> aliasOf = new LinkedHashMap<>();
        final Map<String, Set<String>> aliasRoots = new LinkedHashMap<>();
        final Map<String, Set<String>> aliases = new LinkedHashMap<>();
        final Map<String, Set<String>> syntheticChildren = new LinkedHashMap<>();
        final Map<String, AliasGraph> aliasGraphs = new LinkedHashMap<>();
        final Map<String, String> viewOf = new LinkedHashMap<>();
        final Map<String, Set<String>> views = new LinkedHashMap<>();
        final Map<String, Long> budgetLimits = new LinkedHashMap<>();
        int depth = 0;
        int loopDepth = 0;
        final Deque<Integer> loopEntryDepths = new ArrayDeque<>();
        boolean inSecretMap = false;
        ScopeContext activeScope = null;
        ForkRecord currentFork = null;

        CapEnv(List<String> allowedEffects, List<String> captureBounds) {
            this.allowedEffects = new LinkedHashSet<>(allowedEffects != null ? allowedEffects : List.of());
            this.captureBounds = new LinkedHashSet<>(captureBounds != null ? captureBounds : List.of());
        }

        boolean isCapabilityOrBorrowed(String name, TypeNormalizer normalizer) {
            VarMode m = modes.get(name);
            if (m == VarMode.READ || m == VarMode.UPDATE) return true;
            if (linearVars.contains(name) || viewOf.containsKey(name)) return true;
            TypeExpr t = types.get(name);
            TypeExpr resolved = normalizer != null ? normalizer.resolve(t) : t;
            if (resolved instanceof CapabilityTypeExpr) return true;
            TypeExpr carrier = normalizer != null ? normalizer.unwrapToCarrier(resolved) : resolved;
            return carrier instanceof GenericTypeExpr g
                && g.typeArgs().stream().anyMatch(a -> a instanceof CaptureSetTypeExpr);
        }

        void declare(String name, TypeExpr type, VarMode mode, boolean isLinear, boolean isSecret, int depth) {
            if (type != null) {
                types.put(name, type);
            } else {
                types.remove(name);
            }
            modes.put(name, mode);
            states.put(name, CapState.ALIVE);
            declDepths.put(name, depth);
            if (isLinear) linearVars.add(name); else linearVars.remove(name);
            if (isSecret) secretVars.add(name); else secretVars.remove(name);
            consumeParams.remove(name);
            budgetLimits.remove(name);
        }

        void clearOwnershipLinks(String varName) {
            aliasOf.remove(varName);
            aliasRoots.remove(varName);
            aliasGraphs.remove(varName);
            viewOf.remove(varName);
            for (var it = aliases.entrySet().iterator(); it.hasNext(); ) {
                var entry = it.next();
                entry.getValue().remove(varName);
                if (entry.getValue().isEmpty()) {
                    it.remove();
                }
            }
            for (var it = views.entrySet().iterator(); it.hasNext(); ) {
                var entry = it.next();
                entry.getValue().remove(varName);
                if (entry.getValue().isEmpty()) {
                    it.remove();
                }
            }
            Set<String> synth = syntheticChildren.remove(varName);
            Set<String> children = aliases.remove(varName);
            if (children != null && !children.isEmpty()) {
                List<String> detachedOrphans = new ArrayList<>();
                for (String child : children) {
                    if (synth != null && synth.contains(child)) continue;
                    Set<String> childRoots = aliasRoots.get(child);
                    if (childRoots != null) {
                        childRoots.remove(varName);
                        if (childRoots.isEmpty()) {
                            aliasRoots.remove(child);
                        }
                    }
                    if (varName.equals(aliasOf.get(child))) {
                        if (childRoots != null && !childRoots.isEmpty()) {
                            aliasOf.put(child, childRoots.iterator().next());
                        } else {
                            aliasOf.remove(child);
                        }
                    }
                    if (!aliasOf.containsKey(child) && !aliasRoots.containsKey(child)) {
                        detachedOrphans.add(child);
                    }
                }
                if (detachedOrphans.size() >= 2) {
                    String newAnchor = detachedOrphans.get(0);
                    for (int i = 1; i < detachedOrphans.size(); i++) {
                        String sibling = detachedOrphans.get(i);
                        aliasOf.put(sibling, newAnchor);
                        aliasRoots.computeIfAbsent(sibling, k -> new LinkedHashSet<>()).add(newAnchor);
                        aliases.computeIfAbsent(newAnchor, k -> new LinkedHashSet<>()).add(sibling);
                    }
                }
            }
        }

        boolean isSecret(String name) { return secretVars.contains(name); }
        boolean isLinear(String name) { return linearVars.contains(name); }

        boolean hasLiveViews(String owner) {
            Set<String> vs = views.get(owner);
            if (vs == null) return false;
            for (String v : vs) {
                if (states.get(v) == CapState.ALIVE) return true;
            }
            return false;
        }

        boolean hasConsumedSyntheticChild(String owner) {
            Set<String> visited = new LinkedHashSet<>();
            Deque<String> work = new ArrayDeque<>();
            Set<String> direct = syntheticChildren.get(owner);
            if (direct != null) {
                work.addAll(direct);
            }
            while (!work.isEmpty()) {
                String cur = work.poll();
                if (!visited.add(cur)) continue;
                CapState st = states.get(cur);
                if (st == CapState.CONSUMED || st == CapState.MAYBE_CONSUMED) {
                    return true;
                }
                Set<String> nested = syntheticChildren.get(cur);
                if (nested != null) {
                    work.addAll(nested);
                }
            }
            return false;
        }

        String resolveAlias(String name) {
            String cur = name;
            Set<String> seen = new LinkedHashSet<>();
            while (aliasOf.containsKey(cur) && seen.add(cur)) {
                cur = aliasOf.get(cur);
            }
            return cur;
        }

        Set<String> resolveAllRoots(String name) {
            Set<String> roots = new LinkedHashSet<>();
            Set<String> visited = new LinkedHashSet<>();
            Deque<String> work = new ArrayDeque<>();
            work.add(name);
            while (!work.isEmpty()) {
                String cur = work.poll();
                if (!visited.add(cur)) continue;
                Set<String> parents = aliasRoots.get(cur);
                if (parents != null && !parents.isEmpty()) {
                    work.addAll(parents);
                } else if (aliasOf.containsKey(cur)) {
                    work.add(aliasOf.get(cur));
                } else {
                    roots.add(cur);
                }
            }
            if (roots.isEmpty()) {
                roots.add(name);
            }
            return roots;
        }

        void markConsumed(String name) {
            // Phase 1 (UP): find all possible root owners that `name` may alias
            Set<String> roots = resolveAllRoots(name);
            // Phase 2 (DOWN): invalidate `name`, its possible roots, and all aliases derived from them
            Set<String> visited = new LinkedHashSet<>();
            Deque<String> worklist = new ArrayDeque<>();
            worklist.add(name);
            worklist.addAll(roots);
            while (!worklist.isEmpty()) {
                String cur = worklist.poll();
                if (!visited.add(cur)) continue;
                states.put(cur, CapState.CONSUMED);
                Set<String> al = aliases.get(cur);
                if (al != null) {
                    worklist.addAll(al);
                }
            }
        }

        Set<String> declaredVarsSnapshot() {
            return new LinkedHashSet<>(states.keySet());
        }

        CapEnv copy() {
            CapEnv c = new CapEnv(List.copyOf(allowedEffects), List.copyOf(captureBounds));
            c.types.putAll(types);
            c.modes.putAll(modes);
            c.states.putAll(states);
            c.declDepths.putAll(declDepths);
            c.linearVars.addAll(linearVars);
            c.secretVars.addAll(secretVars);
            c.aliasOf.putAll(aliasOf);
            for (var e : aliasRoots.entrySet()) c.aliasRoots.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
            for (var e : aliases.entrySet()) c.aliases.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
            for (var e : syntheticChildren.entrySet()) c.syntheticChildren.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
            c.aliasGraphs.putAll(aliasGraphs);
            c.viewOf.putAll(viewOf);
            for (var e : views.entrySet()) c.views.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
            c.budgetLimits.putAll(budgetLimits);
            c.depth = depth;
            c.loopDepth = loopDepth;
            c.loopEntryDepths.addAll(loopEntryDepths);
            c.inSecretMap = inSecretMap;
            c.activeScope = activeScope;
            c.currentFork = currentFork;
            return c;
        }

        private void adoptSyntheticFieldsFrom(CapEnv branch) {
            boolean changed = true;
            while (changed) {
                changed = false;
                for (var entry : branch.syntheticChildren.entrySet()) {
                    String owner = entry.getKey();
                    if (!states.containsKey(owner)) continue;
                    for (String child : entry.getValue()) {
                        syntheticChildren.computeIfAbsent(owner, k -> new LinkedHashSet<>()).add(child);
                        aliases.computeIfAbsent(owner, k -> new LinkedHashSet<>()).add(child);
                        if (!states.containsKey(child)) {
                            states.put(child, states.getOrDefault(owner, CapState.ALIVE));
                            if (branch.types.containsKey(child)) types.put(child, branch.types.get(child));
                            if (branch.modes.containsKey(child)) modes.put(child, branch.modes.get(child));
                            if (branch.declDepths.containsKey(child)) declDepths.put(child, branch.declDepths.get(child));
                            if (branch.linearVars.contains(child)) linearVars.add(child);
                            if (branch.secretVars.contains(child)) secretVars.add(child);
                            changed = true;
                        }
                    }
                }
            }
        }

        private void mergeBranchRelationsFrom(CapEnv branch) {
            Set<String> outerVars = states.keySet();
            for (var key : outerVars) {
                Set<String> bRoots = branch.aliasRoots.get(key);
                if (bRoots != null) {
                    for (String r : bRoots) {
                        if (outerVars.contains(r)) {
                            aliasOf.putIfAbsent(key, r);
                            aliasRoots.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(r);
                            aliases.computeIfAbsent(r, k -> new LinkedHashSet<>()).add(key);
                        }
                    }
                }
                String bParent = branch.aliasOf.get(key);
                if (bParent != null && outerVars.contains(bParent)) {
                    aliasOf.putIfAbsent(key, bParent);
                    aliasRoots.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(bParent);
                    aliases.computeIfAbsent(bParent, k -> new LinkedHashSet<>()).add(key);
                }
                Set<String> bAliases = branch.aliases.get(key);
                if (bAliases != null) {
                    for (String al : bAliases) {
                        if (outerVars.contains(al) && !al.contains(".")) {
                            aliasOf.putIfAbsent(al, key);
                            aliasRoots.computeIfAbsent(al, k -> new LinkedHashSet<>()).add(key);
                            aliases.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(al);
                        }
                    }
                }
                AliasGraph bGraph = branch.aliasGraphs.get(key);
                if (bGraph != null && !bGraph.isEmpty()) {
                    AliasGraph filtered = bGraph.filterOuter(outerVars);
                    if (!filtered.isEmpty()) {
                        aliasGraphs.merge(key, filtered, AliasGraph::merge);
                    }
                }
                String bViewOwner = branch.viewOf.get(key);
                if (bViewOwner != null && outerVars.contains(bViewOwner)) {
                    viewOf.putIfAbsent(key, bViewOwner);
                    views.computeIfAbsent(bViewOwner, k -> new LinkedHashSet<>()).add(key);
                }
                if (branch.linearVars.contains(key)) {
                    linearVars.add(key);
                }
                if (branch.secretVars.contains(key)) {
                    secretVars.add(key);
                }
                if (branch.modes.get(key) == VarMode.READ) {
                    modes.put(key, VarMode.READ);
                }
            }
        }

        void copyStatesFrom(CapEnv other) {
            adoptSyntheticFieldsFrom(other);
            for (var key : states.keySet()) {
                if (other.states.containsKey(key)) {
                    states.put(key, other.states.get(key));
                }
            }
            mergeBranchRelationsFrom(other);
        }

        void mergeStates(CapEnv a, CapEnv b) {
            adoptSyntheticFieldsFrom(a);
            adoptSyntheticFieldsFrom(b);
            for (var key : states.keySet()) {
                CapState sa = a.states.getOrDefault(key, CapState.ALIVE);
                CapState sb = b.states.getOrDefault(key, CapState.ALIVE);
                if (sa == sb) {
                    states.put(key, sa);
                } else {
                    states.put(key, CapState.MAYBE_CONSUMED);
                }
            }
            mergeBranchRelationsFrom(a);
            mergeBranchRelationsFrom(b);
        }
    }
}
