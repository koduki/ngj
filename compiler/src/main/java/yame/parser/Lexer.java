package yame.parser;

import yame.diagnostic.SourceSpan;
import yame.diagnostic.Diagnostic;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class Lexer {
    private final String source;
    private final String fileName;
    private final int[] charToUtf8Byte;
    private int pos = 0;
    private int line = 1;
    private int column = 1;
    private final List<Diagnostic> diagnostics = new ArrayList<>();
    
    private static final Map<String, TokenType> KEYWORDS = Map.ofEntries(
        // v0.3 keywords
        Map.entry("package", TokenType.PACKAGE),
        Map.entry("import", TokenType.IMPORT),
        Map.entry("public", TokenType.PUBLIC),
        Map.entry("extern", TokenType.EXTERN),
        Map.entry("fn", TokenType.FN),
        Map.entry("val", TokenType.VAL),
        Map.entry("var", TokenType.VAR),
        Map.entry("return", TokenType.RETURN),
        Map.entry("if", TokenType.IF),
        Map.entry("else", TokenType.ELSE),
        Map.entry("match", TokenType.MATCH),
        Map.entry("case", TokenType.CASE),
        Map.entry("record", TokenType.RECORD),
        Map.entry("enum", TokenType.ENUM),
        Map.entry("effects", TokenType.EFFECTS),
        Map.entry("for", TokenType.FOR),
        Map.entry("yield", TokenType.YIELD),
        Map.entry("while", TokenType.WHILE),
        Map.entry("true", TokenType.TRUE),
        Map.entry("false", TokenType.FALSE),
        // Valhalla foundation keywords
        Map.entry("identity", TokenType.IDENTITY),
        Map.entry("class", TokenType.CLASS),
        // null is a reserved keyword that must be rejected (NULL-01)
        Map.entry("null", TokenType.NULL),
        // Legacy v0.2 keywords (for migration diagnostics)
        Map.entry("module", TokenType.MODULE),
        Map.entry("pub", TokenType.PUB),
        Map.entry("data", TokenType.DATA),
        Map.entry("let", TokenType.LET),
        Map.entry("mut", TokenType.MUT)
    );
    
    public Lexer(String source, String fileName) {
        this.source = source;
        this.fileName = fileName;
        this.charToUtf8Byte = computeCharToUtf8Byte(source);
    }

    private static int[] computeCharToUtf8Byte(String source) {
        int[] map = new int[source.length() + 1];
        int byteOffset = 0;
        for (int i = 0; i < source.length(); ) {
            map[i] = byteOffset;
            int cp = source.codePointAt(i);
            int charCount = Character.charCount(cp);
            int utf8Len;
            if (cp <= 0x7F) {
                utf8Len = 1;
            } else if (cp <= 0x7FF) {
                utf8Len = 2;
            } else if (cp <= 0xFFFF) {
                utf8Len = 3;
            } else {
                utf8Len = 4;
            }
            if (charCount == 2) {
                map[i + 1] = byteOffset;
            }
            byteOffset += utf8Len;
            i += charCount;
        }
        map[source.length()] = byteOffset;
        return map;
    }
    
    public List<Diagnostic> getDiagnostics() {
        return diagnostics;
    }
    
    public Token nextToken() {
        skipWhitespaceAndComments();
        
        if (pos >= source.length()) {
            return new Token(TokenType.EOF, "", span(pos, pos));
        }
        
        int start = pos;
        char c = peek();
        
        // Identifiers and keywords
        if (isAlpha(c)) {
            return scanIdentifier();
        }
        
        // Numbers
        if (isDigit(c)) {
            return scanNumber();
        }
        
        // Strings
        if (c == '"') {
            return scanString();
        }
        
        // Hole: ?identifier
        if (c == '?' && pos + 1 < source.length() && isAlpha(source.charAt(pos + 1))) {
            return scanHole();
        }
        
        // Note: () as unit literal is handled in parser, not lexer
        // because we need to distinguish between fn main() and ()
        
        // Three-character tokens
        if (pos + 2 < source.length() && source.charAt(pos) == '.' && source.charAt(pos + 1) == '.' && source.charAt(pos + 2) == '<') {
            pos += 3;
            return new Token(TokenType.DOT_DOT_LT, "..<", span(start, pos));
        }

        // Two-character tokens
        if (pos + 1 < source.length()) {
            String two = source.substring(pos, pos + 2);
            TokenType twoType = switch (two) {
                case "->" -> TokenType.ARROW;
                case "=>" -> TokenType.FAT_ARROW;
                case "::" -> TokenType.DOUBLE_COLON;
                case "<-" -> TokenType.LEFT_ARROW;
                case "==" -> TokenType.EQ;
                case "!=" -> TokenType.NE;
                case "<=" -> TokenType.LE;
                case ">=" -> TokenType.GE;
                case "&&" -> TokenType.AND;
                case "||" -> TokenType.OR;
                case ".." -> TokenType.DOT_DOT;
                default -> null;
            };
            if (twoType != null) {
                pos += 2;
                return new Token(twoType, two, span(start, pos));
            }
        }
        
        // Single-character tokens
        pos++;
        return switch (c) {
            case '(' -> new Token(TokenType.LPAREN, "(", span(start, pos));
            case ')' -> new Token(TokenType.RPAREN, ")", span(start, pos));
            case '{' -> new Token(TokenType.LBRACE, "{", span(start, pos));
            case '}' -> new Token(TokenType.RBRACE, "}", span(start, pos));
            case '[' -> new Token(TokenType.LBRACKET, "[", span(start, pos));
            case ']' -> new Token(TokenType.RBRACKET, "]", span(start, pos));
            case '<' -> new Token(TokenType.LANGLE, "<", span(start, pos));
            case '>' -> new Token(TokenType.RANGLE, ">", span(start, pos));
            case ',' -> new Token(TokenType.COMMA, ",", span(start, pos));
            case '.' -> new Token(TokenType.DOT, ".", span(start, pos));
            case ':' -> new Token(TokenType.COLON, ":", span(start, pos));
            case ';' -> new Token(TokenType.SEMICOLON, ";", span(start, pos));
            case '+' -> new Token(TokenType.PLUS, "+", span(start, pos));
            case '-' -> new Token(TokenType.MINUS, "-", span(start, pos));
            case '*' -> new Token(TokenType.STAR, "*", span(start, pos));
            case '/' -> new Token(TokenType.SLASH, "/", span(start, pos));
            case '%' -> new Token(TokenType.PERCENT, "%", span(start, pos));
            case '=' -> new Token(TokenType.ASSIGN, "=", span(start, pos));
            case '!' -> new Token(TokenType.BANG, "!", span(start, pos));
            case '?' -> new Token(TokenType.QUESTION, "?", span(start, pos));
            case '@' -> new Token(TokenType.AT, "@", span(start, pos));
            default -> {
                diagnostics.add(Diagnostic.error(
                    "YAME-LEX-001",
                    "Unexpected character: " + c,
                    span(start, pos)
                ));
                yield new Token(TokenType.ERROR, String.valueOf(c), span(start, pos));
            }
        };
    }
    
    private Token scanIdentifier() {
        int start = pos;
        while (pos < source.length() && isAlphaNumeric(peek())) {
            pos++;
        }
        String text = source.substring(start, pos);
        TokenType type = KEYWORDS.getOrDefault(text, TokenType.IDENT);
        return new Token(type, text, span(start, pos));
    }
    
    private Token scanNumber() {
        int start = pos;
        while (pos < source.length() && isDigit(peek())) {
            pos++;
        }

        boolean isFloatingPoint = false;

        // Only consume '.' as decimal point if followed by a digit (preserves 1..10, 1..<10, and 1.toString())
        if (pos + 1 < source.length() && peek() == '.' && isDigit(source.charAt(pos + 1))) {
            isFloatingPoint = true;
            pos++; // consume '.'
            while (pos < source.length() && isDigit(peek())) {
                pos++;
            }
        }

        // Optional exponent part: ('e' | 'E') ['+' | '-'] digits
        if (pos < source.length() && (peek() == 'e' || peek() == 'E')) {
            isFloatingPoint = true;
            pos++; // consume 'e' or 'E'
            if (pos < source.length() && (peek() == '+' || peek() == '-')) {
                pos++;
            }
            if (pos >= source.length() || !isDigit(peek())) {
                // Consume any trailing suffix characters for cleaner error span
                while (pos < source.length() && isAlphaNumeric(peek())) {
                    pos++;
                }
                String badText = source.substring(start, pos);
                diagnostics.add(Diagnostic.error(
                    "YAME-LEX-002",
                    "Malformed float/double literal exponent: " + badText,
                    span(start, pos)
                ));
                return new Token(TokenType.ERROR, badText, span(start, pos));
            }
            while (pos < source.length() && isDigit(peek())) {
                pos++;
            }
        }

        int numEnd = pos;
        boolean isLong = false;
        boolean isFloatSuffix = false;
        boolean isDoubleSuffix = false;

        if (pos < source.length()) {
            char suffix = peek();
            if (!isFloatingPoint && (suffix == 'L' || suffix == 'l')) {
                isLong = true;
                pos++;
            } else if (suffix == 'f' || suffix == 'F') {
                isFloatSuffix = true;
                isFloatingPoint = true;
                pos++;
            } else if (suffix == 'd' || suffix == 'D') {
                isDoubleSuffix = true;
                isFloatingPoint = true;
                pos++;
            }
        }

        // Reject invalid trailing suffix characters (e.g., 3.14L, 3.14g, 123x)
        if (pos < source.length() && isAlpha(peek())) {
            while (pos < source.length() && isAlphaNumeric(peek())) {
                pos++;
            }
            String badText = source.substring(start, pos);
            diagnostics.add(Diagnostic.error(
                "YAME-LEX-002",
                "Invalid number literal suffix: " + badText,
                span(start, pos)
            ));
            return new Token(TokenType.ERROR, badText, span(start, pos));
        }

        String numText = source.substring(start, numEnd);
        String fullText = source.substring(start, pos);
        try {
            if (isFloatingPoint) {
                if (isFloatSuffix) {
                    float value = Float.parseFloat(numText);
                    if (Float.isInfinite(value) || Float.isNaN(value)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-LEX-002",
                            "Float literal out of range: " + fullText,
                            span(start, pos)
                        ));
                        return new Token(TokenType.ERROR, fullText, span(start, pos));
                    }
                    return new Token(TokenType.FLOAT_LITERAL, fullText, value, span(start, pos));
                } else {
                    double value = Double.parseDouble(numText);
                    if (Double.isInfinite(value) || Double.isNaN(value)) {
                        diagnostics.add(Diagnostic.error(
                            "YAME-LEX-002",
                            "Double literal out of range: " + fullText,
                            span(start, pos)
                        ));
                        return new Token(TokenType.ERROR, fullText, span(start, pos));
                    }
                    return new Token(TokenType.DOUBLE_LITERAL, fullText, value, span(start, pos));
                }
            } else if (isLong) {
                long value = Long.parseLong(numText);
                return new Token(TokenType.LONG_LITERAL, fullText, value, span(start, pos));
            } else {
                int value = Integer.parseInt(numText);
                return new Token(TokenType.INT_LITERAL, numText, value, span(start, pos));
            }
        } catch (NumberFormatException e) {
            diagnostics.add(Diagnostic.error(
                "YAME-LEX-002",
                "Invalid number literal: " + fullText,
                span(start, pos)
            ));
            return new Token(TokenType.ERROR, fullText, span(start, pos));
        }
    }
    
    private Token scanString() {
        int start = pos;
        pos++; // skip opening quote
        
        var sb = new StringBuilder();
        while (pos < source.length() && peek() != '"') {
            if (peek() == '\\') {
                pos++;
                if (pos >= source.length()) break;
                char escaped = switch (peek()) {
                    case 'n' -> '\n';
                    case 'r' -> '\r';
                    case 't' -> '\t';
                    case '\\' -> '\\';
                    case '"' -> '"';
                    case 'u' -> {
                        pos++;
                        if (pos + 4 <= source.length()) {
                            String hex = source.substring(pos, pos + 4);
                            pos += 3;
                            yield (char) Integer.parseInt(hex, 16);
                        }
                        yield '?';
                    }
                    default -> peek();
                };
                sb.append(escaped);
            } else if (peek() == '\n') {
                diagnostics.add(Diagnostic.error(
                    "YAME-LEX-003",
                    "Unterminated string literal",
                    span(start, pos)
                ));
                break;
            } else {
                sb.append(peek());
            }
            pos++;
        }
        
        if (pos < source.length() && peek() == '"') {
            pos++;
        }
        
        return new Token(TokenType.STRING_LITERAL, source.substring(start, pos), sb.toString(), span(start, pos));
    }
    
    private Token scanHole() {
        int start = pos;
        pos++; // skip ?
        
        while (pos < source.length() && isAlphaNumeric(peek())) {
            pos++;
        }
        
        String text = source.substring(start, pos);
        String name = text.substring(1); // remove leading ?
        return new Token(TokenType.HOLE, text, name, span(start, pos));
    }
    
    private void skipWhitespaceAndComments() {
        while (pos < source.length()) {
            char c = peek();
            if (c == ' ' || c == '\t' || c == '\r') {
                pos++;
            } else if (c == '\n') {
                pos++;
                line++;
                column = 1;
            } else if (c == '/' && pos + 1 < source.length()) {
                if (source.charAt(pos + 1) == '/') {
                    // Line comment
                    while (pos < source.length() && peek() != '\n') {
                        pos++;
                    }
                } else if (source.charAt(pos + 1) == '*') {
                    // Block comment
                    pos += 2;
                    while (pos + 1 < source.length() && 
                           !(source.charAt(pos) == '*' && source.charAt(pos + 1) == '/')) {
                        if (peek() == '\n') line++;
                        pos++;
                    }
                    if (pos + 1 < source.length()) {
                        pos += 2;
                    }
                } else {
                    break;
                }
            } else {
                break;
            }
        }
    }
    
    private char peek() {
        return source.charAt(pos);
    }
    
    private boolean isAlpha(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }
    
    private boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }
    
    private boolean isAlphaNumeric(char c) {
        return isAlpha(c) || isDigit(c);
    }
    
    private SourceSpan span(int start, int end) {
        int s = Math.max(0, Math.min(start, source.length()));
        int e = Math.max(s, Math.min(end, source.length()));
        return new SourceSpan(fileName, charToUtf8Byte[s], charToUtf8Byte[e]);
    }
}
