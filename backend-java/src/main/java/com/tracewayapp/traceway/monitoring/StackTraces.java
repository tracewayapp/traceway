package com.tracewayapp.traceway.monitoring;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Exceptions as the text {@code printStackTrace} writes, without the parts that change between two runs or two
 * releases of the same code. Traceway groups issues by the text (minus messages and line numbers), so frames of the
 * tracing wrappers, generated proxies and lambda numbers would split one issue into many.
 */
final class StackTraces {
    private static final String CTX_NEXT = "com.tracewayapp.traceway.http.Ctx.next";
    private static final List<String> HIDDEN_CLASSES = List.of(
            "com.tracewayapp.traceway.monitoring.", "com.tracewayapp.traceway.config.Log", "jdk.proxy", "jdk.internal.reflect.", "java.lang.reflect.",
            "io.opentelemetry.");
    private static final Pattern LAMBDA_NUMBER = Pattern.compile("^(lambda\\$.*)\\$\\d+$");

    private StackTraces() {}

    /** The class name of an exception. A nested class is written with dots: grouping only recognises those. */
    static String type(Throwable error) {
        String name = error.getClass().getCanonicalName();
        return name == null ? error.getClass().getName() : name;
    }

    static String message(Throwable error) {
        return error.getMessage() == null ? "" : error.getMessage();
    }

    static String format(Throwable error) {
        return format(error, message(error));
    }

    /** {@code message} replaces the exception's own on the first line. */
    static String format(Throwable error, String message) {
        StringBuilder text = new StringBuilder();
        List<StackTraceElement> outer = List.of();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = error; t != null && seen.add(t); t = t.getCause()) {
            List<StackTraceElement> frames = visible(t.getStackTrace());
            int shared = t == error ? 0 : commonTail(frames, outer);
            if (t == error) {
                text.append(header(type(t), message));
            } else {
                // A message of several lines would leave all but its first in the grouping text.
                text.append("Caused by: ").append(header(type(t), message(t).lines().findFirst().orElse("")));
            }
            text.append('\n');
            for (StackTraceElement frame : frames.subList(0, frames.size() - shared)) {
                text.append("\tat ").append(frame).append('\n');
            }
            if (shared > 0) {
                text.append("\t... ").append(shared).append(" more\n");
            }
            outer = frames;
        }
        return text.toString();
    }

    private static String header(String type, String message) {
        return message.isEmpty() ? type : type + ": " + message;
    }

    /** Hides the wrappers and the {@code Ctx.next} each of them called, so a stack reads as if nothing was traced. */
    private static List<StackTraceElement> visible(StackTraceElement[] stack) {
        List<StackTraceElement> frames = new ArrayList<>(stack.length);
        boolean keptPrevious = false;
        for (StackTraceElement frame : stack) {
            boolean hidden = HIDDEN_CLASSES.stream().anyMatch(frame.getClassName()::startsWith);
            if (hidden && keptPrevious && isNext(frames.getLast())) {
                frames.removeLast();
            }
            if (!hidden) {
                frames.add(withoutLambdaNumber(frame));
            }
            keptPrevious = !hidden;
        }
        return frames;
    }

    private static boolean isNext(StackTraceElement frame) {
        return CTX_NEXT.equals(frame.getClassName() + "." + frame.getMethodName());
    }

    private static StackTraceElement withoutLambdaNumber(StackTraceElement frame) {
        var lambda = LAMBDA_NUMBER.matcher(frame.getMethodName());
        if (!lambda.matches()) {
            return frame;
        }
        return new StackTraceElement(frame.getClassLoaderName(), frame.getModuleName(), frame.getModuleVersion(),
                frame.getClassName(), lambda.group(1), frame.getFileName(), frame.getLineNumber());
    }

    private static int commonTail(List<StackTraceElement> frames, List<StackTraceElement> outer) {
        int shared = 0;
        while (shared < frames.size() && shared < outer.size()
                && frames.get(frames.size() - 1 - shared).equals(outer.get(outer.size() - 1 - shared))) {
            shared++;
        }
        return shared;
    }
}
