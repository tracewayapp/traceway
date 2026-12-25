package com.tracewayapp.traceway.services.email;

import com.tracewayapp.traceway.util.IpAddresses;
import java.util.ArrayList;
import java.util.List;

/** An address of a mail header, with its display name (RFC 5322). */
public record MailAddress(String name, String address) {
    /** The one address in {@code raw}, or null when it is malformed or not a single one. */
    public static MailAddress parse(String raw) {
        try {
            Parser p = new Parser(raw);
            List<MailAddress> found = p.address(true);
            p.skipCfws();
            return p.empty() && found.size() == 1 ? found.getFirst() : null;
        } catch (Malformed e) {
            return null;
        }
    }

    /** {@code (*mail.Address).String()}: the form of a header. */
    @Override
    public String toString() {
        int at = address.lastIndexOf('@');
        String local = at < 0 ? address : address.substring(0, at);
        String domain = at < 0 ? "" : address.substring(at + 1);
        String s = "<" + (needsQuotes(local) ? quote(local) : local) + "@" + domain + ">";
        if (name.isEmpty()) {
            return s;
        }
        if (name.chars().allMatch(c -> (c >= '!' && c <= '~') || c == ' ' || c == '\t')) {
            return quote(name) + " " + s;
        }
        if (name.chars().anyMatch(c -> "\"#$%&'(),.:;<>@[]^`{|}~".indexOf(c) >= 0)) {
            return Mime.bEncode(name) + " " + s;
        }
        return Mime.qEncode(name) + " " + s;
    }

    private static boolean needsQuotes(String local) {
        for (int i = 0; i < local.length(); i++) {
            char c = local.charAt(i);
            if (atext(c, false) || (c == '.' && i > 0 && local.charAt(i - 1) != '.' && i < local.length() - 1)) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (qtext(c) || c == ' ' || c == '\t') {
                b.append(c);
            } else if (vchar(c)) {
                b.append('\\').append(c);
            }
        }
        return b.append('"').toString();
    }

    private static boolean vchar(char c) {
        return (c >= '!' && c <= '~') || c >= 0x80;
    }

    private static boolean qtext(char c) {
        return c != '\\' && c != '"' && vchar(c);
    }

    private static boolean atext(char c, boolean dot) {
        return c == '.' ? dot : "()<>[]:;@\\,\"".indexOf(c) < 0 && vchar(c);
    }

    private static final class Malformed extends Exception {
        Malformed() {
            super(null, null, false, false);
        }
    }

    private static final class Parser {
        private final String s;
        private int i;

        Parser(String s) {
            this.s = s;
        }

        boolean empty() {
            return i >= s.length();
        }

        private boolean at(char c) {
            return !empty() && s.charAt(i) == c;
        }

        private boolean take(char c) {
            if (!at(c)) {
                return false;
            }
            i++;
            return true;
        }

        private void expect(boolean ok) throws Malformed {
            if (!ok) {
                throw new Malformed();
            }
        }

        private void skipSpace() {
            while (at(' ') || at('\t')) {
                i++;
            }
        }

        void skipCfws() throws Malformed {
            skipSpace();
            while (take('(')) {
                comment();
                skipSpace();
            }
        }

        List<MailAddress> address(boolean groups) throws Malformed {
            skipSpace();
            expect(!empty());
            int start = i;
            String spec;
            try {
                spec = addrSpec();
            } catch (Malformed e) {
                i = start;
                spec = null;
            }
            if (spec != null) {
                String display = "";
                skipSpace();
                if (take('(')) {
                    display = displayComment();
                }
                return List.of(new MailAddress(display, spec));
            }
            String display = at('<') ? "" : phrase();
            skipSpace();
            if (groups && take(':')) {
                return group();
            }
            expect(take('<'));
            spec = addrSpec();
            expect(take('>'));
            return List.of(new MailAddress(display, spec));
        }

        private List<MailAddress> group() throws Malformed {
            List<MailAddress> out = new ArrayList<>();
            skipSpace();
            if (take(';')) {
                skipCfws();
                return out;
            }
            while (true) {
                skipSpace();
                out.addAll(address(false));
                skipCfws();
                if (take(';')) {
                    skipCfws();
                    return out;
                }
                expect(take(','));
            }
        }

        private String addrSpec() throws Malformed {
            skipSpace();
            expect(!empty());
            String local;
            if (at('"')) {
                local = quotedString();
                expect(!local.isEmpty());
            } else {
                local = atom(false);
            }
            expect(take('@'));
            skipSpace();
            expect(!empty());
            return local + "@" + (at('[') ? domainLiteral() : atom(false));
        }

        private String phrase() throws Malformed {
            List<String> words = new ArrayList<>();
            StringBuilder encoded = new StringBuilder();
            boolean failed = false;
            while (true) {
                if (!words.isEmpty()) {
                    skipCfws();
                }
                skipSpace();
                if (empty()) {
                    break;
                }
                String word;
                boolean isEncoded = false;
                try {
                    if (at('"')) {
                        word = quotedString();
                    } else {
                        word = atom(true);
                        try {
                            String decoded = Mime.decodeWord(word);
                            isEncoded = decoded != null;
                            word = isEncoded ? decoded : word;
                        } catch (Mime.CharsetException e) {
                            throw new Malformed();
                        }
                    }
                } catch (Malformed e) {
                    failed = true;
                    break;
                }
                if (isEncoded) {
                    encoded.append(word);
                } else {
                    if (!encoded.isEmpty()) {
                        words.add(encoded.toString());
                        encoded.setLength(0);
                    }
                    words.add(word);
                }
            }
            if (!encoded.isEmpty()) {
                words.add(encoded.toString());
            }
            expect(!failed || !words.isEmpty());
            return String.join(" ", words);
        }

        private String quotedString() throws Malformed {
            int at = i + 1;
            StringBuilder out = new StringBuilder();
            boolean escaped = false;
            for (; ; at++) {
                expect(at < s.length());
                char c = s.charAt(at);
                if (escaped) {
                    expect(vchar(c) || c == ' ' || c == '\t');
                    out.append(c);
                    escaped = false;
                } else if (qtext(c) || c == ' ' || c == '\t') {
                    out.append(c);
                } else if (c == '"') {
                    break;
                } else {
                    expect(c == '\\');
                    escaped = true;
                }
            }
            i = at + 1;
            return out.toString();
        }

        private String atom(boolean permissive) throws Malformed {
            int from = i;
            while (!empty() && atext(s.charAt(i), true)) {
                i++;
            }
            String atom = s.substring(from, i);
            expect(!atom.isEmpty());
            expect(permissive || !(atom.startsWith(".") || atom.contains("..") || atom.endsWith(".")));
            return atom;
        }

        private String domainLiteral() throws Malformed {
            i++;
            int from = i;
            while (!at(']')) {
                expect(!empty() && s.charAt(i) != '[' && s.charAt(i) != '\\' && vchar(s.charAt(i)));
                i++;
            }
            String text = s.substring(from, i++);
            expect(IpAddresses.parse(text) != null);
            return "[" + text + "]";
        }

        private String displayComment() throws Malformed {
            List<String> words = new ArrayList<>();
            for (String word : comment().split("[ \t]+")) {
                if (word.isEmpty()) {
                    continue;
                }
                try {
                    String decoded = Mime.decodeWord(word);
                    words.add(decoded == null ? word : decoded);
                } catch (Mime.CharsetException e) {
                    throw new Malformed();
                }
            }
            return String.join(" ", words);
        }

        /** The text of a comment whose opening parenthesis was taken. */
        private String comment() throws Malformed {
            int depth = 1;
            StringBuilder out = new StringBuilder();
            while (!empty() && depth > 0) {
                if (at('\\') && s.length() - i > 1) {
                    i++;
                } else if (at('(')) {
                    depth++;
                } else if (at(')')) {
                    depth--;
                }
                if (depth > 0) {
                    out.append(s.charAt(i));
                }
                i++;
            }
            expect(depth == 0);
            return out.toString();
        }
    }
}
