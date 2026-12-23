package com.tracewayapp.traceway.mcp.text;

import java.util.ArrayList;
import java.util.List;

/** Splits the simple command lines the knowledge shows the way a shell would. */
final class ShellWords {
    private ShellWords() {}

    /** The words, or null for anything beyond them: pipes, variables, substitutions, redirections, {@code [optional]} parts. */
    static List<String> split(String line) {
        List<String> words = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        boolean inWord = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            switch (c) {
                case ' ', '\t' -> {
                    if (inWord) {
                        words.add(word.toString());
                        word.setLength(0);
                        inWord = false;
                    }
                }
                case '"', '\'' -> {
                    int end = line.indexOf(c, i + 1);
                    if (end < 0) {
                        return null;
                    }
                    String quoted = line.substring(i + 1, end);
                    if (c == '"' && (quoted.indexOf('$') >= 0 || quoted.indexOf('`') >= 0)) {
                        return null;
                    }
                    word.append(quoted);
                    inWord = true;
                    i = end;
                }
                case '|', '$', '`', ';', '&', '(', ')', '[', ']', '{', '}', '\\' -> {
                    return null;
                }
                default -> {
                    if (c == '>' && word.indexOf("<") < 0) {
                        return null;
                    }
                    word.append(c);
                    inWord = true;
                }
            }
        }
        if (inWord) {
            words.add(word.toString());
        }
        return words;
    }
}
