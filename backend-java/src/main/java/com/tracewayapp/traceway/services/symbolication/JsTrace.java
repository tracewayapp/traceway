package com.tracewayapp.traceway.services.symbolication;

import com.tracewayapp.traceway.services.symbolication.upload.DebugIds;
import com.tracewayapp.traceway.symbolicator.Frame;
import com.tracewayapp.traceway.symbolicator.sourcemap.SourceMapArtifact;
import com.tracewayapp.traceway.util.FileNames;
import com.tracewayapp.traceway.util.Strings;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves a canonical JavaScript trace: a line with the function ({@code render()}) and an indented one with the place
 * ({@code file:line:column}) for every frame.
 */
final class JsTrace {
    private static final int MAX_FRAMES = 50;
    private static final Pattern PLACE = Pattern.compile("(?d)([\\t\\n\\f\\r ]{4})(.+):([0-9]+):([0-9]+)");
    private static final String CALL = "()";

    private final UUID projectId;
    private final Map<String, String> debugIds;
    private final TraceArtifacts artifacts;
    private final SymbolFiles files;
    private final List<String> lines = new ArrayList<>();
    private int resolved;

    private JsTrace(UUID projectId, Map<String, String> debugIds, TraceArtifacts artifacts, SymbolFiles files) {
        this.projectId = projectId;
        this.debugIds = debugIds == null ? Map.of() : debugIds;
        this.artifacts = artifacts;
        this.files = files;
    }

    /** @param debugIds by the file name in the trace or its last element; may be null */
    static String resolve(UUID projectId, String trace, Map<String, String> debugIds, TraceArtifacts artifacts,
            SymbolFiles files) {
        JsTrace resolving = new JsTrace(projectId, debugIds, artifacts, files);
        for (String line : trace.split("\n", -1)) {
            resolving.add(line);
        }
        return String.join("\n", resolving.lines);
    }

    private void add(String line) {
        Matcher place = PLACE.matcher(line);
        Optional<Frame> found = resolved < MAX_FRAMES && place.matches()
                ? lookup(place.group(2), index(place.group(3)), index(place.group(4))) : Optional.empty();
        if (found.isEmpty()) {
            lines.add(line);
            return;
        }
        Frame frame = found.get();
        resolved++;
        if (!frame.function().isEmpty()) {
            name(frame.function());
        }
        lines.add(place.group(1) + (frame.file().isEmpty() ? "<unknown>" : frame.file()) + ":" + frame.line() + ":"
                + frame.column());
    }

    /** Puts the original name on the line above, when that is one with a function. */
    private void name(String function) {
        String above = lines.isEmpty() ? "" : lines.getLast();
        String call = Strings.trimSpace(above);
        if (call.endsWith(CALL)) {
            lines.set(lines.size() - 1, above.substring(0, above.length() - call.length()) + function + CALL);
        }
    }

    /** From the numbers people read, which start at 1, to the ones of a source map; as unsigned 32 bits. */
    private static int index(String number) {
        try {
            return (int) (Long.parseLong(number) - 1);
        } catch (NumberFormatException e) {
            return (int) (Long.MAX_VALUE - 1);
        }
    }

    private Optional<Frame> lookup(String file, int line, int column) {
        String name = FileNames.base(withoutQuery(file));
        return artifact(file, name).flatMap(artifact -> SourceMapArtifact.lookup(artifact, line, column));
    }

    private static String withoutQuery(String file) {
        for (int i = 0; i < file.length(); i++) {
            if (file.charAt(i) == '?' || file.charAt(i) == '#') {
                return file.substring(0, i);
            }
        }
        return file;
    }

    /** By the debug id, which names one build, else by the name of the file. */
    private Optional<ByteBuffer> artifact(String file, String name) {
        String debugId = DebugIds.normalize(debugIds.get(file));
        debugId = debugId.isEmpty() ? DebugIds.normalize(debugIds.get(name)) : debugId;
        Optional<ByteBuffer> found = debugId.isEmpty() ? Optional.empty()
                : find(SourceMapFiles.of(projectId, DebugIds.bundleName(debugId)));
        return found.isPresent() ? found : find(SourceMapFiles.of(projectId, name));
    }

    private Optional<ByteBuffer> find(SourceMapFiles source) {
        return artifacts.find(source.artifact(), source.loader(files));
    }
}
