package com.tracewayapp.traceway.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * The process environment plus {@code .env} from the working directory, loaded like {@code godotenv.Load()}: a
 * variable already set in the environment wins over the file.
 */
public final class Env {
    private Env() {}

    private static final Map<String, String> DOTENV = new HashMap<>();

    /** Loads ./.env if present. Missing or unreadable files are ignored, as godotenv.Load's error is. */
    public static void loadDotEnv() {
        Path file = Path.of(".env");
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            DOTENV.putAll(parse(Files.readString(file, StandardCharsets.UTF_8)));
        } catch (IOException e) {
            // godotenv.Load's error is discarded by run.go
        }
    }

    /** {@code os.Getenv}: {@code ""} when unset. */
    public static String get(String name) {
        String v = System.getenv(name);
        if (v != null) {
            return v;
        }
        return DOTENV.getOrDefault(name, "");
    }

    /** {@code os.LookupEnv}. */
    public static String lookup(String name) {
        String v = System.getenv(name);
        return v != null ? v : DOTENV.get(name);
    }

    static Map<String, String> parse(String content) {
        Map<String, String> out = new HashMap<>();
        String[] lines = content.replace("\r\n", "\n").split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("export ")) {
                line = line.substring(7).stripLeading();
            }
            int eq = indexOfSeparator(line);
            if (eq < 0) {
                continue;
            }
            String key = line.substring(0, eq).strip();
            String rest = line.substring(eq + 1).stripLeading();
            String value;
            if (rest.startsWith("\"") || rest.startsWith("'")) {
                char quote = rest.charAt(0);
                StringBuilder acc = new StringBuilder(rest.substring(1));
                int end = closingQuote(acc, quote);
                while (end < 0 && i + 1 < lines.length) {
                    i++;
                    acc.append('\n').append(lines[i]);
                    end = closingQuote(acc, quote);
                }
                String raw = end < 0 ? acc.toString() : acc.substring(0, end);
                value = quote == '"' ? unescape(raw, out) : raw;
            } else {
                int hash = rest.indexOf(" #");
                value = (hash >= 0 ? rest.substring(0, hash) : rest).strip();
                value = expand(value, out);
            }
            out.put(key, value);
        }
        return out;
    }

    private static int indexOfSeparator(String line) {
        int eq = line.indexOf('=');
        int colon = line.indexOf(':');
        if (eq < 0) {
            return colon;
        }
        return eq;
    }

    private static int closingQuote(CharSequence s, char quote) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && quote == '"') {
                i++;
                continue;
            }
            if (c == quote) {
                return i;
            }
        }
        return -1;
    }

    private static String unescape(String raw, Map<String, String> seen) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                char n = raw.charAt(++i);
                switch (n) {
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    default -> b.append(n);
                }
            } else {
                b.append(c);
            }
        }
        return expand(b.toString(), seen);
    }

    private static String expand(String value, Map<String, String> seen) {
        if (value.indexOf('$') < 0) {
            return value;
        }
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '$' && i + 1 < value.length()) {
                int start = i + 1;
                boolean braced = value.charAt(start) == '{';
                if (braced) {
                    start++;
                }
                int end = start;
                while (end < value.length() && (Character.isLetterOrDigit(value.charAt(end)) || value.charAt(end) == '_')) {
                    end++;
                }
                if (end == start) {
                    b.append(c);
                    continue;
                }
                String name = value.substring(start, end);
                String sub = System.getenv(name);
                if (sub == null) {
                    sub = seen.getOrDefault(name, "");
                }
                b.append(sub);
                i = braced && end < value.length() && value.charAt(end) == '}' ? end : end - 1;
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }
}
