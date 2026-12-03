package yame.diagnostic;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Deterministic redactor masking Secret values/variables/messages as "Secret(****)"
 * and stripping stack traces and environment variable leaks from diagnostics.
 */
public final class SecretRedactor {
    public static final String MASK = "Secret(****)";

    private static final String QUOTED_STRING_REGEX = "\"(?:\\\\.|[^\"\\\\])*\"";
    private static final String QUOTED_CHAR_REGEX = "'(?:\\\\.|[^'\\\\])*'";
    private static final String INTERVAL_BOUND_REGEX = "[+-]?(?:\\d+(?:\\.\\d+)?L?|inf|∞)";
    private static final String SOLVER_INTERVAL_REGEX =
        "\\[\\s*" + INTERVAL_BOUND_REGEX + "\\s*(?:,|\\.\\.<|\\.\\.)\\s*" + INTERVAL_BOUND_REGEX + "\\s*\\]";
    private static final String NONSTR_LITERAL_REGEX =
        "(?:(?:-?\\d+L?|true|false)\\b|" + QUOTED_CHAR_REGEX + "|" + SOLVER_INTERVAL_REGEX + ")";
    private static final String KEY_ASSIGN_SEP_REGEX =
        "(?:\\s*=\\s*|\\s*:\\s*|\\s*:\\s*(?:[^=:;\\n,<{})]|<(?:[^<>]|<[^>]*>)*>)++\\s*=\\s*)";

    private static final Pattern STACK_TRACE_AT_PATTERN = Pattern.compile("(?m)^\\s*at\\s+[\\w.$<>]+\\([^)]*\\)\\r?\\n?");
    private static final Pattern STACK_TRACE_MORE_PATTERN = Pattern.compile("(?m)^\\s*\\.\\.\\.\\s+\\d+\\s+more\\r?\\n?");
    private static final Pattern CAUSED_BY_PATTERN = Pattern.compile("(?m)^Caused by:\\s+.*\\r?\\n?");
    private static final Pattern SECRET_TYPED_INIT_PATTERN = Pattern.compile(
        "(Secret\\s*(?:<[^>]+>)?\\s*=\\s*)" + QUOTED_STRING_REGEX
    );
    private static final Pattern SECRET_TYPED_NONSTR_INIT_PATTERN = Pattern.compile(
        "(Secret\\s*(?:<[^>]+>)?\\s*=\\s*)(" + NONSTR_LITERAL_REGEX + ")"
    );
    private static final Pattern ENV_SECRET_QUOTED_ASSIGN_PATTERN = Pattern.compile(
        "(?i)(\\b[a-z_][a-z0-9_]*(?:secret|token|password|passwd|api_key|apikey|private_key|credential|auth)[a-z0-9_]*" + KEY_ASSIGN_SEP_REGEX + ")" + QUOTED_STRING_REGEX
    );
    private static final Pattern ENV_SECRET_ASSIGN_PATTERN = Pattern.compile(
        "(?i)\\b([a-z_][a-z0-9_]*(?:secret|token|password|passwd|api_key|apikey|private_key|credential|auth)[a-z0-9_]*)\\s*(=|:)\\s*(?:" + SOLVER_INTERVAL_REGEX + "|[^\\s,;\"'}]+)"
    );

    private SecretRedactor() {}

    public static String maskSecret(Object ignoredValue) {
        return MASK;
    }

    public static boolean isSecretVariableName(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("secret")
            || lower.contains("password")
            || lower.contains("passwd")
            || lower.contains("token")
            || lower.contains("api_key")
            || lower.contains("apikey")
            || lower.contains("private_key")
            || lower.contains("credential");
    }

    public static String redactText(String input) {
        return redactText(input, Set.of(), Set.of(), Set.of());
    }

    public static String redactText(
        String input,
        Set<String> secretKeys,
        Set<String> secretTypeNames,
        Set<String> secretLiterals
    ) {
        if (input == null) {
            return null;
        }
        String result = redactSecretWrappers(input);
        result = redactFactoryOfCalls(result, "Secret");
        result = SECRET_TYPED_INIT_PATTERN.matcher(result).replaceAll("$1\"" + MASK + "\"");
        result = SECRET_TYPED_NONSTR_INIT_PATTERN.matcher(result).replaceAll("$1" + MASK);
        if (secretTypeNames != null && !secretTypeNames.isEmpty()) {
            for (String typeName : secretTypeNames) {
                if (typeName == null || typeName.isBlank()) continue;
                if (!typeName.equals("Secret")) {
                    result = redactNamedWrappers(result, typeName);
                    result = redactFactoryOfCalls(result, typeName);
                }
                String quoted = Pattern.quote(typeName);
                result = Pattern.compile("(\\b" + quoted + "(?:\\s*<[^>]*>)?\\s*=\\s*)" + QUOTED_STRING_REGEX)
                    .matcher(result)
                    .replaceAll("$1\"" + MASK + "\"");
                result = Pattern.compile("(\\b" + quoted + "(?:\\s*<[^>]*>)?\\s*=\\s*)(" + NONSTR_LITERAL_REGEX + ")")
                    .matcher(result)
                    .replaceAll("$1" + MASK);
            }
        }
        if (secretKeys != null && !secretKeys.isEmpty()) {
            for (String key : secretKeys) {
                if (key == null || key.isBlank()) continue;
                String quoted = Pattern.quote(key);
                String assignPrefix = "(\\b" + quoted + KEY_ASSIGN_SEP_REGEX + ")";
                result = Pattern.compile(assignPrefix + QUOTED_STRING_REGEX)
                    .matcher(result)
                    .replaceAll("$1\"" + MASK + "\"");
                result = Pattern.compile(assignPrefix + "(" + NONSTR_LITERAL_REGEX + ")")
                    .matcher(result)
                    .replaceAll("$1" + MASK);
            }
        }
        if (secretLiterals != null && !secretLiterals.isEmpty()) {
            for (String lit : secretLiterals) {
                if (lit == null || lit.isEmpty()) continue;
                String escaped = escapeStringLiteral(lit);
                String unescaped = unescapeStringLiteral(lit);
                result = redactLiteralCandidate(result, escaped);
                if (!lit.equals(escaped)) {
                    result = redactLiteralCandidate(result, lit);
                }
                if (!unescaped.equals(lit) && !unescaped.equals(escaped) && !unescaped.isEmpty()) {
                    result = redactLiteralCandidate(result, unescaped);
                }
            }
        }
        result = ENV_SECRET_QUOTED_ASSIGN_PATTERN.matcher(result).replaceAll("$1\"" + MASK + "\"");
        result = ENV_SECRET_ASSIGN_PATTERN.matcher(result).replaceAll("$1$2" + MASK);
        result = STACK_TRACE_AT_PATTERN.matcher(result).replaceAll("");
        result = STACK_TRACE_MORE_PATTERN.matcher(result).replaceAll("");
        result = CAUSED_BY_PATTERN.matcher(result).replaceAll("");
        return result.stripTrailing();
    }

    private static String redactSecretWrappers(String input) {
        return redactNamedWrappers(input, "Secret");
    }

    private static String redactNamedWrappers(String input, String wrapperName) {
        if (input == null || input.isEmpty() || wrapperName == null || wrapperName.isEmpty()) {
            return input;
        }
        int nameLen = wrapperName.length();
        int len = input.length();
        StringBuilder out = null;
        int cursor = 0;
        int i = 0;
        while (i <= len - nameLen - 1) {
            if (input.regionMatches(i, wrapperName, 0, nameLen)
                && (i == 0 || !isIdentifierPart(input.charAt(i - 1)))) {
                int openIdx = i + nameLen;
                if (openIdx < len && input.charAt(openIdx) == '<') {
                    int afterGeneric = findMatchingTypeArgsEnd(input, openIdx);
                    if (afterGeneric > 0) {
                        openIdx = afterGeneric;
                    }
                }
                if (openIdx < len && input.charAt(openIdx) == '(') {
                    int closeIdx = findMatchingCloseParen(input, openIdx);
                    if (closeIdx >= 0) {
                        if (out == null) {
                            out = new StringBuilder(len);
                        }
                        out.append(input, cursor, i);
                        out.append(MASK);
                        cursor = closeIdx + 1;
                        i = cursor;
                        continue;
                    }
                }
            }
            i++;
        }
        if (out == null) {
            return input;
        }
        out.append(input, cursor, len);
        return out.toString();
    }

    private static String redactFactoryOfCalls(String input, String typeName) {
        if (input == null || input.isEmpty() || typeName == null || typeName.isEmpty()) {
            return input;
        }
        String prefix = typeName + ".of";
        int prefixLen = prefix.length();
        int len = input.length();
        StringBuilder out = null;
        int cursor = 0;
        int i = 0;
        while (i <= len - prefixLen - 1) {
            if (input.regionMatches(i, prefix, 0, prefixLen)
                && (i == 0 || !isIdentifierPart(input.charAt(i - 1)))) {
                int openIdx = i + prefixLen;
                while (openIdx < len && Character.isWhitespace(input.charAt(openIdx))) {
                    openIdx++;
                }
                if (openIdx < len && input.charAt(openIdx) == '(') {
                    int closeIdx = findMatchingCloseParen(input, openIdx);
                    if (closeIdx > openIdx) {
                        String trimmed = input.substring(openIdx + 1, closeIdx).trim();
                        if (!trimmed.isEmpty() && !trimmed.equals(MASK) && !trimmed.equals("\"" + MASK + "\"")) {
                            if (out == null) {
                                out = new StringBuilder(len);
                            }
                            out.append(input, cursor, openIdx + 1);
                            out.append(isSingleQuotedString(trimmed) ? "\"" + MASK + "\"" : MASK);
                            out.append(')');
                            cursor = closeIdx + 1;
                            i = cursor;
                            continue;
                        }
                    }
                }
            }
            i++;
        }
        if (out == null) {
            return input;
        }
        out.append(input, cursor, len);
        return out.toString();
    }

    private static int findMatchingTypeArgsEnd(String input, int openAngleIdx) {
        int len = input.length();
        int depth = 1;
        for (int j = openAngleIdx + 1; j < len; j++) {
            char c = input.charAt(j);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                depth--;
                if (depth == 0) {
                    return j + 1;
                }
            } else if (!(Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == ',' || c == ' '
                || c == '[' || c == ']' || c == '?')) {
                return -1;
            }
        }
        return -1;
    }

    private static int findMatchingCloseParen(String input, int openParenIdx) {
        int len = input.length();
        int depth = 1;
        boolean inDoubleQuote = false;
        for (int j = openParenIdx + 1; j < len; j++) {
            char c = input.charAt(j);
            if (inDoubleQuote) {
                if (c == '\\') {
                    j++;
                } else if (c == '"') {
                    inDoubleQuote = false;
                }
            } else {
                if (c == '"') {
                    inDoubleQuote = true;
                } else if (c == '\'') {
                    if (j + 3 < len && input.charAt(j + 1) == '\\' && input.charAt(j + 3) == '\'') {
                        j += 3;
                    } else if (j + 2 < len && input.charAt(j + 1) != '\\' && input.charAt(j + 1) != '\'' && input.charAt(j + 2) == '\'') {
                        j += 2;
                    }
                } else if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                    if (depth == 0) {
                        return j;
                    }
                }
            }
        }
        return -1;
    }

    private static boolean isIdentifierPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static boolean isSingleQuotedString(String s) {
        if (s.length() < 2 || s.charAt(0) != '"' || s.charAt(s.length() - 1) != '"') {
            return false;
        }
        for (int i = 1; i < s.length() - 1; i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                if (i + 1 >= s.length() - 1) {
                    return false;
                }
                i++;
            } else if (c == '"') {
                return false;
            }
        }
        return true;
    }

    private static String redactLiteralCandidate(String result, String candidate) {
        if (candidate == null || candidate.isEmpty()) {
            return result;
        }
        result = result.replace("\"" + candidate + "\"", "\"" + MASK + "\"");
        if (candidate.length() >= 6) {
            result = result.replace(candidate, MASK);
        }
        return result;
    }

    private static String escapeStringLiteral(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String unescapeStringLiteral(String s) {
        if (s.indexOf('\\') < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(++i);
                switch (next) {
                    case '\\' -> sb.append('\\');
                    case '"' -> sb.append('"');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    default -> {
                        sb.append('\\');
                        sb.append(next);
                    }
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean matchesSecretLiteral(String val, Set<String> secretLiterals) {
        if (val == null || secretLiterals == null || secretLiterals.isEmpty()) {
            return false;
        }
        for (String lit : secretLiterals) {
            if (lit == null || lit.isEmpty()) continue;
            String escaped = escapeStringLiteral(lit);
            String unescaped = unescapeStringLiteral(lit);
            if (val.equals(lit) || val.equals(escaped) || val.equals(unescaped)
                || val.equals("\"" + lit + "\"") || val.equals("\"" + escaped + "\"")
                || val.equals("\"" + unescaped + "\"")) {
                return true;
            }
        }
        return false;
    }

    public static Map<String, String> redactState(Map<String, String> state, Set<String> secretKeys) {
        return redactState(state, secretKeys, Set.of(), Set.of());
    }

    public static Map<String, String> redactState(
        Map<String, String> state,
        Set<String> secretKeys,
        Set<String> secretTypeNames,
        Set<String> secretLiterals
    ) {
        if (state == null || state.isEmpty()) {
            return Map.of();
        }
        Map<String, String> redacted = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : state.entrySet()) {
            String key = entry.getKey();
            String val = entry.getValue();
            boolean isSecretKey = (secretKeys != null && secretKeys.contains(key)) || isSecretVariableName(key);
            if (isSecretKey || matchesSecretLiteral(val, secretLiterals)) {
                redacted.put(key, MASK);
            } else {
                String redactedVal = redactText(val, secretKeys, secretTypeNames, secretLiterals);
                redacted.put(key, redactedVal != null ? redactedVal : "");
            }
        }
        return Map.copyOf(redacted);
    }

    public static SolverDiagnosis redactSolverDiagnosis(SolverDiagnosis diagnosis, Set<String> secretKeys) {
        return redactSolverDiagnosis(diagnosis, secretKeys, Set.of(), Set.of());
    }

    public static SolverDiagnosis redactSolverDiagnosis(
        SolverDiagnosis diagnosis,
        Set<String> secretKeys,
        Set<String> secretTypeNames,
        Set<String> secretLiterals
    ) {
        if (diagnosis == null) {
            return null;
        }
        return new SolverDiagnosis(
            diagnosis.failureClass(),
            diagnosis.suggestedHintAnchor(),
            redactState(diagnosis.counterexampleState(), secretKeys, secretTypeNames, secretLiterals)
        );
    }

    public static Diagnostic redactDiagnostic(Diagnostic diagnostic) {
        return redactDiagnostic(diagnostic, Set.of(), Set.of(), Set.of());
    }

    public static Diagnostic redactDiagnostic(Diagnostic diagnostic, Set<String> secretKeys) {
        return redactDiagnostic(diagnostic, secretKeys, Set.of(), Set.of());
    }

    public static Diagnostic redactDiagnostic(
        Diagnostic diagnostic,
        Set<String> secretKeys,
        Set<String> secretTypeNames,
        Set<String> secretLiterals
    ) {
        if (diagnostic == null) {
            return null;
        }
        List<DerivationStep> redactedTrace = diagnostic.derivationTrace().stream()
            .map(step -> new DerivationStep(
                step.step(),
                step.span(),
                redactText(step.exprSnippet(), secretKeys, secretTypeNames, secretLiterals),
                redactText(step.reason(), secretKeys, secretTypeNames, secretLiterals)
            ))
            .toList();
        List<Suggestion> redactedSuggestions = diagnostic.suggestions().stream()
            .map(s -> new Suggestion(
                s.kind(),
                redactText(s.message(), secretKeys, secretTypeNames, secretLiterals),
                s.applicability(),
                redactText(s.replacement(), secretKeys, secretTypeNames, secretLiterals)
            ))
            .toList();
        return new Diagnostic(
            diagnostic.id(),
            diagnostic.severity(),
            diagnostic.certainty(),
            redactText(diagnostic.message(), secretKeys, secretTypeNames, secretLiterals),
            diagnostic.primarySpan(),
            diagnostic.symbolId(),
            diagnostic.expected(),
            diagnostic.actual(),
            diagnostic.related(),
            redactedSuggestions,
            redactText(diagnostic.exprSnippet(), secretKeys, secretTypeNames, secretLiterals),
            redactedTrace,
            diagnostic.obligationId(),
            redactSolverDiagnosis(diagnostic.solverDiagnosis(), secretKeys, secretTypeNames, secretLiterals)
        );
    }
}
