package ngj.typechecker.protocol;

import ngj.ast.*;
import ngj.diagnostic.*;

import java.util.*;

/**
 * Phase 3 Protocol Checker (PROTO-01):
 * - Structural & liveness validation via ProtocolAutomaton (NGJ-PROTO-001)
 * - Refinement trace-inclusion checking (NGJ-PROTO-003)
 * - Flow-sensitive instance-ID & state-token tracking (NGJ-PROTO-004)
 * - @must_resolve final-state completion on all exits including '?' early returns (NGJ-PROTO-002)
 */
public final class ProtocolChecker {
    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private final Map<String, ProtocolDecl> protocolDecls = new LinkedHashMap<>();
    private final Map<String, ProtocolAutomaton> automata = new LinkedHashMap<>();
    private final Set<String> mustResolveProtocols = new LinkedHashSet<>();
    private final Map<String, TypeAliasDecl> typeAliases = new HashMap<>();

    public List<Diagnostic> getDiagnostics() {
        return diagnostics;
    }

    public Map<String, ProtocolAutomaton> getAutomata() {
        return Collections.unmodifiableMap(automata);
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

    public void checkAll(List<CompilationUnit> units) {
        protocolDecls.clear();
        automata.clear();
        mustResolveProtocols.clear();
        typeAliases.clear();

        for (var unit : units) {
            for (var decl : unit.declarations()) {
                if (decl instanceof ProtocolDecl proto) {
                    protocolDecls.put(proto.name(), proto);
                    ProtocolAutomaton aut = toAutomaton(proto);
                    automata.put(proto.name(), aut);
                    for (var ann : proto.annotations()) {
                        if (ann.name().equals("must_resolve")) {
                            mustResolveProtocols.add(proto.name());
                        }
                    }
                    for (String err : aut.validate()) {
                        diagnostics.add(Diagnostic.error(
                            "NGJ-PROTO-001",
                            "Protocol '" + proto.name() + "' invalid: " + err,
                            proto.span()
                        ));
                    }
                } else if (decl instanceof TypeAliasDecl ta) {
                    typeAliases.put(ta.name(), ta);
                }
            }
        }

        // Check refines trace inclusion
        for (var proto : protocolDecls.values()) {
            if (proto.parentProtocol() != null) {
                ProtocolAutomaton sub = automata.get(proto.name());
                ProtocolAutomaton sup = automata.get(proto.parentProtocol());
                if (sup == null) {
                    diagnostics.add(Diagnostic.error(
                        "NGJ-PROTO-001",
                        "Protocol '" + proto.name() + "' refines unknown protocol '" + proto.parentProtocol() + "'",
                        proto.span()
                    ));
                } else {
                    ProtocolAutomaton projectedSub = projectSubOverSupAlphabet(sub, sup);
                    var ce = ProtocolAutomaton.checkRefines(projectedSub, sup);
                    if (ce.isPresent()) {
                        diagnostics.add(Diagnostic.error(
                            "NGJ-PROTO-003",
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
            for (var decl : unit.declarations()) {
                if (decl instanceof FnDecl fn) {
                    checkFn(fn);
                }
            }
        }
    }

    private void checkFn(FnDecl fn) {
        ProtoEnv env = new ProtoEnv();
        for (var param : fn.params()) {
            String protoName = protocolNameOf(param.type());
            if (protoName != null && automata.containsKey(protoName)) {
                String state = initialStateOf(param.type(), automata.get(protoName));
                int id = nextInstanceId(env);
                env.registerInstance(id, protoName, state);
                env.bind(param.name(), protoName, state, id, 0);
            }
        }
        if (fn.body() != null) {
            checkBlock(fn.body(), env);
            if (!blockAlwaysReturns(fn.body())) {
                checkMustResolveOnExit(env, Set.of(), fn.body().span(), "function exit");
            }
        }
    }

    private void checkBlock(BlockExpr block, ProtoEnv env) {
        checkBlockWithResult(block, env);
    }

    private ProtoValue checkBlockWithResult(BlockExpr block, ProtoEnv env) {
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
                ProtoValue val = checkExpr(assign.value(), env);
                Set<Integer> newIds = new LinkedHashSet<>();
                if (val != null) val.collectInstanceIds(newIds);
                checkOverwriteAbandon(env, assign.name(), newIds, assign.span());
                bindProtoValue(assign.name(), val, env);
            }
            case TupleDestructureStmt td -> {
                int count = td.names().size();
                Expr init = unwrapParens(td.initializer());
                ProtoValue[] extracted = new ProtoValue[count];
                if (init instanceof TupleExpr te) {
                    for (int i = 0; i < te.elements().size(); i++) {
                        ProtoValue elemVal = checkExpr(te.elements().get(i), env);
                        if (i < count) {
                            extracted[i] = elemVal;
                        } else if (elemVal != null) {
                            checkDiscardedValue(elemVal, env, td.span());
                        }
                    }
                } else {
                    ProtoValue initVal = checkExpr(td.initializer(), env);
                    if (initVal != null && initVal.isTuple()) {
                        List<ProtoValue> elems = initVal.tupleElements();
                        for (int i = 0; i < elems.size(); i++) {
                            if (i < count) {
                                extracted[i] = elems.get(i);
                            } else if (elems.get(i) != null) {
                                checkDiscardedValue(elems.get(i), env, td.span());
                            }
                        }
                    }
                }

                for (int i = 0; i < count; i++) {
                    String name = td.names().get(i);
                    ProtoValue elemVal = extracted[i];
                    if (elemVal != null) {
                        Set<Integer> newIds = new LinkedHashSet<>();
                        elemVal.collectInstanceIds(newIds);
                        checkOverwriteAbandon(env, name, newIds, td.span());
                        bindProtoValue(name, elemVal, env);
                    } else if (i < td.explicitTypes().size()) {
                        String protoName = protocolNameOf(td.explicitTypes().get(i));
                        if (protoName != null && automata.containsKey(protoName)) {
                            int id = nextInstanceId(env);
                            String state = initialStateOf(td.explicitTypes().get(i), automata.get(protoName));
                            checkOverwriteAbandon(env, name, Set.of(id), td.span());
                            env.registerInstance(id, protoName, state);
                            env.bind(name, protoName, state, id, 0);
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
                if (ret.value() != null) {
                    ProtoValue retVal = checkExpr(ret.value(), env);
                    if (retVal != null) {
                        retVal.collectInstanceIds(returnedIds);
                    }
                }
                checkMustResolveOnExit(env, returnedIds, ret.span(), "return");
            }
            case ExprStmt es -> {
                ProtoValue discarded = checkExpr(es.expr(), env);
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

    private void bindProtoValue(String name, ProtoValue val, ProtoEnv env) {
        if (val == null) {
            env.unbind(name);
            return;
        }
        if (val.isToken()) {
            TokenResult res = val.token();
            if (env.isStaleResult(res)) {
                env.bindConsumed(name, res.protoName, res.instanceId, res.generation);
            } else {
                env.bind(name, res.protoName, env.stateOfInstance(res.instanceId, res.state),
                    res.instanceId, res.generation);
            }
        } else if (val.isTuple()) {
            env.bindTuple(name, val.tupleElements());
        } else {
            env.unbind(name);
        }
    }

    private void bindInitializedVar(String name, TypeExpr explicitType, Expr initializer, SourceSpan span, ProtoEnv env) {
        ProtoValue res = checkExpr(initializer, env);
        if (res != null) {
            Set<Integer> newIds = new LinkedHashSet<>();
            res.collectInstanceIds(newIds);
            checkOverwriteAbandon(env, name, newIds, span);
            bindProtoValue(name, res, env);
        } else {
            String protoName = protocolNameOf(explicitType);
            if (protoName != null && automata.containsKey(protoName)) {
                int id = nextInstanceId(env);
                String state = initialStateOf(explicitType, automata.get(protoName));
                checkOverwriteAbandon(env, name, Set.of(id), span);
                env.registerInstance(id, protoName, state);
                env.bind(name, protoName, state, id, 0);
            } else {
                checkOverwriteAbandon(env, name, Set.of(), span);
                env.unbind(name);
            }
        }
    }

    private void checkOverwriteAbandon(ProtoEnv env, String varName, Set<Integer> newInstanceIds, SourceSpan span) {
        TokenState old = env.tokens.get(varName);
        if (old != null && !env.isConsumed(old) && !newInstanceIds.contains(old.instanceId)) {
            reportAbandonIfUnresolved(env, old.instanceId, varName, span);
        }
        List<ProtoValue> oldTuple = env.tupleTokens.get(varName);
        if (oldTuple != null) {
            Set<Integer> oldIds = new LinkedHashSet<>();
            for (ProtoValue elem : oldTuple) {
                if (elem != null) elem.collectActiveInstanceIds(env, oldIds);
            }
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
        ProtocolAutomaton aut = automata.get(inst.protoName);
        if (aut != null && !aut.finalStates().contains(inst.state)) {
            diagnostics.add(Diagnostic.error(
                "NGJ-PROTO-002",
                "@must_resolve protocol '" + inst.protoName + "' token '" + varName
                    + "' in non-final state '" + inst.state + "' abandoned by rebinding",
                span
            ));
        }
    }

    private void checkDiscardedValue(ProtoValue val, ProtoEnv env, SourceSpan span) {
        if (val == null) return;
        List<TokenResult> toks = new ArrayList<>();
        val.collectAllTokens(toks);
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
        ProtocolAutomaton aut = automata.get(tok.protoName);
        if (aut == null || aut.finalStates().contains(curState)) return;
        if (env.hasActiveHandle(tok.instanceId, null)) {
            return;
        }
        diagnostics.add(Diagnostic.error(
            "NGJ-PROTO-002",
            "@must_resolve protocol '" + tok.protoName + "' token (instance #" + tok.instanceId
                + ") in non-final state '" + curState + "' discarded without resolution",
            span
        ));
    }

    private Set<Integer> instanceIdsOf(ProtoValue val) {
        Set<Integer> ids = new LinkedHashSet<>();
        if (val != null) {
            val.collectInstanceIds(ids);
        }
        return ids;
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
            ProtocolAutomaton aut = automata.get(inst.protoName);
            if (aut != null && !aut.finalStates().contains(inst.state)) {
                diagnostics.add(Diagnostic.error(
                    "NGJ-PROTO-002",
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
                target.tokens.put(key, inner.tokens.get(key).copy());
            }
        }
        for (String key : new LinkedHashSet<>(target.tupleTokens.keySet())) {
            if (inner.tupleTokens.containsKey(key)) {
                target.tupleTokens.put(key, inner.tupleTokens.get(key));
            }
        }
        target.nextId = Math.max(target.nextId, inner.nextId);
    }

    private ProtoValue refreshProtoValue(ProtoValue val, ProtoEnv env, ProtoEnv sourceEnv) {
        if (val == null) return null;
        if (val.isToken()) {
            return ProtoValue.ofToken(refreshTokenResult(val.token(), env, sourceEnv));
        }
        if (val.isTuple()) {
            List<ProtoValue> refreshed = new ArrayList<>(val.tupleElements().size());
            for (ProtoValue elem : val.tupleElements()) {
                refreshed.add(refreshProtoValue(elem, env, sourceEnv));
            }
            return ProtoValue.ofTuple(refreshed);
        }
        return null;
    }

    private ProtoValue mergeProtoValues(
        ProtoValue a,
        ProtoValue b,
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
        if (a.isToken() && b.isToken()) {
            if (a.token().instanceId() != b.token().instanceId()) {
                diagnostics.add(Diagnostic.error(
                    "NGJ-PROTO-004",
                    "Cannot merge distinct protocol instances (#" + a.token().instanceId()
                        + " vs #" + b.token().instanceId() + ") of '" + a.token().protoName() + "'",
                    span
                ));
            }
            return refreshProtoValue(a, env, sourceA);
        }
        if (a.isTuple() && b.isTuple()) {
            int maxLen = Math.max(a.tupleElements().size(), b.tupleElements().size());
            List<ProtoValue> merged = new ArrayList<>(maxLen);
            for (int i = 0; i < maxLen; i++) {
                ProtoValue ea = i < a.tupleElements().size() ? a.tupleElements().get(i) : null;
                ProtoValue eb = i < b.tupleElements().size() ? b.tupleElements().get(i) : null;
                merged.add(mergeProtoValues(ea, eb, env, sourceA, sourceB, span));
            }
            return ProtoValue.ofTuple(merged);
        }
        diagnostics.add(Diagnostic.error(
            "NGJ-PROTO-004",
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

    private ProtoValue checkExpr(Expr expr, ProtoEnv env) {
        if (expr == null) return null;
        return switch (expr) {
            case IdentExpr id -> {
                TokenState st = env.tokens.get(id.name());
                if (st != null) {
                    if (env.isConsumed(st)) {
                        diagnostics.add(Diagnostic.error(
                            "NGJ-PROTO-004",
                            "Use of consumed protocol token '" + id.name() + "' (instance #" + st.instanceId + ")",
                            id.span()
                        ));
                        yield null;
                    }
                    yield ProtoValue.ofToken(new TokenResult(st.protoName, env.stateOf(st), st.instanceId, st.generation));
                }
                List<ProtoValue> tup = env.tupleTokens.get(id.name());
                yield tup != null ? ProtoValue.ofTuple(tup) : null;
            }
            case ConsumeExpr c -> {
                Expr target = unwrapParens(c.target());
                if (target instanceof IdentExpr id) {
                    TokenState st = env.tokens.get(id.name());
                    if (st != null) {
                        if (env.isConsumed(st)) {
                            diagnostics.add(Diagnostic.error(
                                "NGJ-PROTO-004",
                                "Protocol token '" + id.name() + "' already consumed",
                                c.span()
                            ));
                            yield null;
                        }
                        String curState = env.stateOf(st);
                        int newGen = env.consumeAllAliases(st.instanceId);
                        yield ProtoValue.ofToken(new TokenResult(st.protoName, curState, st.instanceId, newGen));
                    }
                }
                yield checkExpr(c.target(), env);
            }
            case CallExpr call -> checkCall(call, env);
            case PropagateExpr prop -> {
                ProtoValue r = checkExpr(prop.inner(), env);
                // '?' can early-return; all active @must_resolve tokens must already be resolved
                checkMustResolveOnExit(env, Set.of(), prop.span(), "'?' early return");
                yield r;
            }
            case IfExpr ifExpr -> {
                checkExpr(ifExpr.condition(), env);
                Set<String> outerKeys = new LinkedHashSet<>(env.tokens.keySet());
                Set<Integer> outerInstances = new LinkedHashSet<>(env.instances.keySet());
                boolean hasElse = ifExpr.elseBranch() != null;

                ProtoEnv thenEnv = env.copy();
                ProtoValue thenVal = checkBlockWithResult(ifExpr.thenBranch(), thenEnv);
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
                ProtoValue elseVal = null;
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
                checkExpr(matchExpr.scrutinee(), env);
                Set<String> outerKeys = new LinkedHashSet<>(env.tokens.keySet());
                Set<Integer> outerInstances = new LinkedHashSet<>(env.instances.keySet());
                ProtoEnv merged = null;
                ProtoValue mergedVal = null;
                ProtoEnv mergedValSource = null;
                int nextId = env.nextId;
                for (var arm : matchExpr.arms()) {
                    ProtoEnv armEnv = env.copy();
                    armEnv.nextId = nextId;
                    ProtoValue armVal;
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
                    nextId = Math.max(nextId, armEnv.nextId);
                    if (!armRet) {
                        if (merged == null) {
                            merged = env.copy();
                            copyOuterStatesFrom(merged, armEnv, outerKeys, outerInstances, armRetIds);
                            mergedVal = armVal;
                            mergedValSource = armEnv;
                        } else {
                            merged.mergeFrom(merged.copy(), armEnv, diagnostics, arm.span());
                            mergedVal = mergeProtoValues(mergedVal, armVal, merged, mergedValSource, armEnv, arm.span());
                            mergedValSource = merged;
                        }
                    }
                }
                env.nextId = nextId;
                if (merged != null) {
                    copyOuterStatesFrom(env, merged, outerKeys, outerInstances, instanceIdsOf(mergedVal));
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
                ProtoValue bodyVal = checkBlockWithResult(whileExpr.body(), bodyEnv);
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
                checkExpr(forExpr.iterable(), env);
                Set<Integer> outerInstances = new LinkedHashSet<>(env.instances.keySet());
                ProtoEnv bodyEnv = env.copy();
                ProtoValue bodyVal = checkBlockWithResult(forExpr.body(), bodyEnv);
                env.nextId = Math.max(env.nextId, bodyEnv.nextId);
                if (!blockAlwaysReturns(forExpr.body())) {
                    checkScopedLocalTokensOnExit(bodyEnv, outerInstances, Set.of(), forExpr.body().span(), "loop iteration exit");
                    if (bodyVal != null) {
                        checkDiscardedValue(bodyVal, bodyEnv, forExpr.body().span());
                    }
                    env.mergeFrom(env.copy(), bodyEnv, diagnostics, forExpr.span());
                }
                yield null;
            }
            case BlockExpr b -> {
                Set<String> outerKeys = new LinkedHashSet<>(env.tokens.keySet());
                Set<Integer> outerInstances = new LinkedHashSet<>(env.instances.keySet());
                ProtoEnv blockEnv = env.copy();
                ProtoValue val = checkBlockWithResult(b, blockEnv);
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
                Set<String> outerKeys = new LinkedHashSet<>(env.tokens.keySet());
                Set<Integer> outerInstances = new LinkedHashSet<>(env.instances.keySet());
                ProtoEnv scopeEnv = env.copy();
                ProtoValue val = checkBlockWithResult(s.body(), scopeEnv);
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
                Set<String> outerKeys = new LinkedHashSet<>(env.tokens.keySet());
                Set<Integer> outerInstances = new LinkedHashSet<>(env.instances.keySet());
                ProtoEnv forkEnv = env.copy();
                ProtoValue val = checkBlockWithResult(f.body(), forkEnv);
                if (!blockAlwaysReturns(f.body())) {
                    checkScopedLocalTokensOnExit(forkEnv, outerInstances, Set.of(), f.span(), "fork exit");
                    if (val != null) {
                        checkDiscardedValue(val, forkEnv, f.span());
                    }
                    copyOuterStatesFrom(env, forkEnv, outerKeys, outerInstances, Set.of());
                } else {
                    env.nextId = Math.max(env.nextId, forkEnv.nextId);
                }
                yield null;
            }
            case LambdaExpr l -> {
                ProtoEnv lambdaEnv = new ProtoEnv();
                lambdaEnv.nextId = env.nextId;
                for (var param : l.params()) {
                    String protoName = protocolNameOf(param.type());
                    if (protoName != null && automata.containsKey(protoName)) {
                        String state = initialStateOf(param.type(), automata.get(protoName));
                        int id = nextInstanceId(lambdaEnv);
                        lambdaEnv.registerInstance(id, protoName, state);
                        lambdaEnv.bind(param.name(), protoName, state, id, 0);
                    }
                }
                if (l.body() != null) {
                    ProtoValue val = checkBlockWithResult(l.body(), lambdaEnv);
                    if (!blockAlwaysReturns(l.body())) {
                        checkMustResolveOnExit(lambdaEnv, instanceIdsOf(val), l.body().span(), "lambda exit");
                    }
                }
                env.nextId = Math.max(env.nextId, lambdaEnv.nextId);
                yield null;
            }
            case ParenExpr p -> checkExpr(p.inner(), env);
            case BinaryExpr b -> {
                checkExpr(b.left(), env);
                checkExpr(b.right(), env);
                yield null;
            }
            case UnaryExpr u -> {
                checkExpr(u.operand(), env);
                yield null;
            }
            case FieldAccessExpr fa -> {
                checkExpr(fa.object(), env);
                yield null;
            }
            case TupleExpr t -> {
                List<ProtoValue> elems = new ArrayList<>(t.elements().size());
                for (var e : t.elements()) {
                    elems.add(checkExpr(e, env));
                }
                yield ProtoValue.ofTuple(elems);
            }
            case ConstructorExpr c -> {
                for (var f : c.fields()) checkExpr(f.value(), env);
                yield null;
            }
            case LiteralExpr _, HoleExpr _ -> null;
        };
    }

    private ProtoValue checkCall(CallExpr call, ProtoEnv env) {
        if (call.callee() instanceof FieldAccessExpr fa) {
            String method = fa.fieldName();
            if (fa.object() instanceof IdentExpr objId && automata.containsKey(objId.name())) {
                String objName = objId.name();
                ProtocolAutomaton aut = automata.get(objName);
                if (method.equals("start") || method.equals("init") || method.equals("open") || method.equals("new")) {
                    for (var arg : call.args()) checkExpr(arg, env);
                    int id = nextInstanceId(env);
                    env.registerInstance(id, objName, aut.initialState());
                    return ProtoValue.ofToken(new TokenResult(objName, aut.initialState(), id, 0));
                }
                // Transition with first arg as token
                if (!call.args().isEmpty()) {
                    Expr firstArg = call.args().get(0);
                    ProtoValue firstVal = checkExpr(firstArg, env);
                    TokenResult tok = firstVal != null ? firstVal.token() : null;
                    for (int i = 1; i < call.args().size(); i++) checkExpr(call.args().get(i), env);
                    if (tok != null) {
                        if (env.isStaleResult(tok)) {
                            diagnostics.add(Diagnostic.error(
                                "NGJ-PROTO-004",
                                "Transition '" + method + "' on consumed protocol token (instance #" + tok.instanceId + ")",
                                call.span()
                            ));
                            return null;
                        }
                        TokenResult currentTok = new TokenResult(
                            tok.protoName, env.stateOfInstance(tok.instanceId, tok.state), tok.instanceId, tok.generation);
                        TokenResult next = applyTransition(aut, objName, currentTok, method, call.span());
                        if (next != null) {
                            int newGen = env.transitionInstance(next.instanceId, next.state);
                            return ProtoValue.ofToken(new TokenResult(next.protoName, next.state, next.instanceId, newGen));
                        }
                    }
                    return null;
                }
            }
            // Instance method call: token.action(...) or (token).action(...)
            Expr unwrappedObj = unwrapParens(fa.object());
            if (unwrappedObj instanceof IdentExpr objId) {
                TokenState st = env.tokens.get(objId.name());
                if (st != null) {
                    if (env.isConsumed(st)) {
                        diagnostics.add(Diagnostic.error(
                            "NGJ-PROTO-004",
                            "Transition '" + method + "' on consumed protocol token '" + objId.name() + "'",
                            call.span()
                        ));
                        for (var arg : call.args()) checkExpr(arg, env);
                        return null;
                    }
                    ProtocolAutomaton aut = automata.get(st.protoName);
                    for (var arg : call.args()) checkExpr(arg, env);
                    if (env.isConsumed(st)) {
                        diagnostics.add(Diagnostic.error(
                            "NGJ-PROTO-004",
                            "Transition '" + method + "' on consumed protocol token '" + objId.name() + "'",
                            call.span()
                        ));
                        return null;
                    }
                    TokenResult next = applyTransition(aut, st.protoName,
                        new TokenResult(st.protoName, env.stateOf(st), st.instanceId, st.generation),
                        method, call.span());
                    if (next != null) {
                        int newGen = env.transitionInstance(next.instanceId, next.state);
                        return ProtoValue.ofToken(new TokenResult(next.protoName, next.state, next.instanceId, newGen));
                    }
                    return null;
                }
            }
            // Chained / expression receiver: e.g. PaymentFlow.start().charge() or (if (...) { a } else { a }).charge()
            ProtoValue recvVal = checkExpr(fa.object(), env);
            TokenResult recvTok = recvVal != null ? recvVal.token() : null;
            for (var arg : call.args()) checkExpr(arg, env);
            if (recvTok != null && automata.containsKey(recvTok.protoName)) {
                if (env.isStaleResult(recvTok)) {
                    diagnostics.add(Diagnostic.error(
                        "NGJ-PROTO-004",
                        "Transition '" + method + "' on consumed protocol token (instance #" + recvTok.instanceId + ")",
                        call.span()
                    ));
                    return null;
                }
                ProtocolAutomaton aut = automata.get(recvTok.protoName);
                TokenResult next = applyTransition(aut, recvTok.protoName,
                    new TokenResult(recvTok.protoName, env.stateOfInstance(recvTok.instanceId, recvTok.state),
                        recvTok.instanceId, recvTok.generation),
                    method, call.span());
                if (next != null) {
                    int newGen = env.transitionInstance(next.instanceId, next.state);
                    return ProtoValue.ofToken(new TokenResult(next.protoName, next.state, next.instanceId, newGen));
                }
                return null;
            }
            return null;
        }
        checkExpr(call.callee(), env);
        for (var arg : call.args()) checkExpr(arg, env);
        return null;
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
                "NGJ-PROTO-004",
                "Protocol mismatch: expected token of '" + protoName + "', got '" + tok.protoName + "'",
                span
            ));
            return null;
        }
        for (var t : aut.transitions()) {
            if (t.from().equals(tok.state) && t.action().equals(action)) {
                return new TokenResult(protoName, t.to(), tok.instanceId, tok.generation);
            }
        }
        diagnostics.add(Diagnostic.error(
            "NGJ-PROTO-004",
            "Invalid protocol transition '" + action + "' on '" + protoName + "' from state '" + tok.state + "'",
            span
        ));
        return null;
    }

    private void checkMustResolveOnExit(ProtoEnv env, Set<Integer> returnedInstanceIds, SourceSpan span, String exitKind) {
        Map<Integer, String> activeHeld = env.collectActiveHeldInstances();
        for (var entry : activeHeld.entrySet()) {
            int instanceId = entry.getKey();
            if (returnedInstanceIds.contains(instanceId)) continue;
            InstanceState inst = env.instances.get(instanceId);
            if (inst == null || !mustResolveProtocols.contains(inst.protoName)) continue;
            ProtocolAutomaton aut = automata.get(inst.protoName);
            if (aut != null && !aut.finalStates().contains(inst.state)) {
                diagnostics.add(Diagnostic.error(
                    "NGJ-PROTO-002",
                    "@must_resolve protocol '" + inst.protoName + "' token '" + entry.getValue()
                        + "' in non-final state '" + inst.state + "' at " + exitKind,
                    span
                ));
            }
        }
    }

    private TypeExpr resolveTypeAlias(TypeExpr type) {
        return resolveTypeAlias(type, new LinkedHashSet<>());
    }

    private TypeExpr resolveTypeAlias(TypeExpr type, Set<String> seen) {
        if (type == null) return null;
        if (type instanceof SimpleTypeExpr s && typeAliases.containsKey(s.name()) && seen.add(s.name())) {
            TypeExpr resolved = resolveTypeAlias(typeAliases.get(s.name()).targetType(), seen);
            seen.remove(s.name());
            return resolved;
        }
        if (type instanceof GenericTypeExpr g && typeAliases.containsKey(g.name()) && seen.add(g.name())) {
            TypeAliasDecl alias = typeAliases.get(g.name());
            Map<String, TypeExpr> subst = new HashMap<>();
            for (int i = 0; i < Math.min(alias.typeParams().size(), g.typeArgs().size()); i++) {
                subst.put(alias.typeParams().get(i), g.typeArgs().get(i));
            }
            TypeExpr substituted = substituteTypeParams(alias.targetType(), subst);
            TypeExpr resolved = resolveTypeAlias(substituted, seen);
            seen.remove(g.name());
            return resolved;
        }
        return type;
    }

    private TypeExpr substituteTypeParams(TypeExpr type, Map<String, TypeExpr> subst) {
        if (type == null || subst.isEmpty()) return type;
        return switch (type) {
            case SimpleTypeExpr s -> subst.getOrDefault(s.name(), s);
            case GenericTypeExpr g -> new GenericTypeExpr(
                g.name(),
                g.typeArgs().stream().map(a -> substituteTypeParams(a, subst)).toList(),
                g.span()
            );
            case CapabilityTypeExpr c -> new CapabilityTypeExpr(c.mode(), substituteTypeParams(c.inner(), subst), c.span());
            default -> type;
        };
    }

    private String protocolNameOf(TypeExpr type) {
        TypeExpr resolved = resolveTypeAlias(type);
        if (resolved == null) return null;
        return switch (resolved) {
            case SimpleTypeExpr s -> automata.containsKey(s.name()) ? s.name() : null;
            case GenericTypeExpr g -> automata.containsKey(g.name()) ? g.name() : null;
            case CapabilityTypeExpr c -> protocolNameOf(c.inner());
            default -> null;
        };
    }

    private String initialStateOf(TypeExpr type, ProtocolAutomaton aut) {
        TypeExpr resolved = resolveTypeAlias(type);
        if (resolved instanceof CapabilityTypeExpr c) {
            resolved = resolveTypeAlias(c.inner());
        }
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
            default -> false;
        };
    }

    private record TokenResult(String protoName, String state, int instanceId, int generation) {}

    private record ProtoValue(TokenResult token, List<ProtoValue> tupleElements) {
        static ProtoValue ofToken(TokenResult tok) {
            return tok != null ? new ProtoValue(tok, null) : null;
        }

        static ProtoValue ofTuple(List<ProtoValue> elems) {
            if (elems == null || !hasAnyToken(elems)) return null;
            return new ProtoValue(null, elems);
        }

        boolean isToken() {
            return token != null;
        }

        boolean isTuple() {
            return tupleElements != null;
        }

        static boolean hasAnyToken(List<ProtoValue> elems) {
            if (elems == null) return false;
            for (ProtoValue v : elems) {
                if (v == null) continue;
                if (v.token != null || hasAnyToken(v.tupleElements)) return true;
            }
            return false;
        }

        void collectInstanceIds(Set<Integer> out) {
            if (token != null) {
                out.add(token.instanceId);
            }
            if (tupleElements != null) {
                for (ProtoValue elem : tupleElements) {
                    if (elem != null) elem.collectInstanceIds(out);
                }
            }
        }

        void collectActiveInstanceIds(ProtoEnv env, Set<Integer> out) {
            if (token != null && !env.isStaleResult(token)) {
                out.add(token.instanceId);
            }
            if (tupleElements != null) {
                for (ProtoValue elem : tupleElements) {
                    if (elem != null) elem.collectActiveInstanceIds(env, out);
                }
            }
        }

        void collectAllTokens(List<TokenResult> out) {
            if (token != null) {
                out.add(token);
            }
            if (tupleElements != null) {
                for (ProtoValue elem : tupleElements) {
                    if (elem != null) elem.collectAllTokens(out);
                }
            }
        }
    }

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

    private static final class ProtoEnv {
        final Map<Integer, InstanceState> instances = new LinkedHashMap<>();
        final Map<String, TokenState> tokens = new LinkedHashMap<>();
        final Map<String, List<ProtoValue>> tupleTokens = new LinkedHashMap<>();
        int nextId = 0;

        InstanceState registerInstance(int instanceId, String protoName, String state) {
            InstanceState inst = new InstanceState(protoName, state, instanceId, 0);
            instances.put(instanceId, inst);
            return inst;
        }

        void bind(String varName, String protoName, String state, int instanceId, int generation) {
            instances.computeIfAbsent(instanceId, id -> new InstanceState(protoName, state, id, generation));
            tokens.put(varName, new TokenState(protoName, instanceId, generation, false));
            tupleTokens.remove(varName);
        }

        void bindConsumed(String varName, String protoName, int instanceId, int generation) {
            tokens.put(varName, new TokenState(protoName, instanceId, generation, true));
            tupleTokens.remove(varName);
        }

        void bindTuple(String varName, List<ProtoValue> elems) {
            tokens.remove(varName);
            if (elems != null && ProtoValue.hasAnyToken(elems)) {
                tupleTokens.put(varName, elems);
            } else {
                tupleTokens.remove(varName);
            }
        }

        void unbind(String varName) {
            tokens.remove(varName);
            tupleTokens.remove(varName);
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
            for (var entry : tupleTokens.entrySet()) {
                if (entry.getKey().equals(excludeVar)) continue;
                if (tupleHasActiveInstance(entry.getValue(), instanceId)) {
                    return true;
                }
            }
            return false;
        }

        private boolean tupleHasActiveInstance(List<ProtoValue> list, int instanceId) {
            if (list == null) return false;
            for (ProtoValue pv : list) {
                if (pv == null) continue;
                if (pv.token() != null && pv.token().instanceId == instanceId && !isStaleResult(pv.token())) {
                    return true;
                }
                if (pv.tupleElements() != null && tupleHasActiveInstance(pv.tupleElements(), instanceId)) {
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
            for (var entry : tupleTokens.entrySet()) {
                collectActiveTupleInstances(entry.getKey(), entry.getValue(), held);
            }
            return held;
        }

        private void collectActiveTupleInstances(String varName, List<ProtoValue> list, Map<Integer, String> out) {
            if (list == null) return;
            for (ProtoValue pv : list) {
                if (pv == null) continue;
                if (pv.token() != null && !isStaleResult(pv.token())) {
                    out.putIfAbsent(pv.token().instanceId, varName);
                }
                if (pv.tupleElements() != null) {
                    collectActiveTupleInstances(varName, pv.tupleElements(), out);
                }
            }
        }

        ProtoEnv copy() {
            ProtoEnv c = new ProtoEnv();
            c.nextId = this.nextId;
            for (var e : instances.entrySet()) c.instances.put(e.getKey(), e.getValue().copy());
            for (var e : tokens.entrySet()) c.tokens.put(e.getKey(), e.getValue().copy());
            c.tupleTokens.putAll(this.tupleTokens);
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
                            "NGJ-PROTO-004",
                            "Inconsistent protocol state across branches for '" + ia.protoName
                                + "' (instance #" + id + "): '" + ia.state + "' vs '" + ib.state + "'",
                            span
                        ));
                    }
                    int mergedGen = Math.max(ia.generation, ib.generation);
                    instances.put(id, new InstanceState(ia.protoName, ia.state, id, mergedGen));
                }
            }
            for (var key : new LinkedHashSet<>(tokens.keySet())) {
                TokenState sa = a.tokens.get(key);
                TokenState sb = b.tokens.get(key);
                if (sa != null && sb != null) {
                    boolean ca = a.isConsumed(sa);
                    boolean cb = b.isConsumed(sb);
                    if (sa.instanceId != sb.instanceId) {
                        diagnostics.add(Diagnostic.error(
                            "NGJ-PROTO-004",
                            "Cannot merge distinct protocol instances (#" + sa.instanceId
                                + " vs #" + sb.instanceId + ") for '" + key + "'",
                            span
                        ));
                    } else if (ca != cb && !reportedInstances.contains(sa.instanceId)) {
                        diagnostics.add(Diagnostic.error(
                            "NGJ-PROTO-004",
                            "Inconsistent protocol state across branches for '" + key + "': '"
                                + a.stateOf(sa) + "' vs '" + b.stateOf(sb) + "'",
                            span
                        ));
                    }
                    InstanceState mergedInst = instances.get(sa.instanceId);
                    int mergedGen = mergedInst != null ? mergedInst.generation : Math.max(sa.generation, sb.generation);
                    boolean mergedConsumed = ca || cb;
                    tokens.put(key, new TokenState(
                        sa.protoName,
                        sa.instanceId,
                        mergedConsumed ? sa.generation : mergedGen,
                        mergedConsumed
                    ));
                }
            }
        }
    }
}
