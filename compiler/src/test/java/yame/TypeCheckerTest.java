package yame;

import yame.parser.*;
import yame.typechecker.*;
import yame.diagnostic.*;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

class TypeCheckerTest {
    
    private CheckResult check(String source) throws Exception {
        var lexer = new Lexer(source, "test.yame");
        var parser = new Parser(lexer);
        var unit = parser.parse();
        
        var compiler = new Compiler();
        return compiler.check(java.util.List.of());
    }
    
    @Test
    void detectTypeMismatch() throws Exception {
        var source = """
            package test.mismatch;
            
            public fn test() -> Int effects() {
                return "hello";
            }
            """;
        
        var lexer = new Lexer(source, "test.yame");
        var parser = new Parser(lexer);
        var unit = parser.parse();
        
        var typeChecker = new TypeChecker();
        typeChecker.check(unit);
        
        var diagnostics = typeChecker.getDiagnostics();
        assertTrue(diagnostics.stream()
            .anyMatch(d -> d.id().equals("YAME-TYPE-001")));
    }

    @Test
    void detectMissingReturn() throws Exception {
        var source = """
            package test.missingreturn;
            
            public fn test() -> Int effects() {
                42
            }
            """;
        
        var lexer = new Lexer(source, "test.yame");
        var parser = new Parser(lexer);
        var unit = parser.parse();
        
        var typeChecker = new TypeChecker();
        typeChecker.check(unit);
        
        var diagnostics = typeChecker.getDiagnostics();
        assertTrue(diagnostics.stream()
            .anyMatch(d -> d.id().equals("YAME-RETURN-001")));
    }
    
    @Test
    void detectNonExhaustiveMatch() throws Exception {
        var source = """
            package test.nonexhaust;
            
            public enum Status { Ok(), Pending(), Error() }
            
            public fn test(s: Status) -> Int effects() {
                return match (s) {
                    case Ok() => { 1 },
                    case Pending() => { 2 }
                };
            }
            """;
        
        var lexer = new Lexer(source, "test.yame");
        var parser = new Parser(lexer);
        var unit = parser.parse();
        
        var typeChecker = new TypeChecker();
        typeChecker.check(unit);
        
        var diagnostics = typeChecker.getDiagnostics();
        assertTrue(diagnostics.stream()
            .anyMatch(d -> d.id().equals("YAME-MATCH-001")));
    }
    
    @Test
    void detectUnknownType() throws Exception {
        var source = """
            package test.unknown;
            
            public fn test() -> UnknownType effects() {
                return 42;
            }
            """;
        
        var lexer = new Lexer(source, "test.yame");
        var parser = new Parser(lexer);
        var unit = parser.parse();
        
        var resolver = new NameResolver();
        resolver.resolve(unit);
        
        var diagnostics = resolver.getDiagnostics();
        assertTrue(diagnostics.stream()
            .anyMatch(d -> d.id().equals("YAME-NAME-001")));
    }
    
    @Test
    void detectHoleAsIncomplete() throws Exception {
        var source = """
            package test.hole;
            
            public fn calculate() -> Int effects() {
                return ?todo;
            }
            """;
        
        var lexer = new Lexer(source, "test.yame");
        var parser = new Parser(lexer);
        var unit = parser.parse();
        
        var typeChecker = new TypeChecker();
        typeChecker.check(unit);
        
        var diagnostics = typeChecker.getDiagnostics();
        assertTrue(diagnostics.stream()
            .anyMatch(d -> d.id().equals("YAME-HOLE-001")));
    }
    
    @Test
    void allowPureBodyWithinEffectBound() throws Exception {
        var source = """
            package test.effect;
            
            public fn read() -> String effects(FsRead) {
                return "content";
            }
            """;
        
        var lexer = new Lexer(source, "test.yame");
        var parser = new Parser(lexer);
        var unit = parser.parse();
        
        var typeChecker = new TypeChecker();
        typeChecker.check(unit);
        
        var diagnostics = typeChecker.getDiagnostics();
        assertFalse(diagnostics.stream()
            .anyMatch(d -> d.id().equals("YAME-EFFECT-001")));
    }

    @Test
    void rejectEffectExceedingBound() throws Exception {
        var source = """
            package test.effect;
            
            public fn read() -> String effects(FsRead) {
                return "content";
            }
            
            public fn pureCaller() -> String effects() {
                return read();
            }
            """;
        
        var lexer = new Lexer(source, "test.yame");
        var parser = new Parser(lexer);
        var unit = parser.parse();
        
        var typeChecker = new TypeChecker();
        typeChecker.check(unit);
        
        var diagnostics = typeChecker.getDiagnostics();
        assertTrue(diagnostics.stream()
            .anyMatch(d -> d.id().equals("YAME-EFFECT-001")));
    }
    
    @Test
    void detectArithmeticTypeMismatch() throws Exception {
        var source = """
            package test.arith;
            
            public fn test() -> Int effects() {
                return 1 + "hello";
            }
            """;
        
        var lexer = new Lexer(source, "test.yame");
        var parser = new Parser(lexer);
        var unit = parser.parse();
        
        var typeChecker = new TypeChecker();
        typeChecker.check(unit);
        
        var diagnostics = typeChecker.getDiagnostics();
        assertTrue(diagnostics.stream()
            .anyMatch(d -> d.id().startsWith("YAME-TYPE-")));
    }
    
    @Test
    void detectLogicTypeMismatch() throws Exception {
        var source = """
            package test.logic;
            
            public fn test() -> Bool effects() {
                return 1 && true;
            }
            """;
        
        var lexer = new Lexer(source, "test.yame");
        var parser = new Parser(lexer);
        var unit = parser.parse();
        
        var typeChecker = new TypeChecker();
        typeChecker.check(unit);
        
        var diagnostics = typeChecker.getDiagnostics();
        assertTrue(diagnostics.stream()
            .anyMatch(d -> d.id().equals("YAME-TYPE-007")));
    }
}
