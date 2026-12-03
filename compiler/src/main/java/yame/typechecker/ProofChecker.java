package yame.typechecker;

import yame.ast.*;
import yame.diagnostic.*;
import yame.verifier.*;

import java.util.*;

/**
 * Phase 4 Proof, Contract & Tier 2 SMT Checker (PROOF-01):
 * - Checks spec fn, spec predicate, requires, ensures, invariant, proof { ... }, lemma, assume(...)
 * - Handles ?proof_hole (YAME-PROOF-001 with Certainty.INCOMPLETE_PROOF; rejected in proof-required profile)
 * - Enforces spec/ghost isolation (YAME-PROOF-002)
 * - Runs Tier 2 SMT verification (--verify=smt) via PureJvmSmtSolver / ExternalZ3Solver (YAME-VERIFY-001)
 */
public final class ProofChecker {
    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private final Map<String, SpecFnDecl> specFns = new LinkedHashMap<>();
    private final Map<String, LemmaDecl> lemmas = new LinkedHashMap<>();
    private final Map<String, FnDecl> fnDecls = new LinkedHashMap<>();
    private final Map<String, TypeAliasDecl> typeAliases = new HashMap<>();
    private final Map<String, TopLevelDecl> typeDecls = new HashMap<>();
    private final Set<String> secretVars = new LinkedHashSet<>();
    private TypedProgram typedProgram = TypedProgram.empty();

    private final String profile;
    private final String verifyMode;
    private final String smtBackend;

    public ProofChecker() {
        this("standard", "tier1", "jvm");
    }

    public ProofChecker(String profile, String verifyMode, String smtBackend) {
        this.profile = profile != null ? profile : "standard";
        this.verifyMode = verifyMode != null ? verifyMode : "tier1";
        this.smtBackend = smtBackend != null ? smtBackend : "jvm";
    }

    public List<Diagnostic> getDiagnostics() {
        return diagnostics;
    }

    public void checkAll(List<CompilationUnit> units) {
        checkAll(units, TypedProgram.fromUnits(units));
    }

    public void checkAll(List<CompilationUnit> units, TypedProgram typedProgram) {
        this.typedProgram = typedProgram != null ? typedProgram : TypedProgram.fromUnits(units);
        specFns.clear();
        lemmas.clear();
        fnDecls.clear();
        typeAliases.clear();
        typeDecls.clear();
        secretVars.clear();

        for (var unit : units) {
            for (var decl : unit.declarations()) {
                switch (decl) {
                    case SpecFnDecl sf -> specFns.put(sf.name(), sf);
                    case LemmaDecl lm -> lemmas.put(lm.name(), lm);
                    case FnDecl fn -> fnDecls.put(fn.name(), fn);
                    case TypeAliasDecl ta -> typeAliases.put(ta.name(), ta);
                    case RecordDecl r -> typeDecls.put(r.name(), r);
                    case DataDecl d -> typeDecls.put(d.name(), d);
                    case EnumDecl e -> typeDecls.put(e.name(), e);
                    case ProtocolDecl _ -> {}
                }
            }
        }

        VcGenerator vcGen = new VcGenerator(specFns, typeAliases, fnDecls, typeDecls, this.typedProgram);

        for (var unit : units) {
            for (var decl : unit.declarations()) {
                switch (decl) {
                    case SpecFnDecl sf -> checkSpecFn(sf);
                    case LemmaDecl lm -> checkLemma(lm, vcGen);
                    case FnDecl fn -> checkFn(fn, vcGen);
                    case DataDecl _, EnumDecl _, RecordDecl _, TypeAliasDecl _, ProtocolDecl _ -> {}
                }
            }
        }
    }

    private void checkSpecFn(SpecFnDecl sf) {
        if (sf.body() != null) {
            checkBlockPurityAndHoles(sf.body(), true, Set.of());
        }
    }

    private void checkLemma(LemmaDecl lm, VcGenerator vcGen) {
        for (var c : lm.contracts()) {
            checkExprPurityAndHoles(c.condition(), true, Set.of());
        }
        if (lm.body() != null) {
            checkBlockPurityAndHoles(lm.body(), true, Set.of());
        }
        if ("smt".equals(verifyMode)) {
            verifyLemmaWithSmt(lm, vcGen);
        }
    }

    private void checkFn(FnDecl fn, VcGenerator vcGen) {
        for (var p : fn.params()) {
            if (SecretRedactor.isSecretVariableName(p.name()) || isSecretType(typedProgram.resolveAlias(p.type()))) {
                secretVars.add(p.name());
            }
            checkNoMathIntInType(p.type(), p.span() != null ? p.span() : fn.span());
        }
        checkNoMathIntInType(fn.returnType(), fn.span());
        for (var c : fn.contracts()) {
            checkExprPurityAndHoles(c.condition(), true, Set.of());
        }
        if (fn.body() != null) {
            CallSiteCtx ctx = CallSiteCtx.forFn(fn, vcGen);
            checkBlock(fn.body(), false, ctx);
            if ("smt".equals(verifyMode)) {
                verifyFnWithSmt(fn, vcGen);
            }
        }
    }

    private void checkNoMathIntInType(TypeExpr type, SourceSpan span) {
        TypeExpr resolved = typedProgram.resolveAlias(type);
        if (resolved == null) return;
        switch (resolved) {
            case SimpleTypeExpr s -> {
                if (s.name().equals("MathInt")) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-PROOF-002",
                        "Ghost type 'MathInt' cannot be used in executable code signatures or bindings",
                        s.span() != null ? s.span() : span
                    ));
                }
            }
            case GenericTypeExpr g -> {
                if (g.name().equals("MathInt")) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-PROOF-002",
                        "Ghost type 'MathInt' cannot be used in executable code signatures or bindings",
                        g.span() != null ? g.span() : span
                    ));
                }
                for (var arg : g.typeArgs()) {
                    checkNoMathIntInType(arg, span);
                }
            }
            case CapabilityTypeExpr c -> checkNoMathIntInType(c.inner(), span);
            case RefinedTypeExpr r -> checkNoMathIntInType(r.baseType(), span);
            case RangeTypeExpr r -> checkNoMathIntInType(r.baseType(), span);
            case FunctionTypeExpr f -> {
                for (var p : f.paramTypes()) checkNoMathIntInType(p, span);
                checkNoMathIntInType(f.returnType(), span);
            }
            case TupleTypeExpr t -> {
                for (var e : t.elements()) checkNoMathIntInType(e, span);
            }
            case UnitTypeExpr _, CaptureSetTypeExpr _ -> {}
        }
    }

    private record EvalResult(SmtExpr smt, boolean isLong, TypeExpr type, List<EvalResult> tupleElements) {
        static EvalResult of(SmtExpr smt, boolean isLong) {
            return new EvalResult(smt, isLong, null, null);
        }

        static EvalResult of(SmtExpr smt, boolean isLong, TypeExpr type) {
            return new EvalResult(smt, isLong, type, null);
        }

        static EvalResult unsupported(String reason) {
            return new EvalResult(new SmtExpr.UnsupportedExpr(reason), false, null, null);
        }

        static EvalResult unsupported(String reason, TypeExpr type) {
            return new EvalResult(new SmtExpr.UnsupportedExpr(reason), false, type, null);
        }
    }

    private EvalResult checkBlock(BlockExpr block, boolean inProofContext, CallSiteCtx ctx) {
        if (block == null) return EvalResult.unsupported("null_block");
        boolean returned = false;
        for (var stmt : block.statements()) {
            CallSiteCtx activeCtx = returned ? null : ctx;
            switch (stmt) {
                case ValStmt v -> {
                    boolean isSecret = SecretRedactor.isSecretVariableName(v.name()) || isSecretType(v.explicitType());
                    if (isSecret) {
                        secretVars.add(v.name());
                    }
                    if (!inProofContext) checkNoMathIntInType(v.explicitType(), v.span());
                    EvalResult init = checkAndEvalExpr(v.initializer(), inProofContext, activeCtx);
                    if (!inProofContext && activeCtx != null) {
                        activeCtx.bindLocal(v.name(), v.explicitType(), init);
                        if (isSecret || isSecretType(init.type())) {
                            secretVars.add(v.name());
                            String ssa = activeCtx.ssaEnv.get(v.name());
                            if (ssa != null) secretVars.add(ssa);
                        }
                    }
                }
                case LetStmt l -> {
                    boolean isSecret = SecretRedactor.isSecretVariableName(l.name()) || isSecretType(l.explicitType());
                    if (isSecret) {
                        secretVars.add(l.name());
                    }
                    if (!inProofContext) checkNoMathIntInType(l.explicitType(), l.span());
                    EvalResult init = checkAndEvalExpr(l.initializer(), inProofContext, activeCtx);
                    if (!inProofContext && activeCtx != null) {
                        activeCtx.bindLocal(l.name(), l.explicitType(), init);
                        if (isSecret || isSecretType(init.type())) {
                            secretVars.add(l.name());
                            String ssa = activeCtx.ssaEnv.get(l.name());
                            if (ssa != null) secretVars.add(ssa);
                        }
                    }
                }
                case VarStmt v -> {
                    boolean isSecret = SecretRedactor.isSecretVariableName(v.name()) || isSecretType(v.explicitType());
                    if (isSecret) {
                        secretVars.add(v.name());
                    }
                    if (!inProofContext) checkNoMathIntInType(v.explicitType(), v.span());
                    EvalResult init = checkAndEvalExpr(v.initializer(), inProofContext, activeCtx);
                    if (!inProofContext && activeCtx != null) {
                        activeCtx.bindVar(v.name(), v.explicitType(), init);
                        if (isSecret || isSecretType(init.type())) {
                            secretVars.add(v.name());
                            String ssa = activeCtx.ssaEnv.get(v.name());
                            if (ssa != null) secretVars.add(ssa);
                        }
                    }
                }
                case AssignStmt a -> {
                    EvalResult rhs = checkAndEvalExpr(a.value(), inProofContext, activeCtx);
                    if (!inProofContext && activeCtx != null) {
                        activeCtx.assignVar(a.name(), rhs);
                        if (secretVars.contains(a.name()) || isSecretType(rhs.type())) {
                            secretVars.add(a.name());
                            String ssa = activeCtx.ssaEnv.get(a.name());
                            if (ssa != null) secretVars.add(ssa);
                        }
                    }
                }
                case ReturnStmt r -> {
                    if (r.value() != null) checkAndEvalExpr(r.value(), inProofContext, activeCtx);
                    returned = true;
                }
                case ExprStmt es -> checkAndEvalExpr(es.expr(), inProofContext, activeCtx);
                case TupleDestructureStmt td -> {
                    if (!inProofContext) {
                        for (var t : td.explicitTypes()) checkNoMathIntInType(t, td.span());
                    }
                    EvalResult init = checkAndEvalExpr(td.initializer(), inProofContext, activeCtx);
                    if (!inProofContext && activeCtx != null) {
                        activeCtx.bindTupleDestructure(td, init);
                    }
                }
                case InvariantStmt inv -> {
                    checkExprPurityAndHoles(inv.condition(), true, Set.of());
                    if (!inProofContext && activeCtx != null) {
                        SmtExpr invExpr = activeCtx.vcGen.translateExpr(inv.condition(), activeCtx.sorts, activeCtx.ssaEnv, activeCtx.varTypes);
                        SmtExpr vc;
                        if (activeCtx.premises.isEmpty()) {
                            vc = invExpr;
                        } else {
                            SmtExpr conj = activeCtx.premises.size() == 1 ? activeCtx.premises.get(0) : new SmtExpr.And(activeCtx.premises);
                            vc = new SmtExpr.Implies(conj, invExpr);
                        }
                        if (runSmtAndReport(vc, "<invariant>", inv.span())) {
                            activeCtx.addAssumption(inv.condition());
                        }
                    }
                }
                case ProofStmt proof -> checkBlockPurityAndHoles(proof.body(), true, Set.of());
                case AssumeStmt assume -> {
                    checkExprPurityAndHoles(assume.condition(), true, Set.of());
                    if (!inProofContext && activeCtx != null) {
                        activeCtx.addAssumption(assume.condition());
                    }
                }
            }
        }
        if (block.tailExpr() != null) {
            EvalResult tail = checkAndEvalExpr(block.tailExpr(), inProofContext, returned ? null : ctx);
            return returned ? EvalResult.unsupported("block_returned") : tail;
        }
        return EvalResult.unsupported("unit_block");
    }

    private EvalResult checkAndEvalExpr(Expr expr, boolean inProofContext, CallSiteCtx ctx) {
        if (expr == null) return EvalResult.unsupported("null");
        return switch (expr) {
            case HoleExpr hole -> {
                if (hole.isProofHole()) {
                    emitProofHole(hole);
                }
                yield EvalResult.unsupported("Hole present: ?" + hole.name());
            }
            case LiteralExpr lit -> {
                if (inProofContext || ctx == null) {
                    yield EvalResult.unsupported("no_ctx");
                }
                yield switch (lit.kind()) {
                    case INT -> EvalResult.of(SmtExpr.intConst(((Number) lit.value()).longValue()), false, new SimpleTypeExpr("Int", lit.span()));
                    case LONG -> EvalResult.of(SmtExpr.intConst(((Number) lit.value()).longValue()), true, new SimpleTypeExpr("Long", lit.span()));
                    case FLOAT -> EvalResult.unsupported("Unsupported literal: " + lit.kind(), new SimpleTypeExpr("Float", lit.span()));
                    case DOUBLE -> EvalResult.unsupported("Unsupported literal: " + lit.kind(), new SimpleTypeExpr("Double", lit.span()));
                    case BOOL -> EvalResult.of(SmtExpr.boolConst((Boolean) lit.value()), false, new SimpleTypeExpr("Bool", lit.span()));
                    case STRING -> EvalResult.unsupported("Unsupported literal: " + lit.kind(), new SimpleTypeExpr("String", lit.span()));
                    case UNIT -> EvalResult.unsupported("Unsupported literal: " + lit.kind());
                };
            }
            case IdentExpr id -> {
                if (!inProofContext && id.name().equals("MathInt")) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-PROOF-002",
                        "Ghost type 'MathInt' cannot be referenced in executable runtime code",
                        id.span()
                    ));
                }
                if (inProofContext || ctx == null) {
                    yield EvalResult.unsupported("no_ctx");
                }
                String ssaName = ctx.ssaEnv.getOrDefault(id.name(), id.name());
                SmtExpr.Sort sort = ctx.sorts.getOrDefault(ssaName, ctx.sorts.getOrDefault(id.name(), SmtExpr.Sort.INT));
                TypeExpr varType = ctx.varTypes.get(ssaName);
                if (varType == null) {
                    varType = ctx.vcGen.resolveAliasType(typedProgram.typeOf(id));
                }
                if (ctx.vcGen.isUnsupportedSmtCarrier(varType)) {
                    yield EvalResult.unsupported("Unsupported variable type: " + id.name(), varType);
                }
                boolean isLong = ctx.longVars.contains(ssaName) || ctx.vcGen.isLong(varType);
                yield EvalResult.of(new SmtExpr.Var(ssaName, sort), isLong, varType);
            }
            case CallExpr call -> {
                Expr rawCallee = call.callee();
                while (rawCallee instanceof ParenExpr p) rawCallee = p.inner();
                boolean localIdentCallee = rawCallee instanceof IdentExpr id
                    && ctx != null && ctx.isLocalBinding(id.name());
                if (!inProofContext && rawCallee instanceof IdentExpr id && !localIdentCallee) {
                    if (specFns.containsKey(id.name()) || lemmas.containsKey(id.name())) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-PROOF-002",
                            "Ghost/spec declaration '" + id.name() + "' cannot be called from executable runtime code",
                            call.span()
                        ));
                    }
                }
                EvalResult calleeRes = checkAndEvalExpr(call.callee(), inProofContext, ctx);
                List<SmtExpr> evaluatedArgs = new ArrayList<>(call.args().size());
                for (var arg : call.args()) {
                    evaluatedArgs.add(checkAndEvalExpr(arg, inProofContext, ctx).smt());
                }
                if (!inProofContext && ctx != null && !localIdentCallee) {
                    String calleeLabel = rawCallee instanceof IdentExpr id ? id.name() : call.callee().toString();
                    verifyCalleePreconditions(call, calleeLabel, evaluatedArgs, ctx);
                }
                if (inProofContext || ctx == null) {
                    yield EvalResult.unsupported("no_ctx");
                }
                FnDecl resolvedFn = !localIdentCallee ? typedProgram.resolveCallTarget(call) : null;
                if (resolvedFn != null) {
                    TypeExpr retType = ctx.vcGen.resolveAliasType(resolvedFn.returnType());
                    String fnSym = typedProgram.qualifiedName(resolvedFn);
                    if (!resolvedFn.effects().isEmpty()) {
                        yield EvalResult.unsupported("impure_fn_call:" + fnSym, retType);
                    }
                    if (ctx.vcGen.isUnsupportedSmtCarrier(retType)) {
                        yield EvalResult.unsupported("unsupported_fn_return:" + fnSym, retType);
                    }
                    boolean isLong = ctx.vcGen.isLong(retType);
                    SmtExpr.Sort retSort = ctx.vcGen.sortOf(retType);
                    yield EvalResult.of(new SmtExpr.UfApp(fnSym, evaluatedArgs, retSort), isLong, retType);
                }
                TopLevelDecl ctorTarget = !localIdentCallee ? typedProgram.resolveCallConstructorTarget(call) : null;
                if (ctorTarget != null) {
                    TypeExpr recorded = typedProgram.typeOf(call);
                    TypeExpr ctorType = recorded != null ? recorded : new SimpleTypeExpr(
                        ctorTarget instanceof RecordDecl r ? r.name()
                            : ctorTarget instanceof DataDecl d ? d.name()
                            : ctorTarget instanceof EnumDecl e ? e.name() : call.callee().toString(),
                        call.span());
                    String sym = ctorTarget instanceof EnumDecl ? call.callee().toString()
                        : (ctorTarget instanceof RecordDecl r ? r.name() : ((DataDecl) ctorTarget).name());
                    yield EvalResult.of(new SmtExpr.UfApp(sym, evaluatedArgs, SmtExpr.Sort.INT), false, ctorType);
                }
                if (rawCallee instanceof IdentExpr id && !localIdentCallee) {
                    FnDecl decl = fnDecls.get(id.name());
                    if (decl != null) {
                        TypeExpr retType = ctx.vcGen.resolveAliasType(decl.returnType());
                        if (!decl.effects().isEmpty()) {
                            yield EvalResult.unsupported("impure_fn_call:" + id.name(), retType);
                        }
                        if (ctx.vcGen.isUnsupportedSmtCarrier(retType)) {
                            yield EvalResult.unsupported("unsupported_fn_return:" + id.name(), retType);
                        }
                        boolean isLong = ctx.vcGen.isLong(retType);
                        SmtExpr.Sort retSort = ctx.vcGen.sortOf(retType);
                        yield EvalResult.of(new SmtExpr.UfApp(id.name(), evaluatedArgs, retSort), isLong, retType);
                    }
                    if (typeDecls.containsKey(id.name())) {
                        TypeExpr ctorType = call.typeArgs().isEmpty()
                            ? new SimpleTypeExpr(id.name(), call.span())
                            : new GenericTypeExpr(id.name(), call.typeArgs(), call.span());
                        yield EvalResult.of(new SmtExpr.UfApp(id.name(), evaluatedArgs, SmtExpr.Sort.INT), false, ctorType);
                    }
                    if (VcGenerator.isKnownPureBuiltin(id.name())) {
                        yield EvalResult.of(
                            new SmtExpr.UfApp(id.name(), evaluatedArgs, VcGenerator.builtinReturnSort(id.name())),
                            false,
                            null
                        );
                    }
                    yield EvalResult.unsupported("unknown_call:" + id.name());
                }
                if (rawCallee instanceof FieldAccessExpr fa) {
                    TypeExpr resolvedFieldType = ctx.vcGen.resolveAliasType(calleeRes.type());
                    if (resolvedFieldType instanceof FunctionTypeExpr fnType) {
                        TypeExpr retType = ctx.vcGen.resolveAliasType(fnType.returnType());
                        if (!fnType.effects().isEmpty()) {
                            yield EvalResult.unsupported("impure_callback_call", retType);
                        }
                        if (ctx.vcGen.isUnsupportedSmtCarrier(retType)) {
                            yield EvalResult.unsupported("unsupported_callback_return", retType);
                        }
                        List<SmtExpr> allArgs = new ArrayList<>(evaluatedArgs.size() + 1);
                        allArgs.add(calleeRes.smt());
                        allArgs.addAll(evaluatedArgs);
                        SmtExpr.Sort retSort = ctx.vcGen.sortOf(retType);
                        yield EvalResult.of(
                            new SmtExpr.UfApp(VcGenerator.indirectCallSymbol(retSort, allArgs), allArgs, retSort),
                            ctx.vcGen.isLong(retType),
                            retType
                        );
                    }
                    if (fa.object() instanceof IdentExpr objId
                        && !ctx.isLocalBinding(objId.name())
                        && typeDecls.get(objId.name()) instanceof EnumDecl) {
                        yield EvalResult.of(
                            new SmtExpr.UfApp(objId.name() + "." + fa.fieldName(), evaluatedArgs, SmtExpr.Sort.INT),
                            false,
                            new SimpleTypeExpr(objId.name(), call.span())
                        );
                    }
                    TypeExpr recvType = ctx.vcGen.inferExprType(fa.object(), ctx.varTypes, ctx.ssaEnv);
                    if (recvType == null) {
                        recvType = ctx.vcGen.resolveAliasType(typedProgram.typeOf(fa.object()));
                    }
                    TypeExpr methodType = ctx.vcGen.resolveAliasType(typedProgram.typeOf(call));
                    if (methodType == null || (methodType instanceof SimpleTypeExpr s && s.name().equals("_"))) {
                        methodType = ctx.vcGen.inferMethodCallReturnType(fa, call, ctx.varTypes, ctx.ssaEnv);
                        if (methodType != null) {
                            methodType = ctx.vcGen.resolveAliasType(methodType);
                        }
                    }
                    if (ctx.vcGen.isUnsupportedSmtCarrier(recvType) || ctx.vcGen.isUnsupportedSmtCarrier(methodType)) {
                        yield EvalResult.unsupported("Unsupported method call in VC: " + fa.fieldName(), methodType);
                    }
                    boolean isLong = ctx.vcGen.isLong(methodType);
                    SmtExpr.Sort retSort = methodType != null ? ctx.vcGen.sortOf(methodType) : SmtExpr.Sort.INT;
                    SmtExpr objSmt = calleeRes.smt() instanceof SmtExpr.UfApp uf && !uf.args().isEmpty()
                        ? uf.args().get(0)
                        : calleeRes.smt();
                    List<SmtExpr> methodArgs = new ArrayList<>(evaluatedArgs.size() + 1);
                    methodArgs.add(objSmt);
                    methodArgs.addAll(evaluatedArgs);
                    yield EvalResult.of(
                        new SmtExpr.UfApp(VcGenerator.methodCallSymbol(fa.fieldName(), retSort, methodArgs), methodArgs, retSort),
                        isLong,
                        methodType
                    );
                }
                // Local callback binding or arbitrary expression callee
                TypeExpr resolvedCalleeType = ctx.vcGen.resolveAliasType(calleeRes.type());
                if (resolvedCalleeType instanceof FunctionTypeExpr fnType) {
                    TypeExpr retType = ctx.vcGen.resolveAliasType(fnType.returnType());
                    if (!fnType.effects().isEmpty()) {
                        yield EvalResult.unsupported("impure_callback_call", retType);
                    }
                    if (ctx.vcGen.isUnsupportedSmtCarrier(retType)) {
                        yield EvalResult.unsupported("unsupported_callback_return", retType);
                    }
                    List<SmtExpr> allArgs = new ArrayList<>(evaluatedArgs.size() + 1);
                    allArgs.add(calleeRes.smt());
                    allArgs.addAll(evaluatedArgs);
                    SmtExpr.Sort retSort = ctx.vcGen.sortOf(retType);
                    yield EvalResult.of(
                        new SmtExpr.UfApp(VcGenerator.indirectCallSymbol(retSort, allArgs), allArgs, retSort),
                        ctx.vcGen.isLong(retType),
                        retType
                    );
                }
                List<SmtExpr> allArgs = new ArrayList<>(evaluatedArgs.size() + 1);
                allArgs.add(calleeRes.smt());
                allArgs.addAll(evaluatedArgs);
                yield EvalResult.of(
                    new SmtExpr.UfApp(VcGenerator.indirectCallSymbol(SmtExpr.Sort.INT, allArgs), allArgs, SmtExpr.Sort.INT),
                    false,
                    null
                );
            }
            case BlockExpr b -> {
                if (!inProofContext && ctx != null) {
                    int origPremisesSize = ctx.premises.size();
                    CallSiteCtx inner = ctx.fork(null);
                    EvalResult blockRes = checkBlock(b, false, inner);
                    ctx.mergeBlockExit(inner, b, origPremisesSize);
                    yield blockRes;
                } else {
                    checkBlock(b, inProofContext, null);
                    yield EvalResult.unsupported("no_ctx");
                }
            }
            case IfExpr i -> {
                EvalResult condRes = checkAndEvalExpr(i.condition(), inProofContext, ctx);
                if (!inProofContext && ctx != null) {
                    SmtExpr cond = condRes.smt();
                    SmtExpr thenFact = !VcGenerator.containsUnsupported(cond) ? cond : null;
                    SmtExpr elseFact = thenFact != null ? new SmtExpr.Not(cond) : null;
                    CallSiteCtx thenCtx = ctx.fork(thenFact);
                    int thenBasePremises = thenCtx.premises.size();
                    EvalResult thenRes = checkBlock(i.thenBranch(), false, thenCtx);
                    EvalResult elseRes = EvalResult.unsupported("if_without_else");
                    CallSiteCtx elseCtx = null;
                    int elseBasePremises = 0;
                    if (i.elseBranch() != null) {
                        elseCtx = ctx.fork(elseFact);
                        elseBasePremises = elseCtx.premises.size();
                        if (i.elseBranch() instanceof BlockExpr eb) {
                            elseRes = checkBlock(eb, false, elseCtx);
                        } else {
                            elseRes = checkAndEvalExpr(i.elseBranch(), false, elseCtx);
                        }
                    }
                    Set<String> mutated = new LinkedHashSet<>();
                    collectAssignedVars(i.thenBranch(), mutated);
                    collectAssignedVars(i.elseBranch(), mutated);
                    ctx.havocVars(mutated);
                    TypeExpr resType = (thenRes.isLong() || ctx.vcGen.isLong(thenRes.type()))
                        ? thenRes.type()
                        : ((elseRes.isLong() || ctx.vcGen.isLong(elseRes.type()))
                            ? elseRes.type()
                            : (thenRes.type() != null ? thenRes.type() : elseRes.type()));
                    if (i.elseBranch() != null
                        && thenFact != null
                        && !VcGenerator.containsUnsupported(thenRes.smt())
                        && !VcGenerator.containsUnsupported(elseRes.smt())) {
                        addGuardedPremises(thenFact, thenCtx.premises, thenBasePremises, ctx.premises);
                        if (elseCtx != null) {
                            addGuardedPremises(elseFact, elseCtx.premises, elseBasePremises, ctx.premises);
                        }
                        yield EvalResult.of(
                            new SmtExpr.Ite(cond, thenRes.smt(), elseRes.smt()),
                            thenRes.isLong() || elseRes.isLong() || ctx.vcGen.isLong(resType),
                            resType
                        );
                    }
                    yield EvalResult.unsupported("if_expr", resType);
                } else {
                    checkBlock(i.thenBranch(), inProofContext, null);
                    if (i.elseBranch() != null) checkAndEvalExpr(i.elseBranch(), inProofContext, null);
                    yield EvalResult.unsupported("no_ctx");
                }
            }
            case MatchExpr m -> {
                checkAndEvalExpr(m.scrutinee(), inProofContext, ctx);
                Set<String> mutated = new LinkedHashSet<>();
                for (var arm : m.arms()) {
                    CallSiteCtx armCtx = (!inProofContext && ctx != null) ? ctx.fork(null) : null;
                    if (armCtx != null) {
                        bindPatternVars(arm.pattern(), armCtx);
                    }
                    checkAndEvalExpr(arm.body(), inProofContext, armCtx);
                    if (!inProofContext && ctx != null) {
                        collectAssignedVars(arm.body(), mutated);
                    }
                }
                if (!inProofContext && ctx != null) {
                    ctx.havocVars(mutated);
                }
                yield EvalResult.unsupported("match_expr");
            }
            case WhileExpr w -> {
                if (!inProofContext && ctx != null) {
                    Set<String> mutated = new LinkedHashSet<>();
                    collectAssignedVars(w.condition(), mutated);
                    collectAssignedVars(w.body(), mutated);
                    CallSiteCtx headerCtx = ctx.fork(null);
                    headerCtx.havocVars(mutated);
                    SmtExpr cond = checkAndEvalExpr(w.condition(), false, headerCtx).smt();
                    if (!VcGenerator.containsUnsupported(cond)) {
                        headerCtx.premises.add(cond);
                    }
                    checkBlock(w.body(), false, headerCtx);
                    ctx.havocVars(mutated);
                } else {
                    checkAndEvalExpr(w.condition(), inProofContext, null);
                    checkBlock(w.body(), inProofContext, null);
                }
                yield EvalResult.unsupported("while_expr");
            }
            case ForExpr f -> {
                checkAndEvalExpr(f.iterable(), inProofContext, ctx);
                if (!inProofContext && ctx != null) {
                    Set<String> mutated = new LinkedHashSet<>();
                    collectAssignedVars(f.body(), mutated);
                    CallSiteCtx bodyCtx = ctx.fork(null);
                    bodyCtx.havocVars(mutated);
                    bodyCtx.freshSsa(f.varName(), SmtExpr.Sort.INT);
                    checkBlock(f.body(), false, bodyCtx);
                    ctx.havocVars(mutated);
                } else {
                    checkBlock(f.body(), inProofContext, null);
                }
                yield EvalResult.unsupported("for_expr");
            }
            case ScopeExpr s -> {
                if (!inProofContext && ctx != null) {
                    int origPremisesSize = ctx.premises.size();
                    CallSiteCtx inner = ctx.fork(null);
                    EvalResult scopeRes = checkBlock(s.body(), false, inner);
                    ctx.mergeBlockExit(inner, s.body(), origPremisesSize);
                    yield scopeRes;
                } else {
                    checkBlock(s.body(), inProofContext, null);
                    yield EvalResult.unsupported("no_ctx");
                }
            }
            case ForkExpr f -> {
                if (!inProofContext && ctx != null) {
                    Set<String> mutated = new LinkedHashSet<>();
                    collectAssignedVars(f.body(), mutated);
                    CallSiteCtx forkCtx = ctx.fork(null);
                    forkCtx.havocVars(mutated);
                    checkBlock(f.body(), false, forkCtx);
                    ctx.havocVars(mutated);
                } else {
                    checkBlock(f.body(), inProofContext, null);
                }
                yield EvalResult.unsupported("fork_expr");
            }
            case BinaryExpr b -> {
                EvalResult left = checkAndEvalExpr(b.left(), inProofContext, ctx);
                if (!inProofContext && ctx != null
                    && (b.op() == BinaryExpr.BinaryOp.AND || b.op() == BinaryExpr.BinaryOp.OR)) {
                    SmtExpr guard = !VcGenerator.containsUnsupported(left.smt())
                        ? (b.op() == BinaryExpr.BinaryOp.AND ? left.smt() : new SmtExpr.Not(left.smt()))
                        : null;
                    CallSiteCtx rightCtx = ctx.fork(guard);
                    int rightBasePremises = rightCtx.premises.size();
                    EvalResult right = checkAndEvalExpr(b.right(), false, rightCtx);
                    Set<String> rightMutated = new LinkedHashSet<>();
                    collectAssignedVars(b.right(), rightMutated);
                    ctx.havocVars(rightMutated);
                    addGuardedPremises(guard, rightCtx.premises, rightBasePremises, ctx.premises);
                    SmtExpr combined = b.op() == BinaryExpr.BinaryOp.AND
                        ? SmtExpr.and(left.smt(), right.smt())
                        : SmtExpr.or(left.smt(), right.smt());
                    yield EvalResult.of(combined, false, new SimpleTypeExpr("Bool", b.span()));
                }
                EvalResult right = checkAndEvalExpr(b.right(), inProofContext, ctx);
                if (inProofContext || ctx == null) {
                    yield EvalResult.unsupported("no_ctx");
                }
                SmtExpr l = left.smt();
                SmtExpr r = right.smt();
                boolean arithLong = left.isLong() || right.isLong()
                    || ctx.vcGen.isLong(left.type()) || ctx.vcGen.isLong(right.type());
                TypeExpr arithType = arithLong
                    ? new SimpleTypeExpr("Long", b.span())
                    : (left.type() != null ? left.type() : right.type());
                TypeExpr boolType = new SimpleTypeExpr("Bool", b.span());
                if (ctx.vcGen.isUnsupportedSmtCarrier(left.type())
                    || ctx.vcGen.isUnsupportedSmtCarrier(right.type())
                    || ctx.vcGen.isUnsupportedSmtCarrier(typedProgram.typeOf(b.left()))
                    || ctx.vcGen.isUnsupportedSmtCarrier(typedProgram.typeOf(b.right()))) {
                    TypeExpr resType = switch (b.op()) {
                        case EQ, NE, LT, LE, GT, GE, AND, OR -> boolType;
                        case ADD, SUB, MUL, DIV, MOD -> arithType;
                    };
                    yield EvalResult.unsupported("Unsupported binary operand type: " + b.op(), resType);
                }
                yield switch (b.op()) {
                    case ADD -> EvalResult.of(new SmtExpr.Add(l, r), arithLong, arithType);
                    case SUB -> EvalResult.of(new SmtExpr.Sub(l, r), arithLong, arithType);
                    case MUL -> EvalResult.of(new SmtExpr.Mul(l, r), arithLong, arithType);
                    case DIV, MOD -> EvalResult.of(new SmtExpr.UfApp("op_" + b.op().name(), List.of(l, r), SmtExpr.Sort.INT), arithLong, arithType);
                    case EQ -> EvalResult.of(new SmtExpr.Eq(l, r), false, boolType);
                    case NE -> EvalResult.of(new SmtExpr.Not(new SmtExpr.Eq(l, r)), false, boolType);
                    case LT -> EvalResult.of(new SmtExpr.Lt(l, r), false, boolType);
                    case LE -> EvalResult.of(new SmtExpr.Le(l, r), false, boolType);
                    case GT -> EvalResult.of(new SmtExpr.Gt(l, r), false, boolType);
                    case GE -> EvalResult.of(new SmtExpr.Ge(l, r), false, boolType);
                    case AND -> EvalResult.of(SmtExpr.and(l, r), false, boolType);
                    case OR -> EvalResult.of(SmtExpr.or(l, r), false, boolType);
                };
            }
            case UnaryExpr u -> {
                EvalResult op = checkAndEvalExpr(u.operand(), inProofContext, ctx);
                if (inProofContext || ctx == null) {
                    yield EvalResult.unsupported("no_ctx");
                }
                yield switch (u.op()) {
                    case NEG -> {
                        if (ctx.vcGen.isUnsupportedSmtCarrier(op.type())
                            || ctx.vcGen.isUnsupportedSmtCarrier(typedProgram.typeOf(u.operand()))
                            || VcGenerator.containsUnsupported(op.smt())) {
                            yield EvalResult.unsupported("Unsupported unary operand type", op.type());
                        }
                        boolean isLong = op.isLong() || ctx.vcGen.isLong(op.type());
                        long minVal = isLong ? Long.MIN_VALUE : Integer.MIN_VALUE;
                        SmtExpr neg = new SmtExpr.Ite(
                            new SmtExpr.Eq(op.smt(), SmtExpr.intConst(minVal)),
                            SmtExpr.intConst(minVal),
                            new SmtExpr.Sub(SmtExpr.intConst(0), op.smt())
                        );
                        yield EvalResult.of(neg, isLong, op.type());
                    }
                    case NOT -> EvalResult.of(new SmtExpr.Not(op.smt()), false, new SimpleTypeExpr("Bool", u.span()));
                };
            }
            case ParenExpr p -> checkAndEvalExpr(p.inner(), inProofContext, ctx);
            case PropagateExpr p -> {
                checkAndEvalExpr(p.inner(), inProofContext, ctx);
                yield EvalResult.unsupported("propagate_expr");
            }
            case ConsumeExpr c -> checkAndEvalExpr(c.target(), inProofContext, ctx);
            case FieldAccessExpr fa -> {
                EvalResult obj = checkAndEvalExpr(fa.object(), inProofContext, ctx);
                if (inProofContext || ctx == null) {
                    yield EvalResult.unsupported("no_ctx");
                }
                TypeExpr recorded = ctx.vcGen.resolveAliasType(typedProgram.typeOf(fa));
                TypeExpr fieldType = (recorded != null && !(recorded instanceof SimpleTypeExpr s && s.name().equals("_")))
                    ? recorded
                    : ctx.vcGen.resolveFieldType(obj.type(), fa.fieldName());
                if (ctx.vcGen.isUnsupportedSmtCarrier(fieldType)
                    || ctx.vcGen.isUnsupportedSmtCarrier(obj.type())
                    || VcGenerator.containsUnsupported(obj.smt())) {
                    yield EvalResult.unsupported("Unsupported field access type in VC", fieldType);
                }
                boolean isLong = ctx.vcGen.isLong(fieldType);
                SmtExpr.Sort fieldSort = fieldType != null ? ctx.vcGen.sortOf(fieldType) : SmtExpr.Sort.INT;
                yield EvalResult.of(
                    new SmtExpr.UfApp("field_" + fa.fieldName(), List.of(obj.smt()), fieldSort),
                    isLong,
                    fieldType
                );
            }
            case TupleExpr t -> {
                List<EvalResult> elems = new ArrayList<>(t.elements().size());
                List<TypeExpr> elemTypes = new ArrayList<>(t.elements().size());
                for (var e : t.elements()) {
                    EvalResult er = checkAndEvalExpr(e, inProofContext, ctx);
                    elems.add(er);
                    elemTypes.add(er.type());
                }
                yield new EvalResult(
                    new SmtExpr.UnsupportedExpr("tuple_expr"),
                    false,
                    new TupleTypeExpr(elemTypes, t.span()),
                    elems
                );
            }
            case ConstructorExpr c -> {
                for (var field : c.fields()) checkAndEvalExpr(field.value(), inProofContext, ctx);
                String shortName = c.typePath().contains(".")
                    ? c.typePath().substring(c.typePath().lastIndexOf('.') + 1)
                    : c.typePath();
                yield EvalResult.unsupported("constructor_expr", new SimpleTypeExpr(shortName, c.span()));
            }
            case LambdaExpr l -> {
                CallSiteCtx lambdaCtx = (!inProofContext && ctx != null) ? ctx.fork(null) : null;
                if (lambdaCtx != null) {
                    for (var p : l.params()) {
                        TypeExpr resolvedType = lambdaCtx.vcGen.resolveAliasType(p.type());
                        SmtExpr.Sort pSort = lambdaCtx.vcGen.sortOf(resolvedType);
                        String lhs = lambdaCtx.freshSsa(p.name(), pSort);
                        if (resolvedType != null) {
                            lambdaCtx.varTypes.put(lhs, resolvedType);
                        }
                        if (lambdaCtx.vcGen.isLong(resolvedType)) {
                            lambdaCtx.longVars.add(lhs);
                            lambdaCtx.longVars.add(p.name());
                        }
                    }
                }
                checkBlock(l.body(), inProofContext, lambdaCtx);
                yield EvalResult.unsupported("lambda_expr");
            }
        };
    }

    private static void addGuardedPremises(
        SmtExpr guard,
        List<SmtExpr> branchPremises,
        int baseSize,
        List<SmtExpr> targetPremises
    ) {
        if (guard == null || VcGenerator.containsUnsupported(guard) || branchPremises.size() <= baseSize) {
            return;
        }
        List<SmtExpr> added = new ArrayList<>();
        for (int i = baseSize; i < branchPremises.size(); i++) {
            SmtExpr p = branchPremises.get(i);
            if (!VcGenerator.containsUnsupported(p)) {
                added.add(p);
            }
        }
        if (added.isEmpty()) {
            return;
        }
        SmtExpr conj = added.size() == 1 ? added.get(0) : new SmtExpr.And(added);
        targetPremises.add(new SmtExpr.Implies(guard, conj));
    }

    private static void bindPatternVars(Pattern pattern, CallSiteCtx ctx) {
        if (pattern == null) return;
        switch (pattern) {
            case BindingPattern bp -> ctx.freshSsa(bp.name(), SmtExpr.Sort.INT);
            case ConstructorPattern cp -> {
                for (var f : cp.fields()) {
                    if (f.pattern() != null) {
                        bindPatternVars(f.pattern(), ctx);
                    } else if (f.name() != null) {
                        ctx.freshSsa(f.name(), SmtExpr.Sort.INT);
                    }
                }
            }
            case WildcardPattern _, LiteralPattern _ -> {}
        }
    }

    private void verifyCalleePreconditions(CallExpr call, String calleeName, List<SmtExpr> evaluatedArgs, CallSiteCtx ctx) {
        FnDecl resolved = typedProgram.resolveCallTarget(call);
        FnDecl callee = resolved != null ? resolved : fnDecls.get(calleeName);
        if (callee == null || callee.params().size() != evaluatedArgs.size()) {
            return;
        }
        List<ContractClause> calleeRequires = callee.contracts().stream()
            .filter(c -> c.kind() == ContractClause.Kind.REQUIRES)
            .toList();
        if (calleeRequires.isEmpty()) {
            return;
        }

        int callId = ctx.nextCallId();
        Map<String, SmtExpr.Sort> callSorts = new LinkedHashMap<>(ctx.sorts);
        Map<String, TypeExpr> callVarTypes = new LinkedHashMap<>(ctx.varTypes);
        List<SmtExpr> callPremises = new ArrayList<>(ctx.premises);
        Map<String, String> calleeSsaEnv = new LinkedHashMap<>();

        for (int i = 0; i < callee.params().size(); i++) {
            Param p = callee.params().get(i);
            TypeExpr resolvedParamType = ctx.vcGen.resolveAliasType(p.type());
            SmtExpr.Sort pSort = ctx.vcGen.sortOf(resolvedParamType);
            String callParamName = "__callee$" + callId + "$" + p.name();
            callSorts.put(callParamName, pSort);
            if (resolvedParamType != null) {
                callVarTypes.put(callParamName, resolvedParamType);
            }
            calleeSsaEnv.put(p.name(), callParamName);

            SmtExpr argExpr = evaluatedArgs.get(i);
            if (argExpr != null && !VcGenerator.containsUnsupported(argExpr)) {
                callPremises.add(new SmtExpr.Eq(new SmtExpr.Var(callParamName, pSort), argExpr));
            }
        }

        for (var req : calleeRequires) {
            SmtExpr reqExpr = ctx.vcGen.translateExpr(req.condition(), callSorts, calleeSsaEnv, callVarTypes);
            SmtExpr vc;
            if (callPremises.isEmpty()) {
                vc = reqExpr;
            } else {
                SmtExpr conj = callPremises.size() == 1 ? callPremises.get(0) : new SmtExpr.And(callPremises);
                vc = new SmtExpr.Implies(conj, reqExpr);
            }
            runSmtAndReport(vc, callee.name(), call.span());
        }
    }

    private static void collectAssignedVars(Expr expr, Set<String> out) {
        collectAssignedVars(expr, out, Set.of());
    }

    private static void collectAssignedVars(Expr expr, Set<String> out, Set<String> shadowed) {
        if (expr == null) return;
        switch (expr) {
            case BlockExpr b -> {
                Set<String> innerShadowed = new LinkedHashSet<>(shadowed);
                for (var st : b.statements()) {
                    switch (st) {
                        case ValStmt v -> {
                            collectAssignedVars(v.initializer(), out, innerShadowed);
                            innerShadowed.add(v.name());
                        }
                        case LetStmt l -> {
                            collectAssignedVars(l.initializer(), out, innerShadowed);
                            innerShadowed.add(l.name());
                        }
                        case VarStmt v -> {
                            collectAssignedVars(v.initializer(), out, innerShadowed);
                            innerShadowed.add(v.name());
                        }
                        case TupleDestructureStmt td -> {
                            collectAssignedVars(td.initializer(), out, innerShadowed);
                            innerShadowed.addAll(td.names());
                        }
                        case AssignStmt a -> {
                            collectAssignedVars(a.value(), out, innerShadowed);
                            if (!innerShadowed.contains(a.name())) {
                                out.add(a.name());
                            }
                        }
                        case ReturnStmt r -> collectAssignedVars(r.value(), out, innerShadowed);
                        case ExprStmt es -> collectAssignedVars(es.expr(), out, innerShadowed);
                        case InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
                    }
                }
                collectAssignedVars(b.tailExpr(), out, innerShadowed);
            }
            case IfExpr i -> {
                collectAssignedVars(i.condition(), out, shadowed);
                collectAssignedVars(i.thenBranch(), out, shadowed);
                collectAssignedVars(i.elseBranch(), out, shadowed);
            }
            case WhileExpr w -> {
                collectAssignedVars(w.condition(), out, shadowed);
                collectAssignedVars(w.body(), out, shadowed);
            }
            case ForExpr f -> {
                collectAssignedVars(f.iterable(), out, shadowed);
                Set<String> inner = new LinkedHashSet<>(shadowed);
                inner.add(f.varName());
                collectAssignedVars(f.body(), out, inner);
            }
            case MatchExpr m -> {
                collectAssignedVars(m.scrutinee(), out, shadowed);
                for (var arm : m.arms()) collectAssignedVars(arm.body(), out, shadowed);
            }
            case ScopeExpr s -> collectAssignedVars(s.body(), out, shadowed);
            case ForkExpr f -> collectAssignedVars(f.body(), out, shadowed);
            case BinaryExpr b -> {
                collectAssignedVars(b.left(), out, shadowed);
                collectAssignedVars(b.right(), out, shadowed);
            }
            case UnaryExpr u -> collectAssignedVars(u.operand(), out, shadowed);
            case ParenExpr p -> collectAssignedVars(p.inner(), out, shadowed);
            case PropagateExpr p -> collectAssignedVars(p.inner(), out, shadowed);
            case ConsumeExpr c -> collectAssignedVars(c.target(), out, shadowed);
            case FieldAccessExpr fa -> collectAssignedVars(fa.object(), out, shadowed);
            case CallExpr c -> {
                collectAssignedVars(c.callee(), out, shadowed);
                for (var a : c.args()) collectAssignedVars(a, out, shadowed);
            }
            case TupleExpr t -> {
                for (var e : t.elements()) collectAssignedVars(e, out, shadowed);
            }
            case ConstructorExpr c -> {
                for (var f : c.fields()) collectAssignedVars(f.value(), out, shadowed);
            }
            case LiteralExpr _, IdentExpr _, HoleExpr _, LambdaExpr _ -> {}
        }
    }

    private static final class CallSiteCtx {
        final VcGenerator vcGen;
        final Map<String, SmtExpr.Sort> sorts;
        final Map<String, TypeExpr> varTypes;
        final Map<String, String> ssaEnv;
        final Map<String, Integer> ssaCounter;
        final Set<String> longVars;
        final List<SmtExpr> premises;
        final int[] callCounter;

        private CallSiteCtx(
            VcGenerator vcGen,
            Map<String, SmtExpr.Sort> sorts,
            Map<String, TypeExpr> varTypes,
            Map<String, String> ssaEnv,
            Map<String, Integer> ssaCounter,
            Set<String> longVars,
            List<SmtExpr> premises,
            int[] callCounter
        ) {
            this.vcGen = vcGen;
            this.sorts = sorts;
            this.varTypes = varTypes;
            this.ssaEnv = ssaEnv;
            this.ssaCounter = ssaCounter;
            this.longVars = longVars;
            this.premises = premises;
            this.callCounter = callCounter;
        }

        static CallSiteCtx forFn(FnDecl fn, VcGenerator vcGen) {
            Map<String, SmtExpr.Sort> sorts = vcGen.collectSorts(fn.params(), fn.returnType());
            Map<String, TypeExpr> varTypes = vcGen.collectVarTypes(fn.params());
            Set<String> longVars = vcGen.collectLongVarsFor(fn.params());
            List<SmtExpr> premises = new ArrayList<>();
            for (var c : fn.contracts()) {
                if (c.kind() == ContractClause.Kind.REQUIRES) {
                    SmtExpr req = vcGen.translateExpr(c.condition(), sorts, Map.of(), varTypes);
                    if (!VcGenerator.containsUnsupported(req)) {
                        premises.add(req);
                    }
                }
            }
            return new CallSiteCtx(
                vcGen,
                sorts,
                varTypes,
                new LinkedHashMap<>(),
                new LinkedHashMap<>(),
                longVars,
                premises,
                new int[]{0}
            );
        }

        CallSiteCtx fork(SmtExpr extraPremise) {
            List<SmtExpr> nextPremises = new ArrayList<>(premises);
            if (extraPremise != null && !VcGenerator.containsUnsupported(extraPremise)) {
                nextPremises.add(extraPremise);
            }
            return new CallSiteCtx(
                vcGen,
                new LinkedHashMap<>(sorts),
                new LinkedHashMap<>(varTypes),
                new LinkedHashMap<>(ssaEnv),
                ssaCounter,
                new LinkedHashSet<>(longVars),
                nextPremises,
                callCounter
            );
        }

        int nextCallId() {
            return ++callCounter[0];
        }

        boolean isLocalBinding(String name) {
            return VcGenerator.isLocalBinding(name, sorts, ssaEnv, varTypes);
        }

        String freshSsa(String name, SmtExpr.Sort sort) {
            int n = ssaCounter.merge(name, 1, Integer::sum);
            String ssaName = name + "$ssa" + n;
            sorts.put(ssaName, sort);
            ssaEnv.put(name, ssaName);
            return ssaName;
        }

        void bindLocal(String name, TypeExpr explicitType, EvalResult initializer) {
            SmtExpr init = initializer != null ? initializer.smt() : new SmtExpr.UnsupportedExpr("null");
            TypeExpr resolvedType = explicitType != null
                ? vcGen.resolveAliasType(explicitType)
                : (initializer != null ? initializer.type() : null);
            boolean longInit = vcGen.isLong(explicitType) || vcGen.isLong(resolvedType) || (initializer != null && initializer.isLong());
            SmtExpr.Sort sort = explicitType != null
                ? vcGen.sortOf(explicitType)
                : (resolvedType != null
                    ? vcGen.sortOf(resolvedType)
                    : (!VcGenerator.containsUnsupported(init) ? VcGenerator.inferSort(init) : SmtExpr.Sort.INT));
            String lhs = freshSsa(name, sort);
            if (resolvedType != null) {
                varTypes.put(lhs, resolvedType);
            }
            if (longInit) {
                longVars.add(lhs);
            }
            if (!VcGenerator.containsUnsupported(init)) {
                premises.add(new SmtExpr.Eq(new SmtExpr.Var(lhs, sort), init));
            }
        }

        void bindVar(String name, TypeExpr explicitType, EvalResult initializer) {
            SmtExpr init = initializer != null ? initializer.smt() : new SmtExpr.UnsupportedExpr("null");
            TypeExpr resolvedType = explicitType != null
                ? vcGen.resolveAliasType(explicitType)
                : (initializer != null ? initializer.type() : null);
            boolean longInit = vcGen.isLong(explicitType) || vcGen.isLong(resolvedType) || (initializer != null && initializer.isLong());
            SmtExpr.Sort sort = explicitType != null
                ? vcGen.sortOf(explicitType)
                : (resolvedType != null
                    ? vcGen.sortOf(resolvedType)
                    : (!VcGenerator.containsUnsupported(init) ? VcGenerator.inferSort(init) : SmtExpr.Sort.INT));
            String lhs = freshSsa(name, sort);
            if (resolvedType != null) {
                varTypes.put(lhs, resolvedType);
            }
            if (longInit) {
                longVars.add(lhs);
            }
            if (!VcGenerator.containsUnsupported(init)) {
                premises.add(new SmtExpr.Eq(new SmtExpr.Var(lhs, sort), init));
            }
        }

        void bindTupleDestructure(TupleDestructureStmt td, EvalResult initializer) {
            List<EvalResult> elems = initializer != null ? initializer.tupleElements() : null;
            TupleTypeExpr tupType = initializer != null && initializer.type() instanceof TupleTypeExpr tt ? tt : null;
            for (int i = 0; i < td.names().size(); i++) {
                String name = td.names().get(i);
                TypeExpr explicitType = i < td.explicitTypes().size() ? td.explicitTypes().get(i) : null;
                EvalResult elemRes = elems != null && i < elems.size() ? elems.get(i) : null;
                TypeExpr resolvedType = explicitType != null
                    ? vcGen.resolveAliasType(explicitType)
                    : (elemRes != null && elemRes.type() != null
                        ? elemRes.type()
                        : (tupType != null && i < tupType.elements().size() ? vcGen.resolveAliasType(tupType.elements().get(i)) : null));
                SmtExpr rhs = elemRes != null ? elemRes.smt() : null;
                SmtExpr.Sort sort = explicitType != null
                    ? vcGen.sortOf(explicitType)
                    : (resolvedType != null
                        ? vcGen.sortOf(resolvedType)
                        : (rhs != null && !VcGenerator.containsUnsupported(rhs) ? VcGenerator.inferSort(rhs) : SmtExpr.Sort.INT));
                String lhs = freshSsa(name, sort);
                if (resolvedType != null) {
                    varTypes.put(lhs, resolvedType);
                }
                if (vcGen.isLong(explicitType) || vcGen.isLong(resolvedType) || (elemRes != null && elemRes.isLong())) {
                    longVars.add(lhs);
                }
                if (rhs != null && !VcGenerator.containsUnsupported(rhs)) {
                    premises.add(new SmtExpr.Eq(new SmtExpr.Var(lhs, sort), rhs));
                }
            }
        }

        void assignVar(String name, EvalResult value) {
            SmtExpr rhs = value != null ? value.smt() : new SmtExpr.UnsupportedExpr("null");
            String prevName = ssaEnv.getOrDefault(name, name);
            TypeExpr rhsType = varTypes.getOrDefault(prevName, value != null ? value.type() : null);
            boolean longRhs = longVars.contains(prevName) || vcGen.isLong(rhsType) || (value != null && value.isLong());
            SmtExpr.Sort sort = sorts.getOrDefault(
                prevName,
                !VcGenerator.containsUnsupported(rhs) ? VcGenerator.inferSort(rhs) : SmtExpr.Sort.INT
            );
            String lhs = freshSsa(name, sort);
            if (rhsType != null) {
                varTypes.put(lhs, rhsType);
            }
            if (longRhs) {
                longVars.add(lhs);
            }
            if (!VcGenerator.containsUnsupported(rhs)) {
                premises.add(new SmtExpr.Eq(new SmtExpr.Var(lhs, sort), rhs));
            }
        }

        void addAssumption(Expr condExpr) {
            SmtExpr cond = vcGen.translateExpr(condExpr, sorts, ssaEnv, varTypes);
            if (!VcGenerator.containsUnsupported(cond)) {
                premises.add(cond);
            }
        }

        void havocVars(Set<String> vars) {
            for (String v : vars) {
                String prevName = ssaEnv.getOrDefault(v, v);
                SmtExpr.Sort sort = sorts.getOrDefault(prevName, SmtExpr.Sort.INT);
                TypeExpr prevType = varTypes.get(prevName);
                String lhs = freshSsa(v, sort);
                if (prevType != null) {
                    varTypes.put(lhs, prevType);
                }
                if (longVars.contains(prevName) || longVars.contains(v)) {
                    longVars.add(lhs);
                }
            }
        }

        void mergeBlockExit(CallSiteCtx inner, BlockExpr block, int origPremisesSize) {
            Set<String> blockDeclared = new LinkedHashSet<>();
            for (var st : block.statements()) {
                switch (st) {
                    case ValStmt v -> blockDeclared.add(v.name());
                    case LetStmt l -> blockDeclared.add(l.name());
                    case VarStmt v -> blockDeclared.add(v.name());
                    case TupleDestructureStmt td -> blockDeclared.addAll(td.names());
                    case AssignStmt _, ExprStmt _, ReturnStmt _, InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
                }
            }
            Set<String> assignedOuter = new LinkedHashSet<>();
            collectAssignedVars(block, assignedOuter);
            for (int i = origPremisesSize; i < inner.premises.size(); i++) {
                premises.add(inner.premises.get(i));
            }
            for (var entry : inner.ssaEnv.entrySet()) {
                String varName = entry.getKey();
                if (!blockDeclared.contains(varName) && (ssaEnv.containsKey(varName) || sorts.containsKey(varName))) {
                    String updatedSsa = entry.getValue();
                    ssaEnv.put(varName, updatedSsa);
                    SmtExpr.Sort updatedSort = inner.sorts.get(updatedSsa);
                    if (updatedSort != null) {
                        sorts.put(updatedSsa, updatedSort);
                    }
                    TypeExpr updatedType = inner.varTypes.get(updatedSsa);
                    if (updatedType != null) {
                        varTypes.put(updatedSsa, updatedType);
                    }
                    if (inner.longVars.contains(updatedSsa)) {
                        longVars.add(updatedSsa);
                    }
                }
            }
            Set<String> shadowedAssignedOuter = new LinkedHashSet<>();
            for (String varName : assignedOuter) {
                if (blockDeclared.contains(varName) && (ssaEnv.containsKey(varName) || sorts.containsKey(varName))) {
                    shadowedAssignedOuter.add(varName);
                }
            }
            if (!shadowedAssignedOuter.isEmpty()) {
                havocVars(shadowedAssignedOuter);
            }
        }
    }

    private void checkBlockPurityAndHoles(BlockExpr block, boolean inProofContext, Set<String> mutableVars) {
        if (block == null) return;
        for (var stmt : block.statements()) {
            switch (stmt) {
                case VarStmt v -> diagnostics.add(Diagnostic.error(
                    "YAME-PROOF-002",
                    "Proof/spec blocks cannot declare mutable 'var' '" + v.name() + "'",
                    v.span()
                ));
                case AssignStmt a -> diagnostics.add(Diagnostic.error(
                    "YAME-PROOF-002",
                    "Proof/spec blocks cannot mutate variables",
                    a.span()
                ));
                case ValStmt v -> checkExprPurityAndHoles(v.initializer(), inProofContext, mutableVars);
                case LetStmt l -> checkExprPurityAndHoles(l.initializer(), inProofContext, mutableVars);
                case TupleDestructureStmt td -> checkExprPurityAndHoles(td.initializer(), inProofContext, mutableVars);
                case ExprStmt es -> checkExprPurityAndHoles(es.expr(), inProofContext, mutableVars);
                case ReturnStmt r -> {
                    if (r.value() != null) checkExprPurityAndHoles(r.value(), inProofContext, mutableVars);
                }
                case InvariantStmt inv -> checkExprPurityAndHoles(inv.condition(), inProofContext, mutableVars);
                case AssumeStmt assume -> checkExprPurityAndHoles(assume.condition(), inProofContext, mutableVars);
                case ProofStmt p -> checkBlockPurityAndHoles(p.body(), true, mutableVars);
            }
        }
        if (block.tailExpr() != null) {
            checkExprPurityAndHoles(block.tailExpr(), inProofContext, mutableVars);
        }
    }

    private void checkExprPurityAndHoles(Expr expr, boolean inProofContext, Set<String> mutableVars) {
        if (expr == null) return;
        switch (expr) {
            case HoleExpr hole -> {
                if (hole.isProofHole() || inProofContext) {
                    emitProofHole(hole);
                }
            }
            case ScopeExpr _, ForkExpr _, ConsumeExpr _ -> diagnostics.add(Diagnostic.error(
                "YAME-PROOF-002",
                "Proof/spec expressions must be pure and cannot use scope/fork/consume",
                expr.span()
            ));
            case CallExpr call -> {
                FnDecl resolvedFn = typedProgram.resolveCallTarget(call);
                if (resolvedFn != null) {
                    if (!resolvedFn.effects().isEmpty()) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-PROOF-002",
                            "Proof/spec expression cannot call effectful function '" + resolvedFn.name() + "'",
                            call.span()
                        ));
                    }
                } else if (call.callee() instanceof IdentExpr id) {
                    var fn = fnDecls.get(id.name());
                    if (fn != null && !fn.effects().isEmpty()) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-PROOF-002",
                            "Proof/spec expression cannot call effectful function '" + id.name() + "'",
                            call.span()
                        ));
                    }
                } else {
                    checkExprPurityAndHoles(call.callee(), inProofContext, mutableVars);
                }
                for (var arg : call.args()) checkExprPurityAndHoles(arg, inProofContext, mutableVars);
            }
            case BinaryExpr b -> {
                checkExprPurityAndHoles(b.left(), inProofContext, mutableVars);
                checkExprPurityAndHoles(b.right(), inProofContext, mutableVars);
            }
            case UnaryExpr u -> checkExprPurityAndHoles(u.operand(), inProofContext, mutableVars);
            case ParenExpr p -> checkExprPurityAndHoles(p.inner(), inProofContext, mutableVars);
            case BlockExpr b -> checkBlockPurityAndHoles(b, inProofContext, mutableVars);
            case IfExpr i -> {
                checkExprPurityAndHoles(i.condition(), inProofContext, mutableVars);
                checkBlockPurityAndHoles(i.thenBranch(), inProofContext, mutableVars);
                if (i.elseBranch() != null) checkExprPurityAndHoles(i.elseBranch(), inProofContext, mutableVars);
            }
            case FieldAccessExpr fa -> checkExprPurityAndHoles(fa.object(), inProofContext, mutableVars);
            case ConstructorExpr c -> {
                for (var f : c.fields()) checkExprPurityAndHoles(f.value(), inProofContext, mutableVars);
            }
            case MatchExpr m -> {
                checkExprPurityAndHoles(m.scrutinee(), inProofContext, mutableVars);
                for (var arm : m.arms()) checkExprPurityAndHoles(arm.body(), inProofContext, mutableVars);
            }
            case PropagateExpr p -> checkExprPurityAndHoles(p.inner(), inProofContext, mutableVars);
            case ForExpr f -> {
                checkExprPurityAndHoles(f.iterable(), inProofContext, mutableVars);
                checkBlockPurityAndHoles(f.body(), inProofContext, mutableVars);
            }
            case WhileExpr w -> {
                checkExprPurityAndHoles(w.condition(), inProofContext, mutableVars);
                checkBlockPurityAndHoles(w.body(), inProofContext, mutableVars);
            }
            case LambdaExpr l -> checkBlockPurityAndHoles(l.body(), inProofContext, mutableVars);
            case TupleExpr t -> {
                for (var e : t.elements()) checkExprPurityAndHoles(e, inProofContext, mutableVars);
            }
            case LiteralExpr _, IdentExpr _ -> {}
        }
    }

    private void emitProofHole(HoleExpr hole) {
        diagnostics.add(Diagnostic.incompleteProof(
            "YAME-PROOF-001",
            "proof-required".equals(profile)
                ? "Unresolved proof hole ?" + hole.name() + " is rejected under --profile=proof-required"
                : "Unresolved proof hole: ?" + hole.name(),
            hole.span()
        ));
    }

    private void verifyFnWithSmt(FnDecl fn, VcGenerator vcGen) {
        Map<String, SmtExpr.Sort> sorts = vcGen.collectSorts(fn.params(), fn.returnType());
        Map<String, TypeExpr> varTypes = vcGen.collectVarTypes(fn.params());
        List<SmtExpr> requires = new ArrayList<>();
        List<ContractClause> ensuresList = new ArrayList<>();
        for (var c : fn.contracts()) {
            if (c.kind() == ContractClause.Kind.REQUIRES) {
                requires.add(vcGen.translateExpr(c.condition(), sorts, Map.of(), varTypes));
            } else {
                ensuresList.add(c);
            }
        }
        for (var ens : ensuresList) {
            SmtExpr ensExpr = vcGen.translateExpr(ens.condition(), sorts, Map.of(), varTypes);
            SmtExpr vc = vcGen.buildFnPostconditionVc(fn, requires, ensExpr);
            runSmtAndReport(vc, fn.name(), ens.span());
        }
    }

    private void verifyLemmaWithSmt(LemmaDecl lm, VcGenerator vcGen) {
        Map<String, SmtExpr.Sort> sorts = vcGen.collectSorts(lm.params(), null);
        Map<String, TypeExpr> varTypes = vcGen.collectVarTypes(lm.params());
        List<SmtExpr> requires = new ArrayList<>();
        List<ContractClause> ensuresList = new ArrayList<>();
        for (var c : lm.contracts()) {
            if (c.kind() == ContractClause.Kind.REQUIRES) {
                requires.add(vcGen.translateExpr(c.condition(), sorts, Map.of(), varTypes));
            } else {
                ensuresList.add(c);
            }
        }
        for (var ens : ensuresList) {
            SmtExpr ensExpr = vcGen.translateExpr(ens.condition(), sorts, Map.of(), varTypes);
            SmtExpr vc = vcGen.buildLemmaVc(lm, requires, ensExpr);
            runSmtAndReport(vc, lm.name(), ens.span());
        }
    }

    private boolean runSmtAndReport(SmtExpr vc, String symbolName, SourceSpan span) {
        SmtOutcome outcome = solve(vc);
        switch (outcome.status()) {
            case PROVED -> { return true; }
            case COUNTEREXAMPLE -> {
                Map<String, String> redacted = SecretRedactor.redactState(outcome.model(), secretVars);
                var diagnosis = new SolverDiagnosis("counterexample_found", span, redacted);
                diagnostics.add(Diagnostic.error(
                    "YAME-VERIFY-001",
                    "SMT verification failed for '" + symbolName + "': counterexample found (" + outcome.detail() + ")",
                    span
                ).withSolverDiagnosis(diagnosis));
            }
            case TIMEOUT -> diagnostics.add(Diagnostic.error(
                "YAME-VERIFY-001",
                "SMT verification timed out for '" + symbolName + "': " + outcome.detail(),
                span
            ).withSolverDiagnosis(new SolverDiagnosis("timeout", span, Map.of())));
            case UNPROVEN, UNSUPPORTED -> diagnostics.add(Diagnostic.error(
                "YAME-VERIFY-001",
                "SMT verification " + outcome.status().name().toLowerCase(Locale.ROOT)
                    + " for '" + symbolName + "': " + outcome.detail(),
                span
            ).withSolverDiagnosis(new SolverDiagnosis("axiomatization_gap", span, Map.of())));
        }
        return false;
    }

    private SmtOutcome solve(SmtExpr vc) {
        if ("z3".equals(smtBackend)) {
            return new ExternalZ3Solver().prove(vc);
        }
        SmtOutcome jvmOutcome = new PureJvmSmtSolver().prove(vc);
        if ("auto".equals(smtBackend)
            && (jvmOutcome.status() == SmtOutcome.Status.UNSUPPORTED
                || jvmOutcome.status() == SmtOutcome.Status.UNPROVEN
                || jvmOutcome.status() == SmtOutcome.Status.TIMEOUT)) {
            ExternalZ3Solver z3 = new ExternalZ3Solver();
            if (z3.isAvailable()) {
                return z3.prove(vc);
            }
        }
        return jvmOutcome;
    }

    private boolean isSecretType(TypeExpr t) {
        TypeExpr resolved = typedProgram.resolveAlias(t);
        if (resolved instanceof GenericTypeExpr g) return g.name().equals("Secret");
        if (resolved instanceof SimpleTypeExpr s) return s.name().equals("Secret");
        if (resolved instanceof CapabilityTypeExpr c) return isSecretType(c.inner());
        if (resolved instanceof RefinedTypeExpr r) return isSecretType(r.baseType());
        return false;
    }
}
