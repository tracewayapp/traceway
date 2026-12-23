package com.tracewayapp.traceway.symbolication.sourcemap.js;

/**
 * Blanks out {@code import} and {@code export} statements, which the script parser refuses. The offsets of everything
 * else stay the same. Finds what these expressions match, but in linear time whatever the input:
 *
 * <pre>
 * export\s*\{[^}]*\}\s*(?:from\s*("[^"]*"|'[^']*'))?\s*;?
 * export\s+default\s
 * export\s+(const|let|var|function|class|async)\b          (keeps the declaration itself)
 * import\s*(?:[\w$*{},\s]+?from\s*)?("[^"]*"|'[^']*')\s*;?
 * </pre>
 */
final class ModuleSyntax {
    private static final String[] DECLARATIONS = {"const", "let", "var", "function", "class", "async"};

    private final byte[] text;
    private boolean changed;

    /** The last blanked statement, so a line full of them is not scanned back over and over. */
    private int blankFrom = -1;
    private int blankTo = -1;

    /** The names of the import being matched; imports without a path share them. */
    private int namesEnd = -1;
    private int namesFrom = -1;
    private boolean noMoreBraces;

    private ModuleSyntax(byte[] text) {
        this.text = text;
    }

    /** @return the bundle without module statements, or null when it has none */
    static byte[] blankOut(byte[] bundle) {
        ModuleSyntax syntax = new ModuleSyntax(bundle.clone());
        syntax.blankAll("export", syntax::exportList);
        syntax.blankAll("export", syntax::exportDefault);
        syntax.blankAll("export", syntax::exportDeclaration);
        syntax.blankAll("import", syntax::importStatement);
        return syntax.changed ? syntax.text : null;
    }

    /** What a pattern matched after its keyword; blanked up to {@code blankTo}. */
    private record Match(int end, int blankTo) {}

    @FunctionalInterface
    private interface Pattern {
        /** @return the match of the rest of the statement, or null */
        Match match(int afterKeyword);
    }

    private void blankAll(String keyword, Pattern pattern) {
        blankFrom = -1;
        blankTo = -1;
        int at = 0;
        while ((at = indexOf(keyword, at)) >= 0) {
            Match match = pattern.match(at + keyword.length());
            if (match == null) {
                at += keyword.length();
                continue;
            }
            if (isStatementStart(at)) {
                blank(at, match.blankTo);
            }
            at = match.end;
        }
    }

    private void blank(int from, int to) {
        for (int i = from; i < to; i++) {
            if (text[i] != '\n' && text[i] != '\r') {
                text[i] = ' ';
            }
        }
        blankFrom = from;
        blankTo = to;
        changed = true;
    }

    private boolean isStatementStart(int at) {
        int i = at - 1;
        while (i >= 0 && (text[i] == ' ' || text[i] == '\t')) {
            if (i < blankTo && i >= blankFrom) {
                return true;
            }
            i--;
        }
        return i < 0 || text[i] == ';' || text[i] == '}' || text[i] == '\n' || text[i] == '\r';
    }

    private Match exportList(int at) {
        int open = skipSpace(at);
        if (noMoreBraces || !isAt(open, '{')) {
            return null;
        }
        int close = indexOf('}', open);
        if (close < 0) {
            noMoreBraces = true;
            return null;
        }
        int from = skipSpace(close + 1);
        int end = startsWith(from, "from") ? quoted(skipSpace(from + "from".length())) : -1;
        return whole(end < 0 ? from : end);
    }

    private Match exportDefault(int at) {
        int word = skipSpace(at);
        int end = word + "default".length();
        return word > at && startsWith(word, "default") && end < text.length && isSpace(text[end])
                ? new Match(end + 1, end + 1) : null;
    }

    private Match exportDeclaration(int at) {
        int word = skipSpace(at);
        if (word == at) {
            return null;
        }
        for (String declaration : DECLARATIONS) {
            int end = word + declaration.length();
            if (startsWith(word, declaration) && (end == text.length || !isWord(text[end]))) {
                return new Match(end, word);
            }
        }
        return null;
    }

    /**
     * The names between {@code import} and {@code from} are a run of characters without quotes, so whatever follows the
     * last {@code from} has to be the quoted path.
     */
    private Match importStatement(int at) {
        if (at >= namesEnd) {
            findNames(at);
        }
        if (skipSpace(at) != namesEnd && namesFrom <= at) {
            return null;
        }
        int end = quoted(namesEnd);
        return end < 0 ? null : whole(end);
    }

    /** Finds where the names that start here end, and the {@code from} that ends them. */
    private void findNames(int at) {
        int end = at;
        while (end < text.length && isImportCharacter(text[end])) {
            end++;
        }
        int word = end;
        while (word > at && isSpace(text[word - 1])) {
            word--;
        }
        word -= "from".length();
        namesEnd = end;
        namesFrom = word > at && startsWith(word, "from") ? word : -1;
    }

    /** A statement that ends at {@code end}, or at the semicolon after it. */
    private Match whole(int end) {
        int semicolon = skipSpace(end);
        int to = isAt(semicolon, ';') ? semicolon + 1 : semicolon;
        return new Match(to, to);
    }

    /** @return where the quoted string at {@code at} ends, or -1 */
    private int quoted(int at) {
        if (!isAt(at, '"') && !isAt(at, '\'')) {
            return -1;
        }
        int close = indexOf((char) text[at], at + 1);
        return close < 0 ? -1 : close + 1;
    }

    private int skipSpace(int at) {
        int i = at;
        while (i < text.length && isSpace(text[i])) {
            i++;
        }
        return i;
    }

    private boolean isAt(int at, char wanted) {
        return at < text.length && text[at] == wanted;
    }

    private boolean startsWith(int at, String word) {
        if (at < 0 || at + word.length() > text.length) {
            return false;
        }
        for (int i = 0; i < word.length(); i++) {
            if (text[at + i] != word.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private int indexOf(String word, int from) {
        for (int i = from; i <= text.length - word.length(); i++) {
            if (text[i] == word.charAt(0) && startsWith(i, word)) {
                return i;
            }
        }
        return -1;
    }

    private int indexOf(char wanted, int from) {
        for (int i = from; i < text.length; i++) {
            if (text[i] == wanted) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isSpace(byte b) {
        return b == ' ' || b == '\t' || b == '\n' || b == '\f' || b == '\r';
    }

    private static boolean isWord(byte b) {
        return b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || b >= '0' && b <= '9' || b == '_';
    }

    private static boolean isImportCharacter(byte b) {
        return isWord(b) || isSpace(b) || b == '$' || b == '*' || b == '{' || b == '}' || b == ',';
    }
}
