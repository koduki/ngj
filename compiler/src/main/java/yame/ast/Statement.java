package yame.ast;

import yame.diagnostic.SourceSpan;

public sealed interface Statement extends Node
    permits ValStmt, VarStmt, AssignStmt, ExprStmt, LetStmt, ReturnStmt,
            TupleDestructureStmt, InvariantStmt, ProofStmt, AssumeStmt {}
