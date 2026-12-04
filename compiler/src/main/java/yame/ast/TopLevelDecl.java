package yame.ast;

public sealed interface TopLevelDecl extends Node 
    permits FnDecl, DataDecl, EnumDecl, RecordDecl, TypeAliasDecl, ProtocolDecl, SpecFnDecl, LemmaDecl {}
