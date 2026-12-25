package com.tracewayapp.traceway.services.email;

import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The language of the email templates, a subset of Go's html/template: {@code {{.A.B}}}, {@code {{if X}}}/{@code {{if not X}}}
 * with {@code {{else}}}, {@code {{range X}}} and {@code {{end}}}. Values are escaped for where they appear: HTML
 * text, a quoted attribute, a URL attribute ({@code href}/{@code src}: unsafe schemes become {@code #ZgotmplZ}) or a
 * style attribute. A field {@code .Name} is the component or method {@code name} of a record, or an entry of a map.
 */
public final class GoTemplate {
    private sealed interface Node permits Text, Action, If, Range {}

    private record Text(String text) implements Node {}

    private enum Context { TEXT, ATTR, URL, CSS }

    private record Action(String path, Context context) implements Node {}

    private record If(String path, boolean negate, List<Node> then, List<Node> otherwise) implements Node {}

    private record Range(String path, List<Node> body) implements Node {}

    private final List<Node> nodes;

    private GoTemplate(List<Node> nodes) {
        this.nodes = nodes;
    }

    private static final Pattern ACTION = Pattern.compile("\\{\\{(.*?)}}", Pattern.DOTALL);

    public static GoTemplate parse(String source) {
        List<String> tokens = new ArrayList<>();
        var m = ACTION.matcher(source);
        int last = 0;
        while (m.find()) {
            tokens.add(source.substring(last, m.start()));
            tokens.add("{{" + m.group(1).trim());
            last = m.end();
        }
        tokens.add(source.substring(last));
        int[] pos = {0};
        StringBuilder seen = new StringBuilder();
        List<Node> nodes = parseBlock(tokens, pos, seen);
        return new GoTemplate(nodes);
    }

    private static List<Node> parseBlock(List<String> tokens, int[] pos, StringBuilder seen) {
        List<Node> out = new ArrayList<>();
        while (pos[0] < tokens.size()) {
            String t = tokens.get(pos[0]);
            if (!t.startsWith("{{")) {
                out.add(new Text(t));
                seen.append(t);
                pos[0]++;
                continue;
            }
            String a = t.substring(2);
            if (a.equals("end") || a.equals("else")) {
                return out;
            }
            pos[0]++;
            if (a.startsWith("if ")) {
                String cond = a.substring(3).trim();
                boolean negate = cond.startsWith("not ");
                if (negate) {
                    cond = cond.substring(4).trim();
                }
                List<Node> then = parseBlock(tokens, pos, seen);
                List<Node> otherwise = List.of();
                if (pos[0] < tokens.size() && tokens.get(pos[0]).equals("{{else")) {
                    pos[0]++;
                    otherwise = parseBlock(tokens, pos, seen);
                }
                pos[0]++;
                out.add(new If(cond, negate, then, otherwise));
            } else if (a.startsWith("range ")) {
                List<Node> body = parseBlock(tokens, pos, seen);
                pos[0]++;
                out.add(new Range(a.substring(6).trim(), body));
            } else {
                out.add(new Action(a, contextOf(seen)));
            }
        }
        return out;
    }

    /** Where the text so far leaves us: inside a tag's quoted attribute value (which kind), or in HTML text. */
    private static Context contextOf(CharSequence html) {
        int lt = lastIndexOf(html, '<');
        int gt = lastIndexOf(html, '>');
        if (lt < 0 || gt > lt) {
            return Context.TEXT;
        }
        String tag = html.subSequence(lt, html.length()).toString();
        int quotes = 0;
        for (int i = 0; i < tag.length(); i++) {
            if (tag.charAt(i) == '"') {
                quotes++;
            }
        }
        if (quotes % 2 == 0) {
            return Context.ATTR;
        }
        int q = tag.lastIndexOf('"');
        String before = tag.substring(0, q).trim();
        if (before.endsWith("=")) {
            before = before.substring(0, before.length() - 1).trim();
        }
        int sp = Math.max(before.lastIndexOf(' '), before.lastIndexOf('\n'));
        String attr = before.substring(sp + 1).toLowerCase();
        return switch (attr) {
            case "href", "src", "action" -> Context.URL;
            case "style" -> Context.CSS;
            default -> Context.ATTR;
        };
    }

    private static int lastIndexOf(CharSequence s, char c) {
        for (int i = s.length() - 1; i >= 0; i--) {
            if (s.charAt(i) == c) {
                return i;
            }
        }
        return -1;
    }

    public String render(Object data) {
        StringBuilder out = new StringBuilder();
        render(nodes, data, out);
        return out.toString();
    }

    private static void render(List<Node> nodes, Object dot, StringBuilder out) {
        for (Node n : nodes) {
            switch (n) {
                case Text t -> out.append(t.text());
                case Action a -> out.append(escape(stringify(resolve(dot, a.path())), a.context()));
                case If i -> {
                    boolean truth = truthy(resolve(dot, i.path()));
                    render(truth != i.negate() ? i.then() : i.otherwise(), dot, out);
                }
                case Range r -> {
                    Object v = resolve(dot, r.path());
                    if (v instanceof Collection<?> c) {
                        for (Object item : c) {
                            render(r.body(), item, out);
                        }
                    }
                }
            }
        }
    }

    static Object resolve(Object dot, String path) {
        if (path.equals(".")) {
            return dot;
        }
        Object v = dot;
        for (String part : path.substring(1).split("\\.")) {
            if (v == null) {
                return null;
            }
            v = field(v, part);
        }
        return v;
    }

    private static Object field(Object v, String goName) {
        if (v instanceof Map<?, ?> m) {
            return m.get(goName);
        }
        if (v.getClass().isRecord()) {
            for (RecordComponent rc : v.getClass().getRecordComponents()) {
                if (rc.getName().equalsIgnoreCase(goName)) {
                    try {
                        rc.getAccessor().setAccessible(true);
                        return rc.getAccessor().invoke(v);
                    } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
            try {
                return v.getClass().getMethod(Character.toLowerCase(goName.charAt(0)) + goName.substring(1)).invoke(v);
            } catch (ReflectiveOperationException e) {
                // Reported below.
            }
        }
        throw new IllegalArgumentException("can't evaluate field " + goName + " in type " + v.getClass().getSimpleName());
    }

    static boolean truthy(Object v) {
        return switch (v) {
            case null -> false;
            case Boolean b -> b;
            case Number n -> n.doubleValue() != 0;
            case String s -> !s.isEmpty();
            case Collection<?> c -> !c.isEmpty();
            case Map<?, ?> m -> !m.isEmpty();
            default -> true;
        };
    }

    private static String stringify(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    static String escape(String s, Context context) {
        return switch (context) {
            case TEXT, ATTR -> html(s);
            case URL -> url(s);
            case CSS -> css(s);
        };
    }

    /** html/template's htmlEscaper. */
    static String html(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("&#34;");
                case '&' -> b.append("&amp;");
                case '\'' -> b.append("&#39;");
                case '+' -> b.append("&#43;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '\0' -> b.append('\uFFFD');
                default -> b.append(c);
            }
        }
        return b.toString();
    }

    /** urlFilter + urlNormalizer + attribute escaping. */
    static String url(String s) {
        int colon = s.indexOf(':');
        int slash = s.indexOf('/');
        if (colon >= 0 && (slash < 0 || colon < slash)) {
            String scheme = s.substring(0, colon).toLowerCase();
            if (!scheme.equals("http") && !scheme.equals("https") && !scheme.equals("mailto")) {
                return "#ZgotmplZ";
            }
        }
        StringBuilder b = new StringBuilder();
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < bytes.length; i++) {
            int c = bytes[i] & 0xff;
            boolean keep = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || "-._~:/?#[]@!$&*+,;=".indexOf(c) >= 0 || c == '%' && escaped(bytes, i);
            if (keep) {
                b.append((char) c);
            } else {
                b.append(String.format("%%%02x", c));
            }
        }
        return html(b.toString());
    }

    private static boolean escaped(byte[] b, int i) {
        return i + 2 < b.length && Character.digit(b[i + 1], 16) >= 0 && Character.digit(b[i + 2], 16) >= 0;
    }

    /** cssValueFilter: a value with characters that could leave the declaration becomes ZgotmplZ. */
    static String css(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\'' || c == '(' || c == ')' || c == '/' || c == ';' || c == '@' || c == '[' || c == '\\'
                    || c == ']' || c == '`' || c == '{' || c == '}' || c == '<' || c == '>' || c == '\0') {
                return "ZgotmplZ";
            }
        }
        return html(s);
    }
}
