package com.tracewayapp.traceway.symbolication;

import com.tracewayapp.traceway.util.GoStrings;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Rewrites the stack formats of the JavaScript engines into the one the dashboard and the issue hash use. */
public final class JsStack {
    private static final Pattern LOCATION = Pattern.compile("(?d)^.+:[0-9]+:[0-9]+\\z");
    private static final Pattern EVAL_LOCATION = Pattern.compile("\\(([^()]+:[0-9]+:[0-9]+)\\)");
    private static final Pattern GECKO_EVAL_LOCATION = Pattern.compile(
            "(?d)^(.*?) line ([0-9]+) > (?:eval|Function)(?: line [0-9]+ > (?:eval|Function))*:[0-9]+:[0-9]+\\z");

    private JsStack() {}

    private record Frame(String function, String location) {}

    /** A trace in no known engine's format is returned as it is. */
    public static String canonicalize(String trace) {
        return converted(trace).orElse(trace);
    }

    /** Empty for a trace in no known engine's format. */
    public static Optional<String> converted(String trace) {
        String[] lines = trace.split("\n", -1);
        Function<String, Frame> parser = detectParser(lines);
        if (parser == null) {
            return Optional.empty();
        }
        List<String> out = new ArrayList<>(lines.length * 2);
        boolean converted = false;
        for (String line : lines) {
            Frame frame = parser.apply(line);
            if (frame == null) {
                out.add(line);
                continue;
            }
            // Gecko chains engine mechanisms onto frame names with stars: "async*loadRate" is the real loadRate, a bare
            // "async*" is synthetic. Dropping both markers keeps grouping independent of the engine.
            String function = frame.function();
            int star = function.lastIndexOf('*');
            if (star >= 0) {
                function = function.substring(star + 1);
                if (function.isEmpty()) {
                    converted = true;
                    continue;
                }
            }
            if (frame.location().isEmpty()) {
                if (!function.isEmpty()) {
                    out.add("    " + function + " [native code]");
                }
                continue;
            }
            if (!function.isEmpty()) {
                out.add(function + "()");
            }
            out.add("    " + frame.location());
            converted = true;
        }
        return converted ? Optional.of(String.join("\n", out)) : Optional.empty();
    }

    private static Function<String, Frame> detectParser(String[] lines) {
        int v8 = 0;
        int gecko = 0;
        for (String line : lines) {
            if (hasLocation(parseV8(line))) {
                v8++;
            } else if (hasLocation(parseGecko(line))) {
                gecko++;
            }
        }
        if (v8 > 0 && v8 >= gecko) {
            return JsStack::parseV8;
        }
        return gecko > 0 ? JsStack::parseGecko : null;
    }

    private static boolean hasLocation(Frame frame) {
        return frame != null && !frame.location().isEmpty();
    }

    private static boolean isLocation(String text) {
        return LOCATION.matcher(text).find();
    }

    private static Frame parseV8(String line) {
        String text = GoStrings.trimSpace(line);
        if (!text.startsWith("at ")) {
            return null;
        }
        text = withoutPrefix(withoutPrefix(GoStrings.trimSpace(text.substring(3)), "async "), "new ");
        int open = text.endsWith(")") ? text.indexOf(" (") : -1;
        if (open < 0) {
            return isLocation(text) ? new Frame("", text) : null;
        }
        String name = text.substring(0, open);
        String inner = text.substring(open + 2, text.length() - 1);
        int alias = name.indexOf(" [as ");
        if (alias >= 0) {
            name = name.substring(0, alias);
        }
        String location = "";
        if (inner.startsWith("eval at ")) {
            Matcher eval = EVAL_LOCATION.matcher(inner);
            if (eval.find()) {
                location = eval.group(1);
            }
        } else if (isLocation(inner)) {
            location = inner;
        }
        return new Frame(name, location);
    }

    private static String withoutPrefix(String text, String prefix) {
        return text.startsWith(prefix) ? text.substring(prefix.length()) : text;
    }

    private static Frame parseGecko(String line) {
        String text = GoStrings.trimSpace(line);
        int at = text.lastIndexOf('@');
        if (at < 0) {
            return null;
        }
        String name = text.substring(0, at);
        String location = text.substring(at + 1);
        if (location.equals("[native code]")) {
            return new Frame(name, "");
        }
        if (!isLocation(location)) {
            return null;
        }
        Matcher eval = GECKO_EVAL_LOCATION.matcher(location);
        return new Frame(name, eval.find() ? eval.group(1) + ":" + eval.group(2) + ":1" : location);
    }
}
