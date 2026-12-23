package com.tracewayapp.traceway.symbolication.dart;

import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import com.tracewayapp.traceway.symbolication.HexOffset;
import com.tracewayapp.traceway.symbolication.NativeStack;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The stack trace of an app that was built with {@code --split-debug-info}: offsets into its instructions.
 *
 * @param buildId the build the trace is from, "" when it does not say
 * @param arch the processor, "" when the trace does not say
 */
public record DartTrace(String buildId, String arch, List<DartFrame> frames) {
    private static final Pattern BUILD_ID = Pattern.compile("build_id:\\s*'([0-9a-fA-F]+)'");
    private static final Pattern PLATFORM = Pattern.compile("os:\\s*(\\S+)\\s+arch:\\s*(\\S+)");
    private static final Pattern FRAME = Pattern.compile("^\\s*#(\\d+)\\s+abs\\s+[0-9a-fA-F]+"
            + "(?:\\s+virt\\s+[0-9a-fA-F]+)?\\s+(_kDart(?:Isolate|Vm)SnapshotInstructions)\\+0x([0-9a-fA-F]+)");

    /** @return empty when the text has no frame of this kind, so that there is nothing to resolve */
    public static Optional<DartTrace> parse(String text) {
        String buildId = "";
        String arch = "";
        List<DartFrame> frames = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            if (buildId.isEmpty()) {
                buildId = group(BUILD_ID, line, 1).toLowerCase(Locale.ROOT);
            }
            if (arch.isEmpty()) {
                arch = group(PLATFORM, line, 2);
            }
            Matcher frame = FRAME.matcher(line);
            if (frame.find()) {
                frames.add(new DartFrame(frame.group(2).contains("Vm"), HexOffset.parse(frame.group(3))));
            }
        }
        return frames.isEmpty() ? Optional.empty() : Optional.of(new DartTrace(buildId, arch, frames));
    }

    private static String group(Pattern pattern, String line, int group) {
        Matcher found = pattern.matcher(line);
        return found.find() ? found.group(group) : "";
    }

    /** @param symbols the artifact of the build, null when there is none */
    public String render(String rawTrace, ByteBuffer symbols) {
        NativeStack stack = new NativeStack(rawTrace);
        for (DartFrame frame : frames) {
            if (stack.isFull()) {
                break;
            }
            stack.add(symbols == null ? List.of() : DartSymbols.lookup(symbols, frame), frame.unresolved());
        }
        return stack.toString();
    }
}
