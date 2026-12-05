package yame.typechecker.protocol;

import yame.ast.*;
import yame.diagnostic.*;
import yame.typechecker.TypeNormalizer;
import yame.typechecker.TypedProgram;
import yame.typechecker.ValueTree;

import java.util.*;

/**
 * Phase 3 Protocol Checker (PROTO-01):
 * - Structural & liveness validation via ProtocolAutomaton (YAME-PROTO-001)
 * - Refinement trace-inclusion checking (YAME-PROTO-003)
 * - Flow-sensitive instance-ID & state-token tracking (YAME-PROTO-004)
 * - @must_resolve final-state completion on all exits including '?' early returns (YAME-PROTO-002)
 */
public final class ProtocolChecker {
    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private final Map<String, ProtocolDecl> protocolDecls = new LinkedHashMap<>();
    private final Map<String, ProtocolAutomaton> automata = new LinkedHashMap<>();
    private final Map<String, ProtocolDecl> qualifiedProtocolDecls = new LinkedHashMap<>();
    private final Map<String, ProtocolAutomaton> qualifiedAutomata = new LinkedHashMap<>();
    private final IdentityHashMap<ProtocolDecl, String> protocolKeys = new IdentityHashMap<>();
    private final IdentityHashMap<ProtocolDecl, CompilationUnit> protocolUnits = new IdentityHashMap<>();
    private final Map<String, CompilationUnit> unitsByModule = new LinkedHashMap<>();
    private final Set<String> mustResolveProtocols = new LinkedHashSet<>();
    private final Map<String, FnDecl> fnDecls = new HashMap<>();
    private final Map<String, RecordDecl> recordDecls = new HashMap<>();
    private final Map<String, DataDecl> dataDecls = new HashMap<>();
    private TypedProgram typedProgram = TypedProgram.empty();
    private CompilationUnit currentUnit = null;

    public List<Diagnostic> getDiagnostics() {
        return diagnostics;
    }

    public Map<String, ProtocolAutomaton> getAutomata() {
        return Collections.unmodifiableMap(automata);
    }

    private static String qualify(String modulePath, String name) {
        return (modulePath == null || modulePath.isEmpty()) ? name : modulePath + "." + name;
    }

    private String protocolKeyOf(ProtocolDecl proto) {
        if (proto == null) return null;
        String key = protocolKeys.get(proto);
        if (key != null) return key;
        String q = typedProgram.qualifiedName(proto);
        if (q != null && qualifiedAutomata.containsKey(q)) return q;
        return proto.name();
    }

    private CompilationUnit unitForModule(String modulePath) {
        if (modulePath == null) return null;
        return unitsByModule.get(modulePath);
    }

    public static ProtocolAutomaton toAutomaton(ProtocolDecl decl) {
        List<ProtocolAutomaton.Transition> transitions = decl.transitions().stream()
            .map(t -> new ProtocolAutomaton.Transition(
                t.fromState(), t.name(), t.toState(), Set.copyOf(t.effects())))
            .toList();
        return new ProtocolAutomaton(
            decl.initialState(),
            new LinkedHashSet<>(decl.states()),
            new LinkedHashSet<>(decl.finalStates()),
            transitions
        );
    }

    private ProtocolAutomaton buildEffectiveAutomaton(ProtocolDecl decl) {
        if (decl.parentProtocol() == null) {
            return toAutomaton(decl);
        }
        Set<String> states = new LinkedHashSet<>(decl.states());
        Set<String> finalStates = new LinkedHashSet<>(decl.finalStates());
        List<ProtocolAutomaton.Transition> merged = new ArrayList<>();
        Set<String> seenPairs = new HashSet<>();
        for (var t : decl.transitions()) {
            merged.add(new ProtocolAutomaton.Transition(
                t.fromState(), t.name(), t.toState(), Set.copyOf(t.effects())));
            seenPairs.add(t.fromState() + "\0" + t.name());
        }
        Set<String> visited = new HashSet<>();
        String selfKey = protocolKeyOf(decl);
        if (selfKey != null) {
            visited.add(selfKey);
        }
        String parentKey = resolveProtocolKeyInUnit(decl.parentProtocol(), protocolUnits.get(decl));
        while (parentKey != null && visited.add(parentKey)) {
            ProtocolDecl parentDecl = qualifiedProtocolDecls.get(parentKey);
            if (parentDecl == null) {
                break;
            }
            for (var t : parentDecl.transitions()) {
                if (states.contains(t.fromState())
                    && states.contains(t.toState())
                    && !finalStates.contains(t.fromState())
                    && seenPairs.add(t.fromState() + "\0" + t.name())) {
                    merged.add(new ProtocolAutomaton.Transition(
                        t.fromState(), t.name(), t.toState(), Set.copyOf(t.effects())));
                }
            }
            if (parentDecl.parentProtocol() == null) {
                break;
            }
            parentKey = resolveProtocolKeyInUnit(parentDecl.parentProtocol(), protocolUnits.get(parentDecl));
        }
        return new ProtocolAutomaton(decl.initialState(), states, finalStates, merged);
    }

    public void checkAll(List<CompilationUnit> units) {
        checkAll(units, TypedProgram.fromUnits(units));
    }

    public void checkAll(List<CompilationUnit> units, TypedProgram typedProgram) {
        this.typedProgram = typedProgram != null ? typedProgram : TypedProgram.fromUnits(units);
        protocolDecls.clear();
        automata.clear();
        qualifiedProtocolDecls.clear();
        qualifiedAutomata.clear();
        protocolKeys.clear();
        protocolUnits.clear();
        unitsByModule.clear();
        mustResolveProtocols.clear();
        fnDecls.clear();
        recordDecls.clear();
        dataDecls.clear();
        currentUnit = null;

        for (var unit : units) {
            String mod = unit.modulePath() != null ? unit.modulePath() : "";
            unitsByModule.putIfAbsent(mod, unit);
            for (var decl : unit.declarations()) {
                if (decl instanceof ProtocolDecl proto) {
                    String key = qualify(mod, proto.name());
                    protocolDecls.putIfAbsent(proto.name(), proto);
                    qualifiedProtocolDecls.put(key, proto);
                    protocolKeys.put(proto, key);
                    protocolUnits.put(proto, unit);
                    ProtocolAutomaton rawAut = toAutomaton(proto);
                    automata.putIfAbsent(proto.name(), rawAut);
                    qualifiedAutomata.put(key, rawAut);
                    for (var ann : proto.annotations()) {
                        if (ann.name().equals("must_resolve")) {
                            mustResolveProtocols.add(key);
                        }
                    }
                } else if (decl instanceof FnDecl fn) {
                    fnDecls.putIfAbsent(fn.name(), fn);
                } else if (decl instanceof RecordDecl rec) {
                    recordDecls.putIfAbsent(rec.name(), rec);
                } else if (decl instanceof DataDecl data) {
                    dataDecls.putIfAbsent(data.name(), data);
                }
            }
        }

        // Build effective automata (merging inherited refines transitions) and validate structural invariants (YAME-PROTO-001)
        for (var proto : qualifiedProtocolDecls.values()) {
            String key = protocolKeyOf(proto);
            ProtocolAutomaton effectiveAut = buildEffectiveAutomaton(proto);
            qualifiedAutomata.put(key, effectiveAut);
            if (protocolDecls.get(proto.name()) == proto) {
                automata.put(proto.name(), effectiveAut);
            }
            for (String err : effectiveAut.validate()) {
                diagnostics.add(Diagnostic.error(
                    "YAME-PROTO-001",
                    "Protocol '" + proto.name() + "' invalid: " + err,
                    proto.span()
                ));
            }
        }

        // Check refines trace inclusion across all declared protocols (including colliding names in disjoint modules)
        for (var proto : qualifiedProtocolDecls.values()) {
            if (proto.parentProtocol() != null) {
                String subKey = protocolKeyOf(proto);
                ProtocolAutomaton sub = qualifiedAutomata.get(subKey);
                String supKey = resolveProtocolKeyInUnit(proto.parentProtocol(), protocolUnits.get(proto));
                ProtocolAutomaton sup = supKey != null ? qualifiedAutomata.get(supKey) : null;
                if (sup == null) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-PROTO-001",
                        "Protocol '" + proto.name() + "' refines unknown protocol '" + proto.parentProtocol() + "'",
                        proto.span()
                    ));
                } else {
                    ProtocolAutomaton projectedSub = projectSubOverSupAlphabet(sub, sup);
                    var ce = ProtocolAutomaton.checkRefines(projectedSub, sup);
                    if (ce.isPresent()) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-PROTO-003",
                            "Protocol '" + proto.name() + "' does not refine '" + proto.parentProtocol()
                                + "': counterexample trace [" + String.join(" -> ", ce.get()) + "]",
                            proto.span()
                        ));
                    }
                }
            }
        }

        // Flow-sensitive instance-ID & token-state tracking in functions
        for (var unit : units) {
            currentUnit = unit;
            for (var decl : unit.declarations()) {
                if (decl instanceof FnDecl fn) {
                    checkFn(fn);
                }
            }
        }
        currentUnit = null;
    }

    private void checkFn(FnDecl fn) {
        ProtoEnv env = new ProtoEnv();
        for (var param : fn.params()) {
            TypeExpr resolved = typedProgram.resolveAlias(param.type());
            if (resolved != null) {
                env.varTypes.put(param.name(), resolved);
            }
            ValueTree<TokenResult> paramVal = instantiateProtoValueFromType(param.type(), env, new LinkedHashSet<>());
            if (paramVal != null) {
                bindProtoValue(param.name(), paramVal, env);
            }
        }
        if (fn.body() != null) {
            ValueTree<TokenResult> tailVal = checkBlockWithResult(fn.body(), env);
            if (!blockAlwaysReturns(fn.body())) {
                if (tailVal != null) {
                    checkDiscardedValue(tailVal, env, fn.body().span());
                }
                checkMustResolveOnExit(env, Set.of(), fn.body().span(), "function exit");
            }
        }
    }

    private ValueTree<TokenResult> checkBlockWithResult(BlockExpr block, ProtoEnv env) {
        if (block == null) return null;
        for (var stmt : block.statements()) {
            checkStmt(stmt, env);
        }
        if (block.tailExpr() != null) {
            return checkExpr(block.tailExpr(), env);
        }
        return null;
    }

    private static ProtocolAutomaton projectSubOverSupAlphabet(ProtocolAutomaton sub, ProtocolAutomaton sup) {
        Set<String> supActions = new HashSet<>();
        for (var t : sup.transitions()) {
            supActions.add(t.action());
        }
        boolean hasExtra = false;
        for (var t : sub.transitions()) {
            if (!supActions.contains(t.action())) {
                hasExtra = true;
                break;
            }
        }
        if (!hasExtra) {
            return sub;
        }
        // Compute tau-closure for sub-only actions and project observable transitions
        Map<String, Set<String>> tauClosure = new HashMap<>();
        for (String s : sub.states()) {
            Set<String> closure = new LinkedHashSet<>();
            ArrayDeque<String> q = new ArrayDeque<>();
            closure.add(s);
            q.add(s);
            while (!q.isEmpty()) {
                String cur = q.removeFirst();
                for (var t : sub.transitions()) {
                    if (t.from().equals(cur) && !supActions.contains(t.action()) && closure.add(t.to())) {
                        q.addLast(t.to());
                    }
                }
            }
            tauClosure.put(s, closure);
        }
        Set<String> projectedFinals = new LinkedHashSet<>();
        for (String s : sub.states()) {
            for (String reach : tauClosure.get(s)) {
                if (sub.finalStates().contains(reach)) {
                    projectedFinals.add(s);
                    break;
                }
            }
        }
        List<ProtocolAutomaton.Transition> projectedTransitions = new ArrayList<>();
        for (String s : sub.states()) {
            for (String mid : tauClosure.get(s)) {
                for (var t : sub.transitions()) {
                    if (t.from().equals(mid) && supActions.contains(t.action())) {
                        projectedTransitions.add(new ProtocolAutomaton.Transition(s, t.action(), t.to(), t.effects()));
                    }
                }
            }
        }
        return new ProtocolAutomaton(sub.initialState(), sub.states(), projectedFinals, projectedTransitions);
    }

    private void checkStmt(Statement stmt, ProtoEnv env) {
        switch (stmt) {
            case ValStmt val -> bindInitializedVar(val.name(), val.explicitType(), val.initializer(), val.span(), env);
            case LetStmt let -> bindInitializedVar(let.name(), let.explicitType(), let.initializer(), let.span(), env);
            case VarStmt varStmt -> bindInitializedVar(varStmt.name(), varStmt.explicitType(), varStmt.initializer(), varStmt.span(), env);
            case AssignStmt assign -> {
                TypeExpr inferred = inferVarType(assign.value(), env);
                ValueTree<TokenResult> val = checkExpr(assign.value(), env);
                if (!env.varTypes.containsKey(assign.name()) && inferred != null) {
                    env.varTypes.put(assign.name(), typedProgram.resolveAlias(inferred));
                }
                Set<Integer> newIds = instanceIdsOf(val);
                checkOverwriteAbandon(env, assign.name(), newIds, assign.span());
                bindProtoValue(assign.name(), val, env);
            }
            case TupleDestructureStmt td -> {
                int count = td.names().size();
                Expr init = unwrapParens(td.initializer());
                TypeExpr initType = typedProgram.normalizer().unwrapToCarrier(inferVarType(td.initializer(), env));
                List<TypeExpr> inferredElemTypes = initType instanceof TupleTypeExpr tt ? tt.elements() : List.of();
                List<ValueTree<TokenResult>> extracted = new ArrayList<>(Collections.nCopies(count, null));
                if (init instanceof TupleExpr te) {
                    for (int i = 0; i < te.elements().size(); i++) {
                        ValueTree<TokenResult> elemVal = checkExpr(te.elements().get(i), env);
                        if (i < count) {
                            extracted.set(i, elemVal);
                        } else if (elemVal != null) {
                            checkDiscardedValue(elemVal, env, td.span());
                        }
                    }
                } else {
                    ValueTree<TokenResult> initVal = checkExpr(td.initializer(), env);
                    if (initVal != null && initVal.isTuple()) {
                        List<ValueTree<TokenResult>> elems = initVal.asTupleElements();
                        for (int i = 0; i < elems.size(); i++) {
                            if (i < count) {
                                extracted.set(i, elems.get(i));
                            } else if (elems.get(i) != null) {
                                checkDiscardedValue(elems.get(i), env, td.span());
                            }
                        }
                    }
                }

                for (int i = 0; i < count; i++) {
                    String name = td.names().get(i);
                    TypeExpr explicitType = i < td.explicitTypes().size() ? td.explicitTypes().get(i) : null;
                    TypeExpr resolvedType = typedProgram.resolveAlias(explicitType);
                    if (resolvedType == null && i < inferredElemTypes.size()) {
                        resolvedType = typedProgram.resolveAlias(inferredElemTypes.get(i));
                    }
                    if (resolvedType != null) {
                        env.varTypes.put(name, resolvedType);
                    } else {
                        env.varTypes.remove(name);
                    }
                    ValueTree<TokenResult> elemVal = extracted.get(i);
                    if (elemVal != null) {
                        Set<Integer> newIds = instanceIdsOf(elemVal);
                        checkOverwriteAbandon(env, name, newIds, td.span());
                        bindProtoValue(name, elemVal, env);
                    } else if (explicitType != null) {
                        ValueTree<TokenResult> typedVal = instantiateProtoValueFromType(explicitType, env, new LinkedHashSet<>());
                        if (typedVal != null) {
                            Set<Integer> newIds = instanceIdsOf(typedVal);
                            checkOverwriteAbandon(env, name, newIds, td.span());
                            bindProtoValue(name, typedVal, env);
                        } else {
                            checkOverwriteAbandon(env, name, Set.of(), td.span());
                            env.unbind(name);
                        }
                    } else {
                        checkOverwriteAbandon(env, name, Set.of(), td.span());
                        env.unbind(name);
                    }
                }
            }
            case ReturnStmt ret -> {
                Set<Integer> returnedIds = new LinkedHashSet<>();
                ValueTree<TokenResult> retVal = null;
                if (ret.value() != null) {
                    retVal = checkExpr(ret.value(), env);
                    collectInstanceIds(retVal, returnedIds);
                }
                checkMustResolveOnExit(env, returnedIds, ret.span(), "return");
                if (env.forkReturns != null) {
                    env.forkReturns.add(new ForkReturn(retVal, env.copy()));
                }
            }
            case ExprStmt es -> {
                ValueTree<TokenResult> discarded = checkExpr(es.expr(), env);
                if (discarded != null) {
                    checkDiscardedValue(discarded, env, es.span());
                }
            }
            case InvariantStmt inv -> checkExpr(inv.condition(), env);
            case ProofStmt _ -> {}
            case AssumeStmt _ -> {}
        }
    }

    private Expr unwrapParens(Expr expr) {
        Expr cur = expr;
        while (cur instanceof ParenExpr p) cur = p.inner();
        return cur;
    }

    private void bindProtoValue(String name, ValueTree<TokenResult> val, ProtoEnv env) {
        if (val == null) {
            env.unbind(name);
            return;
        }
        if (val.isLeaf()) {
            TokenResult res = val.asLeaf();
            if (env.isStaleResult(res)) {
                env.bindConsumed(name, res.protoName, res.instanceId, res.generation);
            } else {
                env.bind(name, res.protoName, env.stateOfInstance(res.instanceId, res.state),
                    res.instanceId, res.generation);
            }
        } else if (val.isTuple() || val.isFields()) {
            env.bindComposite(name, val);
        } else {
            env.unbind(name);
        }
    }

    private void bindInitializedVar(String name, TypeExpr explicitType, Expr initializer, SourceSpan span, ProtoEnv env) {
        TypeExpr resolvedExplicit = typedProgram.resolveAlias(explicitType);
        TypeExpr inferredInitType = inferVarType(initializer, env);
        ValueTree<TokenResult> res = checkExpr(initializer, env);
        TypeExpr effectiveType = resolvedExplicit != null ? resolvedExplicit : inferredInitType;
        if (effectiveType != null) {
            env.varTypes.put(name, effectiveType);
        } else {
            env.varTypes.remove(name);
        }
        if (res != null) {
            Set<Integer> newIds = instanceIdsOf(res);
            checkOverwriteAbandon(env, name, newIds, span);
            bindProtoValue(name, res, env);
        } else if (explicitType != null && !isKnownEnumVariantConstructor(initializer)) {
            ValueTree<TokenResult> typedVal = instantiateProtoValueFromType(explicitType, env, new LinkedHashSet<>());
            if (typedVal != null) {
                Set<Integer> newIds = instanceIdsOf(typedVal);
                checkOverwriteAbandon(env, name, newIds, span);
                bindProtoValue(name, typedVal, env);
            } else {
                checkOverwriteAbandon(env, name, Set.of(), span);
                env.unbind(name);
            }
        } else {
            checkOverwriteAbandon(env, name, Set.of(), span);
            env.unbind(name);
        }
    }

    private TypeExpr inferVarType(Expr expr, ProtoEnv env) {
        if (expr == null) return null;
        Expr unwrapped = unwrapParens(expr);
        if (unwrapped instanceof LambdaExpr l) {
            return inferLambdaType(l, env);
        }
        if (unwrapped instanceof IdentExpr id) {
            TypeExpr vt = env.varTypes.get(id.name());
            if (vt instanceof FunctionTypeExpr) {
                return vt;
            }
        }
        TypeExpr recorded = typedProgram.typeOf(expr);
        if (recorded != null) {
            return recorded;
        }
        return switch (unwrapped) {
            case IdentExpr id -> {
                TypeExpr vt = env.varTypes.get(id.name());
                if (vt != null) yield vt;
                FnDecl fn = fnDecls.get(id.name());
                if (fn != null) {
                    yield new FunctionTypeExpr(
                        fn.params().stream().map(Param::type).toList(),
                        fn.returnType(),
                        fn.effects(),
                        List.of(),
                        fn.span()
                    );
                }
                yield null;
            }
            case LambdaExpr l -> inferLambdaType(l, env);
            case TupleExpr t -> new TupleTypeExpr(
                t.elements().stream().map(e -> inferVarType(e, env)).toList(),
                t.span()
            );
            case FieldAccessExpr fa -> typedProgram.resolveFieldType(inferVarType(fa.object(), env), fa.fieldName());
            case BlockExpr b -> b.tailExpr() != null ? inferVarType(b.tailExpr(), env) : null;
            case ScopeExpr s -> s.body() != null && s.body().tailExpr() != null
                ? inferVarType(s.body().tailExpr(), env) : null;
            case IfExpr i -> {
                TypeExpr t = inferVarType(i.thenBranch(), env);
                yield t != null ? t : inferVarType(i.elseBranch(), env);
            }
            case MatchExpr m -> {
                for (var arm : m.arms()) {
                    TypeExpr at = inferVarType(arm.body(), env);
                    if (at != null) yield at;
                }
                yield null;
            }
            case PropagateExpr p -> {
                TypeExpr inner = typedProgram.normalizer().unwrapToCarrier(inferVarType(p.inner(), env));
                if (inner instanceof GenericTypeExpr g
                    && (g.name().equals("Result") || g.name().equals("Option"))
                    && !g.typeArgs().isEmpty()) {
                    yield typedProgram.resolveAlias(g.typeArgs().get(0));
                }
                yield null;
            }
            case CallExpr c -> {
                FnDecl resolvedFn = typedProgram.resolveCallTarget(c);
                if (resolvedFn != null) {
                    yield typedProgram.resolveAlias(resolvedFn.returnType());
                }
                TopLevelDecl ctorTarget = typedProgram.resolveCallConstructorTarget(c);
                if (ctorTarget instanceof RecordDecl r) {
                    yield new SimpleTypeExpr(r.name(), c.span());
                }
                if (ctorTarget instanceof DataDecl d) {
                    yield new SimpleTypeExpr(d.name(), c.span());
                }
                if (ctorTarget instanceof EnumDecl e) {
                    yield new SimpleTypeExpr(e.name(), c.span());
                }
                Expr rawCallee = unwrapParens(c.callee());
                if (rawCallee instanceof IdentExpr id) {
                    TypeExpr localType = typedProgram.normalizer().unwrapToCarrier(env.varTypes.get(id.name()));
                    if (localType instanceof FunctionTypeExpr fnType) {
                        yield typedProgram.resolveAlias(fnType.returnType());
                    }
                    FnDecl fn = fnDecls.get(id.name());
                    if (fn != null) {
                        yield typedProgram.resolveAlias(fn.returnType());
                    }
                    if (recordDecls.containsKey(id.name()) || dataDecls.containsKey(id.name())) {
                        yield new SimpleTypeExpr(id.name(), c.span());
                    }
                    EnumVariantMatch enumMatch = resolveEnumVariant(id.name(), null);
                    if (enumMatch != null) {
                        yield inferEnumVariantCallType(enumMatch, c.args(), env, c.span());
                    }
                } else if (rawCallee instanceof FieldAccessExpr fa) {
                    TypeExpr fieldType = typedProgram.normalizer().unwrapToCarrier(
                        typedProgram.resolveFieldType(inferVarType(fa.object(), env), fa.fieldName())
                    );
                    if (fieldType instanceof FunctionTypeExpr fnType) {
                        yield typedProgram.resolveAlias(fnType.returnType());
                    }
                    String qObjPath = extractQualifiedPath(fa.object());
                    String rootIdent = rootIdentName(fa.object());
                    if (qObjPath != null && (rootIdent == null || !isLocalVar(rootIdent, env))) {
                        String protoKey = resolveProtocolKey(qObjPath);
                        if (protoKey != null) {
                            yield new SimpleTypeExpr(protoKey, c.span());
                        }
                    }
                    if (fa.object() instanceof IdentExpr objId) {
                        EnumVariantMatch enumMatch = resolveEnumVariant(objId.name() + "." + fa.fieldName(), null);
                        if (enumMatch != null) {
                            yield inferEnumVariantCallType(enumMatch, c.args(), env, c.span());
                        }
                    }
                } else {
                    TypeExpr calleeType = typedProgram.normalizer().unwrapToCarrier(inferVarType(rawCallee, env));
                    if (calleeType instanceof FunctionTypeExpr fnType) {
                        yield typedProgram.resolveAlias(fnType.returnType());
                    }
                }
                yield null;
            }
            case ConstructorExpr c -> {
                TopLevelDecl target = typedProgram.resolveConstructorTarget(c);
                if (target instanceof EnumDecl ed) {
                    yield new SimpleTypeExpr(ed.name(), c.span());
                }
                EnumVariantMatch enumMatch = resolveEnumVariant(c.typePath(), null);
                if (enumMatch != null) {
                    List<Expr> fieldVals = c.fields().stream().map(ConstructorExpr.FieldInit::value).toList();
                    yield inferEnumVariantCallType(enumMatch, fieldVals, env, c.span());
                }
                yield new SimpleTypeExpr(c.typePath(), c.span());
            }
            case ConsumeExpr c -> inferVarType(c.target(), env);
            case ParenExpr p -> inferVarType(p.inner(), env);
            case LiteralExpr _, HoleExpr _, BinaryExpr _, UnaryExpr _,
                 ForExpr _, WhileExpr _, ForkExpr _ -> null;
        };
    }

    private FunctionTypeExpr inferLambdaType(LambdaExpr l, ProtoEnv env) {
        TypeExpr retType = typedProgram.typeOf(l);
        if (retType == null && l.body() != null) {
            ProtoEnv lambdaEnv = env.copy();
            for (var p : l.params()) {
                TypeExpr pt = typedProgram.resolveAlias(p.type());
                if (pt != null) {
                    lambdaEnv.varTypes.put(p.name(), pt);
                }
            }
            retType = inferBlockReturnType(l.body(), lambdaEnv);
        }
        return new FunctionTypeExpr(
            l.params().stream().map(Param::type).toList(),
            retType,
            List.of(),
            List.of(),
            l.span()
        );
    }

    private TypeExpr inferBlockReturnType(BlockExpr block, ProtoEnv env) {
        if (block == null) return null;
        for (Statement st : block.statements()) {
            switch (st) {
                case ValStmt v -> {
                    TypeExpr t = v.explicitType() != null ? typedProgram.resolveAlias(v.explicitType()) : inferVarType(v.initializer(), env);
                    if (t != null) env.varTypes.put(v.name(), t);
                }
                case LetStmt l -> {
                    TypeExpr t = l.explicitType() != null ? typedProgram.resolveAlias(l.explicitType()) : inferVarType(l.initializer(), env);
                    if (t != null) env.varTypes.put(l.name(), t);
                }
                case VarStmt v -> {
                    TypeExpr t = v.explicitType() != null ? typedProgram.resolveAlias(v.explicitType()) : inferVarType(v.initializer(), env);
                    if (t != null) env.varTypes.put(v.name(), t);
                }
                case ReturnStmt r -> {
                    if (r.value() != null) {
                        TypeExpr t = inferVarType(r.value(), env);
                        if (t != null) return t;
                    }
                }
                case AssignStmt _, ExprStmt _, TupleDestructureStmt _, InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
            }
        }
        return block.tailExpr() != null ? inferVarType(block.tailExpr(), env) : null;
    }

    private void checkOverwriteAbandon(ProtoEnv env, String varName, Set<Integer> newInstanceIds, SourceSpan span) {
        TokenState old = env.tokens.get(varName);
        if (old != null && !env.isConsumed(old) && !newInstanceIds.contains(old.instanceId)) {
            reportAbandonIfUnresolved(env, old.instanceId, varName, span);
        }
        ValueTree<TokenResult> oldComp = env.compositeTokens.get(varName);
        if (oldComp != null) {
            Set<Integer> oldIds = new LinkedHashSet<>();
            collectActiveInstanceIds(oldComp, env, oldIds);
            for (Integer oldId : oldIds) {
                if (!newInstanceIds.contains(oldId)) {
                    reportAbandonIfUnresolved(env, oldId, varName, span);
                }
            }
        }
    }

    private void reportAbandonIfUnresolved(ProtoEnv env, int instanceId, String varName, SourceSpan span) {
        InstanceState inst = env.instances.get(instanceId);
        if (inst == null || !mustResolveProtocols.contains(inst.protoName)) return;
        if (env.hasActiveHandle(instanceId, varName)) return;
        ProtocolAutomaton aut = qualifiedAutomata.get(inst.protoName);
        if (aut != null && !aut.finalStates().contains(inst.state)) {
            diagnostics.add(Diagnostic.error(
                "YAME-PROTO-002",
                "@must_resolve protocol '" + inst.protoName + "' token '" + varName
                    + "' in non-final state '" + inst.state + "' abandoned by rebinding",
                span
            ));
        }
    }

    private void checkDiscardedValue(ValueTree<TokenResult> val, ProtoEnv env, SourceSpan span) {
        if (val == null) return;
        List<TokenResult> toks = val.collectLeaves();
        Set<Integer> checkedIds = new HashSet<>();
        for (TokenResult tok : toks) {
            if (tok != null && checkedIds.add(tok.instanceId)) {
                checkDiscardedToken(tok, env, span);
            }
        }
    }

    private void checkDiscardedToken(TokenResult tok, ProtoEnv env, SourceSpan span) {
        if (tok == null || !mustResolveProtocols.contains(tok.protoName)) return;
        String curState = env.stateOfInstance(tok.instanceId, tok.state);
        ProtocolAutomaton aut = qualifiedAutomata.get(tok.protoName);
        if (aut == null || aut.finalStates().contains(curState)) return;
        if (env.hasActiveHandle(tok.instanceId, null)) {
            return;
        }
        diagnostics.add(Diagnostic.error(
            "YAME-PROTO-002",
            "@must_resolve protocol '" + tok.protoName + "' token (instance #" + tok.instanceId
                + ") in non-final state '" + curState + "' discarded without resolution",
            span
        ));
    }

    private Set<Integer> instanceIdsOf(ValueTree<TokenResult> val) {
        Set<Integer> ids = new LinkedHashSet<>();
        collectInstanceIds(val, ids);
        return ids;
    }

    private static void collectInstanceIds(ValueTree<TokenResult> val, Set<Integer> out) {
        if (val != null) {
            val.forEachLeaf(tok -> out.add(tok.instanceId));
        }
    }

    private static void collectActiveInstanceIds(ValueTree<TokenResult> val, ProtoEnv env, Set<Integer> out) {
        if (val != null) {
            val.forEachLeaf(tok -> {
                if (!env.isStaleResult(tok)) {
                    out.add(tok.instanceId);
                }
            });
        }
    }

    private void checkScopedLocalTokensOnExit(
        ProtoEnv innerEnv,
        Set<Integer> outerInstances,
        Set<Integer> returnedInstanceIds,
        SourceSpan span,
        String exitKind
    ) {
        Map<Integer, String> activeHeld = innerEnv.collectActiveHeldInstances();
        for (var entry : activeHeld.entrySet()) {
            int instanceId = entry.getKey();
            if (outerInstances.contains(instanceId) || returnedInstanceIds.contains(instanceId)) continue;
            InstanceState inst = innerEnv.instances.get(instanceId);
            if (inst == null || !mustResolveProtocols.contains(inst.protoName)) continue;
            ProtocolAutomaton aut = qualifiedAutomata.get(inst.protoName);
            if (aut != null && !aut.finalStates().contains(inst.state)) {
                diagnostics.add(Diagnostic.error(
                    "YAME-PROTO-002",
                    "@must_resolve protocol '" + inst.protoName + "' token '" + entry.getValue()
                        + "' in non-final state '" + inst.state + "' at " + exitKind,
                    span
                ));
            }
        }
    }

    private void copyOuterStatesFrom(
        ProtoEnv target,
        ProtoEnv inner,
        Set<String> outerKeys,
        Set<Integer> outerInstances,
        Set<Integer> returnedInstanceIds
    ) {
        for (Integer id : outerInstances) {
            if (inner.instances.containsKey(id)) {
                target.instances.put(id, inner.instances.get(id).copy());
            }
        }
        for (Integer id : returnedInstanceIds) {
            if (inner.instances.containsKey(id)) {
                target.instances.put(id, inner.instances.get(id).copy());
            }
        }
        for (String key : outerKeys) {
            if (inner.tokens.containsKey(key)) {
                TokenState st = inner.tokens.get(key).copy();
                target.tokens.put(key, st);
                target.compositeTokens.remove(key);
                if (inner.instances.containsKey(st.instanceId) && !target.instances.containsKey(st.instanceId)) {
                    target.instances.put(st.instanceId, inner.instances.get(st.instanceId).copy());
                }
            } else if (inner.compositeTokens.containsKey(key)) {
                ValueTree<TokenResult> comp = inner.compositeTokens.get(key);
                target.compositeTokens.put(key, comp);
                target.tokens.remove(key);
                for (Integer id : instanceIdsOf(comp)) {
                    if (inner.instances.containsKey(id) && !target.instances.containsKey(id)) {
                        target.instances.put(id, inner.instances.get(id).copy());
                    }
                }
            } else {
                target.unbind(key);
            }
        }
        target.nextId = Math.max(target.nextId, inner.nextId);
    }

    private ValueTree<TokenResult> refreshProtoValue(ValueTree<TokenResult> val, ProtoEnv env, ProtoEnv sourceEnv) {
        return val != null ? val.mapLeaves(tok -> refreshTokenResult(tok, env, sourceEnv)) : null;
    }

    private ValueTree<TokenResult> mergeProtoValues(
        ValueTree<TokenResult> a,
        ValueTree<TokenResult> b,
        ProtoEnv env,
        ProtoEnv sourceA,
        ProtoEnv sourceB,
        SourceSpan span
    ) {
        if (a == null && b == null) return null;
        if (a != null && b == null) {
            return refreshProtoValue(a, env, sourceA);
        }
        if (a == null) {
            return refreshProtoValue(b, env, sourceB);
        }
        if (a.isLeaf() && b.isLeaf()) {
            TokenResult ta = a.asLeaf();
            TokenResult tb = b.asLeaf();
            if (ta.instanceId() != tb.instanceId()) {
                diagnostics.add(Diagnostic.error(
                    "YAME-PROTO-004",
                    "Cannot merge distinct protocol instances (#" + ta.instanceId()
                        + " vs #" + tb.instanceId() + ") of '" + ta.protoName() + "'",
                    span
                ));
            }
            return refreshProtoValue(a, env, sourceA);
        }
        if (a.isTuple() && b.isTuple()) {
            List<ValueTree<TokenResult>> aElems = a.asTupleElements();
            List<ValueTree<TokenResult>> bElems = b.asTupleElements();
            int maxLen = Math.max(aElems.size(), bElems.size());
            List<ValueTree<TokenResult>> merged = new ArrayList<>(maxLen);
            for (int i = 0; i < maxLen; i++) {
                ValueTree<TokenResult> ea = i < aElems.size() ? aElems.get(i) : null;
                ValueTree<TokenResult> eb = i < bElems.size() ? bElems.get(i) : null;
                merged.add(mergeProtoValues(ea, eb, env, sourceA, sourceB, span));
            }
            return ValueTree.ofTuple(merged);
        }
        if (a.isFields() && b.isFields()) {
            Map<String, ValueTree<TokenResult>> aFields = a.asFieldMap();
            Map<String, ValueTree<TokenResult>> bFields = b.asFieldMap();
            Set<String> keys = new LinkedHashSet<>(aFields.keySet());
            keys.addAll(bFields.keySet());
            Map<String, ValueTree<TokenResult>> merged = new LinkedHashMap<>();
            for (String k : keys) {
                merged.put(k, mergeProtoValues(aFields.get(k), bFields.get(k),
                    env, sourceA, sourceB, span));
            }
            return ValueTree.ofFields(merged);
        }
        diagnostics.add(Diagnostic.error(
            "YAME-PROTO-004",
            "Cannot merge incompatible protocol values across branches",
            span
        ));
        return refreshProtoValue(a, env, sourceA);
    }

    private TokenResult refreshTokenResult(TokenResult tok, ProtoEnv env, ProtoEnv sourceEnv) {
        if (tok == null) return null;
        if (!env.instances.containsKey(tok.instanceId)
            && sourceEnv != null
            && sourceEnv.instances.containsKey(tok.instanceId)) {
            env.instances.put(tok.instanceId, sourceEnv.instances.get(tok.instanceId).copy());
        }
        InstanceState inst = env.instances.get(tok.instanceId);
        return inst != null
            ? new TokenResult(inst.protoName, inst.state, inst.instanceId, inst.generation)
            : tok;
    }

    private ValueTree<TokenResult> checkExpr(Expr expr, ProtoEnv env) {
        if (expr == null) return null;
        return switch (expr) {
            case IdentExpr id -> {
                TokenState st = env.tokens.get(id.name());
                if (st != null) {
                    if (env.isConsumed(st)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-PROTO-004",
                            "Use of consumed protocol token '" + id.name() + "' (instance #" + st.instanceId + ")",
                            id.span()
                        ));
                        yield null;
                    }
                    yield ValueTree.ofLeaf(new TokenResult(st.protoName, env.stateOf(st), st.instanceId, st.generation));
                }
                yield env.compositeTokens.get(id.name());
            }
            case ConsumeExpr c -> {
                Expr target = unwrapParens(c.target());
                if (target instanceof IdentExpr id) {
                    TokenState st = env.tokens.get(id.name());
                    if (st != null) {
                        if (env.isConsumed(st)) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-PROTO-004",
                                "Protocol token '" + id.name() + "' already consumed",
                                c.span()
                            ));
                            yield null;
                        }
                        String curState = env.stateOf(st);
                        int newGen = env.consumeAllAliases(st.instanceId);
                        yield ValueTree.ofLeaf(new TokenResult(st.protoName, curState, st.instanceId, newGen));
                    }
                    ValueTree<TokenResult> comp = env.compositeTokens.get(id.name());
                    if (comp != null) {
                        if (hasAnyStaleToken(comp, env)) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-PROTO-004",
                                "Protocol token '" + id.name() + "' already consumed",
                                c.span()
                            ));
                            yield null;
                        }
                        yield consumeAndRefreshProtoValue(comp, env);
                    }
                }
                yield checkExpr(c.target(), env);
            }
            case CallExpr call -> checkCall(call, env);
            case PropagateExpr prop -> {
                TypeExpr innerType = typedProgram.normalizer().unwrapToCarrier(inferVarType(prop.inner(), env));
                ValueTree<TokenResult> r = checkExpr(prop.inner(), env);
                // '?' can early-return; all active @must_resolve tokens must already be resolved
                checkMustResolveOnExit(env, Set.of(), prop.span(), "'?' early return");
                if (r != null) {
                    if (r.isTuple() && r.asTupleElements().size() == 1) {
                        yield r.asTupleElements().get(0);
                    }
                    yield r;
                }
                if (innerType instanceof GenericTypeExpr g
                    && (g.name().equals("Result") || g.name().equals("Option"))
                    && !g.typeArgs().isEmpty()) {
                    yield instantiateProtoValueFromType(g.typeArgs().get(0), env, new LinkedHashSet<>());
                }
                yield null;
            }
            case IfExpr ifExpr -> {
                checkExpr(ifExpr.condition(), env);
                Set<String> outerKeys = env.outerTokenKeys();
                Set<Integer> outerInstances = new LinkedHashSet<>(env.instances.keySet());
                boolean hasElse = ifExpr.elseBranch() != null;

                ProtoEnv thenEnv = env.copy();
                ValueTree<TokenResult> thenVal = checkBlockWithResult(ifExpr.thenBranch(), thenEnv);
                boolean thenRet = blockAlwaysReturns(ifExpr.thenBranch());
                Set<Integer> thenRetIds = hasElse ? instanceIdsOf(thenVal) : Set.of();
                if (!thenRet) {
                    checkScopedLocalTokensOnExit(
                        thenEnv, outerInstances, thenRetIds,
                        ifExpr.thenBranch().span(), "branch exit");
                    if (!hasElse && thenVal != null) {
                        checkDiscardedValue(thenVal, thenEnv, ifExpr.thenBranch().span());
                    }
                }

                ProtoEnv elseEnv = env.copy();
                elseEnv.nextId = Math.max(elseEnv.nextId, thenEnv.nextId);
                ValueTree<TokenResult> elseVal = null;
                boolean elseRet = hasElse && exprAlwaysReturns(ifExpr.elseBranch());
                Set<Integer> elseRetIds = Set.of();
                if (hasElse) {
                    if (ifExpr.elseBranch() instanceof BlockExpr eb) {
                        elseVal = checkBlockWithResult(eb, elseEnv);
                        elseRetIds = instanceIdsOf(elseVal);
                        if (!elseRet) {
                            checkScopedLocalTokensOnExit(
                                elseEnv, outerInstances, elseRetIds,
                                eb.span(), "branch exit");
                        }
                    } else {
                        elseVal = checkExpr(ifExpr.elseBranch(), elseEnv);
                        elseRetIds = instanceIdsOf(elseVal);
                    }
                }

                env.nextId = Math.max(env.nextId, elseEnv.nextId);
                if (thenRet && !elseRet) {
                    copyOuterStatesFrom(env, elseEnv, outerKeys, outerInstances, elseRetIds);
                    yield hasElse ? refreshProtoValue(elseVal, env, elseEnv) : null;
                } else if (!thenRet && elseRet) {
                    copyOuterStatesFrom(env, thenEnv, outerKeys, outerInstances, thenRetIds);
                    yield hasElse ? refreshProtoValue(thenVal, env, thenEnv) : null;
                } else if (!thenRet && !elseRet) {
                    env.mergeFrom(thenEnv, elseEnv, diagnostics, ifExpr.span());
                    yield hasElse ? mergeProtoValues(thenVal, elseVal, env, thenEnv, elseEnv, ifExpr.span()) : null;
                }
                yield null;
            }
            case MatchExpr matchExpr -> {
                Set<Integer> outerInstances = new LinkedHashSet<>(env.instances.keySet());
                TypeExpr scrutineeType = typedProgram.resolveAlias(inferVarType(matchExpr.scrutinee(), env));
                ValueTree<TokenResult> scrutineeVal = checkExpr(matchExpr.scrutinee(), env);
                Expr rawScrutinee = unwrapParens(matchExpr.scrutinee());
                String scrutineeVar = rawScrutinee instanceof IdentExpr id ? id.name() : null;
                Set<Integer> scrutineeIds = instanceIdsOf(scrutineeVal);
                Set<String> outerKeys = env.outerTokenKeys();
                ProtoEnv merged = null;
                ValueTree<TokenResult> mergedVal = null;
                ProtoEnv mergedValSource = null;
                int nextId = env.nextId;
                for (var arm : matchExpr.arms()) {
                    ProtoEnv armEnv = env.copy();
                    armEnv.nextId = nextId;
                    Set<Integer> rawExcluded = computeVariantExcludedInstanceIds(arm.pattern(), scrutineeVal, scrutineeType);
                    Set<Integer> armExcludedIds = new LinkedHashSet<>();
                    for (Integer id : rawExcluded) {
                        if (!armEnv.hasActiveHandle(id, scrutineeVar)) {
                            armExcludedIds.add(id);
                        }
                    }
                    if (!armExcludedIds.isEmpty()) {
                        if (scrutineeVar != null) {
                            armEnv.unbind(scrutineeVar);
                        }
                        for (Integer id : armExcludedIds) {
                            armEnv.instances.remove(id);
                        }
                    }
                    bindMatchPattern(arm.pattern(), scrutineeVal, scrutineeType, armEnv);
                    ValueTree<TokenResult> armVal;
                    boolean armRet = exprAlwaysReturns(arm.body());
                    Set<Integer> armRetIds;
                    if (arm.body() instanceof BlockExpr eb) {
                        armVal = checkBlockWithResult(eb, armEnv);
                        armRetIds = instanceIdsOf(armVal);
                        if (!armRet) {
                            checkScopedLocalTokensOnExit(
                                armEnv, outerInstances, armRetIds,
                                eb.span(), "match arm exit");
                        }
                    } else {
                        armVal = checkExpr(arm.body(), armEnv);
                        armRetIds = instanceIdsOf(armVal);
                    }
                    if (!armRet && scrutineeVal != null) {
                        List<TokenResult> scrToks = scrutineeVal.collectLeaves();
                        Set<Integer> checked = new HashSet<>();
                        for (TokenResult tok : scrToks) {
                            if (tok != null && checked.add(tok.instanceId)
                                && !armRetIds.contains(tok.instanceId)
                                && !armExcludedIds.contains(tok.instanceId)) {
                                checkDiscardedToken(tok, armEnv, arm.span());
                            }
                        }
                    }
                    nextId = Math.max(nextId, armEnv.nextId);
                    if (!armRet) {
                        if (merged == null) {
                            merged = env.copy();
                            if (!armExcludedIds.isEmpty()) {
                                if (scrutineeVar != null) {
                                    merged.unbind(scrutineeVar);
                                }
                                for (Integer id : armExcludedIds) {
                                    merged.instances.remove(id);
                                }
                            }
                            copyOuterStatesFrom(merged, armEnv, outerKeys, outerInstances, armRetIds);
                            mergedVal = armVal;
                            mergedValSource = armEnv;
                        } else {
                            for (Integer id : outerInstances) {
                                if (!merged.instances.containsKey(id) && armEnv.instances.containsKey(id)) {
                                    merged.instances.put(id, armEnv.instances.get(id).copy());
                                }
                            }
                            if (scrutineeVar != null && !merged.compositeTokens.containsKey(scrutineeVar)
                                && armEnv.compositeTokens.containsKey(scrutineeVar)) {
                                merged.compositeTokens.put(scrutineeVar, armEnv.compositeTokens.get(scrutineeVar));
                            }
                            merged.mergeFrom(merged.copy(), armEnv, diagnostics, arm.span());
                            mergedVal = mergeProtoValues(mergedVal, armVal, merged, mergedValSource, armEnv, arm.span());
                            mergedValSource = merged;
                        }
                    }
                }
                env.nextId = nextId;
                if (merged != null) {
                    copyOuterStatesFrom(env, merged, outerKeys, outerInstances, instanceIdsOf(mergedVal));
                    for (Integer id : scrutineeIds) {
                        if (!merged.instances.containsKey(id) && !env.hasActiveHandle(id, scrutineeVar)) {
                            env.instances.remove(id);
                        }
                    }
                    if (scrutineeVar != null && !merged.compositeTokens.containsKey(scrutineeVar)
                        && !merged.tokens.containsKey(scrutineeVar)) {
                        env.unbind(scrutineeVar);
                    }
                }
                yield refreshProtoValue(mergedVal, env, mergedValSource);
            }
            case WhileExpr whileExpr -> {
                checkExpr(whileExpr.condition(), env);
                if (whileExpr.invariant() != null) {
                    checkExpr(whileExpr.invariant(), env);
                }
                Set<Integer> outerInstances = new LinkedHashSet<>(env.instances.keySet());
                ProtoEnv bodyEnv = env.copy();
                ValueTree<TokenResult> bodyVal = checkBlockWithResult(whileExpr.body(), bodyEnv);
                env.nextId = Math.max(env.nextId, bodyEnv.nextId);
                if (!blockAlwaysReturns(whileExpr.body())) {
                    checkScopedLocalTokensOnExit(bodyEnv, outerInstances, Set.of(), whileExpr.body().span(), "loop iteration exit");
                    if (bodyVal != null) {
                        checkDiscardedValue(bodyVal, bodyEnv, whileExpr.body().span());
                    }
                    env.mergeFrom(env.copy(), bodyEnv, diagnostics, whileExpr.span());
                }
                yield null;
            }
            case ForExpr forExpr -> {
                ValueTree<TokenResult> iterVal = checkExpr(forExpr.iterable(), env);
                Set<Integer> outerInstances = new LinkedHashSet<>(env.instances.keySet());
                ProtoEnv bodyEnv = env.copy();
                String loopVar = forExpr.varName();
                TokenState savedOuterTok = bodyEnv.tokens.get(loopVar) != null ? bodyEnv.tokens.get(loopVar).copy() : null;
                ValueTree<TokenResult> savedOuterComp = bodyEnv.compositeTokens.get(loopVar);
                TypeExpr savedOuterType = bodyEnv.varTypes.get(loopVar);
                TypeExpr iterType = inferVarType(forExpr.iterable(), env);
                if (iterType == null) {
                    iterType = typedProgram.typeOf(forExpr.iterable());
                }
                TypeExpr iterCarrier = typedProgram.normalizer().unwrapToCarrier(iterType);
                ValueTree<TokenResult> trackedListElem =
                    (iterVal != null && iterVal.asFieldMap() != null) ? iterVal.asFieldMap().get("$list") : null;
                if (trackedListElem != null
                    && trackedListElem.collectLeaves().stream().noneMatch(t -> t != null && mustResolveProtocols.contains(t.protoName))) {
                    trackedListElem = null;
                }
                if (trackedListElem != null) {
                    bodyEnv.unbind(loopVar);
                    if (iterCarrier instanceof GenericTypeExpr g && !g.typeArgs().isEmpty()) {
                        TypeExpr elemType = typedProgram.resolveAlias(g.typeArgs().get(0));
                        if (elemType != null) {
                            bodyEnv.varTypes.put(loopVar, elemType);
                        }
                    }
                    bindProtoValue(loopVar, trackedListElem, bodyEnv);
                } else if (iterCarrier instanceof GenericTypeExpr g
                    && (g.name().equals("List") || g.name().equals("Set") || g.name().equals("Iterable"))
                    && !g.typeArgs().isEmpty()) {
                    TypeExpr elemType = typedProgram.resolveAlias(g.typeArgs().get(0));
                    bodyEnv.unbind(loopVar);
                    if (elemType != null) {
                        bodyEnv.varTypes.put(loopVar, elemType);
                        ValueTree<TokenResult> elemVal = instantiateProtoValueFromType(elemType, bodyEnv, new LinkedHashSet<>());
                        if (elemVal != null) {
                            bindProtoValue(loopVar, elemVal, bodyEnv);
                        }
                    }
                }
                ValueTree<TokenResult> bodyVal = checkBlockWithResult(forExpr.body(), bodyEnv);
                env.nextId = Math.max(env.nextId, bodyEnv.nextId);
                if (!blockAlwaysReturns(forExpr.body())) {
                    Set<Integer> exemptIds = forExpr.hasYield() ? instanceIdsOf(bodyVal) : Set.of();
                    checkScopedLocalTokensOnExit(bodyEnv, outerInstances, exemptIds, forExpr.body().span(), "loop iteration exit");
                    if (!forExpr.hasYield() && bodyVal != null) {
                        checkDiscardedValue(bodyVal, bodyEnv, forExpr.body().span());
                    }
                    // Restore outer shadowed binding for loopVar before merging back to outer env
                    bodyEnv.unbind(loopVar);
                    if (savedOuterTok != null) {
                        bodyEnv.tokens.put(loopVar, savedOuterTok);
                    } else if (savedOuterComp != null) {
                        bodyEnv.compositeTokens.put(loopVar, savedOuterComp);
                    }
                    if (savedOuterType != null) {
                        bodyEnv.varTypes.put(loopVar, savedOuterType);
                    } else {
                        bodyEnv.varTypes.remove(loopVar);
                    }
                    if (trackedListElem != null) {
                        Expr rawIter = unwrapParens(forExpr.iterable());
                        String iterVar = rawIter instanceof IdentExpr id ? id.name() : null;
                        for (TokenResult tok : trackedListElem.collectLeaves()) {
                            if (env.hasActiveHandle(tok.instanceId, iterVar)) {
                                continue;
                            }
                            InstanceState after = bodyEnv.instances.get(tok.instanceId);
                            if (after != null) {
                                ProtocolAutomaton aut = qualifiedAutomata.get(after.protoName);
                                if (aut != null && aut.finalStates().contains(after.state)) {
                                    env.instances.put(tok.instanceId, after.copy());
                                }
                            }
                        }
                    }
                    env.mergeFrom(env.copy(), bodyEnv, diagnostics, forExpr.span());
                    if (forExpr.hasYield() && bodyVal != null) {
                        for (Integer id : exemptIds) {
                            if (bodyEnv.instances.containsKey(id) && !env.instances.containsKey(id)) {
                                env.instances.put(id, bodyEnv.instances.get(id).copy());
                            }
                        }
                        ValueTree<TokenResult> refreshed = refreshProtoValue(bodyVal, env, bodyEnv);
                        yield refreshed != null ? ValueTree.ofFields(Map.of("$list", refreshed)) : null;
                    }
                }
                yield null;
            }
            case BlockExpr b -> {
                Set<String> outerKeys = env.outerTokenKeys();
                Set<Integer> outerInstances = new LinkedHashSet<>(env.instances.keySet());
                ProtoEnv blockEnv = env.copy();
                ValueTree<TokenResult> val = checkBlockWithResult(b, blockEnv);
                Set<Integer> retIds = instanceIdsOf(val);
                if (!blockAlwaysReturns(b)) {
                    checkScopedLocalTokensOnExit(blockEnv, outerInstances, retIds, b.span(), "block exit");
                    copyOuterStatesFrom(env, blockEnv, outerKeys, outerInstances, retIds);
                } else {
                    env.nextId = Math.max(env.nextId, blockEnv.nextId);
                }
                yield refreshProtoValue(val, env, blockEnv);
            }
            case ScopeExpr s -> {
                Set<String> outerKeys = env.outerTokenKeys();
                Set<Integer> outerInstances = new LinkedHashSet<>(env.instances.keySet());
                ProtoEnv scopeEnv = env.copy();
                ValueTree<TokenResult> val = checkBlockWithResult(s.body(), scopeEnv);
                Set<Integer> retIds = instanceIdsOf(val);
                if (!blockAlwaysReturns(s.body())) {
                    checkScopedLocalTokensOnExit(scopeEnv, outerInstances, retIds, s.span(), "scope exit");
                    copyOuterStatesFrom(env, scopeEnv, outerKeys, outerInstances, retIds);
                } else {
                    env.nextId = Math.max(env.nextId, scopeEnv.nextId);
                }
                yield refreshProtoValue(val, env, scopeEnv);
            }
            case ForkExpr f -> {
                Set<String> outerKeys = env.outerTokenKeys();
                Set<Integer> outerInstances = new LinkedHashSet<>(env.instances.keySet());
                ProtoEnv forkEnv = env.copy();
                Set<Integer> excluded = new LinkedHashSet<>(env.outerExcludedOnReturn);
                excluded.addAll(outerInstances);
                forkEnv.outerExcludedOnReturn = excluded;
                List<ForkReturn> forkReturns = new ArrayList<>();
                forkEnv.forkReturns = forkReturns;
                ValueTree<TokenResult> val = checkBlockWithResult(f.body(), forkEnv);
                boolean alwaysRet = blockAlwaysReturns(f.body());
                ValueTree<TokenResult> taskResultVal = alwaysRet ? null : val;
                ProtoEnv taskResultSource = forkEnv;
                Set<Integer> retIds = new LinkedHashSet<>(instanceIdsOf(taskResultVal));
                ProtoEnv mergedExitEnv = alwaysRet ? null : forkEnv.copy();
                for (ForkReturn fr : forkReturns) {
                    if (fr.value() != null) {
                        Set<Integer> frIds = instanceIdsOf(fr.value());
                        retIds.addAll(frIds);
                        for (Integer id : frIds) {
                            if (fr.env().instances.containsKey(id) && !forkEnv.instances.containsKey(id)) {
                                forkEnv.instances.put(id, fr.env().instances.get(id).copy());
                            }
                        }
                        if (taskResultVal == null) {
                            taskResultVal = fr.value();
                            taskResultSource = fr.env();
                        } else {
                            taskResultVal = mergeProtoValues(taskResultVal, fr.value(), forkEnv, taskResultSource, fr.env(), f.span());
                            taskResultSource = forkEnv;
                        }
                    }
                    if (mergedExitEnv == null) {
                        mergedExitEnv = fr.env().copy();
                    } else {
                        mergedExitEnv.mergeFrom(mergedExitEnv.copy(), fr.env(), diagnostics, f.span());
                    }
                }
                if (!alwaysRet) {
                    checkScopedLocalTokensOnExit(forkEnv, outerInstances, retIds, f.span(), "fork exit");
                }
                ProtoEnv finalForkEnv = mergedExitEnv != null ? mergedExitEnv : forkEnv;
                for (Integer id : retIds) {
                    if (!finalForkEnv.instances.containsKey(id) && forkEnv.instances.containsKey(id)) {
                        finalForkEnv.instances.put(id, forkEnv.instances.get(id).copy());
                    }
                }
                finalForkEnv.nextId = Math.max(finalForkEnv.nextId, forkEnv.nextId);
                copyOuterStatesFrom(env, finalForkEnv, outerKeys, outerInstances, retIds);
                ValueTree<TokenResult> refreshed = refreshProtoValue(taskResultVal, env, taskResultSource);
                yield refreshed != null ? ValueTree.ofFields(Map.of("$task", refreshed)) : null;
            }
            case LambdaExpr l -> {
                Set<Integer> outerInstances = new LinkedHashSet<>(env.instances.keySet());
                ProtoEnv lambdaEnv = env.copy();
                Set<Integer> excluded = new LinkedHashSet<>(env.outerExcludedOnReturn);
                excluded.addAll(outerInstances);
                lambdaEnv.outerExcludedOnReturn = excluded;
                lambdaEnv.forkReturns = null;
                for (var param : l.params()) {
                    lambdaEnv.unbind(param.name());
                    TypeExpr resolved = typedProgram.resolveAlias(param.type());
                    if (resolved != null) {
                        lambdaEnv.varTypes.put(param.name(), resolved);
                    } else {
                        lambdaEnv.varTypes.remove(param.name());
                    }
                    ValueTree<TokenResult> paramVal = instantiateProtoValueFromType(param.type(), lambdaEnv, new LinkedHashSet<>());
                    if (paramVal != null) {
                        bindProtoValue(param.name(), paramVal, lambdaEnv);
                    }
                }
                if (l.body() != null) {
                    ValueTree<TokenResult> val = checkBlockWithResult(l.body(), lambdaEnv);
                    for (Integer outerId : outerInstances) {
                        InstanceState before = env.instances.get(outerId);
                        InstanceState after = lambdaEnv.instances.get(outerId);
                        if (before != null && after != null
                            && (after.generation != before.generation || !Objects.equals(after.state, before.state))) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-PROTO-004",
                                "Cannot consume or transition captured outer protocol token (instance #" + outerId
                                    + ") inside a lambda",
                                l.span()
                            ));
                        }
                    }
                    if (!blockAlwaysReturns(l.body())) {
                        checkScopedLocalTokensOnExit(lambdaEnv, outerInstances, instanceIdsOf(val), l.body().span(), "lambda exit");
                    }
                }
                env.nextId = Math.max(env.nextId, lambdaEnv.nextId);
                yield null;
            }
            case ParenExpr p -> checkExpr(p.inner(), env);
            case BinaryExpr b -> {
                ValueTree<TokenResult> lv = checkExpr(b.left(), env);
                ValueTree<TokenResult> rv = checkExpr(b.right(), env);
                if (lv != null) checkDiscardedValue(lv, env, b.span());
                if (rv != null) checkDiscardedValue(rv, env, b.span());
                yield null;
            }
            case UnaryExpr u -> {
                ValueTree<TokenResult> ov = checkExpr(u.operand(), env);
                if (ov != null) checkDiscardedValue(ov, env, u.span());
                yield null;
            }
            case FieldAccessExpr fa -> {
                ValueTree<TokenResult> objVal = checkExpr(fa.object(), env);
                if (objVal != null && objVal.isFields()) {
                    ValueTree<TokenResult> fv = objVal.field(fa.fieldName());
                    if (fv != null && fv.isLeaf() && env.isStaleResult(fv.asLeaf())) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-PROTO-004",
                            "Use of consumed protocol token field '" + fa.fieldName()
                                + "' (instance #" + fv.asLeaf().instanceId() + ")",
                            fa.span()
                        ));
                        yield null;
                    }
                    yield fv;
                }
                yield null;
            }
            case TupleExpr t -> {
                List<ValueTree<TokenResult>> elems = new ArrayList<>(t.elements().size());
                for (var e : t.elements()) {
                    elems.add(checkExpr(e, env));
                }
                yield ValueTree.ofTuple(elems);
            }
            case ConstructorExpr c -> {
                EnumVariantMatch enumMatch = resolveEnumVariant(c.typePath(), null);
                Map<String, ValueTree<TokenResult>> fields = new LinkedHashMap<>();
                if (enumMatch != null) {
                    Variant variant = enumMatch.variant();
                    List<FieldDecl> vFields = variant.fields();
                    Set<String> declaredNames = new LinkedHashSet<>();
                    for (FieldDecl fd : vFields) {
                        declaredNames.add(fd.name());
                    }
                    for (int i = 0; i < c.fields().size(); i++) {
                        var f = c.fields().get(i);
                        ValueTree<TokenResult> fv = checkExpr(f.value(), env);
                        if (fv != null) {
                            String fieldName = (f.name() != null && declaredNames.contains(f.name()))
                                ? f.name()
                                : (i < vFields.size() ? vFields.get(i).name() : f.name());
                            if (fieldName != null) {
                                fields.put(variant.name() + "." + fieldName, fv);
                            }
                        }
                    }
                } else {
                    for (var f : c.fields()) {
                        ValueTree<TokenResult> fv = checkExpr(f.value(), env);
                        if (fv != null) {
                            fields.put(f.name(), fv);
                        }
                    }
                }
                yield ValueTree.ofFields(fields);
            }
            case LiteralExpr _, HoleExpr _ -> null;
        };
    }

    private record EnumVariantMatch(EnumDecl enumDecl, Variant variant) {}

    private EnumDecl resolveEnumDeclByName(String name) {
        if (name == null || name.isEmpty()) return null;
        EnumDecl direct = typedProgram.enumDecls().get(name);
        if (direct != null) return direct;
        if (typedProgram.typeAliases().containsKey(name)) {
            TypeExpr carrier = typedProgram.normalizer().unwrapToCarrier(new SimpleTypeExpr(name, null));
            String resolvedName = carrier instanceof SimpleTypeExpr s ? s.name()
                : carrier instanceof GenericTypeExpr g ? g.name() : null;
            if (resolvedName != null) {
                return typedProgram.enumDecls().get(resolvedName);
            }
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
        }

        if (hintType != null) {
            TypeExpr carrier = typedProgram.normalizer().unwrapToCarrier(hintType);
            String hintName = carrier instanceof SimpleTypeExpr s ? s.name()
                : carrier instanceof GenericTypeExpr g ? g.name() : null;
            if (hintName != null) {
                EnumDecl ed = typedProgram.enumDecls().get(hintName);
                if (ed != null) {
                    for (Variant v : ed.variants()) {
                        if (v.name().equals(shortName)) {
                            return new EnumVariantMatch(ed, v);
                        }
                    }
                }
            }
        }

        for (EnumDecl ed : typedProgram.enumDecls().values()) {
            for (Variant v : ed.variants()) {
                if (v.name().equals(shortName)) {
                    return new EnumVariantMatch(ed, v);
                }
            }
        }
        return null;
    }

    private boolean isKnownEnumVariantConstructor(Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case ParenExpr p -> isKnownEnumVariantConstructor(p.inner());
            case BlockExpr b -> b.tailExpr() != null && isKnownEnumVariantConstructor(b.tailExpr());
            case IfExpr i -> i.elseBranch() != null
                && isKnownEnumVariantConstructor(i.thenBranch())
                && isKnownEnumVariantConstructor(i.elseBranch());
            case ConstructorExpr c -> resolveEnumVariant(c.typePath(), null) != null;
            case CallExpr c -> {
                Expr rawCallee = unwrapParens(c.callee());
                if (rawCallee instanceof IdentExpr id) {
                    String n = id.name();
                    if (n.equals("None") || n.equals("Some") || n.equals("Ok") || n.equals("Err")) yield true;
                    yield resolveEnumVariant(n, null) != null;
                }
                if (rawCallee instanceof FieldAccessExpr fa && fa.object() instanceof IdentExpr objId) {
                    if ((objId.name().equals("Option") && (fa.fieldName().equals("None") || fa.fieldName().equals("Some")))
                        || (objId.name().equals("Result") && (fa.fieldName().equals("Ok") || fa.fieldName().equals("Err")))) {
                        yield true;
                    }
                    yield resolveEnumVariant(objId.name() + "." + fa.fieldName(), null) != null;
                }
                yield false;
            }
            case LiteralExpr _, IdentExpr _, HoleExpr _, BinaryExpr _, UnaryExpr _,
                 FieldAccessExpr _, MatchExpr _, PropagateExpr _, ForExpr _, WhileExpr _,
                 LambdaExpr _, ScopeExpr _, ForkExpr _, ConsumeExpr _, TupleExpr _ -> false;
        };
    }

    private TypeExpr inferEnumVariantCallType(EnumVariantMatch enumMatch, List<Expr> args, ProtoEnv env, SourceSpan span) {
        EnumDecl ed = enumMatch.enumDecl();
        if (!ed.isGeneric()) {
            return new SimpleTypeExpr(ed.name(), span);
        }
        Map<String, TypeExpr> inferred = new LinkedHashMap<>();
        List<FieldDecl> vFields = enumMatch.variant().fields();
        for (int i = 0; i < Math.min(vFields.size(), args.size()); i++) {
            TypeExpr ft = vFields.get(i).type();
            if (ft instanceof SimpleTypeExpr st && ed.typeParams().contains(st.name()) && !inferred.containsKey(st.name())) {
                TypeExpr at = inferVarType(args.get(i), env);
                if (at != null) {
                    inferred.put(st.name(), at);
                }
            }
        }
        List<TypeExpr> typeArgs = new ArrayList<>(ed.typeParams().size());
        for (String tp : ed.typeParams()) {
            typeArgs.add(inferred.getOrDefault(tp, new SimpleTypeExpr("_", span)));
        }
        return new GenericTypeExpr(ed.name(), typeArgs, span);
    }

    private ValueTree<TokenResult> buildEnumVariantValueTree(
        Variant variant,
        List<ValueTree<TokenResult>> argVals,
        ProtoEnv env,
        SourceSpan span
    ) {
        Map<String, ValueTree<TokenResult>> fields = new LinkedHashMap<>();
        int fieldCount = variant.fields().size();
        for (int i = 0; i < argVals.size(); i++) {
            ValueTree<TokenResult> av = argVals.get(i);
            if (av == null) continue;
            if (i < fieldCount) {
                fields.put(variant.name() + "." + variant.fields().get(i).name(), av);
            } else {
                checkDiscardedValue(av, env, span);
            }
        }
        return ValueTree.ofFields(fields);
    }

    private ValueTree<TokenResult> extractEnumVariantField(
        ValueTree<TokenResult> val,
        Variant variant,
        FieldDecl fd,
        String patternFieldName,
        int posIdx
    ) {
        if (val == null) return null;
        if (val.isFields()) {
            if (fd != null) {
                ValueTree<TokenResult> qualified = val.field(variant.name() + "." + fd.name());
                if (qualified != null) return qualified;
                ValueTree<TokenResult> plain = val.field(fd.name());
                if (plain != null) return plain;
            }
            if (patternFieldName != null) {
                ValueTree<TokenResult> qualified = val.field(variant.name() + "." + patternFieldName);
                if (qualified != null) return qualified;
                return val.field(patternFieldName);
            }
            return null;
        }
        if (val.isTuple()) {
            List<ValueTree<TokenResult>> elems = val.asTupleElements();
            return posIdx >= 0 && posIdx < elems.size() ? elems.get(posIdx) : null;
        }
        return null;
    }

    private Set<Integer> computeVariantExcludedInstanceIds(
        Pattern pattern,
        ValueTree<TokenResult> scrutineeVal,
        TypeExpr scrutineeType
    ) {
        if (scrutineeVal == null || !(pattern instanceof ConstructorPattern cp)) {
            return Set.of();
        }
        TypeExpr carrier = scrutineeType != null ? typedProgram.normalizer().unwrapToCarrier(scrutineeType) : null;
        String path = cp.typePath();
        int dot = path.lastIndexOf('.');
        String shortName = dot >= 0 ? path.substring(dot + 1) : path;

        EnumVariantMatch enumMatch = resolveEnumVariant(path, carrier);
        if (enumMatch != null) {
            Variant variant = enumMatch.variant();
            Set<Integer> matchedIds = new LinkedHashSet<>();
            List<FieldDecl> vFields = variant.fields();
            boolean hasQualifiedKeys = scrutineeVal.isFields()
                && scrutineeVal.asFieldMap().keySet().stream().anyMatch(k -> k.contains("."));
            for (int i = 0; i < vFields.size(); i++) {
                FieldDecl fd = vFields.get(i);
                ValueTree<TokenResult> fv = null;
                if (scrutineeVal.isFields()) {
                    fv = scrutineeVal.field(variant.name() + "." + fd.name());
                    if (fv == null && !hasQualifiedKeys) {
                        fv = scrutineeVal.field(fd.name());
                    }
                } else if (scrutineeVal.isTuple()) {
                    List<ValueTree<TokenResult>> elems = scrutineeVal.asTupleElements();
                    if (i < elems.size()) fv = elems.get(i);
                }
                collectInstanceIds(fv, matchedIds);
            }
            Set<Integer> excluded = instanceIdsOf(scrutineeVal);
            excluded.removeAll(matchedIds);
            return excluded;
        }

        if (shortName.equals("None")) {
            return instanceIdsOf(scrutineeVal);
        }
        if (carrier instanceof GenericTypeExpr g && g.name().equals("Result")) {
            if (shortName.equals("Err") && g.typeArgs().size() >= 2
                && !typeContainsProtocol(g.typeArgs().get(1), new LinkedHashSet<>())) {
                return instanceIdsOf(scrutineeVal);
            }
            if (shortName.equals("Ok") && !g.typeArgs().isEmpty()
                && !typeContainsProtocol(g.typeArgs().get(0), new LinkedHashSet<>())) {
                return instanceIdsOf(scrutineeVal);
            }
        }
        return Set.of();
    }

    private void bindPatternOrName(Pattern subPattern, String fallbackName, ValueTree<TokenResult> fv, TypeExpr fieldType, ProtoEnv armEnv) {
        if (subPattern != null) {
            bindMatchPattern(subPattern, fv, fieldType, armEnv);
        } else if (fallbackName != null) {
            if (fv != null) {
                bindProtoValue(fallbackName, fv, armEnv);
            }
            if (fieldType != null) {
                armEnv.varTypes.put(fallbackName, typedProgram.resolveAlias(fieldType));
            }
        }
    }

    private void bindMatchPattern(Pattern pattern, ValueTree<TokenResult> val, TypeExpr valType, ProtoEnv armEnv) {
        if (pattern == null) return;
        switch (pattern) {
            case BindingPattern bp -> {
                if (val != null) {
                    bindProtoValue(bp.name(), val, armEnv);
                }
                if (valType != null) {
                    armEnv.varTypes.put(bp.name(), typedProgram.resolveAlias(valType));
                }
            }
            case ConstructorPattern cp -> {
                String path = cp.typePath();
                TypeExpr carrier = valType != null ? typedProgram.normalizer().unwrapToCarrier(valType) : null;
                String carrierName = carrier instanceof SimpleTypeExpr s ? s.name()
                    : carrier instanceof GenericTypeExpr g ? g.name() : null;
                TopLevelDecl patTarget = typedProgram.resolvePatternTarget(cp);
                TopLevelDecl carrierTarget = carrier != null ? typedProgram.resolveTypeTarget(carrier) : null;

                RecordDecl rec = patTarget instanceof RecordDecl pr ? pr
                    : (carrierTarget instanceof RecordDecl cr ? cr
                        : typedProgram.qualifiedRecordDecls().getOrDefault(path, recordDecls.get(path)));
                if (rec == null && carrierName != null) {
                    rec = typedProgram.qualifiedRecordDecls().getOrDefault(carrierName, recordDecls.get(carrierName));
                }
                if (rec != null) {
                    Map<String, Integer> idxByName = new LinkedHashMap<>();
                    for (int j = 0; j < rec.params().size(); j++) {
                        idxByName.put(rec.params().get(j).name(), j);
                    }
                    for (int i = 0; i < cp.fields().size(); i++) {
                        ConstructorPattern.PatternField pf = cp.fields().get(i);
                        Integer idx = (pf.name() != null && idxByName.containsKey(pf.name()))
                            ? idxByName.get(pf.name())
                            : (i < rec.params().size() ? i : null);
                        Param p = idx != null ? rec.params().get(idx) : null;
                        TypeExpr ft = p != null ? typedProgram.resolveAlias(p.type()) : null;
                        ValueTree<TokenResult> fv = null;
                        if (val != null) {
                            if (val.isFields() && p != null) fv = val.field(p.name());
                            else if (val.isTuple() && idx != null && idx < val.asTupleElements().size()) {
                                fv = val.asTupleElements().get(idx);
                            }
                        } else if (ft != null) {
                            fv = instantiateProtoValueFromType(ft, armEnv, new LinkedHashSet<>());
                        }
                        bindPatternOrName(pf.pattern(), pf.name(), fv, ft, armEnv);
                    }
                    return;
                }

                DataDecl data = patTarget instanceof DataDecl pd ? pd
                    : (carrierTarget instanceof DataDecl cd ? cd
                        : typedProgram.qualifiedDataDecls().getOrDefault(path, dataDecls.get(path)));
                if (data == null && carrierName != null) {
                    data = typedProgram.qualifiedDataDecls().getOrDefault(carrierName, dataDecls.get(carrierName));
                }
                if (data != null) {
                    Map<String, Integer> idxByName = new LinkedHashMap<>();
                    for (int j = 0; j < data.fields().size(); j++) {
                        idxByName.put(data.fields().get(j).name(), j);
                    }
                    for (int i = 0; i < cp.fields().size(); i++) {
                        ConstructorPattern.PatternField pf = cp.fields().get(i);
                        Integer idx = (pf.name() != null && idxByName.containsKey(pf.name()))
                            ? idxByName.get(pf.name())
                            : (i < data.fields().size() ? i : null);
                        FieldDecl f = idx != null ? data.fields().get(idx) : null;
                        TypeExpr ft = f != null ? typedProgram.resolveAlias(f.type()) : null;
                        ValueTree<TokenResult> fv = null;
                        if (val != null) {
                            if (val.isFields() && f != null) fv = val.field(f.name());
                            else if (val.isTuple() && idx != null && idx < val.asTupleElements().size()) {
                                fv = val.asTupleElements().get(idx);
                            }
                        } else if (ft != null) {
                            fv = instantiateProtoValueFromType(ft, armEnv, new LinkedHashSet<>());
                        }
                        bindPatternOrName(pf.pattern(), pf.name(), fv, ft, armEnv);
                    }
                    return;
                }

                EnumVariantMatch enumMatch = resolveEnumVariant(path, carrier);
                if (enumMatch != null) {
                    EnumDecl enumDecl = enumMatch.enumDecl();
                    Variant variant = enumMatch.variant();
                    Map<String, TypeExpr> typeParamSubst = new LinkedHashMap<>();
                    if (carrier instanceof GenericTypeExpr g && !enumDecl.typeParams().isEmpty()) {
                        for (int j = 0; j < Math.min(enumDecl.typeParams().size(), g.typeArgs().size()); j++) {
                            typeParamSubst.put(enumDecl.typeParams().get(j), typedProgram.resolveAlias(g.typeArgs().get(j)));
                        }
                    }
                    List<FieldDecl> vFields = variant.fields();
                    Map<String, Integer> idxByName = new LinkedHashMap<>();
                    for (int j = 0; j < vFields.size(); j++) {
                        idxByName.put(vFields.get(j).name(), j);
                    }
                    for (int i = 0; i < cp.fields().size(); i++) {
                        ConstructorPattern.PatternField pf = cp.fields().get(i);
                        Integer idx = (pf.name() != null && idxByName.containsKey(pf.name()))
                            ? idxByName.get(pf.name())
                            : (i < vFields.size() ? i : null);
                        FieldDecl fd = idx != null ? vFields.get(idx) : null;
                        TypeExpr fieldType = null;
                        if (fd != null) {
                            TypeExpr substituted = TypeNormalizer.substituteTypeParams(fd.type(), typeParamSubst);
                            fieldType = typedProgram.resolveAlias(substituted);
                        }
                        ValueTree<TokenResult> fv;
                        if (val != null) {
                            fv = extractEnumVariantField(val, variant, fd, pf.name(), idx != null ? idx : i);
                        } else {
                            fv = fieldType != null
                                ? instantiateProtoValueFromType(fieldType, armEnv, new LinkedHashSet<>())
                                : null;
                        }
                        bindPatternOrName(pf.pattern(), pf.name(), fv, fieldType, armEnv);
                    }
                    return;
                }

                int dot = path.lastIndexOf('.');
                String shortName = dot >= 0 ? path.substring(dot + 1) : path;
                if (shortName.equals("Some") || shortName.equals("Ok") || shortName.equals("Err")) {
                    TypeExpr innerType = null;
                    if (carrier instanceof GenericTypeExpr g && !g.typeArgs().isEmpty()) {
                        innerType = shortName.equals("Err") && g.typeArgs().size() > 1
                            ? typedProgram.resolveAlias(g.typeArgs().get(1))
                            : typedProgram.resolveAlias(g.typeArgs().get(0));
                    }
                    for (int i = 0; i < cp.fields().size(); i++) {
                        ConstructorPattern.PatternField pf = cp.fields().get(i);
                        TypeExpr elemType = i == 0 ? innerType : null;
                        ValueTree<TokenResult> fv = null;
                        if (val != null) {
                            if (val.isTuple() && i < val.asTupleElements().size()) {
                                fv = val.asTupleElements().get(i);
                            } else if (val.isFields()) {
                                fv = pf.name() != null ? val.field(pf.name()) : null;
                                if (fv == null) {
                                    fv = val.field(shortName.equals("Err") ? "error" : "value");
                                }
                            }
                        } else if (elemType != null) {
                            fv = instantiateProtoValueFromType(elemType, armEnv, new LinkedHashSet<>());
                        }
                        bindPatternOrName(pf.pattern(), pf.name(), fv, elemType, armEnv);
                    }
                }
            }
            case WildcardPattern _, LiteralPattern _ -> {}
        }
    }

    private String extractQualifiedPath(Expr expr) {
        if (expr == null) return null;
        Expr unwrapped = unwrapParens(expr);
        if (unwrapped instanceof IdentExpr id) {
            return id.name();
        }
        if (unwrapped instanceof FieldAccessExpr fa) {
            String prefix = extractQualifiedPath(fa.object());
            return prefix != null ? prefix + "." + fa.fieldName() : null;
        }
        return null;
    }

    private String rootIdentName(Expr expr) {
        Expr cur = unwrapParens(expr);
        while (cur instanceof FieldAccessExpr fa) {
            cur = unwrapParens(fa.object());
        }
        return cur instanceof IdentExpr id ? id.name() : null;
    }

    private static boolean isLocalVar(String name, ProtoEnv env) {
        return name != null
            && (env.tokens.containsKey(name)
                || env.compositeTokens.containsKey(name)
                || env.varTypes.containsKey(name));
    }

    private static boolean isFactoryMethod(String method) {
        return method.equals("start") || method.equals("init") || method.equals("open") || method.equals("new");
    }

    private String resolveProtocolKey(String name) {
        return resolveProtocolKeyInUnit(name, currentUnit, new HashSet<>());
    }

    private String resolveProtocolKeyInUnit(String name, CompilationUnit unit) {
        return resolveProtocolKeyInUnit(name, unit, new HashSet<>());
    }

    private String resolveProtocolKeyInUnit(String name, CompilationUnit unit, Set<String> visited) {
        if (name == null || name.isBlank() || !visited.add(name)) {
            return null;
        }
        if (qualifiedAutomata.containsKey(name)) {
            return name;
        }
        ProtocolDecl qDecl = typedProgram.qualifiedProtocolDecls().get(name);
        if (qDecl != null) {
            String key = protocolKeyOf(qDecl);
            if (qualifiedAutomata.containsKey(key)) {
                return key;
            }
        }
        if (unit != null && !name.contains(".")) {
            String mod = unit.modulePath() != null ? unit.modulePath() : "";
            String localKey = qualify(mod, name);
            if (qualifiedAutomata.containsKey(localKey)) {
                return localKey;
            }
            for (TopLevelDecl decl : unit.declarations()) {
                if ((decl instanceof RecordDecl r && r.name().equals(name))
                    || (decl instanceof DataDecl d && d.name().equals(name))
                    || (decl instanceof EnumDecl e && e.name().equals(name))) {
                    return null;
                }
            }
            for (ImportDecl imp : unit.imports()) {
                if (imp.isWildcard() || imp.names().contains(name)) {
                    String impKey = qualify(imp.modulePath(), name);
                    if (qualifiedAutomata.containsKey(impKey)) {
                        return impKey;
                    }
                    TypeAliasDecl impAlias = typedProgram.qualifiedTypeAliases().get(impKey);
                    if (impAlias != null) {
                        String fromAlias = resolveProtocolKeyFromTypeInUnit(
                            impAlias.targetType(), unitForModule(imp.modulePath()), visited);
                        if (fromAlias != null) {
                            return fromAlias;
                        }
                    }
                    if (typedProgram.qualifiedRecordDecls().containsKey(impKey)
                        || typedProgram.qualifiedDataDecls().containsKey(impKey)
                        || typedProgram.qualifiedEnumDecls().containsKey(impKey)) {
                        return null;
                    }
                }
            }
            TypeAliasDecl localAlias = typedProgram.qualifiedTypeAliases().get(localKey);
            if (localAlias != null) {
                String fromAlias = resolveProtocolKeyFromTypeInUnit(localAlias.targetType(), unit, visited);
                if (fromAlias != null) {
                    return fromAlias;
                }
            }
        }
        TypeAliasDecl qAlias = typedProgram.qualifiedTypeAliases().get(name);
        if (qAlias != null) {
            String aliasMod = typedProgram.moduleOf(qAlias);
            String fromAlias = resolveProtocolKeyFromTypeInUnit(qAlias.targetType(), unitForModule(aliasMod), visited);
            if (fromAlias != null) {
                return fromAlias;
            }
        }
        if (typedProgram.typeAliases().containsKey(name)) {
            TypeAliasDecl alias = typedProgram.typeAliases().get(name);
            String aliasMod = typedProgram.moduleOf(alias);
            String fromAlias = resolveProtocolKeyFromTypeInUnit(
                alias.targetType(), aliasMod != null ? unitForModule(aliasMod) : unit, visited);
            if (fromAlias != null) {
                return fromAlias;
            }
        }
        if (name.contains(".")) {
            return null;
        }
        ProtocolDecl fallback = protocolDecls.get(name);
        if (fallback != null) {
            String key = protocolKeyOf(fallback);
            if (qualifiedAutomata.containsKey(key)) {
                return key;
            }
        }
        return null;
    }

    private String resolveProtocolKeyFromTypeInUnit(TypeExpr type, CompilationUnit unit, Set<String> visited) {
        if (type == null) return null;
        TopLevelDecl rawTarget = typedProgram.resolveTypeTarget(type);
        if (rawTarget instanceof ProtocolDecl tp) {
            String key = protocolKeyOf(tp);
            if (qualifiedAutomata.containsKey(key)) {
                return key;
            }
            return null;
        }
        if (rawTarget != null && !(rawTarget instanceof TypeAliasDecl)) {
            return null;
        }
        TypeExpr carrier = typedProgram.normalizer().unwrapToCarrier(type);
        if (carrier == null) return null;
        TopLevelDecl target = typedProgram.resolveTypeTarget(carrier);
        if (target instanceof ProtocolDecl tp) {
            String key = protocolKeyOf(tp);
            if (qualifiedAutomata.containsKey(key)) {
                return key;
            }
            return null;
        }
        if (target != null) {
            return null;
        }
        if (carrier instanceof SimpleTypeExpr s) {
            return resolveProtocolKeyInUnit(s.name(), unit, visited);
        }
        if (carrier instanceof GenericTypeExpr g) {
            return resolveProtocolKeyInUnit(g.name(), unit, visited);
        }
        return null;
    }

    private ProtocolAutomaton.Transition findTransition(String protoKey, String fromState, String action) {
        ProtocolAutomaton curAut = qualifiedAutomata.get(protoKey);
        if (curAut == null) {
            return null;
        }
        for (var t : curAut.transitions()) {
            if (t.from().equals(fromState) && t.action().equals(action)) {
                return t;
            }
        }
        return null;
    }

    private boolean hasUserTransition(String protoKey, String action) {
        ProtocolAutomaton curAut = qualifiedAutomata.get(protoKey);
        if (curAut == null) {
            return false;
        }
        for (var t : curAut.transitions()) {
            if (t.action().equals(action)) {
                return true;
            }
        }
        return false;
    }

    private ValueTree<TokenResult> checkCall(CallExpr call, ProtoEnv env) {
        Expr rawCallee = unwrapParens(call.callee());
        if (rawCallee instanceof FieldAccessExpr fa) {
            String method = fa.fieldName();
            String qObjPath = extractQualifiedPath(fa.object());
            String rootIdent = rootIdentName(fa.object());
            if (qObjPath != null && (rootIdent == null || !isLocalVar(rootIdent, env))) {
                String protoKey = resolveProtocolKey(qObjPath);
                if (protoKey != null) {
                    ProtocolAutomaton aut = qualifiedAutomata.get(protoKey);
                    if (isFactoryMethod(method) && (call.args().isEmpty() || !hasUserTransition(protoKey, method))) {
                        for (var arg : call.args()) checkExpr(arg, env);
                        int id = nextInstanceId(env);
                        env.registerInstance(id, protoKey, aut.initialState());
                        return ValueTree.ofLeaf(new TokenResult(protoKey, aut.initialState(), id, 0));
                    }
                    // Transition with first arg as token
                    if (!call.args().isEmpty()) {
                        Expr firstArg = call.args().get(0);
                        ValueTree<TokenResult> firstVal = checkExpr(firstArg, env);
                        TokenResult tok = firstVal != null ? firstVal.asLeaf() : null;
                        for (int i = 1; i < call.args().size(); i++) checkExpr(call.args().get(i), env);
                        if (tok != null) {
                            if (env.isStaleResult(tok)) {
                                diagnostics.add(Diagnostic.error(
                                    "YAME-PROTO-004",
                                    "Transition '" + method + "' on consumed protocol token (instance #" + tok.instanceId + ")",
                                    call.span()
                                ));
                                return null;
                            }
                            TokenResult currentTok = new TokenResult(
                                tok.protoName, env.stateOfInstance(tok.instanceId, tok.state), tok.instanceId, tok.generation);
                            TokenResult next = applyTransition(aut, protoKey, currentTok, method, call.span());
                            if (next != null) {
                                int newGen = env.transitionInstance(next.instanceId, next.state);
                                return ValueTree.ofLeaf(new TokenResult(next.protoName, next.state, next.instanceId, newGen));
                            }
                        }
                        return null;
                    }
                }
            }
            if (fa.object() instanceof IdentExpr objId
                && !isLocalVar(objId.name(), env)) {
                EnumVariantMatch enumMatch = resolveEnumVariant(objId.name() + "." + method, null);
                if (enumMatch != null) {
                    List<ValueTree<TokenResult>> argVals = new ArrayList<>(call.args().size());
                    for (var arg : call.args()) argVals.add(checkExpr(arg, env));
                    return buildEnumVariantValueTree(enumMatch.variant(), argVals, env, call.span());
                }
                if ((objId.name().equals("Option") && method.equals("Some"))
                    || (objId.name().equals("Result") && (method.equals("Ok") || method.equals("Err")))) {
                    List<ValueTree<TokenResult>> argVals = new ArrayList<>(call.args().size());
                    for (var arg : call.args()) argVals.add(checkExpr(arg, env));
                    return ValueTree.ofTuple(argVals);
                }
            }
            // Instance method call: token.action(...) or (token).action(...)
            Expr unwrappedObj = unwrapParens(fa.object());
            if (unwrappedObj instanceof IdentExpr objId) {
                TokenState st = env.tokens.get(objId.name());
                if (st != null) {
                    if (env.isConsumed(st)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-PROTO-004",
                            "Transition '" + method + "' on consumed protocol token '" + objId.name() + "'",
                            call.span()
                        ));
                        for (var arg : call.args()) checkExpr(arg, env);
                        return null;
                    }
                    ProtocolAutomaton aut = qualifiedAutomata.get(st.protoName);
                    for (var arg : call.args()) checkExpr(arg, env);
                    if (env.isConsumed(st)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-PROTO-004",
                            "Transition '" + method + "' on consumed protocol token '" + objId.name() + "'",
                            call.span()
                        ));
                        return null;
                    }
                    if (method.equals("state") && call.args().isEmpty() && !hasUserTransition(st.protoName, "state")) {
                        // Read-only non-consuming state inspection on live bound token
                        return null;
                    }
                    TokenResult next = applyTransition(aut, st.protoName,
                        new TokenResult(st.protoName, env.stateOf(st), st.instanceId, st.generation),
                        method, call.span());
                    if (next != null) {
                        int newGen = env.transitionInstance(next.instanceId, next.state);
                        return ValueTree.ofLeaf(new TokenResult(next.protoName, next.state, next.instanceId, newGen));
                    }
                    return null;
                }
            }
            // Chained / expression receiver: e.g. PaymentFlow.start().charge() or w.tok.charge() or holder.make()
            ValueTree<TokenResult> recvVal = checkExpr(fa.object(), env);
            TokenResult recvTok = recvVal != null ? recvVal.asLeaf() : null;
            List<ValueTree<TokenResult>> argVals = new ArrayList<>(call.args().size());
            for (var arg : call.args()) argVals.add(checkExpr(arg, env));
            if (method.equals("join") && call.args().isEmpty()
                && recvVal != null && recvVal.asFieldMap() != null && recvVal.asFieldMap().containsKey("$task")) {
                if (unwrappedObj instanceof IdentExpr taskObjId) {
                    env.unbind(taskObjId.name());
                }
                return ValueTree.ofTuple(List.of(recvVal.asFieldMap().get("$task")));
            }
            if (recvTok != null && qualifiedAutomata.containsKey(recvTok.protoName)) {
                if (env.isStaleResult(recvTok)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-PROTO-004",
                        "Transition '" + method + "' on consumed protocol token (instance #" + recvTok.instanceId + ")",
                        call.span()
                    ));
                    return null;
                }
                if (method.equals("state") && call.args().isEmpty() && !hasUserTransition(recvTok.protoName, "state")) {
                    // Check for discarded anonymous @must_resolve receiver (e.g., OrderFlow.start().state())
                    checkDiscardedValue(recvVal, env, call.span());
                    return null;
                }
                ProtocolAutomaton aut = qualifiedAutomata.get(recvTok.protoName);
                TokenResult next = applyTransition(aut, recvTok.protoName,
                    new TokenResult(recvTok.protoName, env.stateOfInstance(recvTok.instanceId, recvTok.state),
                        recvTok.instanceId, recvTok.generation),
                    method, call.span());
                if (next != null) {
                    int newGen = env.transitionInstance(next.instanceId, next.state);
                    return ValueTree.ofLeaf(new TokenResult(next.protoName, next.state, next.instanceId, newGen));
                }
                return null;
            }
            TypeExpr fieldFnType = typedProgram.normalizer().unwrapToCarrier(
                typedProgram.resolveFieldType(inferVarType(fa.object(), env), method)
            );
            if (fieldFnType instanceof FunctionTypeExpr fnType) {
                return checkFunctionTypeCall(fnType, argVals, env, call.span());
            }
            FnDecl qualifiedFn = typedProgram.resolveCallTarget(call);
            if (qualifiedFn != null) {
                return checkOrdinaryFnCall(qualifiedFn, qualifiedFn.name(), argVals, env, call.span());
            }
            TopLevelDecl qualifiedCtor = typedProgram.resolveCallConstructorTarget(call);
            if (qualifiedCtor instanceof RecordDecl rec) {
                return buildRecordValueTree(rec, argVals);
            }
            if (qualifiedCtor instanceof DataDecl data) {
                return buildDataValueTree(data, argVals);
            }
            for (ValueTree<TokenResult> av : argVals) {
                if (av != null) checkDiscardedValue(av, env, call.span());
            }
            return null;
        }

        if (rawCallee instanceof IdentExpr id) {
            String name = id.name();
            List<ValueTree<TokenResult>> argVals = new ArrayList<>(call.args().size());
            for (var arg : call.args()) {
                argVals.add(checkExpr(arg, env));
            }

            // Local or parameter function-typed callback
            TypeExpr localType = typedProgram.normalizer().unwrapToCarrier(env.varTypes.get(name));
            if (localType instanceof FunctionTypeExpr fnType) {
                return checkFunctionTypeCall(fnType, argVals, env, call.span());
            }

            // Top-level ordinary function call
            FnDecl resolvedFn = typedProgram.resolveCallTarget(call);
            FnDecl fn = resolvedFn != null ? resolvedFn : fnDecls.get(name);
            if (fn != null) {
                return checkOrdinaryFnCall(fn, name, argVals, env, call.span());
            }

            TopLevelDecl ctorTarget = typedProgram.resolveCallConstructorTarget(call);

            // Record constructor call
            RecordDecl rec = ctorTarget instanceof RecordDecl tr ? tr : recordDecls.get(name);
            if (rec != null) {
                return buildRecordValueTree(rec, argVals);
            }

            // Data constructor call
            DataDecl data = ctorTarget instanceof DataDecl td ? td : dataDecls.get(name);
            if (data != null) {
                return buildDataValueTree(data, argVals);
            }

            // User-defined enum variant constructor call preserving embedded tokens
            EnumVariantMatch enumMatch = resolveEnumVariant(name, null);
            if (enumMatch != null) {
                return buildEnumVariantValueTree(enumMatch.variant(), argVals, env, call.span());
            }

            // Built-in Option / Result wrapper constructors preserving embedded tokens
            if (name.equals("Some") || name.equals("Ok") || name.equals("Err")) {
                return ValueTree.ofTuple(argVals);
            }
            for (ValueTree<TokenResult> av : argVals) {
                if (av != null) checkDiscardedValue(av, env, call.span());
            }
            return null;
        }

        TypeExpr calleeType = typedProgram.normalizer().unwrapToCarrier(inferVarType(call.callee(), env));
        checkExpr(call.callee(), env);
        List<ValueTree<TokenResult>> argVals = new ArrayList<>(call.args().size());
        for (var arg : call.args()) argVals.add(checkExpr(arg, env));
        if (calleeType instanceof FunctionTypeExpr fnType) {
            return checkFunctionTypeCall(fnType, argVals, env, call.span());
        }
        for (ValueTree<TokenResult> av : argVals) {
            if (av != null) checkDiscardedValue(av, env, call.span());
        }
        return null;
    }

    private ValueTree<TokenResult> checkOrdinaryFnCall(
        FnDecl fn,
        String label,
        List<ValueTree<TokenResult>> argVals,
        ProtoEnv env,
        SourceSpan span
    ) {
        CompilationUnit prevUnit = currentUnit;
        CompilationUnit fnUnit = unitForModule(typedProgram.moduleOf(fn));
        if (fnUnit != null) {
            currentUnit = fnUnit;
        }
        try {
            Set<String> fnTypeParams = inferFnTypeParams(fn);
            Map<String, ValueTree<TokenResult>> typeParamArgVals = new LinkedHashMap<>();
            for (int i = 0; i < Math.min(argVals.size(), fn.params().size()); i++) {
                Param p = fn.params().get(i);
                ValueTree<TokenResult> av = argVals.get(i);
                if (av == null) continue;
                if (p.isConsume() || typeContainsProtocol(p.type(), new LinkedHashSet<>())) {
                    if (hasAnyStaleToken(av, env)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-PROTO-004",
                            "Cannot pass consumed protocol token to '" + label + "'",
                            span
                        ));
                    } else {
                        consumeProtoValue(av, env);
                    }
                } else if (!fnTypeParams.isEmpty()) {
                    bindTypeParamArgs(p.type(), av, fnTypeParams, typeParamArgVals, env, span);
                } else {
                    checkDiscardedValue(av, env, span);
                }
            }
            if (!typeParamArgVals.isEmpty()) {
                ValueTree<TokenResult> retVal = instantiateProtoValueFromTypeWithTypeParams(
                    fn.returnType(), typeParamArgVals, env, new LinkedHashSet<>());
                Set<Integer> returnedIds = instanceIdsOf(retVal);
                for (ValueTree<TokenResult> tpVal : typeParamArgVals.values()) {
                    if (tpVal == null) continue;
                    List<TokenResult> toks = tpVal.collectLeaves();
                    Set<Integer> checked = new HashSet<>();
                    for (TokenResult tok : toks) {
                        if (tok != null && checked.add(tok.instanceId) && !returnedIds.contains(tok.instanceId)) {
                            checkDiscardedToken(tok, env, span);
                        }
                    }
                }
                return retVal;
            }
            return instantiateProtoValueFromType(fn.returnType(), env, new LinkedHashSet<>());
        } finally {
            currentUnit = prevUnit;
        }
    }

    private static ValueTree<TokenResult> buildRecordValueTree(RecordDecl rec, List<ValueTree<TokenResult>> argVals) {
        Map<String, ValueTree<TokenResult>> fields = new LinkedHashMap<>();
        for (int i = 0; i < Math.min(argVals.size(), rec.params().size()); i++) {
            if (argVals.get(i) != null) {
                fields.put(rec.params().get(i).name(), argVals.get(i));
            }
        }
        return ValueTree.ofFields(fields);
    }

    private static ValueTree<TokenResult> buildDataValueTree(DataDecl data, List<ValueTree<TokenResult>> argVals) {
        Map<String, ValueTree<TokenResult>> fields = new LinkedHashMap<>();
        for (int i = 0; i < Math.min(argVals.size(), data.fields().size()); i++) {
            if (argVals.get(i) != null) {
                fields.put(data.fields().get(i).name(), argVals.get(i));
            }
        }
        return ValueTree.ofFields(fields);
    }

    private Set<String> inferFnTypeParams(FnDecl fn) {
        if (fn == null || fn.returnType() == null) return Set.of();
        Set<String> paramTypeVars = new LinkedHashSet<>();
        for (Param p : fn.params()) {
            collectUnresolvedTypeVarNames(p.type(), paramTypeVars);
        }
        if (paramTypeVars.isEmpty()) return Set.of();
        Set<String> returnTypeVars = new LinkedHashSet<>();
        collectUnresolvedTypeVarNames(fn.returnType(), returnTypeVars);
        paramTypeVars.retainAll(returnTypeVars);
        return paramTypeVars;
    }

    private void collectUnresolvedTypeVarNames(TypeExpr type, Set<String> out) {
        TypeExpr resolved = typedProgram.resolveAlias(type);
        if (resolved == null) return;
        switch (resolved) {
            case SimpleTypeExpr s -> {
                String n = s.name();
                if (!n.equals("Int") && !n.equals("Long") && !n.equals("Bool")
                    && !n.equals("Byte") && !n.equals("Float") && !n.equals("Double")
                    && !n.equals("String") && !n.equals("Char") && !n.equals("Unit")
                    && !n.equals("_")
                    && resolveProtocolKey(n) == null
                    && !recordDecls.containsKey(n)
                    && !dataDecls.containsKey(n)
                    && !typedProgram.enumDecls().containsKey(n)
                    && !typedProgram.typeAliases().containsKey(n)) {
                    out.add(n);
                }
            }
            case GenericTypeExpr g -> {
                for (TypeExpr arg : g.typeArgs()) {
                    collectUnresolvedTypeVarNames(arg, out);
                }
            }
            case CapabilityTypeExpr c -> collectUnresolvedTypeVarNames(c.inner(), out);
            case RefinedTypeExpr r -> collectUnresolvedTypeVarNames(r.baseType(), out);
            case RangeTypeExpr r -> collectUnresolvedTypeVarNames(r.baseType(), out);
            case FunctionTypeExpr f -> {
                for (TypeExpr p : f.paramTypes()) collectUnresolvedTypeVarNames(p, out);
                collectUnresolvedTypeVarNames(f.returnType(), out);
            }
            case TupleTypeExpr t -> {
                for (TypeExpr e : t.elements()) collectUnresolvedTypeVarNames(e, out);
            }
            case UnitTypeExpr _, CaptureSetTypeExpr _ -> {}
        }
    }

    private void bindTypeParamArgs(
        TypeExpr paramType,
        ValueTree<TokenResult> argVal,
        Set<String> fnTypeParams,
        Map<String, ValueTree<TokenResult>> typeParamArgVals,
        ProtoEnv env,
        SourceSpan span
    ) {
        if (paramType == null || argVal == null) return;
        TypeExpr resolved = typedProgram.normalizer().unwrapToCarrier(paramType);
        if (resolved instanceof SimpleTypeExpr st && fnTypeParams.contains(st.name())) {
            if (hasAnyStaleToken(argVal, env)) {
                diagnostics.add(Diagnostic.error(
                    "YAME-PROTO-004",
                    "Cannot pass consumed protocol token to generic parameter '" + st.name() + "'",
                    span
                ));
                return;
            }
            typeParamArgVals.put(st.name(), consumeAndRefreshProtoValue(argVal, env));
        } else if (resolved instanceof TupleTypeExpr tt && argVal.isTuple()) {
            List<TypeExpr> pElems = tt.elements();
            List<ValueTree<TokenResult>> aElems = argVal.asTupleElements();
            for (int i = 0; i < Math.min(pElems.size(), aElems.size()); i++) {
                bindTypeParamArgs(pElems.get(i), aElems.get(i), fnTypeParams, typeParamArgVals, env, span);
            }
        }
    }

    private ValueTree<TokenResult> checkFunctionTypeCall(
        FunctionTypeExpr fnType,
        List<ValueTree<TokenResult>> argVals,
        ProtoEnv env,
        SourceSpan span
    ) {
        for (int i = 0; i < Math.min(argVals.size(), fnType.paramTypes().size()); i++) {
            ValueTree<TokenResult> av = argVals.get(i);
            if (av != null && typeContainsProtocol(fnType.paramTypes().get(i), new LinkedHashSet<>())) {
                if (hasAnyStaleToken(av, env)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-PROTO-004",
                        "Cannot pass consumed protocol token to function value",
                        span
                    ));
                } else {
                    consumeProtoValue(av, env);
                }
            }
        }
        return instantiateProtoValueFromType(fnType.returnType(), env, new LinkedHashSet<>());
    }

    private TokenResult applyTransition(
        ProtocolAutomaton aut,
        String protoName,
        TokenResult tok,
        String action,
        SourceSpan span
    ) {
        if (!tok.protoName.equals(protoName)) {
            diagnostics.add(Diagnostic.error(
                "YAME-PROTO-004",
                "Protocol mismatch: expected token of '" + protoName + "', got '" + tok.protoName + "'",
                span
            ));
            return null;
        }
        ProtocolAutomaton.Transition matched = findTransition(protoName, tok.state, action);
        if (matched != null) {
            return new TokenResult(protoName, matched.to(), tok.instanceId, tok.generation);
        }
        diagnostics.add(Diagnostic.error(
            "YAME-PROTO-004",
            "Invalid protocol transition '" + action + "' on '" + protoName + "' from state '" + tok.state + "'",
            span
        ));
        return null;
    }

    private void checkMustResolveOnExit(ProtoEnv env, Set<Integer> returnedInstanceIds, SourceSpan span, String exitKind) {
        Map<Integer, String> activeHeld = env.collectActiveHeldInstances();
        for (var entry : activeHeld.entrySet()) {
            int instanceId = entry.getKey();
            if (returnedInstanceIds.contains(instanceId) || env.outerExcludedOnReturn.contains(instanceId)) continue;
            InstanceState inst = env.instances.get(instanceId);
            if (inst == null || !mustResolveProtocols.contains(inst.protoName)) continue;
            ProtocolAutomaton aut = qualifiedAutomata.get(inst.protoName);
            if (aut != null && !aut.finalStates().contains(inst.state)) {
                diagnostics.add(Diagnostic.error(
                    "YAME-PROTO-002",
                    "@must_resolve protocol '" + inst.protoName + "' token '" + entry.getValue()
                        + "' in non-final state '" + inst.state + "' at " + exitKind,
                    span
                ));
            }
        }
    }

    private ValueTree<TokenResult> instantiateProtoValueFromType(TypeExpr type, ProtoEnv env, Set<String> visitingTypes) {
        return instantiateProtoValueFromTypeWithTypeParams(type, Map.of(), env, visitingTypes);
    }

    private ValueTree<TokenResult> instantiateProtoValueFromTypeWithTypeParams(
        TypeExpr type,
        Map<String, ValueTree<TokenResult>> typeParamArgVals,
        ProtoEnv env,
        Set<String> visitingTypes
    ) {
        TypeExpr resolved = typedProgram.resolveAlias(type);
        if (resolved == null) return null;
        return switch (resolved) {
            case CapabilityTypeExpr c -> instantiateProtoValueFromTypeWithTypeParams(
                c.inner(), typeParamArgVals, env, visitingTypes);
            case RefinedTypeExpr r -> instantiateProtoValueFromTypeWithTypeParams(
                r.baseType(), typeParamArgVals, env, visitingTypes);
            case RangeTypeExpr r -> instantiateProtoValueFromTypeWithTypeParams(
                r.baseType(), typeParamArgVals, env, visitingTypes);
            case SimpleTypeExpr s -> {
                if (typeParamArgVals.containsKey(s.name())) {
                    yield typeParamArgVals.get(s.name());
                }
                TopLevelDecl target = typedProgram.resolveTypeTarget(s);
                if (target instanceof ProtocolDecl tp) {
                    String protoKey = protocolKeyOf(tp);
                    ProtocolAutomaton aut = qualifiedAutomata.get(protoKey);
                    if (aut != null) {
                        String state = aut.initialState();
                        int id = nextInstanceId(env);
                        env.registerInstance(id, protoKey, state);
                        yield ValueTree.ofLeaf(new TokenResult(protoKey, state, id, 0));
                    }
                    yield null;
                }
                if (target == null) {
                    String protoKey = resolveProtocolKey(s.name());
                    if (protoKey != null) {
                        ProtocolAutomaton aut = qualifiedAutomata.get(protoKey);
                        if (aut != null) {
                            String state = aut.initialState();
                            int id = nextInstanceId(env);
                            env.registerInstance(id, protoKey, state);
                            yield ValueTree.ofLeaf(new TokenResult(protoKey, state, id, 0));
                        }
                    }
                }
                RecordDecl rec = target instanceof RecordDecl tr ? tr : (target == null ? recordDecls.get(s.name()) : null);
                if (rec != null && visitingTypes.add(s.name())) {
                    Map<String, ValueTree<TokenResult>> fields = new LinkedHashMap<>();
                    for (var p : rec.params()) {
                        ValueTree<TokenResult> fv = instantiateProtoValueFromTypeWithTypeParams(
                            p.type(), typeParamArgVals, env, visitingTypes);
                        if (fv != null) fields.put(p.name(), fv);
                    }
                    visitingTypes.remove(s.name());
                    yield ValueTree.ofFields(fields);
                }
                DataDecl data = target instanceof DataDecl td ? td : (target == null ? dataDecls.get(s.name()) : null);
                if (data != null && visitingTypes.add(s.name())) {
                    Map<String, ValueTree<TokenResult>> fields = new LinkedHashMap<>();
                    for (var f : data.fields()) {
                        ValueTree<TokenResult> fv = instantiateProtoValueFromTypeWithTypeParams(
                            f.type(), typeParamArgVals, env, visitingTypes);
                        if (fv != null) fields.put(f.name(), fv);
                    }
                    visitingTypes.remove(s.name());
                    yield ValueTree.ofFields(fields);
                }
                EnumDecl ed = target instanceof EnumDecl te ? te : (target == null ? typedProgram.enumDecls().get(s.name()) : null);
                if (ed != null && visitingTypes.add(s.name())) {
                    Map<String, ValueTree<TokenResult>> fields = new LinkedHashMap<>();
                    for (Variant v : ed.variants()) {
                        for (FieldDecl f : v.fields()) {
                            ValueTree<TokenResult> fv = instantiateProtoValueFromTypeWithTypeParams(
                                f.type(), typeParamArgVals, env, visitingTypes);
                            if (fv != null) fields.put(v.name() + "." + f.name(), fv);
                        }
                    }
                    visitingTypes.remove(s.name());
                    yield ValueTree.ofFields(fields);
                }
                yield null;
            }
            case GenericTypeExpr g -> {
                TopLevelDecl target = typedProgram.resolveTypeTarget(g);
                if (target instanceof ProtocolDecl tp) {
                    String protoKey = protocolKeyOf(tp);
                    ProtocolAutomaton aut = qualifiedAutomata.get(protoKey);
                    if (aut != null) {
                        String state = initialStateOf(g, aut);
                        int id = nextInstanceId(env);
                        env.registerInstance(id, protoKey, state);
                        yield ValueTree.ofLeaf(new TokenResult(protoKey, state, id, 0));
                    }
                    yield null;
                }
                if (target == null) {
                    String protoKey = resolveProtocolKey(g.name());
                    if (protoKey != null) {
                        ProtocolAutomaton aut = qualifiedAutomata.get(protoKey);
                        if (aut != null) {
                            String state = initialStateOf(g, aut);
                            int id = nextInstanceId(env);
                            env.registerInstance(id, protoKey, state);
                            yield ValueTree.ofLeaf(new TokenResult(protoKey, state, id, 0));
                        }
                    }
                }
                EnumDecl ed = target instanceof EnumDecl te ? te : (target == null ? typedProgram.enumDecls().get(g.name()) : null);
                if (ed != null && visitingTypes.add(g.name())) {
                    Map<String, TypeExpr> subst = new LinkedHashMap<>();
                    for (int i = 0; i < Math.min(ed.typeParams().size(), g.typeArgs().size()); i++) {
                        subst.put(ed.typeParams().get(i), g.typeArgs().get(i));
                    }
                    Map<String, ValueTree<TokenResult>> fields = new LinkedHashMap<>();
                    for (Variant v : ed.variants()) {
                        for (FieldDecl f : v.fields()) {
                            TypeExpr ft = TypeNormalizer.substituteTypeParams(f.type(), subst);
                            ValueTree<TokenResult> fv = instantiateProtoValueFromTypeWithTypeParams(
                                ft, typeParamArgVals, env, visitingTypes);
                            if (fv != null) fields.put(v.name() + "." + f.name(), fv);
                        }
                    }
                    visitingTypes.remove(g.name());
                    yield ValueTree.ofFields(fields);
                }
                if (target == null
                    && (g.name().equals("List") || g.name().equals("Set") || g.name().equals("Iterable"))
                    && !g.typeArgs().isEmpty()) {
                    ValueTree<TokenResult> elemVal = instantiateProtoValueFromTypeWithTypeParams(
                        g.typeArgs().get(0), typeParamArgVals, env, visitingTypes);
                    yield elemVal != null ? ValueTree.ofFields(Map.of("$list", elemVal)) : null;
                }
                if (target == null && g.name().equals("Task") && !g.typeArgs().isEmpty()) {
                    ValueTree<TokenResult> innerVal = instantiateProtoValueFromTypeWithTypeParams(
                        g.typeArgs().get(0), typeParamArgVals, env, visitingTypes);
                    yield innerVal != null ? ValueTree.ofFields(Map.of("$task", innerVal)) : null;
                }
                yield null;
            }
            case TupleTypeExpr tt -> {
                List<ValueTree<TokenResult>> elems = new ArrayList<>(tt.elements().size());
                for (TypeExpr elemType : tt.elements()) {
                    elems.add(instantiateProtoValueFromTypeWithTypeParams(elemType, typeParamArgVals, env, visitingTypes));
                }
                yield ValueTree.ofTuple(elems);
            }
            case UnitTypeExpr _, CaptureSetTypeExpr _, FunctionTypeExpr _ -> null;
        };
    }

    private boolean typeContainsProtocol(TypeExpr type, Set<String> visitingTypes) {
        TypeExpr resolved = typedProgram.resolveAlias(type);
        if (resolved == null) return false;
        return switch (resolved) {
            case CapabilityTypeExpr c -> typeContainsProtocol(c.inner(), visitingTypes);
            case RefinedTypeExpr r -> typeContainsProtocol(r.baseType(), visitingTypes);
            case RangeTypeExpr r -> typeContainsProtocol(r.baseType(), visitingTypes);
            case SimpleTypeExpr s -> {
                TopLevelDecl target = typedProgram.resolveTypeTarget(s);
                if (target instanceof ProtocolDecl tp) yield qualifiedAutomata.containsKey(protocolKeyOf(tp));
                if (target == null && resolveProtocolKey(s.name()) != null) yield true;
                RecordDecl rec = target instanceof RecordDecl tr ? tr : (target == null ? recordDecls.get(s.name()) : null);
                if (rec != null && visitingTypes.add(s.name())) {
                    boolean found = rec.params().stream()
                        .anyMatch(p -> typeContainsProtocol(p.type(), visitingTypes));
                    visitingTypes.remove(s.name());
                    yield found;
                }
                DataDecl data = target instanceof DataDecl td ? td : (target == null ? dataDecls.get(s.name()) : null);
                if (data != null && visitingTypes.add(s.name())) {
                    boolean found = data.fields().stream()
                        .anyMatch(f -> typeContainsProtocol(f.type(), visitingTypes));
                    visitingTypes.remove(s.name());
                    yield found;
                }
                EnumDecl ed = target instanceof EnumDecl te ? te : (target == null ? typedProgram.enumDecls().get(s.name()) : null);
                if (ed != null && visitingTypes.add(s.name())) {
                    boolean found = ed.variants().stream()
                        .anyMatch(v -> v.fields().stream().anyMatch(f -> typeContainsProtocol(f.type(), visitingTypes)));
                    visitingTypes.remove(s.name());
                    yield found;
                }
                yield false;
            }
            case GenericTypeExpr g -> {
                TopLevelDecl target = typedProgram.resolveTypeTarget(g);
                if (target instanceof ProtocolDecl tp) yield qualifiedAutomata.containsKey(protocolKeyOf(tp));
                if (target == null && resolveProtocolKey(g.name()) != null) yield true;
                EnumDecl ed = target instanceof EnumDecl te ? te : (target == null ? typedProgram.enumDecls().get(g.name()) : null);
                if (ed != null && visitingTypes.add(g.name())) {
                    Map<String, TypeExpr> subst = new LinkedHashMap<>();
                    for (int i = 0; i < Math.min(ed.typeParams().size(), g.typeArgs().size()); i++) {
                        subst.put(ed.typeParams().get(i), g.typeArgs().get(i));
                    }
                    boolean found = ed.variants().stream()
                        .anyMatch(v -> v.fields().stream().anyMatch(
                            f -> typeContainsProtocol(TypeNormalizer.substituteTypeParams(f.type(), subst), visitingTypes)));
                    visitingTypes.remove(g.name());
                    yield found;
                }
                if (g.name().equals("Option") || g.name().equals("Result") || g.name().equals("Pair")) {
                    yield g.typeArgs().stream().anyMatch(a -> typeContainsProtocol(a, visitingTypes));
                }
                yield false;
            }
            case TupleTypeExpr tt -> tt.elements().stream().anyMatch(e -> typeContainsProtocol(e, visitingTypes));
            case UnitTypeExpr _, CaptureSetTypeExpr _, FunctionTypeExpr _ -> false;
        };
    }

    private boolean hasAnyStaleToken(ValueTree<TokenResult> val, ProtoEnv env) {
        return val != null && val.anyLeaf(env::isStaleResult);
    }

    private void consumeProtoValue(ValueTree<TokenResult> val, ProtoEnv env) {
        if (val == null) return;
        Set<Integer> ids = new LinkedHashSet<>();
        collectInstanceIds(val, ids);
        for (Integer id : ids) {
            env.consumeAllAliases(id);
        }
    }

    private ValueTree<TokenResult> consumeAndRefreshProtoValue(ValueTree<TokenResult> val, ProtoEnv env) {
        if (val == null) return null;
        Set<Integer> ids = new LinkedHashSet<>();
        collectInstanceIds(val, ids);
        Map<Integer, Integer> newGens = new HashMap<>();
        for (Integer id : ids) {
            newGens.put(id, env.consumeAllAliases(id));
        }
        return withGenerations(val, newGens, env);
    }

    private ValueTree<TokenResult> withGenerations(ValueTree<TokenResult> val, Map<Integer, Integer> gens, ProtoEnv env) {
        return val != null ? val.mapLeaves(t -> new TokenResult(
            t.protoName,
            env.stateOfInstance(t.instanceId, t.state),
            t.instanceId,
            gens.getOrDefault(t.instanceId, t.generation)
        )) : null;
    }

    private String initialStateOf(TypeExpr type, ProtocolAutomaton aut) {
        TypeExpr resolved = typedProgram.normalizer().unwrapToCarrier(type);
        if (resolved instanceof GenericTypeExpr g && !g.typeArgs().isEmpty()
            && g.typeArgs().get(0) instanceof SimpleTypeExpr st && aut.states().contains(st.name())) {
            return st.name();
        }
        return aut.initialState();
    }

    private int nextInstanceId(ProtoEnv env) {
        return ++env.nextId;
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

    private record TokenResult(String protoName, String state, int instanceId, int generation) {}

    private static final class InstanceState {
        final String protoName;
        String state;
        final int instanceId;
        int generation;

        InstanceState(String protoName, String state, int instanceId, int generation) {
            this.protoName = protoName;
            this.state = state;
            this.instanceId = instanceId;
            this.generation = generation;
        }

        InstanceState copy() {
            return new InstanceState(protoName, state, instanceId, generation);
        }
    }

    private static final class TokenState {
        final String protoName;
        final int instanceId;
        final int generation;
        boolean consumed;

        TokenState(String protoName, int instanceId, int generation, boolean consumed) {
            this.protoName = protoName;
            this.instanceId = instanceId;
            this.generation = generation;
            this.consumed = consumed;
        }

        TokenState copy() {
            return new TokenState(protoName, instanceId, generation, consumed);
        }
    }

    private record ForkReturn(ValueTree<TokenResult> value, ProtoEnv env) {}

    private static final class ProtoEnv {
        final Map<Integer, InstanceState> instances = new LinkedHashMap<>();
        final Map<String, TokenState> tokens = new LinkedHashMap<>();
        final Map<String, ValueTree<TokenResult>> compositeTokens = new LinkedHashMap<>();
        final Map<String, TypeExpr> varTypes = new LinkedHashMap<>();
        Set<Integer> outerExcludedOnReturn = Set.of();
        List<ForkReturn> forkReturns = null;
        int nextId = 0;

        InstanceState registerInstance(int instanceId, String protoName, String state) {
            InstanceState inst = new InstanceState(protoName, state, instanceId, 0);
            instances.put(instanceId, inst);
            return inst;
        }

        void bind(String varName, String protoName, String state, int instanceId, int generation) {
            instances.computeIfAbsent(instanceId, id -> new InstanceState(protoName, state, id, generation));
            tokens.put(varName, new TokenState(protoName, instanceId, generation, false));
            compositeTokens.remove(varName);
        }

        void bindConsumed(String varName, String protoName, int instanceId, int generation) {
            tokens.put(varName, new TokenState(protoName, instanceId, generation, true));
            compositeTokens.remove(varName);
        }

        void bindComposite(String varName, ValueTree<TokenResult> composite) {
            tokens.remove(varName);
            if (composite != null && composite.containsAnyLeaf()) {
                compositeTokens.put(varName, composite);
            } else {
                compositeTokens.remove(varName);
            }
        }

        void unbind(String varName) {
            tokens.remove(varName);
            compositeTokens.remove(varName);
        }

        boolean isConsumed(TokenState st) {
            if (st == null || st.consumed) return true;
            InstanceState inst = instances.get(st.instanceId);
            return inst != null && inst.generation != st.generation;
        }

        boolean isStaleResult(TokenResult tok) {
            if (tok == null) return true;
            InstanceState inst = instances.get(tok.instanceId);
            return inst != null && inst.generation != tok.generation;
        }

        String stateOf(TokenState st) {
            if (st == null) return "";
            InstanceState inst = instances.get(st.instanceId);
            return inst != null ? inst.state : "";
        }

        String stateOfInstance(int instanceId, String fallback) {
            InstanceState inst = instances.get(instanceId);
            return inst != null ? inst.state : fallback;
        }

        int consumeAllAliases(int instanceId) {
            InstanceState inst = instances.get(instanceId);
            int newGen = inst != null ? ++inst.generation : 1;
            for (TokenState st : tokens.values()) {
                if (st.instanceId == instanceId) {
                    st.consumed = true;
                }
            }
            return newGen;
        }

        int transitionInstance(int instanceId, String nextState) {
            InstanceState inst = instances.get(instanceId);
            int newGen;
            if (inst != null) {
                inst.state = nextState;
                newGen = ++inst.generation;
            } else {
                newGen = 1;
            }
            for (TokenState st : tokens.values()) {
                if (st.instanceId == instanceId) {
                    st.consumed = true;
                }
            }
            return newGen;
        }

        boolean hasActiveHandle(int instanceId, String excludeVar) {
            for (var entry : tokens.entrySet()) {
                if (entry.getKey().equals(excludeVar)) continue;
                TokenState st = entry.getValue();
                if (st.instanceId == instanceId && !isConsumed(st)) {
                    return true;
                }
            }
            for (var entry : compositeTokens.entrySet()) {
                if (entry.getKey().equals(excludeVar)) continue;
                Set<Integer> ids = new HashSet<>();
                collectActiveInstanceIds(entry.getValue(), this, ids);
                if (ids.contains(instanceId)) {
                    return true;
                }
            }
            return false;
        }

        Map<Integer, String> collectActiveHeldInstances() {
            Map<Integer, String> held = new LinkedHashMap<>();
            for (var entry : tokens.entrySet()) {
                TokenState st = entry.getValue();
                if (!isConsumed(st)) {
                    held.putIfAbsent(st.instanceId, entry.getKey());
                }
            }
            for (var entry : compositeTokens.entrySet()) {
                Set<Integer> ids = new LinkedHashSet<>();
                collectActiveInstanceIds(entry.getValue(), this, ids);
                for (Integer id : ids) {
                    held.putIfAbsent(id, entry.getKey());
                }
            }
            return held;
        }

        Set<String> outerTokenKeys() {
            Set<String> keys = new LinkedHashSet<>(tokens.keySet());
            keys.addAll(compositeTokens.keySet());
            return keys;
        }

        ProtoEnv copy() {
            ProtoEnv c = new ProtoEnv();
            c.nextId = this.nextId;
            for (var e : instances.entrySet()) c.instances.put(e.getKey(), e.getValue().copy());
            for (var e : tokens.entrySet()) c.tokens.put(e.getKey(), e.getValue().copy());
            c.compositeTokens.putAll(this.compositeTokens);
            c.varTypes.putAll(this.varTypes);
            c.outerExcludedOnReturn = this.outerExcludedOnReturn;
            c.forkReturns = this.forkReturns;
            return c;
        }

        void mergeFrom(ProtoEnv a, ProtoEnv b, List<Diagnostic> diagnostics, SourceSpan span) {
            Set<Integer> reportedInstances = new HashSet<>();
            for (Integer id : new LinkedHashSet<>(instances.keySet())) {
                InstanceState ia = a.instances.get(id);
                InstanceState ib = b.instances.get(id);
                if (ia != null && ib != null) {
                    if (!ia.state.equals(ib.state)) {
                        reportedInstances.add(id);
                        diagnostics.add(Diagnostic.error(
                            "YAME-PROTO-004",
                            "Inconsistent protocol state across branches for '" + ia.protoName
                                + "' (instance #" + id + "): '" + ia.state + "' vs '" + ib.state + "'",
                            span
                        ));
                    }
                    int mergedGen = Math.max(ia.generation, ib.generation);
                    instances.put(id, new InstanceState(ia.protoName, ia.state, id, mergedGen));
                }
            }
            for (String key : outerTokenKeys()) {
                TokenState sa = a.tokens.get(key);
                TokenState sb = b.tokens.get(key);
                ValueTree<TokenResult> ca = a.compositeTokens.get(key);
                ValueTree<TokenResult> cb = b.compositeTokens.get(key);
                if (sa != null && sb != null) {
                    boolean consumedA = a.isConsumed(sa);
                    boolean consumedB = b.isConsumed(sb);
                    if (sa.instanceId != sb.instanceId) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-PROTO-004",
                            "Cannot merge distinct protocol instances (#" + sa.instanceId
                                + " vs #" + sb.instanceId + ") for '" + key + "'",
                            span
                        ));
                    } else if (consumedA != consumedB && !reportedInstances.contains(sa.instanceId)) {
                        reportedInstances.add(sa.instanceId);
                        diagnostics.add(Diagnostic.error(
                            "YAME-PROTO-004",
                            "Inconsistent protocol state across branches for '" + key + "': '"
                                + a.stateOf(sa) + "' vs '" + b.stateOf(sb) + "'",
                            span
                        ));
                    }
                    InstanceState mergedInst = instances.get(sa.instanceId);
                    int mergedGen = mergedInst != null ? mergedInst.generation : Math.max(sa.generation, sb.generation);
                    boolean mergedConsumed = consumedA || consumedB;
                    tokens.put(key, new TokenState(
                        sa.protoName,
                        sa.instanceId,
                        mergedConsumed ? sa.generation : mergedGen,
                        mergedConsumed
                    ));
                    compositeTokens.remove(key);
                } else if (ca != null && cb != null) {
                    ValueTree<TokenResult> mergedComp = mergeCompositeTree(
                        key, ca, cb, a, b, reportedInstances, diagnostics, span);
                    tokens.remove(key);
                    if (mergedComp != null && mergedComp.containsAnyLeaf()) {
                        compositeTokens.put(key, mergedComp);
                    } else {
                        compositeTokens.remove(key);
                    }
                } else if ((sa != null && cb != null) || (ca != null && sb != null)) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-PROTO-004",
                        "Cannot merge incompatible protocol values across branches for '" + key + "'",
                        span
                    ));
                    if (sa != null) {
                        tokens.put(key, sa.copy());
                        compositeTokens.remove(key);
                    } else {
                        tokens.remove(key);
                        compositeTokens.put(key, refreshCompositeForMerge(ca, a));
                    }
                } else if (sa != null) {
                    tokens.put(key, sa.copy());
                    compositeTokens.remove(key);
                } else if (sb != null) {
                    tokens.put(key, sb.copy());
                    compositeTokens.remove(key);
                } else if (ca != null) {
                    checkOneSidedCompositeLeaves(key, ca, a, b, reportedInstances, diagnostics, span);
                    tokens.remove(key);
                    compositeTokens.put(key, refreshCompositeForMerge(ca, a));
                } else if (cb != null) {
                    checkOneSidedCompositeLeaves(key, cb, b, a, reportedInstances, diagnostics, span);
                    tokens.remove(key);
                    compositeTokens.put(key, refreshCompositeForMerge(cb, b));
                } else {
                    unbind(key);
                }
            }
        }

        private ValueTree<TokenResult> mergeCompositeTree(
            String path,
            ValueTree<TokenResult> ca,
            ValueTree<TokenResult> cb,
            ProtoEnv a,
            ProtoEnv b,
            Set<Integer> reportedInstances,
            List<Diagnostic> diagnostics,
            SourceSpan span
        ) {
            if (ca == null && cb == null) return null;
            if (ca != null && cb == null) {
                checkOneSidedCompositeLeaves(path, ca, a, b, reportedInstances, diagnostics, span);
                return refreshCompositeForMerge(ca, a);
            }
            if (ca == null) {
                checkOneSidedCompositeLeaves(path, cb, b, a, reportedInstances, diagnostics, span);
                return refreshCompositeForMerge(cb, b);
            }
            if (ca.isLeaf() && cb.isLeaf()) {
                TokenResult ta = ca.asLeaf();
                TokenResult tb = cb.asLeaf();
                boolean consumedA = a.isStaleResult(ta);
                boolean consumedB = b.isStaleResult(tb);
                if (ta.instanceId != tb.instanceId) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-PROTO-004",
                        "Cannot merge distinct protocol instances (#" + ta.instanceId
                            + " vs #" + tb.instanceId + ") for '" + path + "'",
                        span
                    ));
                    return refreshCompositeForMerge(ca, a);
                }
                if (consumedA != consumedB && !reportedInstances.contains(ta.instanceId)) {
                    reportedInstances.add(ta.instanceId);
                    diagnostics.add(Diagnostic.error(
                        "YAME-PROTO-004",
                        "Inconsistent protocol state across branches for '" + path + "': '"
                            + a.stateOfInstance(ta.instanceId, ta.state) + "' vs '"
                            + b.stateOfInstance(tb.instanceId, tb.state) + "'",
                        span
                    ));
                }
                InstanceState mergedInst = instances.get(ta.instanceId);
                if (mergedInst == null) {
                    InstanceState ia = a.instances.get(ta.instanceId);
                    InstanceState ib = b.instances.get(ta.instanceId);
                    if (ia != null || ib != null) {
                        InstanceState base = ia != null ? ia : ib;
                        int g = Math.max(ia != null ? ia.generation : 0, ib != null ? ib.generation : 0);
                        mergedInst = new InstanceState(base.protoName, base.state, ta.instanceId, g);
                        instances.put(ta.instanceId, mergedInst);
                    }
                }
                int mergedGen = mergedInst != null ? mergedInst.generation : Math.max(ta.generation, tb.generation);
                String mergedState = mergedInst != null ? mergedInst.state : ta.state;
                boolean mergedConsumed = consumedA || consumedB;
                int leafGen;
                if (mergedConsumed) {
                    if (ta.generation != mergedGen) leafGen = ta.generation;
                    else if (tb.generation != mergedGen) leafGen = tb.generation;
                    else leafGen = mergedGen - 1;
                } else {
                    leafGen = mergedGen;
                }
                return ValueTree.ofLeaf(new TokenResult(ta.protoName, mergedState, ta.instanceId, leafGen));
            }
            if (ca.isTuple() && cb.isTuple()) {
                List<ValueTree<TokenResult>> aElems = ca.asTupleElements();
                List<ValueTree<TokenResult>> bElems = cb.asTupleElements();
                if (aElems.size() != bElems.size()) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-PROTO-004",
                        "Cannot merge incompatible protocol values across branches for '" + path + "'",
                        span
                    ));
                }
                int maxLen = Math.max(aElems.size(), bElems.size());
                List<ValueTree<TokenResult>> merged = new ArrayList<>(maxLen);
                for (int i = 0; i < maxLen; i++) {
                    ValueTree<TokenResult> ea = i < aElems.size() ? aElems.get(i) : null;
                    ValueTree<TokenResult> eb = i < bElems.size() ? bElems.get(i) : null;
                    merged.add(mergeCompositeTree(path + "." + i, ea, eb, a, b, reportedInstances, diagnostics, span));
                }
                return ValueTree.ofTuple(merged);
            }
            if (ca.isFields() && cb.isFields()) {
                Map<String, ValueTree<TokenResult>> aFields = ca.asFieldMap();
                Map<String, ValueTree<TokenResult>> bFields = cb.asFieldMap();
                Set<String> keys = new LinkedHashSet<>(aFields.keySet());
                keys.addAll(bFields.keySet());
                Map<String, ValueTree<TokenResult>> merged = new LinkedHashMap<>();
                for (String k : keys) {
                    merged.put(k, mergeCompositeTree(path + "." + k, aFields.get(k), bFields.get(k),
                        a, b, reportedInstances, diagnostics, span));
                }
                return ValueTree.ofFields(merged);
            }
            diagnostics.add(Diagnostic.error(
                "YAME-PROTO-004",
                "Cannot merge incompatible protocol values across branches for '" + path + "'",
                span
            ));
            return refreshCompositeForMerge(ca, a);
        }

        private void checkOneSidedCompositeLeaves(
            String path,
            ValueTree<TokenResult> present,
            ProtoEnv presentEnv,
            ProtoEnv missingEnv,
            Set<Integer> reportedInstances,
            List<Diagnostic> diagnostics,
            SourceSpan span
        ) {
            present.forEachLeaf(tok -> {
                boolean presentConsumed = presentEnv.isStaleResult(tok);
                InstanceState missingInst = missingEnv.instances.get(tok.instanceId);
                if (missingInst != null) {
                    boolean missingConsumed = missingInst.generation != tok.generation;
                    if (presentConsumed != missingConsumed && !reportedInstances.contains(tok.instanceId)) {
                        reportedInstances.add(tok.instanceId);
                        diagnostics.add(Diagnostic.error(
                            "YAME-PROTO-004",
                            "Inconsistent protocol state across branches for '" + path + "': '"
                                + presentEnv.stateOfInstance(tok.instanceId, tok.state) + "' vs '"
                                + missingInst.state + "'",
                            span
                        ));
                    }
                }
            });
        }

        private ValueTree<TokenResult> refreshCompositeForMerge(ValueTree<TokenResult> comp, ProtoEnv sourceEnv) {
            return comp != null ? comp.mapLeaves(tok -> {
                boolean wasConsumed = sourceEnv.isStaleResult(tok);
                InstanceState mergedInst = instances.get(tok.instanceId);
                if (mergedInst == null && sourceEnv.instances.containsKey(tok.instanceId)) {
                    mergedInst = sourceEnv.instances.get(tok.instanceId).copy();
                    instances.put(tok.instanceId, mergedInst);
                }
                int mergedGen = mergedInst != null ? mergedInst.generation : tok.generation;
                String mergedState = mergedInst != null ? mergedInst.state : tok.state;
                int leafGen = wasConsumed && tok.generation == mergedGen ? mergedGen - 1 : tok.generation;
                return new TokenResult(tok.protoName, mergedState, tok.instanceId, leafGen);
            }) : null;
        }
    }
}
