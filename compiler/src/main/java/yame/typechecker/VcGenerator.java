package yame.typechecker;

import yame.ast.*;
import yame.verifier.SmtExpr;
import yame.verifier.SmtExpr.Sort;

import java.math.BigInteger;
import java.util.*;

/**
 * Translates YAME contracts, invariants, lemmas, and pure expressions into
 * {@link SmtExpr} verification conditions for Tier 2 SMT solving.
 */
public final class VcGenerator {
    private final Map<String, SpecFnDecl> specFns;
    private final Map<String, TypeAliasDecl> typeAliases;
    private final Map<String, FnDecl> fnDecls;
    private final Map<String, TopLevelDecl> typeDecls;
    private final TypeNormalizer typeNormalizer;
    private final TypedProgram typedProgram;
    private int alphaCounter = 0;

    public VcGenerator(TypedProgram typedProgram) {
        TypedProgram tp = typedProgram != null ? typedProgram : TypedProgram.empty();
        this.specFns = tp.specFnDecls();
        this.typeAliases = tp.typeAliases();
        this.fnDecls = tp.fnDecls();
        Map<String, TopLevelDecl> decls = new LinkedHashMap<>();
        decls.putAll(tp.recordDecls());
        decls.putAll(tp.dataDecls());
        decls.putAll(tp.enumDecls());
        this.typeDecls = Collections.unmodifiableMap(decls);
        this.typeNormalizer = tp.normalizer();
        this.typedProgram = tp;
    }

    public VcGenerator(Map<String, SpecFnDecl> specFns) {
        this(specFns, Map.of(), Map.of(), Map.of());
    }

    public VcGenerator(Map<String, SpecFnDecl> specFns, Map<String, TypeAliasDecl> typeAliases) {
        this(specFns, typeAliases, Map.of(), Map.of());
    }

    public VcGenerator(
        Map<String, SpecFnDecl> specFns,
        Map<String, TypeAliasDecl> typeAliases,
        Map<String, FnDecl> fnDecls
    ) {
        this(specFns, typeAliases, fnDecls, Map.of());
    }

    public VcGenerator(
        Map<String, SpecFnDecl> specFns,
        Map<String, TypeAliasDecl> typeAliases,
        Map<String, FnDecl> fnDecls,
        Map<String, TopLevelDecl> typeDecls
    ) {
        this(specFns, typeAliases, fnDecls, typeDecls, null);
    }

    public VcGenerator(
        Map<String, SpecFnDecl> specFns,
        Map<String, TypeAliasDecl> typeAliases,
        Map<String, FnDecl> fnDecls,
        Map<String, TopLevelDecl> typeDecls,
        TypedProgram typedProgram
    ) {
        this.specFns = specFns != null ? specFns : Map.of();
        this.typeAliases = typeAliases != null ? typeAliases : Map.of();
        this.fnDecls = fnDecls != null ? fnDecls : Map.of();
        this.typeDecls = typeDecls != null ? typeDecls : Map.of();
        this.typedProgram = typedProgram;
        this.typeNormalizer = typedProgram != null
            ? typedProgram.normalizer()
            : TypeNormalizer.fromDecls(this.typeAliases, this.typeDecls);
    }

    private String freshAlphaName(String base) {
        return "__alpha$" + (++alphaCounter) + "$" + base;
    }

    public SmtExpr translateExpr(Expr expr, Map<String, Sort> varSorts) {
        return translateExpr(expr, varSorts, Map.of(), new LinkedHashSet<>(), false, Set.of(), Map.of(), false);
    }

    public SmtExpr translateExpr(
        Expr expr,
        Map<String, Sort> varSorts,
        Map<String, String> ssaEnv
    ) {
        return translateExpr(expr, varSorts, ssaEnv, new LinkedHashSet<>(), false, Set.of(), Map.of(), false);
    }

    public SmtExpr translateExpr(
        Expr expr,
        Map<String, Sort> varSorts,
        Map<String, String> ssaEnv,
        Map<String, TypeExpr> varTypes
    ) {
        return translateExpr(
            expr, varSorts, ssaEnv, new LinkedHashSet<>(), false, Set.of(),
            varTypes != null ? varTypes : Map.of(), false
        );
    }

    public SmtExpr translateExecutableExpr(
        Expr expr,
        Map<String, Sort> varSorts,
        Map<String, String> ssaEnv,
        Set<String> longVars
    ) {
        return translateExecutableExpr(expr, varSorts, ssaEnv, longVars, Map.of());
    }

    public SmtExpr translateExecutableExpr(
        Expr expr,
        Map<String, Sort> varSorts,
        Map<String, String> ssaEnv,
        Set<String> longVars,
        Map<String, TypeExpr> varTypes
    ) {
        return translateExpr(
            expr, varSorts, ssaEnv, new LinkedHashSet<>(), true,
            longVars != null ? longVars : Set.of(),
            varTypes != null ? varTypes : Map.of(),
            false
        );
    }

    private SmtExpr translateExpr(
        Expr expr,
        Map<String, Sort> varSorts,
        Map<String, String> ssaEnv,
        Set<String> inliningSpecFns,
        boolean executableIntOverflow,
        Set<String> longVars,
        Map<String, TypeExpr> varTypes,
        boolean allowBranchReturn
    ) {
        if (expr == null) {
            return new SmtExpr.UnsupportedExpr("null expression");
        }
        return switch (expr) {
            case LiteralExpr lit -> switch (lit.kind()) {
                case INT, LONG -> SmtExpr.intConst(((Number) lit.value()).longValue());
                case BOOL -> SmtExpr.boolConst((Boolean) lit.value());
                case FLOAT, DOUBLE, STRING, UNIT -> new SmtExpr.UnsupportedExpr("Unsupported literal: " + lit.kind());
            };
            case IdentExpr id -> {
                if (isUnsupportedSmtCarrier(inferExprType(id, varTypes, ssaEnv))) {
                    yield new SmtExpr.UnsupportedExpr("Unsupported variable type in VC: " + id.name());
                }
                String ssaName = ssaEnv.getOrDefault(id.name(), id.name());
                Sort sort = varSorts.getOrDefault(ssaName, varSorts.getOrDefault(id.name(), Sort.INT));
                yield new SmtExpr.Var(ssaName, sort);
            }
            case ParenExpr p -> translateExpr(p.inner(), varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, allowBranchReturn);
            case UnaryExpr u -> {
                if (u.op() == UnaryExpr.UnaryOp.NEG
                    && isUnsupportedSmtCarrier(inferExprType(u.operand(), varTypes, ssaEnv))) {
                    yield new SmtExpr.UnsupportedExpr("Unsupported unary operand type in VC");
                }
                SmtExpr op = translateExpr(u.operand(), varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, false);
                yield switch (u.op()) {
                    case NEG -> {
                        if (op instanceof SmtExpr.UnsupportedExpr) {
                            yield op;
                        }
                        if (executableIntOverflow) {
                            long minVal = isLongExpr(u.operand(), longVars, ssaEnv, varTypes) ? Long.MIN_VALUE : Integer.MIN_VALUE;
                            yield new SmtExpr.Ite(
                                new SmtExpr.Eq(op, SmtExpr.intConst(minVal)),
                                SmtExpr.intConst(minVal),
                                new SmtExpr.Sub(SmtExpr.intConst(0), op)
                            );
                        }
                        yield new SmtExpr.Sub(SmtExpr.intConst(0), op);
                    }
                    case NOT -> new SmtExpr.Not(op);
                };
            }
            case BinaryExpr b -> {
                if (isUnsupportedSmtCarrier(inferExprType(b.left(), varTypes, ssaEnv))
                    || isUnsupportedSmtCarrier(inferExprType(b.right(), varTypes, ssaEnv))) {
                    yield new SmtExpr.UnsupportedExpr("Unsupported binary operand type in VC: " + b.op());
                }
                SmtExpr l = translateExpr(b.left(), varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, false);
                SmtExpr r = translateExpr(b.right(), varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, false);
                yield switch (b.op()) {
                    case ADD -> new SmtExpr.Add(l, r);
                    case SUB -> new SmtExpr.Sub(l, r);
                    case MUL -> new SmtExpr.Mul(l, r);
                    case DIV, MOD -> new SmtExpr.UfApp("op_" + b.op().name(), List.of(l, r), Sort.INT);
                    case EQ -> new SmtExpr.Eq(l, r);
                    case NE -> new SmtExpr.Not(new SmtExpr.Eq(l, r));
                    case LT -> new SmtExpr.Lt(l, r);
                    case LE -> new SmtExpr.Le(l, r);
                    case GT -> new SmtExpr.Gt(l, r);
                    case GE -> new SmtExpr.Ge(l, r);
                    case AND -> SmtExpr.and(l, r);
                    case OR -> SmtExpr.or(l, r);
                };
            }
            case IfExpr ifExpr -> {
                if (ifExpr.elseBranch() == null) {
                    yield new SmtExpr.UnsupportedExpr("if without else in VC");
                }
                SmtExpr cond = translateExpr(ifExpr.condition(), varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, false);
                SmtExpr thenSmt = translateBranchExpr(ifExpr.thenBranch(), varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, allowBranchReturn);
                SmtExpr elseSmt = translateBranchExpr(ifExpr.elseBranch(), varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, allowBranchReturn);
                if (thenSmt instanceof SmtExpr.UnsupportedExpr || elseSmt instanceof SmtExpr.UnsupportedExpr) {
                    yield new SmtExpr.UnsupportedExpr("Non-expression if branch in VC");
                }
                yield new SmtExpr.Ite(cond, thenSmt, elseSmt);
            }
            case CallExpr call -> {
                if (isUnsupportedSmtCarrier(inferExprType(call, varTypes, ssaEnv))) {
                    yield new SmtExpr.UnsupportedExpr("Unsupported call return type in VC: " + call.callee());
                }
                Expr rawCallee = call.callee();
                while (rawCallee instanceof ParenExpr p) rawCallee = p.inner();
                if (rawCallee instanceof IdentExpr id
                    && !isLocalBinding(id.name(), varSorts, ssaEnv, varTypes)
                    && specFns.containsKey(id.name())) {
                    SpecFnDecl spec = specFns.get(id.name());
                    Sort retSort = sortOf(spec.returnType());
                    if (!inliningSpecFns.contains(id.name())
                        && spec.body() != null
                        && spec.params().size() == call.args().size()) {
                        Map<String, Expr> subst = new LinkedHashMap<>();
                        for (int i = 0; i < spec.params().size(); i++) {
                            subst.put(spec.params().get(i).name(), call.args().get(i));
                        }
                        inliningSpecFns.add(id.name());
                        try {
                            BlockExpr substitutedBody = substituteBlock(spec.body(), subst);
                            SmtExpr inlined = translateBranchExpr(substitutedBody, varSorts, ssaEnv, inliningSpecFns, false, longVars, varTypes, true);
                            if (!(inlined instanceof SmtExpr.UnsupportedExpr)) {
                                yield inlined;
                            }
                        } finally {
                            inliningSpecFns.remove(id.name());
                        }
                    }
                    List<SmtExpr> args = call.args().stream()
                        .map(a -> translateExpr(a, varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, false)).toList();
                    yield new SmtExpr.UfApp(id.name(), args, retSort);
                }
                List<SmtExpr> args = call.args().stream()
                    .map(a -> translateExpr(a, varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, false)).toList();
                FnDecl resolvedCallFn = typedProgram != null ? typedProgram.resolveCallTarget(call) : null;
                if (resolvedCallFn == null && typedProgram != null && !(rawCallee instanceof IdentExpr id && isLocalBinding(id.name(), varSorts, ssaEnv, varTypes))) {
                    String qPath = extractQualifiedPath(rawCallee);
                    if (qPath != null) {
                        resolvedCallFn = typedProgram.qualifiedFnDecls().get(qPath);
                    }
                }
                if (resolvedCallFn != null && !(rawCallee instanceof IdentExpr id && isLocalBinding(id.name(), varSorts, ssaEnv, varTypes))) {
                    String fnSym = typedProgram.qualifiedName(resolvedCallFn);
                    if (!resolvedCallFn.effects().isEmpty()) {
                        yield new SmtExpr.UnsupportedExpr("impure_fn_call:" + fnSym);
                    }
                    if (isUnsupportedSmtCarrier(resolvedCallFn.returnType())) {
                        yield new SmtExpr.UnsupportedExpr("Unsupported call return type in VC: " + fnSym);
                    }
                    yield new SmtExpr.UfApp(fnSym, args, sortOf(resolvedCallFn.returnType()));
                }
                TopLevelDecl ctorTarget = typedProgram != null ? typedProgram.resolveCallConstructorTarget(call) : null;
                if (ctorTarget != null && !(rawCallee instanceof IdentExpr id && isLocalBinding(id.name(), varSorts, ssaEnv, varTypes))) {
                    String sym = typedProgram.qualifiedName(ctorTarget);
                    yield new SmtExpr.UfApp(sym, args, Sort.INT);
                }
                if (rawCallee instanceof IdentExpr id && !isLocalBinding(id.name(), varSorts, ssaEnv, varTypes)) {
                    FnDecl decl = fnDecls.get(id.name());
                    if (decl != null) {
                        if (!decl.effects().isEmpty()) {
                            yield new SmtExpr.UnsupportedExpr("impure_fn_call:" + id.name());
                        }
                        if (isUnsupportedSmtCarrier(decl.returnType())) {
                            yield new SmtExpr.UnsupportedExpr("Unsupported call return type in VC: " + id.name());
                        }
                        yield new SmtExpr.UfApp(id.name(), args, sortOf(decl.returnType()));
                    }
                    if (typeDecls.containsKey(id.name())) {
                        yield new SmtExpr.UfApp(id.name(), args, Sort.INT);
                    }
                    if (isKnownPureBuiltin(id.name())) {
                        yield new SmtExpr.UfApp(id.name(), args, builtinReturnSort(id.name()));
                    }
                    yield new SmtExpr.UnsupportedExpr("unknown_call:" + id.name());
                }
                if (rawCallee instanceof FieldAccessExpr fa) {
                    TypeExpr recvType = inferExprType(fa.object(), varTypes, ssaEnv);
                    if (isUnsupportedSmtCarrier(recvType)) {
                        yield new SmtExpr.UnsupportedExpr("Unsupported receiver type in VC: " + fa.fieldName());
                    }
                    TypeExpr fieldType = resolveAliasType(inferExprType(rawCallee, varTypes, ssaEnv));
                    if (fieldType instanceof FunctionTypeExpr fnType) {
                        if (!fnType.effects().isEmpty()) {
                            yield new SmtExpr.UnsupportedExpr("impure_callback_call");
                        }
                        if (isUnsupportedSmtCarrier(fnType.returnType())) {
                            yield new SmtExpr.UnsupportedExpr("Unsupported callback return type in VC");
                        }
                        SmtExpr calleeSmt = translateExpr(rawCallee, varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, false);
                        List<SmtExpr> allArgs = new ArrayList<>(args.size() + 1);
                        allArgs.add(calleeSmt);
                        allArgs.addAll(args);
                        Sort retSort = sortOf(fnType.returnType());
                        yield new SmtExpr.UfApp(indirectCallSymbol(retSort, allArgs), allArgs, retSort);
                    }
                    if (fa.object() instanceof IdentExpr objId
                        && !isLocalBinding(objId.name(), varSorts, ssaEnv, varTypes)
                        && typeDecls.get(objId.name()) instanceof EnumDecl) {
                        yield new SmtExpr.UfApp(objId.name() + "." + fa.fieldName(), args, Sort.INT);
                    }
                    SmtExpr objSmt = translateExpr(fa.object(), varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, false);
                    List<SmtExpr> methodArgs = new ArrayList<>(args.size() + 1);
                    methodArgs.add(objSmt);
                    methodArgs.addAll(args);
                    TypeExpr callRetType = inferExprType(call, varTypes, ssaEnv);
                    Sort retSort = callRetType != null ? sortOf(callRetType) : (fieldType != null ? sortOf(fieldType) : Sort.INT);
                    yield new SmtExpr.UfApp(methodCallSymbol(fa.fieldName(), retSort, methodArgs), methodArgs, retSort);
                }
                // Local callback variable or arbitrary expression callee
                TypeExpr calleeType = resolveAliasType(inferExprType(rawCallee, varTypes, ssaEnv));
                if (calleeType instanceof FunctionTypeExpr fnType && !fnType.effects().isEmpty()) {
                    yield new SmtExpr.UnsupportedExpr("impure_callback_call");
                }
                if (calleeType instanceof FunctionTypeExpr fnType && isUnsupportedSmtCarrier(fnType.returnType())) {
                    yield new SmtExpr.UnsupportedExpr("Unsupported callback return type in VC");
                }
                SmtExpr calleeSmt = translateExpr(rawCallee, varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, false);
                List<SmtExpr> allArgs = new ArrayList<>(args.size() + 1);
                allArgs.add(calleeSmt);
                allArgs.addAll(args);
                Sort retSort = calleeType instanceof FunctionTypeExpr fnType ? sortOf(fnType.returnType()) : Sort.INT;
                yield new SmtExpr.UfApp(indirectCallSymbol(retSort, allArgs), allArgs, retSort);
            }
            case FieldAccessExpr fa -> {
                TypeExpr objType = inferExprType(fa.object(), varTypes, ssaEnv);
                TypeExpr fieldType = resolveFieldType(objType, fa.fieldName());
                if (isUnsupportedSmtCarrier(objType) || isUnsupportedSmtCarrier(fieldType)) {
                    yield new SmtExpr.UnsupportedExpr("Unsupported field access type in VC");
                }
                Sort fieldSort = fieldType != null ? sortOf(fieldType) : Sort.INT;
                yield new SmtExpr.UfApp(
                    "field_" + fa.fieldName(),
                    List.of(translateExpr(fa.object(), varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, false)),
                    fieldSort
                );
            }
            case HoleExpr h -> new SmtExpr.UnsupportedExpr("Hole present: ?" + h.name());
            case ConstructorExpr _, MatchExpr _, BlockExpr _, PropagateExpr _,
                 ForExpr _, WhileExpr _, LambdaExpr _, ScopeExpr _, ForkExpr _,
                 ConsumeExpr _, TupleExpr _ ->
                new SmtExpr.UnsupportedExpr("Unsupported AST node in VC: " + expr.getClass().getSimpleName());
        };
    }

    private Expr extractBranchReturnOrTail(BlockExpr block) {
        if (block == null) return null;
        if (block.tailExpr() != null) return block.tailExpr();
        for (var st : block.statements()) {
            if (st instanceof ReturnStmt r && r.value() != null) return r.value();
        }
        return null;
    }

    public SmtExpr buildFnPostconditionVc(FnDecl fn, List<SmtExpr> requires, SmtExpr ensures) {
        Map<String, Sort> sorts = collectSorts(fn.params(), fn.returnType());
        Map<String, TypeExpr> varTypes = collectVarTypes(fn.params());
        List<SmtExpr> premises = new ArrayList<>(requires);
        Set<String> longVars = collectLongVarsFor(fn.params());

        if (fn.body() != null) {
            if (containsNeg(fn.body())) {
                for (var p : fn.params()) {
                    if (isIntOrLong(p.type())) {
                        SmtExpr.Var pVar = new SmtExpr.Var(p.name(), Sort.INT);
                        if (isLong(p.type())) {
                            premises.add(new SmtExpr.Ge(pVar, SmtExpr.intConst(Long.MIN_VALUE)));
                            premises.add(new SmtExpr.Le(pVar, SmtExpr.intConst(Long.MAX_VALUE)));
                        } else {
                            premises.add(new SmtExpr.Ge(pVar, SmtExpr.intConst(Integer.MIN_VALUE)));
                            premises.add(new SmtExpr.Le(pVar, SmtExpr.intConst(Integer.MAX_VALUE)));
                        }
                    }
                }
            }
            extractBodyFacts(fn.body(), sorts, premises, longVars, varTypes);
        }

        if (premises.isEmpty()) {
            return ensures;
        }
        SmtExpr conj = premises.size() == 1 ? premises.get(0) : new SmtExpr.And(premises);
        return new SmtExpr.Implies(conj, ensures);
    }

    public SmtExpr buildLemmaVc(LemmaDecl lemma, List<SmtExpr> requires, SmtExpr ensures) {
        if (requires.isEmpty()) {
            return ensures;
        }
        SmtExpr conj = requires.size() == 1 ? requires.get(0) : new SmtExpr.And(requires);
        return new SmtExpr.Implies(conj, ensures);
    }

    private void extractBodyFacts(
        BlockExpr body,
        Map<String, Sort> sorts,
        List<SmtExpr> premises,
        Set<String> longVars,
        Map<String, TypeExpr> varTypes
    ) {
        Sort resSort = sorts.getOrDefault("result", Sort.INT);
        Map<String, String> ssaEnv = new LinkedHashMap<>();
        Map<String, Integer> ssaCounter = new LinkedHashMap<>();
        SmtExpr bodyResult = translateBlockResult(body.statements(), 0, body.tailExpr(), sorts, premises, ssaEnv, ssaCounter, longVars, varTypes);
        if (bodyResult != null && !(bodyResult instanceof SmtExpr.UnsupportedExpr)) {
            premises.add(new SmtExpr.Eq(new SmtExpr.Var("result", resSort), bodyResult));
        }
    }

    private String freshSsa(
        String name,
        Sort sort,
        Map<String, Sort> sorts,
        Map<String, String> ssaEnv,
        Map<String, Integer> ssaCounter
    ) {
        int n = ssaCounter.merge(name, 1, Integer::sum);
        String ssaName = name + "$ssa" + n;
        sorts.put(ssaName, sort);
        ssaEnv.put(name, ssaName);
        return ssaName;
    }

    private SmtExpr translateBlockResult(
        List<Statement> stmts,
        int idx,
        Expr tailExpr,
        Map<String, Sort> sorts,
        List<SmtExpr> premises,
        Map<String, String> ssaEnv,
        Map<String, Integer> ssaCounter,
        Set<String> longVars,
        Map<String, TypeExpr> varTypes
    ) {
        if (idx >= stmts.size()) {
            if (tailExpr != null && (containsMutationOrWhile(tailExpr) || containsNonTailReturn(tailExpr))) {
                return new SmtExpr.UnsupportedExpr("tail_control_flow");
            }
            return tailExpr != null ? translateExpr(tailExpr, sorts, ssaEnv, new LinkedHashSet<>(), true, longVars, varTypes, true) : null;
        }
        Statement stmt = stmts.get(idx);
        switch (stmt) {
            case ValStmt v -> {
                if (containsMutationOrWhileOrReturn(v.initializer())) {
                    return new SmtExpr.UnsupportedExpr("val_init_control_flow");
                }
                SmtExpr init = translateExpr(v.initializer(), sorts, ssaEnv, new LinkedHashSet<>(), true, longVars, varTypes, false);
                TypeExpr initType = v.explicitType() != null
                    ? resolveAliasType(v.explicitType())
                    : inferExprType(v.initializer(), varTypes, ssaEnv);
                boolean longInit = isLong(v.explicitType()) || isLong(initType) || isLongExpr(v.initializer(), longVars, ssaEnv, varTypes);
                Sort sort = v.explicitType() != null ? sortOf(v.explicitType()) : (initType != null ? sortOf(initType) : inferSort(init));
                String lhs = (ssaEnv.containsKey(v.name()) || sorts.containsKey(v.name()))
                    ? freshSsa(v.name(), sort, sorts, ssaEnv, ssaCounter)
                    : v.name();
                sorts.put(lhs, sort);
                ssaEnv.put(v.name(), lhs);
                if (initType != null) {
                    varTypes.put(lhs, initType);
                }
                if (longInit) {
                    longVars.add(lhs);
                }
                if (!containsUnsupported(init)) {
                    premises.add(new SmtExpr.Eq(new SmtExpr.Var(lhs, sort), init));
                }
                return translateBlockResult(stmts, idx + 1, tailExpr, sorts, premises, ssaEnv, ssaCounter, longVars, varTypes);
            }
            case LetStmt l -> {
                if (containsMutationOrWhileOrReturn(l.initializer())) {
                    return new SmtExpr.UnsupportedExpr("let_init_control_flow");
                }
                SmtExpr init = translateExpr(l.initializer(), sorts, ssaEnv, new LinkedHashSet<>(), true, longVars, varTypes, false);
                TypeExpr initType = l.explicitType() != null
                    ? resolveAliasType(l.explicitType())
                    : inferExprType(l.initializer(), varTypes, ssaEnv);
                boolean longInit = isLong(l.explicitType()) || isLong(initType) || isLongExpr(l.initializer(), longVars, ssaEnv, varTypes);
                Sort sort = l.explicitType() != null ? sortOf(l.explicitType()) : (initType != null ? sortOf(initType) : inferSort(init));
                String lhs = (ssaEnv.containsKey(l.name()) || sorts.containsKey(l.name()))
                    ? freshSsa(l.name(), sort, sorts, ssaEnv, ssaCounter)
                    : l.name();
                sorts.put(lhs, sort);
                ssaEnv.put(l.name(), lhs);
                if (initType != null) {
                    varTypes.put(lhs, initType);
                }
                if (longInit) {
                    longVars.add(lhs);
                }
                if (!containsUnsupported(init)) {
                    premises.add(new SmtExpr.Eq(new SmtExpr.Var(lhs, sort), init));
                }
                return translateBlockResult(stmts, idx + 1, tailExpr, sorts, premises, ssaEnv, ssaCounter, longVars, varTypes);
            }
            case VarStmt v -> {
                if (containsMutationOrWhileOrReturn(v.initializer())) {
                    return new SmtExpr.UnsupportedExpr("var_init_control_flow");
                }
                SmtExpr init = translateExpr(v.initializer(), sorts, ssaEnv, new LinkedHashSet<>(), true, longVars, varTypes, false);
                TypeExpr initType = v.explicitType() != null
                    ? resolveAliasType(v.explicitType())
                    : inferExprType(v.initializer(), varTypes, ssaEnv);
                boolean longInit = isLong(v.explicitType()) || isLong(initType) || isLongExpr(v.initializer(), longVars, ssaEnv, varTypes);
                Sort sort = v.explicitType() != null ? sortOf(v.explicitType()) : (initType != null ? sortOf(initType) : inferSort(init));
                String lhs = freshSsa(v.name(), sort, sorts, ssaEnv, ssaCounter);
                if (initType != null) {
                    varTypes.put(lhs, initType);
                }
                if (longInit) {
                    longVars.add(lhs);
                }
                if (!containsUnsupported(init)) {
                    premises.add(new SmtExpr.Eq(new SmtExpr.Var(lhs, sort), init));
                }
                return translateBlockResult(stmts, idx + 1, tailExpr, sorts, premises, ssaEnv, ssaCounter, longVars, varTypes);
            }
            case AssignStmt a -> {
                if (containsMutationOrWhileOrReturn(a.value())) {
                    return new SmtExpr.UnsupportedExpr("assign_value_control_flow");
                }
                SmtExpr rhs = translateExpr(a.value(), sorts, ssaEnv, new LinkedHashSet<>(), true, longVars, varTypes, false);
                String prevName = ssaEnv.getOrDefault(a.name(), a.name());
                TypeExpr rhsType = varTypes.getOrDefault(prevName, inferExprType(a.value(), varTypes, ssaEnv));
                boolean longRhs = longVars.contains(prevName) || isLong(rhsType) || isLongExpr(a.value(), longVars, ssaEnv, varTypes);
                Sort sort = sorts.getOrDefault(prevName, inferSort(rhs));
                String lhs = freshSsa(a.name(), sort, sorts, ssaEnv, ssaCounter);
                if (rhsType != null) {
                    varTypes.put(lhs, rhsType);
                }
                if (longRhs) {
                    longVars.add(lhs);
                }
                if (!containsUnsupported(rhs)) {
                    premises.add(new SmtExpr.Eq(new SmtExpr.Var(lhs, sort), rhs));
                }
                return translateBlockResult(stmts, idx + 1, tailExpr, sorts, premises, ssaEnv, ssaCounter, longVars, varTypes);
            }
            case AssumeStmt a -> {
                premises.add(translateExpr(a.condition(), sorts, ssaEnv, new LinkedHashSet<>(), false, longVars, varTypes, false));
                return translateBlockResult(stmts, idx + 1, tailExpr, sorts, premises, ssaEnv, ssaCounter, longVars, varTypes);
            }
            case TupleDestructureStmt td -> {
                if (containsMutationOrWhileOrReturn(td.initializer())) {
                    return new SmtExpr.UnsupportedExpr("tuple_destructure_mutated_state");
                }
                Expr init = td.initializer();
                while (init instanceof ParenExpr p) init = p.inner();
                TupleExpr te = init instanceof TupleExpr t ? t : null;
                TypeExpr initType = inferExprType(td.initializer(), varTypes, ssaEnv);
                TupleTypeExpr tupType = initType instanceof TupleTypeExpr tt ? tt : null;
                List<SmtExpr> rhsList = new ArrayList<>(td.names().size());
                List<Boolean> longFlags = new ArrayList<>(td.names().size());
                List<TypeExpr> elemTypes = new ArrayList<>(td.names().size());
                for (int i = 0; i < td.names().size(); i++) {
                    if (te != null && i < te.elements().size()) {
                        Expr elem = te.elements().get(i);
                        TypeExpr elemType = inferExprType(elem, varTypes, ssaEnv);
                        rhsList.add(translateExpr(elem, sorts, ssaEnv, new LinkedHashSet<>(), true, longVars, varTypes, false));
                        longFlags.add(isLong(elemType) || isLongExpr(elem, longVars, ssaEnv, varTypes));
                        elemTypes.add(elemType);
                    } else {
                        TypeExpr elemType = tupType != null && i < tupType.elements().size()
                            ? resolveAliasType(tupType.elements().get(i))
                            : null;
                        rhsList.add(null);
                        longFlags.add(isLong(elemType));
                        elemTypes.add(elemType);
                    }
                }
                for (int i = 0; i < td.names().size(); i++) {
                    String name = td.names().get(i);
                    TypeExpr explicitType = i < td.explicitTypes().size() ? td.explicitTypes().get(i) : null;
                    TypeExpr resolvedElemType = explicitType != null ? resolveAliasType(explicitType) : elemTypes.get(i);
                    SmtExpr rhs = rhsList.get(i);
                    Sort sort = explicitType != null
                        ? sortOf(explicitType)
                        : (resolvedElemType != null ? sortOf(resolvedElemType) : (rhs != null ? inferSort(rhs) : Sort.INT));
                    String lhs = freshSsa(name, sort, sorts, ssaEnv, ssaCounter);
                    if (resolvedElemType != null) {
                        varTypes.put(lhs, resolvedElemType);
                    }
                    if (isLong(explicitType) || Boolean.TRUE.equals(longFlags.get(i))) {
                        longVars.add(lhs);
                    }
                    if (rhs != null && !containsUnsupported(rhs)) {
                        premises.add(new SmtExpr.Eq(new SmtExpr.Var(lhs, sort), rhs));
                    }
                }
                return translateBlockResult(stmts, idx + 1, tailExpr, sorts, premises, ssaEnv, ssaCounter, longVars, varTypes);
            }
            case ReturnStmt r -> {
                if (r.value() == null) return null;
                if (containsMutationOrWhile(r.value()) || containsNonTailReturn(r.value())) {
                    return new SmtExpr.UnsupportedExpr("return_value_control_flow");
                }
                return translateExpr(r.value(), sorts, ssaEnv, new LinkedHashSet<>(), true, longVars, varTypes, true);
            }
            case ExprStmt es -> {
                if (es.expr() instanceof WhileExpr) {
                    return new SmtExpr.UnsupportedExpr("while_mutated_state");
                }
                if (es.expr() instanceof IfExpr ifExpr) {
                    return translateStmtIfResult(ifExpr, stmts, idx + 1, tailExpr, sorts, premises, ssaEnv, ssaCounter, longVars, varTypes);
                } else if (es.expr() instanceof BlockExpr nestedBlock) {
                    if (containsMutationOrWhile(nestedBlock)) {
                        return new SmtExpr.UnsupportedExpr("block_mutated_state");
                    }
                    List<SmtExpr> blockPremises = new ArrayList<>();
                    SmtExpr blockRes = translateBlockResult(
                        nestedBlock.statements(), 0, null,
                        sorts, blockPremises, new LinkedHashMap<>(ssaEnv), ssaCounter, longVars, varTypes);
                    if (blockRes instanceof SmtExpr.UnsupportedExpr) {
                        return blockRes;
                    }
                    if (blockRes != null) {
                        premises.addAll(blockPremises);
                        return blockRes;
                    }
                    if (containsReturn(nestedBlock)) {
                        return new SmtExpr.UnsupportedExpr("block_partial_return");
                    }
                } else if (containsMutationOrWhileOrReturn(es.expr())) {
                    return new SmtExpr.UnsupportedExpr("expr_mutated_or_return_state");
                }
                return translateBlockResult(stmts, idx + 1, tailExpr, sorts, premises, ssaEnv, ssaCounter, longVars, varTypes);
            }
            case InvariantStmt _, ProofStmt _ -> {
                return translateBlockResult(stmts, idx + 1, tailExpr, sorts, premises, ssaEnv, ssaCounter, longVars, varTypes);
            }
        }
    }

    private SmtExpr translateStmtIfResult(
        IfExpr ifExpr,
        List<Statement> continuationStmts,
        int nextIdx,
        Expr continuationTail,
        Map<String, Sort> sorts,
        List<SmtExpr> premises,
        Map<String, String> ssaEnv,
        Map<String, Integer> ssaCounter,
        Set<String> longVars,
        Map<String, TypeExpr> varTypes
    ) {
        if (containsMutationOrWhileOrReturn(ifExpr.condition())) {
            return new SmtExpr.UnsupportedExpr("if_cond_control_flow");
        }
        if (containsMutationOrWhile(ifExpr.thenBranch()) || containsReturn(ifExpr.thenBranch().tailExpr())) {
            return new SmtExpr.UnsupportedExpr("if_mutated_state");
        }
        SmtExpr cond = translateExpr(ifExpr.condition(), sorts, ssaEnv, new LinkedHashSet<>(), true, longVars, varTypes, false);

        List<SmtExpr> thenPremises = new ArrayList<>();
        Map<String, String> thenEnv = new LinkedHashMap<>(ssaEnv);
        SmtExpr thenRes = translateBlockResult(
            ifExpr.thenBranch().statements(), 0, null,
            sorts, thenPremises, thenEnv, ssaCounter, longVars, varTypes);
        if (thenRes instanceof SmtExpr.UnsupportedExpr) {
            return thenRes;
        }
        if (thenRes == null && containsReturn(ifExpr.thenBranch())) {
            return new SmtExpr.UnsupportedExpr("partial_return_if");
        }

        List<SmtExpr> elsePremises = new ArrayList<>();
        Map<String, String> elseEnv = new LinkedHashMap<>(ssaEnv);
        SmtExpr elseRes = null;
        boolean elseAlreadyContinued = false;
        if (ifExpr.elseBranch() instanceof BlockExpr eb) {
            if (containsMutationOrWhile(eb) || containsReturn(eb.tailExpr())) {
                return new SmtExpr.UnsupportedExpr("if_mutated_state");
            }
            elseRes = translateBlockResult(
                eb.statements(), 0, null,
                sorts, elsePremises, elseEnv, ssaCounter, longVars, varTypes);
            if (elseRes instanceof SmtExpr.UnsupportedExpr) {
                return elseRes;
            }
            if (elseRes == null && containsReturn(eb)) {
                return new SmtExpr.UnsupportedExpr("partial_return_if");
            }
        } else if (ifExpr.elseBranch() instanceof IfExpr elseIf) {
            elseRes = translateStmtIfResult(
                elseIf, continuationStmts, nextIdx, continuationTail,
                sorts, elsePremises, elseEnv, ssaCounter, longVars, varTypes);
            elseAlreadyContinued = true;
            if (elseRes instanceof SmtExpr.UnsupportedExpr) {
                return elseRes;
            }
        } else if (ifExpr.elseBranch() != null && containsMutationOrWhileOrReturn(ifExpr.elseBranch())) {
            return new SmtExpr.UnsupportedExpr("if_mutated_state");
        }

        if (thenRes == null && elseRes == null && !elseAlreadyContinued) {
            addGuardedPremises(cond, thenPremises, premises);
            addGuardedPremises(new SmtExpr.Not(cond), elsePremises, premises);
            return translateBlockResult(continuationStmts, nextIdx, continuationTail, sorts, premises, ssaEnv, ssaCounter, longVars, varTypes);
        }

        if (thenRes == null) {
            thenRes = translateBlockResult(continuationStmts, nextIdx, continuationTail, sorts, thenPremises, thenEnv, ssaCounter, longVars, varTypes);
        }
        if (elseRes == null && !elseAlreadyContinued) {
            elseRes = translateBlockResult(continuationStmts, nextIdx, continuationTail, sorts, elsePremises, elseEnv, ssaCounter, longVars, varTypes);
        }

        if (thenRes instanceof SmtExpr.UnsupportedExpr) {
            return thenRes;
        }
        if (elseRes instanceof SmtExpr.UnsupportedExpr) {
            return elseRes;
        }
        if (cond instanceof SmtExpr.UnsupportedExpr) {
            return cond;
        }

        addGuardedPremises(cond, thenPremises, premises);
        addGuardedPremises(new SmtExpr.Not(cond), elsePremises, premises);

        if (thenRes != null && elseRes != null) {
            return new SmtExpr.Ite(cond, thenRes, elseRes);
        }
        if (thenRes == null && elseRes == null) {
            return null;
        }
        return new SmtExpr.UnsupportedExpr("partial_return_if");
    }

    private void addGuardedPremises(SmtExpr guard, List<SmtExpr> branchPremises, List<SmtExpr> targetPremises) {
        if (branchPremises.isEmpty() || containsUnsupported(guard)) {
            return;
        }
        SmtExpr conj = branchPremises.size() == 1 ? branchPremises.get(0) : new SmtExpr.And(branchPremises);
        targetPremises.add(new SmtExpr.Implies(guard, conj));
    }

    private boolean containsMutationOrWhileOrReturn(Expr expr) {
        return containsMutationOrWhile(expr) || containsReturn(expr);
    }

    private boolean containsNonTailReturn(Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case ParenExpr p -> containsNonTailReturn(p.inner());
            case IfExpr i -> containsReturn(i.condition())
                || containsNonTailReturn(i.thenBranch())
                || containsNonTailReturn(i.elseBranch());
            case BlockExpr b -> {
                for (var st : b.statements()) {
                    if (st instanceof ReturnStmt r) {
                        if (containsNonTailReturn(r.value())) yield true;
                    } else if (st instanceof ValStmt v && containsReturn(v.initializer())) {
                        yield true;
                    } else if (st instanceof LetStmt l && containsReturn(l.initializer())) {
                        yield true;
                    } else if (st instanceof VarStmt v && containsReturn(v.initializer())) {
                        yield true;
                    } else if (st instanceof AssignStmt a && containsReturn(a.value())) {
                        yield true;
                    } else if (st instanceof TupleDestructureStmt td && containsReturn(td.initializer())) {
                        yield true;
                    } else if (st instanceof ExprStmt es && containsReturn(es.expr())) {
                        yield true;
                    }
                }
                yield containsNonTailReturn(b.tailExpr());
            }
            case LiteralExpr _, IdentExpr _, HoleExpr _, BinaryExpr _, UnaryExpr _,
                 CallExpr _, FieldAccessExpr _, ConstructorExpr _, MatchExpr _,
                 PropagateExpr _, ForExpr _, WhileExpr _, LambdaExpr _, ScopeExpr _,
                 ForkExpr _, ConsumeExpr _, TupleExpr _ -> containsReturn(expr);
        };
    }

    private boolean containsReturn(Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case BlockExpr b -> {
                for (var st : b.statements()) {
                    if (st instanceof ReturnStmt) yield true;
                    if (st instanceof ExprStmt es && containsReturn(es.expr())) yield true;
                    if (st instanceof ValStmt v && containsReturn(v.initializer())) yield true;
                    if (st instanceof LetStmt l && containsReturn(l.initializer())) yield true;
                    if (st instanceof VarStmt v && containsReturn(v.initializer())) yield true;
                    if (st instanceof AssignStmt a && containsReturn(a.value())) yield true;
                    if (st instanceof TupleDestructureStmt td && containsReturn(td.initializer())) yield true;
                }
                yield containsReturn(b.tailExpr());
            }
            case IfExpr i -> containsReturn(i.condition()) || containsReturn(i.thenBranch()) || containsReturn(i.elseBranch());
            case WhileExpr w -> containsReturn(w.condition()) || containsReturn(w.body());
            case ForExpr f -> containsReturn(f.iterable()) || containsReturn(f.body());
            case MatchExpr m -> {
                if (containsReturn(m.scrutinee())) yield true;
                for (var arm : m.arms()) {
                    if (containsReturn(arm.body())) yield true;
                }
                yield false;
            }
            case ScopeExpr s -> containsReturn(s.body());
            case ForkExpr _ -> false;
            case ParenExpr p -> containsReturn(p.inner());
            case PropagateExpr p -> containsReturn(p.inner());
            case ConsumeExpr c -> containsReturn(c.target());
            case BinaryExpr b -> containsReturn(b.left()) || containsReturn(b.right());
            case UnaryExpr u -> containsReturn(u.operand());
            case FieldAccessExpr fa -> containsReturn(fa.object());
            case CallExpr c -> containsReturn(c.callee()) || c.args().stream().anyMatch(this::containsReturn);
            case TupleExpr t -> t.elements().stream().anyMatch(this::containsReturn);
            case ConstructorExpr c -> c.fields().stream().anyMatch(f -> containsReturn(f.value()));
            case LiteralExpr _, IdentExpr _, HoleExpr _, LambdaExpr _ -> false;
        };
    }

    private boolean containsMutationOrWhile(Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case WhileExpr _ -> true;
            case ForExpr f -> containsMutationOrWhile(f.iterable()) || containsMutationOrWhile(f.body());
            case BlockExpr b -> {
                for (var st : b.statements()) {
                    if (st instanceof AssignStmt) yield true;
                    if (st instanceof ExprStmt es && containsMutationOrWhile(es.expr())) yield true;
                    if (st instanceof ValStmt v && containsMutationOrWhile(v.initializer())) yield true;
                    if (st instanceof LetStmt l && containsMutationOrWhile(l.initializer())) yield true;
                    if (st instanceof VarStmt v && containsMutationOrWhile(v.initializer())) yield true;
                    if (st instanceof TupleDestructureStmt td && containsMutationOrWhile(td.initializer())) yield true;
                    if (st instanceof ReturnStmt r && containsMutationOrWhile(r.value())) yield true;
                }
                yield containsMutationOrWhile(b.tailExpr());
            }
            case IfExpr i -> containsMutationOrWhile(i.condition()) || containsMutationOrWhile(i.thenBranch()) || containsMutationOrWhile(i.elseBranch());
            case MatchExpr m -> {
                if (containsMutationOrWhile(m.scrutinee())) yield true;
                for (var arm : m.arms()) {
                    if (containsMutationOrWhile(arm.body())) yield true;
                }
                yield false;
            }
            case ScopeExpr s -> containsMutationOrWhile(s.body());
            case ForkExpr f -> containsMutationOrWhile(f.body());
            case ParenExpr p -> containsMutationOrWhile(p.inner());
            case PropagateExpr p -> containsMutationOrWhile(p.inner());
            case ConsumeExpr c -> containsMutationOrWhile(c.target());
            case BinaryExpr b -> containsMutationOrWhile(b.left()) || containsMutationOrWhile(b.right());
            case UnaryExpr u -> containsMutationOrWhile(u.operand());
            case FieldAccessExpr fa -> containsMutationOrWhile(fa.object());
            case CallExpr c -> containsMutationOrWhile(c.callee()) || c.args().stream().anyMatch(this::containsMutationOrWhile);
            case TupleExpr t -> t.elements().stream().anyMatch(this::containsMutationOrWhile);
            case ConstructorExpr c -> c.fields().stream().anyMatch(f -> containsMutationOrWhile(f.value()));
            case LiteralExpr _, IdentExpr _, HoleExpr _, LambdaExpr _ -> false;
        };
    }

    public Map<String, Sort> collectSorts(List<Param> params, TypeExpr returnType) {
        Map<String, Sort> sorts = new LinkedHashMap<>();
        for (var p : params) {
            sorts.put(p.name(), sortOf(p.type()));
        }
        if (returnType != null) {
            sorts.put("result", sortOf(returnType));
        }
        return sorts;
    }

    public Map<String, TypeExpr> collectVarTypes(List<Param> params) {
        Map<String, TypeExpr> varTypes = new LinkedHashMap<>();
        for (var p : params) {
            TypeExpr resolved = resolveAliasType(p.type());
            if (resolved != null) {
                varTypes.put(p.name(), resolved);
            }
        }
        return varTypes;
    }

    public Set<String> collectLongVarsFor(List<Param> params) {
        Set<String> longVars = new LinkedHashSet<>();
        for (var p : params) {
            if (isLong(p.type())) {
                longVars.add(p.name());
            }
        }
        return longVars;
    }

    public Sort sortOf(TypeExpr type) {
        return sortOfType(typeNormalizer.resolve(type));
    }

    public boolean isLong(TypeExpr type) {
        return isLongType(typeNormalizer.resolve(type));
    }

    public boolean isIntOrLong(TypeExpr type) {
        TypeExpr resolved = typeNormalizer.unwrapToCarrier(type);
        return resolved instanceof SimpleTypeExpr s && (s.name().equals("Int") || s.name().equals("Long"));
    }

    public boolean isUnsupportedSmtCarrier(TypeExpr type) {
        TypeExpr resolved = resolveAliasType(type);
        return resolved instanceof SimpleTypeExpr s
            && (s.name().equals("Float") || s.name().equals("Double") || s.name().equals("String"));
    }

    public TypeExpr resolveAliasType(TypeExpr type) {
        return typeNormalizer.unwrapToCarrier(type);
    }

    static boolean isLocalBinding(
        String name,
        Map<String, Sort> varSorts,
        Map<String, String> ssaEnv,
        Map<String, TypeExpr> varTypes
    ) {
        if (name == null) return false;
        if (ssaEnv != null && ssaEnv.containsKey(name)) return true;
        if (varTypes != null && varTypes.containsKey(name)) return true;
        return !name.equals("result") && varSorts != null && varSorts.containsKey(name);
    }

    static boolean isKnownPureBuiltin(String name) {
        return switch (name) {
            case "Ok", "Err", "Some", "None", "Validated", "Untrusted",
                 "isSome", "isNone", "isOk", "isErr", "isEmpty", "length",
                 "head", "get", "getOrElse", "toOption", "toResult",
                 "listOf", "Cons", "Nil",
                 "checkedAdd", "checkedSub", "checkedMul", "refine" -> true;
            default -> false;
        };
    }

    static Sort builtinReturnSort(String name) {
        return switch (name) {
            case "isSome", "isNone", "isOk", "isErr", "isEmpty" -> Sort.BOOL;
            default -> Sort.INT;
        };
    }

    static String indirectCallSymbol(Sort retSort, List<SmtExpr> allArgs) {
        StringBuilder sb = new StringBuilder("$call_").append(retSort.name());
        for (SmtExpr arg : allArgs) {
            sb.append('_').append(inferSort(arg).name());
        }
        return sb.toString();
    }

    static String methodCallSymbol(String methodName, Sort retSort, List<SmtExpr> allArgs) {
        StringBuilder sb = new StringBuilder("method_").append(methodName).append('_').append(retSort.name());
        for (SmtExpr arg : allArgs) {
            sb.append('_').append(inferSort(arg).name());
        }
        return sb.toString();
    }

    public TypeExpr resolveFieldType(TypeExpr ownerType, String fieldName) {
        if (ownerType == null || fieldName == null) return null;
        TypeExpr direct = typeNormalizer.resolveFieldType(ownerType, fieldName);
        if (direct != null) {
            return resolveAliasType(direct);
        }
        TypeExpr resolved = resolveAliasType(ownerType);
        if (resolved == null) return null;
        String ownerName = switch (resolved) {
            case SimpleTypeExpr s -> s.name();
            case GenericTypeExpr g -> g.name();
            case UnitTypeExpr _, CapabilityTypeExpr _, CaptureSetTypeExpr _,
                 RefinedTypeExpr _, RangeTypeExpr _, FunctionTypeExpr _, TupleTypeExpr _ -> null;
        };
        if (ownerName == null) return null;
        TopLevelDecl decl = typedProgram != null ? typedProgram.resolveTypeTarget(resolved) : null;
        if (decl == null) {
            decl = typeDecls.get(ownerName);
        }
        if (decl instanceof EnumDecl e) {
            Map<String, TypeExpr> subst = new HashMap<>();
            if (resolved instanceof GenericTypeExpr g && g.name().equals(e.name())) {
                for (int i = 0; i < Math.min(e.typeParams().size(), g.typeArgs().size()); i++) {
                    subst.put(e.typeParams().get(i), g.typeArgs().get(i));
                }
            }
            for (var v : e.variants()) {
                for (var f : v.fields()) {
                    if (f.name().equals(fieldName)) {
                        return resolveAliasType(TypeNormalizer.substituteTypeParams(f.type(), subst));
                    }
                }
            }
        }
        return null;
    }

    public TypeExpr inferExprType(Expr expr, Map<String, TypeExpr> varTypes, Map<String, String> ssaEnv) {
        if (expr == null) return null;
        if (typedProgram != null) {
            TypeExpr recorded = resolveAliasType(typedProgram.typeOf(expr));
            if (recorded != null && !(recorded instanceof SimpleTypeExpr s && s.name().equals("_"))) {
                return recorded;
            }
        }
        return switch (expr) {
            case LiteralExpr lit -> switch (lit.kind()) {
                case INT -> new SimpleTypeExpr("Int", lit.span());
                case LONG -> new SimpleTypeExpr("Long", lit.span());
                case FLOAT -> new SimpleTypeExpr("Float", lit.span());
                case DOUBLE -> new SimpleTypeExpr("Double", lit.span());
                case BOOL -> new SimpleTypeExpr("Bool", lit.span());
                case STRING -> new SimpleTypeExpr("String", lit.span());
                case UNIT -> null;
            };
            case IdentExpr id -> {
                String resolvedName = ssaEnv != null ? ssaEnv.getOrDefault(id.name(), id.name()) : id.name();
                yield varTypes != null ? resolveAliasType(varTypes.get(resolvedName)) : null;
            }
            case ParenExpr p -> inferExprType(p.inner(), varTypes, ssaEnv);
            case ConsumeExpr c -> inferExprType(c.target(), varTypes, ssaEnv);
            case FieldAccessExpr fa -> resolveFieldType(inferExprType(fa.object(), varTypes, ssaEnv), fa.fieldName());
            case UnaryExpr u -> u.op() == UnaryExpr.UnaryOp.NOT
                ? new SimpleTypeExpr("Bool", u.span())
                : inferExprType(u.operand(), varTypes, ssaEnv);
            case BinaryExpr b -> switch (b.op()) {
                case ADD, SUB, MUL, DIV, MOD -> {
                    TypeExpr lt = inferExprType(b.left(), varTypes, ssaEnv);
                    TypeExpr rt = inferExprType(b.right(), varTypes, ssaEnv);
                    if (isLong(lt)) yield lt;
                    if (isLong(rt)) yield rt;
                    yield lt != null ? lt : rt;
                }
                case EQ, NE, LT, LE, GT, GE, AND, OR -> new SimpleTypeExpr("Bool", b.span());
            };
            case CallExpr c -> {
                Expr rawCallee = c.callee();
                while (rawCallee instanceof ParenExpr p) rawCallee = p.inner();
                boolean localIdent = rawCallee instanceof IdentExpr id && isLocalBinding(id.name(), null, ssaEnv, varTypes);
                FnDecl resolvedCallFn = typedProgram != null ? typedProgram.resolveCallTarget(c) : null;
                if (resolvedCallFn == null && typedProgram != null && !localIdent) {
                    String qPath = extractQualifiedPath(rawCallee);
                    if (qPath != null) {
                        resolvedCallFn = typedProgram.qualifiedFnDecls().get(qPath);
                    }
                }
                if (resolvedCallFn != null && !localIdent) {
                    yield resolveAliasType(resolvedCallFn.returnType());
                }
                if (rawCallee instanceof IdentExpr id) {
                    if (localIdent) {
                        TypeExpr localCallee = resolveAliasType(inferExprType(rawCallee, varTypes, ssaEnv));
                        if (localCallee instanceof FunctionTypeExpr fnType) {
                            yield resolveAliasType(fnType.returnType());
                        }
                        yield null;
                    }
                    if (specFns.containsKey(id.name())) {
                        yield resolveAliasType(specFns.get(id.name()).returnType());
                    }
                    if (fnDecls.containsKey(id.name())) {
                        yield resolveAliasType(fnDecls.get(id.name()).returnType());
                    }
                    if (typeDecls.containsKey(id.name())) {
                        yield c.typeArgs().isEmpty()
                            ? new SimpleTypeExpr(id.name(), c.span())
                            : new GenericTypeExpr(id.name(), c.typeArgs(), c.span());
                    }
                }
                if (rawCallee instanceof FieldAccessExpr fa) {
                    TypeExpr methodRet = inferMethodCallReturnType(fa, c, varTypes, ssaEnv);
                    if (methodRet != null) {
                        yield resolveAliasType(methodRet);
                    }
                }
                TypeExpr calleeType = resolveAliasType(inferExprType(rawCallee, varTypes, ssaEnv));
                if (calleeType instanceof FunctionTypeExpr fnType) {
                    yield resolveAliasType(fnType.returnType());
                }
                yield null;
            }
            case ConstructorExpr c -> {
                String shortName = c.typePath().contains(".")
                    ? c.typePath().substring(c.typePath().lastIndexOf('.') + 1)
                    : c.typePath();
                yield new SimpleTypeExpr(shortName, c.span());
            }
            case TupleExpr t -> new TupleTypeExpr(
                t.elements().stream().map(e -> inferExprType(e, varTypes, ssaEnv)).toList(),
                t.span()
            );
            case IfExpr i -> {
                TypeExpr thenT = inferExprType(i.thenBranch(), varTypes, ssaEnv);
                TypeExpr elseT = inferExprType(i.elseBranch(), varTypes, ssaEnv);
                if (isLong(thenT)) yield thenT;
                if (isLong(elseT)) yield elseT;
                yield thenT != null ? thenT : elseT;
            }
            case BlockExpr b -> {
                Map<String, TypeExpr> localTypes = new LinkedHashMap<>(varTypes != null ? varTypes : Map.of());
                Map<String, String> localSsa = new LinkedHashMap<>(ssaEnv != null ? ssaEnv : Map.of());
                TypeExpr retType = null;
                for (var st : b.statements()) {
                    switch (st) {
                        case ValStmt v -> {
                            TypeExpr t = v.explicitType() != null
                                ? resolveAliasType(v.explicitType())
                                : inferExprType(v.initializer(), localTypes, localSsa);
                            String key = "__blk$" + v.name();
                            localSsa.put(v.name(), key);
                            if (t != null) localTypes.put(key, t); else localTypes.remove(key);
                        }
                        case LetStmt l -> {
                            TypeExpr t = l.explicitType() != null
                                ? resolveAliasType(l.explicitType())
                                : inferExprType(l.initializer(), localTypes, localSsa);
                            String key = "__blk$" + l.name();
                            localSsa.put(l.name(), key);
                            if (t != null) localTypes.put(key, t); else localTypes.remove(key);
                        }
                        case VarStmt v -> {
                            TypeExpr t = v.explicitType() != null
                                ? resolveAliasType(v.explicitType())
                                : inferExprType(v.initializer(), localTypes, localSsa);
                            String key = "__blk$" + v.name();
                            localSsa.put(v.name(), key);
                            if (t != null) localTypes.put(key, t); else localTypes.remove(key);
                        }
                        case ReturnStmt r -> {
                            TypeExpr rt = inferExprType(r.value(), localTypes, localSsa);
                            if (rt != null) retType = rt;
                        }
                        case AssignStmt _, ExprStmt _, TupleDestructureStmt _,
                             InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
                    }
                }
                TypeExpr tailT = inferExprType(b.tailExpr(), localTypes, localSsa);
                yield tailT != null ? tailT : retType;
            }
            case HoleExpr _, MatchExpr _, PropagateExpr _, ForExpr _,
                 WhileExpr _, LambdaExpr _, ScopeExpr _, ForkExpr _ -> null;
        };
    }

    static String extractQualifiedPath(Expr expr) {
        if (expr instanceof IdentExpr id) {
            return id.name();
        }
        if (expr instanceof FieldAccessExpr fa) {
            String prefix = extractQualifiedPath(fa.object());
            return prefix != null ? prefix + "." + fa.fieldName() : null;
        }
        if (expr instanceof ParenExpr p) {
            return extractQualifiedPath(p.inner());
        }
        return null;
    }

    public TypeExpr inferMethodCallReturnType(
        FieldAccessExpr fa,
        CallExpr call,
        Map<String, TypeExpr> varTypes,
        Map<String, String> ssaEnv
    ) {
        if (fa == null || call == null) return null;
        String method = fa.fieldName();
        if (fa.object() instanceof IdentExpr objId && !isLocalBinding(objId.name(), null, ssaEnv, varTypes)) {
            if ("String".equals(objId.name())) {
                return switch (method) {
                    case "join" -> new SimpleTypeExpr("String", call.span());
                    case "parseInt" -> new GenericTypeExpr("Option", List.of(new SimpleTypeExpr("Int", call.span())), call.span());
                    case "parseLong" -> new GenericTypeExpr("Option", List.of(new SimpleTypeExpr("Long", call.span())), call.span());
                    case "parseDouble" -> new GenericTypeExpr("Option", List.of(new SimpleTypeExpr("Double", call.span())), call.span());
                    default -> null;
                };
            }
            if ("List".equals(objId.name())) {
                if ("filter".equals(method) || "append".equals(method)
                    || "concat".equals(method) || "reverse".equals(method)) {
                    TypeExpr listArg = !call.args().isEmpty()
                        ? resolveAliasType(inferExprType(call.args().get(0), varTypes, ssaEnv))
                        : null;
                    if (listArg instanceof GenericTypeExpr g && "List".equals(g.name())) {
                        return g;
                    }
                    return new GenericTypeExpr("List", List.of(new SimpleTypeExpr("_", call.span())), call.span());
                }
            }
            if (typeDecls.get(objId.name()) instanceof EnumDecl) {
                return new SimpleTypeExpr(objId.name(), call.span());
            }
        }
        switch (method) {
            case "toInt" -> { return new SimpleTypeExpr("Int", call.span()); }
            case "toLong" -> { return new SimpleTypeExpr("Long", call.span()); }
            case "toFloat" -> { return new SimpleTypeExpr("Float", call.span()); }
            case "toDouble" -> { return new SimpleTypeExpr("Double", call.span()); }
            case "toString", "toJson" -> { return new SimpleTypeExpr("String", call.span()); }
            case "isNaN", "isInfinite" -> { return new SimpleTypeExpr("Bool", call.span()); }
            default -> {}
        }
        TypeExpr recvType = resolveAliasType(inferExprType(fa.object(), varTypes, ssaEnv));
        if (recvType instanceof SimpleTypeExpr s && "String".equals(s.name())) {
            return switch (method) {
                case "length" -> new SimpleTypeExpr("Int", call.span());
                case "isEmpty", "contains", "startsWith", "endsWith" -> new SimpleTypeExpr("Bool", call.span());
                case "trim", "toUpperCase", "toLowerCase", "replace", "toString" -> new SimpleTypeExpr("String", call.span());
                case "split" -> new GenericTypeExpr("List", List.of(new SimpleTypeExpr("String", call.span())), call.span());
                case "substring" -> new GenericTypeExpr("Option", List.of(new SimpleTypeExpr("String", call.span())), call.span());
                case "indexOf" -> new GenericTypeExpr("Option", List.of(new SimpleTypeExpr("Int", call.span())), call.span());
                default -> null;
            };
        }
        if (recvType instanceof GenericTypeExpr g && "Map".equals(g.name())) {
            TypeExpr keyType = g.typeArgs().size() >= 1 ? g.typeArgs().get(0) : new SimpleTypeExpr("_", call.span());
            TypeExpr valType = g.typeArgs().size() >= 2 ? g.typeArgs().get(1) : new SimpleTypeExpr("_", call.span());
            return switch (method) {
                case "size" -> new SimpleTypeExpr("Int", call.span());
                case "isEmpty", "containsKey" -> new SimpleTypeExpr("Bool", call.span());
                case "get" -> new GenericTypeExpr("Option", List.of(valType), call.span());
                case "keys" -> new GenericTypeExpr("List", List.of(keyType), call.span());
                case "values" -> new GenericTypeExpr("List", List.of(valType), call.span());
                case "put", "remove" -> new GenericTypeExpr("Map", List.of(keyType, valType), call.span());
                default -> null;
            };
        }
        if (recvType instanceof GenericTypeExpr g && "List".equals(g.name())) {
            TypeExpr elemType = !g.typeArgs().isEmpty() ? g.typeArgs().get(0) : new SimpleTypeExpr("_", call.span());
            return switch (method) {
                case "length" -> new SimpleTypeExpr("Int", call.span());
                case "isEmpty", "contains" -> new SimpleTypeExpr("Bool", call.span());
                case "get", "head" -> new GenericTypeExpr("Option", List.of(elemType), call.span());
                case "append", "concat", "reverse", "filter" -> new GenericTypeExpr("List", List.of(elemType), call.span());
                default -> null;
            };
        }
        return null;
    }

    public static Set<String> collectLongVars(List<Param> params) {
        Set<String> longVars = new LinkedHashSet<>();
        for (var p : params) {
            if (isLongType(p.type())) {
                longVars.add(p.name());
            }
        }
        return longVars;
    }

    public static boolean isLongType(TypeExpr type) {
        if (type == null) return false;
        return switch (type) {
            case SimpleTypeExpr s -> s.name().equals("Long");
            case RefinedTypeExpr r -> isLongType(r.baseType());
            case RangeTypeExpr r -> isLongType(r.baseType());
            case CapabilityTypeExpr c -> isLongType(c.inner());
            case GenericTypeExpr _, UnitTypeExpr _, CaptureSetTypeExpr _,
                 FunctionTypeExpr _, TupleTypeExpr _ -> false;
        };
    }

    public boolean isLongExpr(Expr expr, Set<String> longVars, Map<String, String> ssaEnv) {
        return isLongExpr(expr, longVars, ssaEnv, Map.of());
    }

    public boolean isLongExpr(
        Expr expr,
        Set<String> longVars,
        Map<String, String> ssaEnv,
        Map<String, TypeExpr> varTypes
    ) {
        if (expr == null) return false;
        if (typedProgram != null && isLong(typedProgram.typeOf(expr))) {
            return true;
        }
        if (varTypes != null && !varTypes.isEmpty() && isLong(inferExprType(expr, varTypes, ssaEnv))) {
            return true;
        }
        return switch (expr) {
            case LiteralExpr lit -> lit.kind() == LiteralExpr.LiteralKind.LONG;
            case IdentExpr id -> {
                String resolvedName = ssaEnv != null ? ssaEnv.getOrDefault(id.name(), id.name()) : id.name();
                yield longVars != null && longVars.contains(resolvedName);
            }
            case ParenExpr p -> isLongExpr(p.inner(), longVars, ssaEnv, varTypes);
            case ConsumeExpr c -> isLongExpr(c.target(), longVars, ssaEnv, varTypes);
            case PropagateExpr p -> isLongExpr(p.inner(), longVars, ssaEnv, varTypes);
            case FieldAccessExpr fa -> isLong(resolveFieldType(inferExprType(fa.object(), varTypes, ssaEnv), fa.fieldName()));
            case UnaryExpr u -> u.op() == UnaryExpr.UnaryOp.NEG && isLongExpr(u.operand(), longVars, ssaEnv, varTypes);
            case BinaryExpr b -> switch (b.op()) {
                case ADD, SUB, MUL, DIV, MOD -> isLongExpr(b.left(), longVars, ssaEnv, varTypes) || isLongExpr(b.right(), longVars, ssaEnv, varTypes);
                case EQ, NE, LT, LE, GT, GE, AND, OR -> false;
            };
            case IfExpr i -> isLongExpr(i.thenBranch(), longVars, ssaEnv, varTypes) || isLongExpr(i.elseBranch(), longVars, ssaEnv, varTypes);
            case BlockExpr b -> {
                Set<String> localLong = new LinkedHashSet<>(longVars != null ? longVars : Set.of());
                Map<String, String> localSsa = new LinkedHashMap<>(ssaEnv != null ? ssaEnv : Map.of());
                Map<String, TypeExpr> localTypes = new LinkedHashMap<>(varTypes != null ? varTypes : Map.of());
                for (var st : b.statements()) {
                    switch (st) {
                        case ValStmt v -> {
                            TypeExpr t = v.explicitType() != null
                                ? resolveAliasType(v.explicitType())
                                : inferExprType(v.initializer(), localTypes, localSsa);
                            boolean isL = isLong(v.explicitType()) || isLong(t) || isLongExpr(v.initializer(), localLong, localSsa, localTypes);
                            String key = "__blk$" + v.name();
                            localSsa.put(v.name(), key);
                            if (t != null) localTypes.put(key, t); else localTypes.remove(key);
                            if (isL) localLong.add(key); else localLong.remove(key);
                        }
                        case LetStmt l -> {
                            TypeExpr t = l.explicitType() != null
                                ? resolveAliasType(l.explicitType())
                                : inferExprType(l.initializer(), localTypes, localSsa);
                            boolean isL = isLong(l.explicitType()) || isLong(t) || isLongExpr(l.initializer(), localLong, localSsa, localTypes);
                            String key = "__blk$" + l.name();
                            localSsa.put(l.name(), key);
                            if (t != null) localTypes.put(key, t); else localTypes.remove(key);
                            if (isL) localLong.add(key); else localLong.remove(key);
                        }
                        case VarStmt v -> {
                            TypeExpr t = v.explicitType() != null
                                ? resolveAliasType(v.explicitType())
                                : inferExprType(v.initializer(), localTypes, localSsa);
                            boolean isL = isLong(v.explicitType()) || isLong(t) || isLongExpr(v.initializer(), localLong, localSsa, localTypes);
                            String key = "__blk$" + v.name();
                            localSsa.put(v.name(), key);
                            if (t != null) localTypes.put(key, t); else localTypes.remove(key);
                            if (isL) localLong.add(key); else localLong.remove(key);
                        }
                        case ReturnStmt r -> {
                            if (isLongExpr(r.value(), localLong, localSsa, localTypes)) yield true;
                        }
                        case AssignStmt _, ExprStmt _, TupleDestructureStmt _,
                             InvariantStmt _, ProofStmt _, AssumeStmt _ -> {}
                    }
                }
                yield isLongExpr(b.tailExpr(), localLong, localSsa, localTypes);
            }
            case CallExpr c -> {
                if (c.callee() instanceof FieldAccessExpr fa && fa.fieldName().equals("toLong")) {
                    yield true;
                }
                FnDecl resolvedCallFn = typedProgram != null ? typedProgram.resolveCallTarget(c) : null;
                if (resolvedCallFn != null && isLong(resolvedCallFn.returnType())) {
                    yield true;
                }
                if (c.callee() instanceof IdentExpr id) {
                    if (specFns.containsKey(id.name()) && isLong(specFns.get(id.name()).returnType())) {
                        yield true;
                    }
                    if (fnDecls.containsKey(id.name()) && isLong(fnDecls.get(id.name()).returnType())) {
                        yield true;
                    }
                }
                yield false;
            }
            case HoleExpr _, ConstructorExpr _, MatchExpr _, ForExpr _,
                 WhileExpr _, LambdaExpr _, ScopeExpr _, ForkExpr _, TupleExpr _ -> false;
        };
    }

    public static Sort inferSort(SmtExpr expr) {
        if (expr == null) return Sort.INT;
        return switch (expr) {
            case SmtExpr.BoolConst _, SmtExpr.Eq _, SmtExpr.Lt _, SmtExpr.Le _, SmtExpr.Gt _, SmtExpr.Ge _,
                 SmtExpr.And _, SmtExpr.Or _, SmtExpr.Not _, SmtExpr.Implies _ -> Sort.BOOL;
            case SmtExpr.Var v -> v.sort();
            case SmtExpr.UfApp u -> u.sort();
            case SmtExpr.Ite i -> inferSort(i.thenExpr());
            case SmtExpr.IntConst _, SmtExpr.Add _, SmtExpr.Sub _, SmtExpr.Mul _, SmtExpr.UnsupportedExpr _ -> Sort.INT;
        };
    }

    private static boolean containsNeg(Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case UnaryExpr u -> u.op() == UnaryExpr.UnaryOp.NEG || containsNeg(u.operand());
            case BinaryExpr b -> containsNeg(b.left()) || containsNeg(b.right());
            case ParenExpr p -> containsNeg(p.inner());
            case IfExpr i -> containsNeg(i.condition()) || containsNegBlock(i.thenBranch()) || containsNeg(i.elseBranch());
            case BlockExpr b -> containsNegBlock(b);
            case CallExpr c -> {
                for (var a : c.args()) {
                    if (containsNeg(a)) yield true;
                }
                yield false;
            }
            case LiteralExpr _, IdentExpr _, HoleExpr _, FieldAccessExpr _, ConstructorExpr _,
                 MatchExpr _, PropagateExpr _, ForExpr _, WhileExpr _, LambdaExpr _,
                 ScopeExpr _, ForkExpr _, ConsumeExpr _, TupleExpr _ -> false;
        };
    }

    private static boolean containsNegBlock(BlockExpr block) {
        if (block == null) return false;
        for (var st : block.statements()) {
            boolean found = switch (st) {
                case ValStmt v -> containsNeg(v.initializer());
                case LetStmt l -> containsNeg(l.initializer());
                case VarStmt v -> containsNeg(v.initializer());
                case AssignStmt a -> containsNeg(a.value());
                case ReturnStmt r -> containsNeg(r.value());
                case ExprStmt es -> containsNeg(es.expr());
                case TupleDestructureStmt _, InvariantStmt _, ProofStmt _, AssumeStmt _ -> false;
            };
            if (found) return true;
        }
        return containsNeg(block.tailExpr());
    }

    public static boolean containsUnsupported(SmtExpr expr) {
        if (expr == null) return true;
        return switch (expr) {
            case SmtExpr.UnsupportedExpr _ -> true;
            case SmtExpr.IntConst _, SmtExpr.BoolConst _, SmtExpr.Var _ -> false;
            case SmtExpr.Add a -> containsUnsupported(a.left()) || containsUnsupported(a.right());
            case SmtExpr.Sub s -> containsUnsupported(s.left()) || containsUnsupported(s.right());
            case SmtExpr.Mul m -> containsUnsupported(m.left()) || containsUnsupported(m.right());
            case SmtExpr.Eq e -> containsUnsupported(e.left()) || containsUnsupported(e.right());
            case SmtExpr.Lt l -> containsUnsupported(l.left()) || containsUnsupported(l.right());
            case SmtExpr.Le l -> containsUnsupported(l.left()) || containsUnsupported(l.right());
            case SmtExpr.Gt g -> containsUnsupported(g.left()) || containsUnsupported(g.right());
            case SmtExpr.Ge g -> containsUnsupported(g.left()) || containsUnsupported(g.right());
            case SmtExpr.Not n -> containsUnsupported(n.inner());
            case SmtExpr.Implies i -> containsUnsupported(i.premise()) || containsUnsupported(i.conclusion());
            case SmtExpr.Ite i -> containsUnsupported(i.cond()) || containsUnsupported(i.thenExpr()) || containsUnsupported(i.elseExpr());
            case SmtExpr.And a -> a.conjuncts().stream().anyMatch(VcGenerator::containsUnsupported);
            case SmtExpr.Or o -> o.disjuncts().stream().anyMatch(VcGenerator::containsUnsupported);
            case SmtExpr.UfApp u -> u.args().stream().anyMatch(VcGenerator::containsUnsupported);
        };
    }

    public static Sort sortOfType(TypeExpr type) {
        if (type == null) return Sort.INT;
        return switch (type) {
            case SimpleTypeExpr s -> s.name().equals("Bool") ? Sort.BOOL : Sort.INT;
            case RefinedTypeExpr r -> sortOfType(r.baseType());
            case RangeTypeExpr r -> sortOfType(r.baseType());
            case CapabilityTypeExpr c -> sortOfType(c.inner());
            case GenericTypeExpr _, UnitTypeExpr _, CaptureSetTypeExpr _,
                 FunctionTypeExpr _, TupleTypeExpr _ -> Sort.INT;
        };
    }

    private Expr substituteExpr(Expr expr, Map<String, Expr> subst) {
        if (expr == null || subst.isEmpty()) return expr;
        return switch (expr) {
            case IdentExpr id -> subst.getOrDefault(id.name(), id);
            case BinaryExpr b -> new BinaryExpr(substituteExpr(b.left(), subst), b.op(), substituteExpr(b.right(), subst), b.span());
            case UnaryExpr u -> new UnaryExpr(u.op(), substituteExpr(u.operand(), subst), u.span());
            case ParenExpr p -> new ParenExpr(substituteExpr(p.inner(), subst), p.span());
            case IfExpr i -> new IfExpr(
                substituteExpr(i.condition(), subst),
                substituteBlock(i.thenBranch(), subst),
                substituteExpr(i.elseBranch(), subst),
                i.span()
            );
            case BlockExpr b -> substituteBlock(b, subst);
            case CallExpr c -> new CallExpr(
                c.callee() instanceof IdentExpr id && !subst.containsKey(id.name())
                    ? id
                    : substituteExpr(c.callee(), subst),
                c.typeArgs(),
                c.args().stream().map(a -> substituteExpr(a, subst)).toList(),
                c.span()
            );
            case FieldAccessExpr fa -> new FieldAccessExpr(substituteExpr(fa.object(), subst), fa.fieldName(), fa.span());
            case PropagateExpr p -> new PropagateExpr(substituteExpr(p.inner(), subst), p.span());
            case ConsumeExpr c -> new ConsumeExpr(substituteExpr(c.target(), subst), c.span());
            case TupleExpr t -> new TupleExpr(
                t.elements().stream().map(e -> substituteExpr(e, subst)).toList(),
                t.span()
            );
            case ConstructorExpr c -> new ConstructorExpr(
                c.typePath(),
                c.fields().stream()
                    .map(f -> new ConstructorExpr.FieldInit(f.name(), substituteExpr(f.value(), subst), f.span()))
                    .toList(),
                c.span()
            );
            case MatchExpr m -> new MatchExpr(
                substituteExpr(m.scrutinee(), subst),
                m.arms().stream().map(arm -> {
                    Map<String, Expr> armSubst = new LinkedHashMap<>(subst);
                    Pattern renamedPattern = alphaRenamePattern(arm.pattern(), armSubst);
                    return new MatchExpr.MatchArm(renamedPattern, substituteExpr(arm.body(), armSubst), arm.span());
                }).toList(),
                m.span()
            );
            case ScopeExpr s -> new ScopeExpr(substituteBlock(s.body(), subst), s.span());
            case ForkExpr f -> new ForkExpr(substituteBlock(f.body(), subst), f.span());
            case LiteralExpr _, HoleExpr _, ForExpr _, WhileExpr _, LambdaExpr _ -> expr;
        };
    }

    private BlockExpr substituteBlock(BlockExpr block, Map<String, Expr> subst) {
        if (block == null) return null;
        Map<String, Expr> curSubst = new LinkedHashMap<>(subst);
        Map<String, String> renamedVars = new LinkedHashMap<>();
        List<Statement> newStmts = new ArrayList<>(block.statements().size());
        for (var st : block.statements()) {
            switch (st) {
                case ValStmt v -> {
                    Expr newInit = substituteExpr(v.initializer(), curSubst);
                    String fresh = freshAlphaName(v.name());
                    curSubst.put(v.name(), new IdentExpr(fresh, v.span()));
                    renamedVars.put(v.name(), fresh);
                    newStmts.add(new ValStmt(fresh, v.explicitType(), newInit, v.span()));
                }
                case LetStmt l -> {
                    Expr newInit = substituteExpr(l.initializer(), curSubst);
                    String fresh = freshAlphaName(l.name());
                    curSubst.put(l.name(), new IdentExpr(fresh, l.span()));
                    renamedVars.put(l.name(), fresh);
                    newStmts.add(new LetStmt(fresh, l.explicitType(), newInit, l.span()));
                }
                case VarStmt v -> {
                    Expr newInit = substituteExpr(v.initializer(), curSubst);
                    String fresh = freshAlphaName(v.name());
                    curSubst.put(v.name(), new IdentExpr(fresh, v.span()));
                    renamedVars.put(v.name(), fresh);
                    newStmts.add(new VarStmt(fresh, v.explicitType(), newInit, v.span()));
                }
                case AssignStmt a -> newStmts.add(new AssignStmt(
                    renamedVars.getOrDefault(a.name(), a.name()),
                    substituteExpr(a.value(), curSubst),
                    a.span()
                ));
                case ReturnStmt r -> newStmts.add(new ReturnStmt(substituteExpr(r.value(), curSubst), r.span()));
                case ExprStmt es -> newStmts.add(new ExprStmt(substituteExpr(es.expr(), curSubst), es.span()));
                case TupleDestructureStmt td -> {
                    Expr newInit = substituteExpr(td.initializer(), curSubst);
                    List<String> freshNames = new ArrayList<>(td.names().size());
                    for (String n : td.names()) {
                        String fresh = freshAlphaName(n);
                        curSubst.put(n, new IdentExpr(fresh, td.span()));
                        renamedVars.put(n, fresh);
                        freshNames.add(fresh);
                    }
                    newStmts.add(new TupleDestructureStmt(freshNames, td.explicitTypes(), newInit, td.span()));
                }
                case InvariantStmt inv -> newStmts.add(new InvariantStmt(substituteExpr(inv.condition(), curSubst), inv.span()));
                case AssumeStmt a -> newStmts.add(new AssumeStmt(substituteExpr(a.condition(), curSubst), a.span()));
                case ProofStmt p -> newStmts.add(new ProofStmt(substituteBlock(p.body(), curSubst), p.span()));
            }
        }
        Expr newTail = substituteExpr(block.tailExpr(), curSubst);
        return new BlockExpr(newStmts, newTail, block.span());
    }

    private Pattern alphaRenamePattern(Pattern pattern, Map<String, Expr> subst) {
        if (pattern == null) return null;
        return switch (pattern) {
            case BindingPattern bp -> {
                String fresh = freshAlphaName(bp.name());
                subst.put(bp.name(), new IdentExpr(fresh, bp.span()));
                yield new BindingPattern(fresh, bp.span());
            }
            case ConstructorPattern cp -> {
                List<ConstructorPattern.PatternField> fields = new ArrayList<>(cp.fields().size());
                for (var f : cp.fields()) {
                    if (f.pattern() != null) {
                        fields.add(new ConstructorPattern.PatternField(f.name(), alphaRenamePattern(f.pattern(), subst), f.span()));
                    } else if (f.name() != null) {
                        String fresh = freshAlphaName(f.name());
                        subst.put(f.name(), new IdentExpr(fresh, f.span()));
                        fields.add(new ConstructorPattern.PatternField(f.name(), new BindingPattern(fresh, f.span()), f.span()));
                    } else {
                        fields.add(f);
                    }
                }
                yield new ConstructorPattern(cp.typePath(), fields, cp.span());
            }
            case WildcardPattern _, LiteralPattern _ -> pattern;
        };
    }

    private SmtExpr translateBranchExpr(
        Expr branch,
        Map<String, Sort> varSorts,
        Map<String, String> ssaEnv,
        Set<String> inliningSpecFns,
        boolean executableIntOverflow,
        Set<String> longVars,
        Map<String, TypeExpr> varTypes,
        boolean allowBranchReturn
    ) {
        if (!(branch instanceof BlockExpr block)) {
            return translateExpr(branch, varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, allowBranchReturn);
        }
        Map<String, Expr> localSubst = new LinkedHashMap<>();
        for (var stmt : block.statements()) {
            switch (stmt) {
                case ValStmt v -> {
                    if (containsMutationOrWhileOrReturn(v.initializer())) {
                        return new SmtExpr.UnsupportedExpr("Nonlocal control flow in branch val initializer");
                    }
                    localSubst.put(v.name(), substituteExpr(v.initializer(), localSubst));
                }
                case LetStmt l -> {
                    if (containsMutationOrWhileOrReturn(l.initializer())) {
                        return new SmtExpr.UnsupportedExpr("Nonlocal control flow in branch let initializer");
                    }
                    localSubst.put(l.name(), substituteExpr(l.initializer(), localSubst));
                }
                case ReturnStmt r -> {
                    if (!allowBranchReturn) {
                        return new SmtExpr.UnsupportedExpr("Nonlocal return in value expression");
                    }
                    if (r.value() == null) {
                        return new SmtExpr.UnsupportedExpr("void return in if branch");
                    }
                    return translateExpr(substituteExpr(r.value(), localSubst), varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, true);
                }
                case VarStmt _, AssignStmt _, ExprStmt _, TupleDestructureStmt _,
                     InvariantStmt _, ProofStmt _, AssumeStmt _ -> {
                    return new SmtExpr.UnsupportedExpr("Non-expression statement in if branch");
                }
            }
        }
        if (block.tailExpr() == null) {
            return new SmtExpr.UnsupportedExpr("Missing tail expression in if branch");
        }
        return translateExpr(substituteExpr(block.tailExpr(), localSubst), varSorts, ssaEnv, inliningSpecFns, executableIntOverflow, longVars, varTypes, allowBranchReturn);
    }
}
