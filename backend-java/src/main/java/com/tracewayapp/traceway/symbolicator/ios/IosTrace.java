package com.tracewayapp.traceway.symbolicator.ios;

import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import com.tracewayapp.traceway.services.symbolication.upload.SymbolKeys;
import com.tracewayapp.traceway.symbolicator.HexOffset;
import com.tracewayapp.traceway.symbolicator.NativeStack;
import com.tracewayapp.traceway.util.Strings;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/** The stack trace of an iOS app: offsets into binaries that are named by their build UUID. */
public record IosTrace(String arch, List<IosFrame> frames) {
    private static final String DEFAULT_ARCH = "arm64";
    private static final Pattern PLATFORM = Pattern.compile("os:\\s*(\\S+)\\s+arch:\\s*(\\S+)");
    /** The UUID comes without dashes from the SDK's list of binaries and with them from MetricKit. */
    private static final Pattern FRAME = Pattern.compile("^\\s*#(\\d+)\\s+([0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?"
            + "[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12})\\s+0x([0-9a-fA-F]+)\\s*(.*)$");

    /** @param image the name of the binary, "" when the trace does not have it */
    record IosFrame(String uuid, long offset, String image) {
        String unresolved() {
            return (image.isEmpty() ? uuid.substring(0, 8) : image) + "+0x" + Long.toHexString(offset);
        }
    }

    /** @return empty when the text has no frame of this kind, so that there is nothing to resolve */
    public static Optional<IosTrace> parse(String text) {
        String arch = "";
        List<IosFrame> frames = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            if (arch.isEmpty()) {
                Matcher platform = PLATFORM.matcher(line);
                arch = platform.find() ? platform.group(2) : "";
            }
            Matcher frame = FRAME.matcher(line);
            if (frame.find()) {
                frames.add(new IosFrame(SymbolKeys.normalizeDebugId(frame.group(2)), HexOffset.parse(frame.group(3)),
                        Strings.trimSpace(frame.group(4))));
            }
        }
        return frames.isEmpty() ? Optional.empty()
                : Optional.of(new IosTrace(arch.isEmpty() ? DEFAULT_ARCH : arch, frames));
    }

    /** @param symbols the artifact of the binary with a UUID, null when there is none */
    public String render(String rawTrace, Function<String, ByteBuffer> symbols) {
        NativeStack stack = new NativeStack(rawTrace);
        for (IosFrame frame : frames) {
            if (stack.isFull()) {
                break;
            }
            ByteBuffer artifact = symbols.apply(frame.uuid);
            stack.add(artifact == null ? List.of() : IosSymbols.lookup(artifact, frame.offset), frame.unresolved());
        }
        return stack.toString();
    }
}
