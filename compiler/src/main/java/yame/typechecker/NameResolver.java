package yame.typechecker;

import yame.ast.*;
import yame.diagnostic.*;

import java.util.*;

/**
 * Name resolution pass: resolves identifiers to their declarations.
 */
public final class NameResolver {
    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private final Map<String, Symbol> builtinSymbols = new HashMap<>();
    private final Map<String, RegisteredSymbol> qualifiedSymbols = new HashMap<>();
    private final Map<String, Map<String, Symbol>> packageSymbols = new HashMap<>();
    private Map<String, Symbol> unitSymbols = new HashMap<>();
    private final Deque<Map<String, Symbol>> scopes = new ArrayDeque<>();
    private String currentModule = "";

    private record RegisteredSymbol(Symbol symbol, String modulePath, TopLevelDecl decl) {}

    private static String qualify(String modulePath, String name) {
        return (modulePath == null || modulePath.isEmpty()) ? name : modulePath + "." + name;
    }

    public List<Diagnostic> getDiagnostics() {
        return diagnostics;
    }

    public void resolve(CompilationUnit unit) {
        resolveAll(List.of(unit));
    }

    public void resolveAll(List<CompilationUnit> units) {
        diagnostics.clear();
        builtinSymbols.clear();
        qualifiedSymbols.clear();
        packageSymbols.clear();
        unitSymbols = new HashMap<>();

        // Register built-in types
        registerBuiltins();

        // First pass: register all top-level declarations across all units by qualified name
        for (var unit : units) {
            currentModule = unit.modulePath() != null ? unit.modulePath() : "";
            for (var decl : unit.declarations()) {
                registerTopLevel(decl);
            }
        }

        // Second pass: resolve imports and references per unit
        for (var unit : units) {
            currentModule = unit.modulePath() != null ? unit.modulePath() : "";
            unitSymbols = new HashMap<>(builtinSymbols);
            Map<String, Symbol> samePkg = packageSymbols.getOrDefault(currentModule, Map.of());
            unitSymbols.putAll(samePkg);

            for (var imp : unit.imports()) {
                String impMod = imp.modulePath() != null ? imp.modulePath() : "";
                for (var importedName : imp.names()) {
                    String fullId = qualify(impMod, importedName);
                    RegisteredSymbol reg = qualifiedSymbols.get(fullId);
                    if (reg != null) {
                        if (!reg.symbol().isPublic() && !Objects.equals(impMod, currentModule)) {
                            diagnostics.add(Diagnostic.error(
                                "YAME-NAME-001",
                                "Cannot import non-public symbol '" + fullId + "'",
                                imp.span()
                            ));
                        } else {
                            unitSymbols.put(importedName, reg.symbol());
                            unitSymbols.put(fullId, reg.symbol());
                            if (reg.decl() instanceof EnumDecl enumDecl) {
                                for (var variant : enumDecl.variants()) {
                                    String variantId = fullId + "." + variant.name();
                                    Symbol vSym = new Symbol(variantId, Symbol.Kind.CONSTRUCTOR, enumDecl.isPublic());
                                    unitSymbols.putIfAbsent(variant.name(), vSym);
                                    unitSymbols.putIfAbsent(enumDecl.name() + "." + variant.name(), vSym);
                                    unitSymbols.putIfAbsent(variantId, vSym);
                                }
                            } else if (reg.decl() instanceof ProtocolDecl proto) {
                                if (proto.initialState() != null && !proto.initialState().isEmpty()) {
                                    unitSymbols.putIfAbsent(proto.initialState(),
                                        new Symbol(fullId + "." + proto.initialState(), Symbol.Kind.TYPE, proto.isPublic()));
                                }
                                for (var st : proto.states()) {
                                    unitSymbols.putIfAbsent(st,
                                        new Symbol(fullId + "." + st, Symbol.Kind.TYPE, proto.isPublic()));
                                }
                                for (var fst : proto.finalStates()) {
                                    unitSymbols.putIfAbsent(fst,
                                        new Symbol(fullId + "." + fst, Symbol.Kind.TYPE, proto.isPublic()));
                                }
                            }
                        }
                    } else {
                        diagnostics.add(Diagnostic.error(
                            "YAME-NAME-001",
                            "Unknown imported symbol: " + fullId,
                            imp.span()
                        ));
                    }
                }
            }
            for (var decl : unit.declarations()) {
                resolveDecl(decl);
            }
        }
    }

    private void registerBuiltins() {
        // Built-in value types (STDLIB-01)
        builtinSymbols.put("Int", new Symbol("Int", Symbol.Kind.TYPE, true));
        builtinSymbols.put("Long", new Symbol("Long", Symbol.Kind.TYPE, true));
        builtinSymbols.put("Bool", new Symbol("Bool", Symbol.Kind.TYPE, true));
        builtinSymbols.put("Byte", new Symbol("Byte", Symbol.Kind.TYPE, true));
        builtinSymbols.put("Float", new Symbol("Float", Symbol.Kind.TYPE, true));
        builtinSymbols.put("Double", new Symbol("Double", Symbol.Kind.TYPE, true));
        builtinSymbols.put("String", new Symbol("String", Symbol.Kind.TYPE, true));
        builtinSymbols.put("Unit", new Symbol("Unit", Symbol.Kind.TYPE, true));

        // Generic types (STDLIB-02, STDLIB-03, STDLIB-04)
        builtinSymbols.put("Result", new Symbol("Result", Symbol.Kind.TYPE, true));
        builtinSymbols.put("Option", new Symbol("Option", Symbol.Kind.TYPE, true));
        builtinSymbols.put("List", new Symbol("List", Symbol.Kind.TYPE, true));
        builtinSymbols.put("Map", new Symbol("Map", Symbol.Kind.TYPE, true));

        // Standard error types and variants (STDLIB-07)
        builtinSymbols.put("AdapterError", new Symbol("AdapterError", Symbol.Kind.TYPE, true));
        builtinSymbols.put("OverflowError", new Symbol("OverflowError", Symbol.Kind.TYPE, true));
        builtinSymbols.put("IntOverflow", new Symbol("OverflowError.IntOverflow", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("OverflowError.IntOverflow", new Symbol("OverflowError.IntOverflow", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("LongOverflow", new Symbol("OverflowError.LongOverflow", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("OverflowError.LongOverflow", new Symbol("OverflowError.LongOverflow", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("RangeError", new Symbol("RangeError", Symbol.Kind.TYPE, true));
        builtinSymbols.put("OutOfRange", new Symbol("RangeError.OutOfRange", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("RangeError.OutOfRange", new Symbol("RangeError.OutOfRange", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("IndexError", new Symbol("IndexError", Symbol.Kind.TYPE, true));
        builtinSymbols.put("IndexOutOfBounds", new Symbol("IndexError.IndexOutOfBounds", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("IndexError.IndexOutOfBounds", new Symbol("IndexError.IndexOutOfBounds", Symbol.Kind.CONSTRUCTOR, true));

        // Built-in constructors (STDLIB-02, STDLIB-03)
        builtinSymbols.put("Ok", new Symbol("Ok", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("Result.Ok", new Symbol("Ok", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("Err", new Symbol("Err", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("Result.Err", new Symbol("Err", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("Some", new Symbol("Some", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("Option.Some", new Symbol("Some", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("None", new Symbol("None", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("Option.None", new Symbol("None", Symbol.Kind.CONSTRUCTOR, true));

        // List constructors (STDLIB-04)
        builtinSymbols.put("Nil", new Symbol("Nil", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("Cons", new Symbol("Cons", Symbol.Kind.CONSTRUCTOR, true));
        builtinSymbols.put("listOf", new Symbol("listOf", Symbol.Kind.FUNCTION, true));

        // Checked arithmetic functions (STDLIB-07)
        builtinSymbols.put("checkedAdd", new Symbol("checkedAdd", Symbol.Kind.FUNCTION, true));
        builtinSymbols.put("checkedSub", new Symbol("checkedSub", Symbol.Kind.FUNCTION, true));
        builtinSymbols.put("checkedMul", new Symbol("checkedMul", Symbol.Kind.FUNCTION, true));

        // List operations (STDLIB-08)
        builtinSymbols.put("head", new Symbol("head", Symbol.Kind.FUNCTION, true));
        builtinSymbols.put("get", new Symbol("get", Symbol.Kind.FUNCTION, true));
        builtinSymbols.put("length", new Symbol("length", Symbol.Kind.FUNCTION, true));
        builtinSymbols.put("isEmpty", new Symbol("isEmpty", Symbol.Kind.FUNCTION, true));

        // Option/Result utility functions
        builtinSymbols.put("isSome", new Symbol("isSome", Symbol.Kind.FUNCTION, true));
        builtinSymbols.put("isNone", new Symbol("isNone", Symbol.Kind.FUNCTION, true));
        builtinSymbols.put("isOk", new Symbol("isOk", Symbol.Kind.FUNCTION, true));
        builtinSymbols.put("isErr", new Symbol("isErr", Symbol.Kind.FUNCTION, true));
        builtinSymbols.put("getOrElse", new Symbol("getOrElse", Symbol.Kind.FUNCTION, true));
        builtinSymbols.put("toOption", new Symbol("toOption", Symbol.Kind.FUNCTION, true));
        builtinSymbols.put("toResult", new Symbol("toResult", Symbol.Kind.FUNCTION, true));

        // Phase 2-4 stdlib, capability, effect, and verification types
        for (String typeName : List.of(
            "Secret", "Untrusted", "Validated", "Arena", "OwnedBytes", "Bytes",
            "Slice", "Task", "MutableList", "Budget", "Pair",
            "DbRead", "DbWrite", "FsRead", "FsWrite", "Net", "PaymentWrite", "Declassify",
            "RefinementError", "ValidationError", "TaskError", "ScopeError", "MathInt"
        )) {
            builtinSymbols.put(typeName, new Symbol(typeName, Symbol.Kind.TYPE, true));
        }

        // Phase 2-4 stdlib functions and error constructors
        for (String fnName : List.of(
            "refine", "declassify", "validate", "close", "split", "spend", "join",
            "alloc", "slice", "sliceExact", "len", "map", "filter", "push", "pop", "assert"
        )) {
            builtinSymbols.put(fnName, new Symbol(fnName, Symbol.Kind.FUNCTION, true));
        }
    }

    private void registerPkgSymbol(String simpleName, String id, Symbol sym, TopLevelDecl decl) {
        Map<String, Symbol> pkgMap = packageSymbols.computeIfAbsent(currentModule, _ -> new HashMap<>());
        pkgMap.put(simpleName, sym);
        pkgMap.put(id, sym);
        qualifiedSymbols.put(id, new RegisteredSymbol(sym, currentModule, decl));
    }

    private void registerTopLevel(TopLevelDecl decl) {
        switch (decl) {
            case FnDecl fn -> {
                String id = qualify(currentModule, fn.name());
                registerPkgSymbol(fn.name(), id, new Symbol(id, Symbol.Kind.FUNCTION, fn.isPublic()), fn);
            }
            case DataDecl data -> {
                String id = qualify(currentModule, data.name());
                registerPkgSymbol(data.name(), id, new Symbol(id, Symbol.Kind.TYPE, data.isPublic()), data);
            }
            case RecordDecl record -> {
                String id = qualify(currentModule, record.name());
                registerPkgSymbol(record.name(), id, new Symbol(id, Symbol.Kind.TYPE, record.isPublic()), record);
            }
            case EnumDecl enumDecl -> {
                String id = qualify(currentModule, enumDecl.name());
                registerPkgSymbol(enumDecl.name(), id, new Symbol(id, Symbol.Kind.TYPE, enumDecl.isPublic()), enumDecl);
                Map<String, Symbol> pkgMap = packageSymbols.computeIfAbsent(currentModule, _ -> new HashMap<>());
                for (var variant : enumDecl.variants()) {
                    String variantId = id + "." + variant.name();
                    var sym = new Symbol(variantId, Symbol.Kind.CONSTRUCTOR, enumDecl.isPublic());
                    pkgMap.put(variant.name(), sym);
                    pkgMap.put(enumDecl.name() + "." + variant.name(), sym);
                    pkgMap.put(variantId, sym);
                    qualifiedSymbols.put(variantId, new RegisteredSymbol(sym, currentModule, enumDecl));
                }
            }
            case TypeAliasDecl alias -> {
                String id = qualify(currentModule, alias.name());
                registerPkgSymbol(alias.name(), id, new Symbol(id, Symbol.Kind.TYPE, alias.isPublic()), alias);
            }
            case ProtocolDecl protocol -> {
                String id = qualify(currentModule, protocol.name());
                registerPkgSymbol(protocol.name(), id, new Symbol(id, Symbol.Kind.TYPE, protocol.isPublic()), protocol);
                Map<String, Symbol> pkgMap = packageSymbols.computeIfAbsent(currentModule, _ -> new HashMap<>());
                if (protocol.initialState() != null && !protocol.initialState().isEmpty()) {
                    pkgMap.putIfAbsent(protocol.initialState(),
                        new Symbol(id + "." + protocol.initialState(), Symbol.Kind.TYPE, protocol.isPublic()));
                }
                for (var st : protocol.states()) {
                    pkgMap.putIfAbsent(st, new Symbol(id + "." + st, Symbol.Kind.TYPE, protocol.isPublic()));
                }
                for (var fst : protocol.finalStates()) {
                    pkgMap.putIfAbsent(fst, new Symbol(id + "." + fst, Symbol.Kind.TYPE, protocol.isPublic()));
                }
            }
            case SpecFnDecl specFn -> {
                String id = qualify(currentModule, specFn.name());
                registerPkgSymbol(specFn.name(), id, new Symbol(id, Symbol.Kind.FUNCTION, specFn.isPublic()), specFn);
            }
            case LemmaDecl lemma -> {
                String id = qualify(currentModule, lemma.name());
                registerPkgSymbol(lemma.name(), id, new Symbol(id, Symbol.Kind.FUNCTION, lemma.isPublic()), lemma);
            }
        }
    }
    
    private void resolveDecl(TopLevelDecl decl) {
        switch (decl) {
            case FnDecl fn -> resolveFn(fn);
            case DataDecl data -> resolveData(data);
            case RecordDecl record -> resolveRecord(record);
            case EnumDecl enumDecl -> resolveEnum(enumDecl);
            case TypeAliasDecl alias -> resolveTypeAlias(alias);
            case ProtocolDecl protocol -> resolveProtocol(protocol);
            case SpecFnDecl specFn -> resolveSpecFn(specFn);
            case LemmaDecl lemma -> resolveLemma(lemma);
        }
    }
    
    private void resolveRecord(RecordDecl record) {
        pushScope();
        for (var param : record.params()) {
            if (param.type() instanceof RefinedTypeExpr ref && ref.binderName() == null) {
                addLocal(param.name(), new Symbol(param.name(), Symbol.Kind.VARIABLE, false));
            }
            resolveType(param.type());
            addLocal(param.name(), new Symbol(param.name(), Symbol.Kind.VARIABLE, false));
        }
        popScope();
    }
    
    private void resolveFn(FnDecl fn) {
        pushScope();
        
        // Left-to-right sequential parameter scope for dependent parameter bounds
        for (var param : fn.params()) {
            if (param.type() instanceof RefinedTypeExpr ref && ref.binderName() == null) {
                addLocal(param.name(), new Symbol(param.name(), Symbol.Kind.VARIABLE, false));
            }
            resolveType(param.type());
            addLocal(param.name(), new Symbol(param.name(), Symbol.Kind.VARIABLE, false));
        }
        
        // Resolve return type
        resolveType(fn.returnType());

        // Resolve contract clauses
        for (var contract : fn.contracts()) {
            if (contract.kind() == ContractClause.Kind.ENSURES) {
                pushScope();
                addLocal("result", new Symbol("result", Symbol.Kind.VARIABLE, false));
                resolveExpr(contract.condition());
                popScope();
            } else {
                resolveExpr(contract.condition());
            }
        }
        
        // Resolve body
        if (fn.body() != null) {
            resolveBlock(fn.body());
        }
        
        popScope();
    }
    
    private void resolveData(DataDecl data) {
        for (var field : data.fields()) {
            resolveType(field.type());
        }
    }
    
    private void resolveEnum(EnumDecl enumDecl) {
        for (var variant : enumDecl.variants()) {
            for (var field : variant.fields()) {
                resolveType(field.type());
            }
        }
    }

    private void resolveTypeAlias(TypeAliasDecl alias) {
        pushScope();
        for (var tp : alias.typeParams()) {
            addLocal(tp, new Symbol(tp, Symbol.Kind.TYPE, false));
        }
        resolveType(alias.targetType());
        popScope();
    }

    private void resolveProtocol(ProtocolDecl protocol) {
        // Parent protocol and transition effects are validated by ProtocolChecker
    }

    private void resolveSpecFn(SpecFnDecl specFn) {
        pushScope();
        for (var param : specFn.params()) {
            resolveType(param.type());
            addLocal(param.name(), new Symbol(param.name(), Symbol.Kind.VARIABLE, false));
        }
        resolveType(specFn.returnType());
        if (specFn.body() != null) {
            resolveBlock(specFn.body());
        }
        popScope();
    }

    private void resolveLemma(LemmaDecl lemma) {
        pushScope();
        for (var param : lemma.params()) {
            resolveType(param.type());
            addLocal(param.name(), new Symbol(param.name(), Symbol.Kind.VARIABLE, false));
        }
        for (var contract : lemma.contracts()) {
            resolveExpr(contract.condition());
        }
        if (lemma.body() != null) {
            resolveBlock(lemma.body());
        }
        popScope();
    }
    
    private void resolveType(TypeExpr type) {
        if (type == null) return;
        switch (type) {
            case SimpleTypeExpr simple -> {
                if (!lookupSymbol(simple.name()) && !isAccessibleQualifiedProtocol(simple.name())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-NAME-001",
                        "Unknown type: " + simple.name(),
                        simple.span()
                    ));
                }
            }
            case GenericTypeExpr generic -> {
                if (!lookupSymbol(generic.name()) && !isAccessibleQualifiedProtocol(generic.name())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-NAME-001",
                        "Unknown type: " + generic.name(),
                        generic.span()
                    ));
                }
                if (!generic.name().equals("Budget") && !resolvesToProtocol(generic.name())) {
                    for (var arg : generic.typeArgs()) {
                        resolveType(arg);
                    }
                }
            }
            case UnitTypeExpr _ -> {} // Built-in
            case CapabilityTypeExpr cap -> resolveType(cap.inner());
            case CaptureSetTypeExpr _ -> {} // Capture targets are symbolic capability/region names
            case RefinedTypeExpr refined -> {
                resolveType(refined.baseType());
                pushScope();
                if (refined.binderName() != null) {
                    addLocal(refined.binderName(), new Symbol(refined.binderName(), Symbol.Kind.VARIABLE, false));
                }
                if (refined.predicate() != null) {
                    resolveExpr(refined.predicate());
                }
                popScope();
            }
            case RangeTypeExpr range -> {
                resolveType(range.baseType());
                if (range.lowerBound() != null) {
                    resolveExpr(range.lowerBound());
                }
                if (range.upperBound() != null) {
                    resolveExpr(range.upperBound());
                }
            }
            case FunctionTypeExpr fnType -> {
                for (var p : fnType.paramTypes()) {
                    resolveType(p);
                }
                resolveType(fnType.returnType());
            }
            case TupleTypeExpr tuple -> {
                for (var elem : tuple.elements()) {
                    resolveType(elem);
                }
            }
        }
    }
    
    private void resolveBlock(BlockExpr block) {
        pushScope();
        
        for (var stmt : block.statements()) {
            resolveStmt(stmt);
        }
        
        if (block.tailExpr() != null) {
            resolveExpr(block.tailExpr());
        }
        
        popScope();
    }
    
    private void resolveStmt(Statement stmt) {
        switch (stmt) {
            case ValStmt val -> {
                if (val.explicitType() != null) {
                    resolveType(val.explicitType());
                }
                resolveExpr(val.initializer());
                addLocal(val.name(), new Symbol(val.name(), Symbol.Kind.VARIABLE, false));
            }
            case VarStmt var -> {
                if (var.explicitType() != null) {
                    resolveType(var.explicitType());
                }
                resolveExpr(var.initializer());
                addLocal(var.name(), new Symbol(var.name(), Symbol.Kind.VARIABLE, false));
            }
            case AssignStmt assign -> {
                if (!lookupSymbol(assign.name())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-NAME-002",
                        "Unknown identifier: " + assign.name(),
                        assign.span()
                    ));
                }
                resolveExpr(assign.value());
            }
            case LetStmt let -> {
                if (let.explicitType() != null) {
                    resolveType(let.explicitType());
                }
                resolveExpr(let.initializer());
                addLocal(let.name(), new Symbol(let.name(), Symbol.Kind.VARIABLE, false));
            }
            case ExprStmt expr -> resolveExpr(expr.expr());
            case ReturnStmt ret -> {
                if (ret.value() != null) {
                    resolveExpr(ret.value());
                }
            }
            case TupleDestructureStmt destruct -> {
                for (var t : destruct.explicitTypes()) {
                    if (t != null) {
                        resolveType(t);
                    }
                }
                resolveExpr(destruct.initializer());
                for (var name : destruct.names()) {
                    addLocal(name, new Symbol(name, Symbol.Kind.VARIABLE, false));
                }
            }
            case InvariantStmt inv -> resolveExpr(inv.condition());
            case ProofStmt proof -> resolveBlock(proof.body());
            case AssumeStmt assume -> resolveExpr(assume.condition());
        }
    }
    
    private void resolveExpr(Expr expr) {
        switch (expr) {
            case LiteralExpr _ -> {}
            case IdentExpr ident -> {
                if (!lookupSymbol(ident.name())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-NAME-002",
                        "Unknown identifier: " + ident.name(),
                        ident.span()
                    ));
                }
            }
            case HoleExpr _ -> {} // Holes are allowed
            case BinaryExpr binary -> {
                resolveExpr(binary.left());
                resolveExpr(binary.right());
            }
            case UnaryExpr unary -> resolveExpr(unary.operand());
            case CallExpr call -> {
                String qCallee = extractQualifiedPath(call.callee());
                if (qCallee == null || !unitSymbols.containsKey(qCallee)) {
                    resolveExpr(call.callee());
                }
                boolean isBudgetCall = call.callee() instanceof FieldAccessExpr fa
                    && fa.object() instanceof IdentExpr id && id.name().equals("Budget");
                if (!isBudgetCall) {
                    for (var typeArg : call.typeArgs()) {
                        resolveType(typeArg);
                    }
                }
                for (var arg : call.args()) {
                    resolveExpr(arg);
                }
            }
            case FieldAccessExpr access -> {
                String qPath = extractQualifiedPath(access);
                if (qPath == null || (!unitSymbols.containsKey(qPath) && !isAccessibleQualifiedProtocol(qPath))) {
                    resolveExpr(access.object());
                }
            }
            case ConstructorExpr ctor -> {
                if (!unitSymbols.containsKey(ctor.typePath())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-NAME-003",
                        "Unknown type: " + ctor.typePath(),
                        ctor.span()
                    ));
                }
                for (var field : ctor.fields()) {
                    resolveExpr(field.value());
                }
            }
            case IfExpr ifExpr -> {
                resolveExpr(ifExpr.condition());
                resolveBlock(ifExpr.thenBranch());
                if (ifExpr.elseBranch() != null) {
                    if (ifExpr.elseBranch() instanceof BlockExpr block) {
                        resolveBlock(block);
                    } else if (ifExpr.elseBranch() instanceof IfExpr nested) {
                        resolveExpr(nested);
                    }
                }
            }
            case MatchExpr matchExpr -> {
                resolveExpr(matchExpr.scrutinee());
                for (var arm : matchExpr.arms()) {
                    resolvePattern(arm.pattern());
                    pushScope();
                    bindPatternVars(arm.pattern());
                    resolveExpr(arm.body());
                    popScope();
                }
            }
            case BlockExpr block -> resolveBlock(block);
            case PropagateExpr prop -> resolveExpr(prop.inner());
            case ParenExpr paren -> resolveExpr(paren.inner());
            case ForExpr forExpr -> {
                resolveExpr(forExpr.iterable());
                pushScope();
                addLocal(forExpr.varName(), new Symbol(forExpr.varName(), Symbol.Kind.VARIABLE, false));
                resolveBlock(forExpr.body());
                popScope();
            }
            case WhileExpr whileExpr -> {
                resolveExpr(whileExpr.condition());
                resolveBlock(whileExpr.body());
            }
            case LambdaExpr lambda -> {
                pushScope();
                for (var param : lambda.params()) {
                    resolveType(param.type());
                    addLocal(param.name(), new Symbol(param.name(), Symbol.Kind.VARIABLE, false));
                }
                resolveBlock(lambda.body());
                popScope();
            }
            case ScopeExpr scope -> resolveBlock(scope.body());
            case ForkExpr fork -> resolveBlock(fork.body());
            case ConsumeExpr consume -> resolveExpr(consume.target());
            case TupleExpr tuple -> {
                for (var elem : tuple.elements()) {
                    resolveExpr(elem);
                }
            }
        }
    }
    
    private void resolvePattern(Pattern pattern) {
        switch (pattern) {
            case WildcardPattern _ -> {}
            case LiteralPattern _ -> {}
            case BindingPattern _ -> {}
            case ConstructorPattern ctor -> {
                if (!unitSymbols.containsKey(ctor.typePath())) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-NAME-003",
                        "Unknown constructor: " + ctor.typePath(),
                        ctor.span()
                    ));
                }
                for (var field : ctor.fields()) {
                    if (field.pattern() != null) {
                        resolvePattern(field.pattern());
                    }
                }
            }
        }
    }
    
    private void bindPatternVars(Pattern pattern) {
        switch (pattern) {
            case WildcardPattern _ -> {}
            case LiteralPattern _ -> {}
            case BindingPattern binding -> 
                addLocal(binding.name(), new Symbol(binding.name(), Symbol.Kind.VARIABLE, false));
            case ConstructorPattern ctor -> {
                for (var field : ctor.fields()) {
                    if (field.pattern() != null) {
                        bindPatternVars(field.pattern());
                    } else {
                        addLocal(field.name(), new Symbol(field.name(), Symbol.Kind.VARIABLE, false));
                    }
                }
            }
        }
    }
    
    private void pushScope() {
        scopes.push(new HashMap<>());
    }
    
    private void popScope() {
        scopes.pop();
    }
    
    private void addLocal(String name, Symbol symbol) {
        if (!scopes.isEmpty()) {
            scopes.peek().put(name, symbol);
        }
    }
    
    private boolean lookupSymbol(String name) {
        // Check local scopes first
        for (var scope : scopes) {
            if (scope.containsKey(name)) {
                return true;
            }
        }
        // Check current unit scope
        return unitSymbols.containsKey(name);
    }

    private boolean isAccessibleQualifiedProtocol(String name) {
        if (name == null || !name.contains(".")) {
            return false;
        }
        RegisteredSymbol reg = qualifiedSymbols.get(name);
        return reg != null
            && reg.decl() instanceof ProtocolDecl
            && (reg.symbol().isPublic() || Objects.equals(reg.modulePath(), currentModule));
    }

    private boolean resolvesToProtocol(String name) {
        if (name == null) {
            return false;
        }
        for (var scope : scopes) {
            if (scope.containsKey(name)) {
                return false;
            }
        }
        Symbol sym = unitSymbols.get(name);
        if (sym != null) {
            RegisteredSymbol reg = qualifiedSymbols.get(sym.id());
            if (reg != null && reg.decl() instanceof ProtocolDecl) {
                return true;
            }
        }
        return isAccessibleQualifiedProtocol(name);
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
    
    public record Symbol(String id, Kind kind, boolean isPublic) {
        public enum Kind { TYPE, FUNCTION, CONSTRUCTOR, VARIABLE }
    }
}
