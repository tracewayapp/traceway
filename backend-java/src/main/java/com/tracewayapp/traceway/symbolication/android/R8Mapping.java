package com.tracewayapp.traceway.symbolication.android;

import com.tracewayapp.traceway.util.GoStrings;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The {@code mapping.txt} of an Android build: what R8 or ProGuard renamed, inlined and moved to other lines. */
final class R8Mapping {
    private static final String ARROW = " -> ";
    private static final String SOURCE_FILE = "\"id\":\"sourceFile\",\"fileName\":\"";
    private static final String SYNTHESIZED = "com.android.tools.r8.synthesized";

    /** Original names by obfuscated ones, in the byte order lookups search in. */
    private final Map<String, String> classes = new TreeMap<>(R8Mapping::compareBytes);
    private final Map<String, Map<String, List<Member>>> members = new HashMap<>();
    private final Map<String, String> sourceFiles = new HashMap<>();

    private String original = "";
    private String obfuscated = "";
    private List<Member> last = List.of();

    record Lines(long first, long last) {}

    /**
     * A method that code of an obfuscated method came from.
     *
     * @param className the original class
     * @param obfuscated the lines of the obfuscated method it covers, null for all of them
     * @param original the lines it had, null when they are not known
     * @param synthesized whether the compiler made it up
     */
    record Member(String className, String method, Lines obfuscated, Lines original, boolean synthesized) {}

    private R8Mapping() {}

    static R8Mapping parse(String text) {
        R8Mapping mapping = new R8Mapping();
        for (int start = 0; start < text.length(); ) {
            int end = text.indexOf('\n', start);
            end = end < 0 ? text.length() : end;
            if (end > start) {
                mapping.readLine(text.substring(start, end));
            }
            start = end + 1;
        }
        return mapping;
    }

    Map<String, String> classes() {
        return classes;
    }

    /** The members behind each method name of an obfuscated class. */
    Map<String, List<Member>> members(String obfuscatedClass) {
        return members.get(obfuscatedClass);
    }

    /** The source file of a class: what the mapping says, else the name of its outermost class. */
    String sourceFile(String className) {
        String known = sourceFiles.get(className);
        if (known != null) {
            return known;
        }
        String simple = className.substring(className.lastIndexOf('.') + 1);
        int nested = simple.indexOf('$');
        simple = nested < 0 ? simple : simple.substring(0, nested);
        return simple.isEmpty() ? "" : simple + ".java";
    }

    /** Orders names as their UTF-8 bytes. */
    static int compareBytes(String a, String b) {
        int length = Math.min(a.length(), b.length());
        for (int i = 0; i < length; i++) {
            char x = a.charAt(i);
            char y = b.charAt(i);
            if (x != y) {
                // Characters outside the basic plane have the longest encoding, but not the highest surrogates.
                return Character.isSurrogate(x) == Character.isSurrogate(y) ? Character.compare(x, y)
                        : Character.isSurrogate(x) ? 1 : -1;
            }
        }
        return Integer.compare(a.length(), b.length());
    }

    private void readLine(String line) {
        if (GoStrings.trimSpace(line).startsWith("#")) {
            readComment(line);
            return;
        }
        last = List.of();
        if (!isSpace(line.charAt(0))) {
            readClass(line);
        } else if (!obfuscated.isEmpty()) {
            Map<String, List<Member>> methods = members.get(obfuscated);
            R8MemberLine.parse(line, original).ifPresent(member -> {
                last = methods.computeIfAbsent(member.obfuscatedMethod(), name -> new ArrayList<>());
                last.add(member.member());
            });
        }
    }

    private void readComment(String line) {
        if (!original.isEmpty()) {
            readSourceFile(line);
        }
        if (!last.isEmpty() && line.contains(SYNTHESIZED)) {
            Member member = last.removeLast();
            last.add(new Member(member.className, member.method, member.obfuscated, member.original, true));
        }
    }

    private void readSourceFile(String line) {
        for (int at = line.indexOf(SOURCE_FILE); at >= 0; at = line.indexOf(SOURCE_FILE, at + 1)) {
            int start = at + SOURCE_FILE.length();
            int end = line.indexOf('"', start);
            if (end > start) {
                sourceFiles.put(original, line.substring(start, end));
                return;
            }
        }
    }

    /** {@code original.Name -> obfuscated:} */
    private void readClass(String line) {
        int arrow = line.indexOf(ARROW);
        int start = arrow + ARROW.length();
        if (arrow <= 0 || !line.endsWith(":") || start >= line.length() - 1) {
            return;
        }
        String from = line.substring(0, arrow);
        String to = line.substring(start, line.length() - 1);
        if (!hasSpace(from) && !hasSpace(to)) {
            original = from;
            obfuscated = to;
            classes.put(to, from);
            members.computeIfAbsent(to, name -> new HashMap<>());
        }
    }

    static boolean isSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\f' || c == '\r';
    }

    static boolean hasSpace(String text) {
        return text.chars().anyMatch(c -> isSpace((char) c));
    }
}
