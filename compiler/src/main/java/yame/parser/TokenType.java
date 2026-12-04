package yame.parser;

public enum TokenType {
    // v0.3 Keywords
    PACKAGE, IMPORT, PUBLIC, EXTERN, FN, VAL, VAR, RETURN, IF, ELSE, MATCH, CASE, 
    RECORD, ENUM, EFFECTS, FOR, YIELD, WHILE,
    TRUE, FALSE,
    
    // Valhalla foundation keywords
    IDENTITY, CLASS,
    
    // Reserved keyword that must be rejected (NULL-01)
    NULL,
    
    // Legacy v0.2 keywords (for migration diagnostics)
    MODULE, PUB, DATA, LET, MUT,
    
    // Punctuation
    LPAREN, RPAREN,     // ( )
    LBRACE, RBRACE,     // { }
    LBRACKET, RBRACKET, // [ ]
    LANGLE, RANGLE,     // < >
    COMMA, DOT, COLON, SEMICOLON,
    ARROW,              // ->
    FAT_ARROW,          // =>
    DOUBLE_COLON,       // ::
    LEFT_ARROW,         // <-
    BANG,               // !
    QUESTION,           // ?
    DOT_DOT,            // ..
    DOT_DOT_LT,         // ..<
    AT,                 // @
    
    // Operators
    PLUS, MINUS, STAR, SLASH, PERCENT,
    EQ, NE, LT, LE, GT, GE,
    AND, OR,
    ASSIGN,             // =
    
    // Literals
    INT_LITERAL, LONG_LITERAL, FLOAT_LITERAL, DOUBLE_LITERAL, STRING_LITERAL,
    
    // Identifier
    IDENT,
    
    // Special
    HOLE,               // ?name
    UNIT,               // ()
    
    // End of file
    EOF,
    
    // Error
    ERROR
}
