package com.tracewayapp.traceway.monitoring;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The operation of a SQL statement and the table it works on ({@code dbtrace.Summarize}).
 *
 * @param collection empty when the statement does not work on one named table (a subquery, no FROM)
 */
record StatementSummary(String operation, String collection) {
    private static final Set<String> STATEMENT_KEYWORDS = Set.of("SELECT", "INSERT", "UPDATE", "DELETE", "REPLACE");

    /** @param depth how many parentheses the word is in */
    private record Token(String text, int depth) {
        boolean is(String keyword) {
            return text.equalsIgnoreCase(keyword);
        }

        String upper() {
            return text.toUpperCase(Locale.ROOT);
        }

        String tableName() {
            if (text.equals("(")) {
                return "";
            }
            int start = 0;
            int end = text.length();
            while (start < end && "\"`[]".indexOf(text.charAt(start)) >= 0) {
                start++;
            }
            while (end > start && "\"`[]".indexOf(text.charAt(end - 1)) >= 0) {
                end--;
            }
            return text.substring(start, end);
        }
    }

    static StatementSummary of(String query) {
        List<Token> tokens = tokens(query);
        if (tokens.isEmpty()) {
            return new StatementSummary("QUERY", "");
        }
        if (!tokens.getFirst().is("WITH")) {
            return ofStatement(tokens);
        }
        for (int i = 1; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.depth == 0 && STATEMENT_KEYWORDS.contains(token.upper())) {
                return ofStatement(tokens.subList(i, tokens.size()));
            }
        }
        return new StatementSummary("WITH", "");
    }

    /** "{operation} {table}", as the OpenTelemetry database conventions name a span. */
    String spanName() {
        return collection.isEmpty() ? operation : operation + " " + collection;
    }

    private static StatementSummary ofStatement(List<Token> tokens) {
        String operation = tokens.getFirst().upper();
        int size = tokens.size();
        String table = switch (operation) {
            case "SELECT", "DELETE" -> tableAfter(tokens, "FROM");
            case "INSERT", "REPLACE" -> tableAfter(tokens, "INTO");
            case "UPDATE" -> size > 3 && tokens.get(1).is("OR") ? tokens.get(3).tableName()
                    : size > 1 ? tokens.get(1).tableName() : "";
            default -> size > 2 && tokens.get(1).is("TABLE") ? tokens.get(2).tableName() : "";
        };
        return new StatementSummary(operation, table);
    }

    /** A FROM over a subquery names the table the subquery reads. */
    private static String tableAfter(List<Token> tokens, String keyword) {
        int depth = 0;
        String wanted = keyword;
        for (int i = 0; i + 1 < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.depth != depth || !token.is(wanted)) {
                continue;
            }
            Token next = tokens.get(i + 1);
            if (!next.text.equals("(")) {
                return next.tableName();
            }
            wanted = "FROM";
            depth++;
            i++;
        }
        return "";
    }

    /** Words and opening parentheses, without string literals and comments. */
    private static List<Token> tokens(String query) {
        List<Token> tokens = new ArrayList<>();
        int depth = 0;
        int i = 0;
        while (i < query.length()) {
            char c = query.charAt(i);
            if (c == '\'') {
                i = afterQuoted(query, i, c);
            } else if (query.startsWith("--", i)) {
                int end = query.indexOf('\n', i);
                i = end < 0 ? query.length() : end;
            } else if (query.startsWith("/*", i)) {
                int end = query.indexOf("*/", i + 2);
                if (end < 0) {
                    return tokens;
                }
                i = end + 2;
            } else if (c == '(') {
                tokens.add(new Token("(", depth++));
                i++;
            } else if (c == ')') {
                depth = Math.max(0, depth - 1);
                i++;
            } else if (c == '"' || c == '`') {
                int end = afterQuoted(query, i, c);
                tokens.add(new Token(query.substring(i, end), depth));
                i = end;
            } else if (isWord(c)) {
                int start = i;
                while (i < query.length() && isWord(query.charAt(i))) {
                    i++;
                }
                tokens.add(new Token(query.substring(start, i), depth));
            } else {
                i++;
            }
        }
        return tokens;
    }

    private static int afterQuoted(String query, int start, char quote) {
        for (int i = start + 1; i < query.length(); i++) {
            if (query.charAt(i) != quote) {
                continue;
            }
            if (i + 1 < query.length() && query.charAt(i + 1) == quote) {
                i++;
            } else {
                return i + 1;
            }
        }
        return query.length();
    }

    private static boolean isWord(char c) {
        return c == '_' || c == '.' || c >= 0x80 || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9';
    }

    /** At most {@code max} bytes of UTF-8, cut between characters. */
    static String truncate(String text, int max) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= max) {
            return text;
        }
        int cut = max;
        while (cut > 0 && (bytes[cut] & 0xC0) == 0x80) {
            cut--;
        }
        return new String(bytes, 0, cut, StandardCharsets.UTF_8);
    }
}
