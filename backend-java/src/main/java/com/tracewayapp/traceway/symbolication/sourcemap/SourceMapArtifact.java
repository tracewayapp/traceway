package com.tracewayapp.traceway.symbolication.sourcemap;

import com.tracewayapp.traceway.symbolication.Frame;
import com.tracewayapp.traceway.symbolication.flat.FlatReader;
import com.tracewayapp.traceway.symbolication.flat.FlatWriter;
import com.tracewayapp.traceway.symbolication.sourcemap.js.FunctionScopes;

import java.nio.ByteBuffer;
import java.util.Optional;

/**
 * The {@code .tw} artifact of a source map and its bundle: every mapping with its file and enclosing function, sorted so
 * a lookup is a binary search in the raw bytes. The format ({@code TWSM}) is the Go server's.
 *
 * <pre>
 * header   magic, version, token count, file count, function count, 0
 * tokens   generated line, generated column, line, column, file, function (24 bytes; -1 for none)
 * files    string table
 * functions string table
 * </pre>
 */
public final class SourceMapArtifact {
    private static final String MAGIC = "TWSM";
    private static final int VERSION = 1;
    private static final int HEADER_BYTES = 24;
    private static final int TOKEN_BYTES = 24;
    private static final int NONE = -1;

    private SourceMapArtifact() {}

    /** @param bundle the generated file, empty when it was not uploaded; then no function names are known */
    public static byte[] build(byte[] sourceMap, byte[] bundle) throws SourceMapException {
        SourceMap map = SourceMap.parse(sourceMap);
        FunctionScopes scopes = bundle.length == 0 ? FunctionScopes.NONE : FunctionScopes.parse(bundle);
        Tokens tokens = map.tokens();
        FlatWriter.Strings files = new FlatWriter.Strings();
        FlatWriter.Strings functions = new FlatWriter.Strings();
        FlatWriter records = new FlatWriter(Math.multiplyExact(tokens.size(), TOKEN_BYTES));

        int scope = NONE;
        int function = NONE;
        boolean functionKnown = false;
        for (int i = 0; i < tokens.size(); i++) {
            while (scope + 1 < scopes.count()
                    && tokens.compare(i, scopes.line(scope + 1), scopes.column(scope + 1)) >= 0) {
                scope++;
                functionKnown = false;
            }
            records.int32(tokens.line(i)).int32(tokens.column(i));
            if (tokens.source(i) == Tokens.NONE) {
                records.int32(0).int32(0).int32(NONE).int32(NONE);
                continue;
            }
            int file = files.intern(map.sources().get(tokens.source(i)));
            if (!functionKnown && scope >= 0) {
                function = functionName(map, scopes, scope, functions);
                functionKnown = true;
            }
            records.int32(tokens.sourceLine(i) + 1).int32(tokens.sourceColumn(i) + 1).int32(file).int32(function);
        }
        return new FlatWriter(HEADER_BYTES).magic(MAGIC).int32(VERSION)
                .int32(tokens.size()).int32(files.count()).int32(functions.count()).int32(0)
                .bytes(records.toByteArray()).strings(files).strings(functions).toByteArray();
    }

    /** The original name of the function, which is the name mapped where the bundle declares it. */
    private static int functionName(SourceMap map, FunctionScopes scopes, int scope, FlatWriter.Strings functions) {
        if (!scopes.isNamed(scope)) {
            return NONE;
        }
        int token = map.tokens().floor(scopes.nameLine(scope), scopes.nameColumn(scope));
        if (token == Tokens.NONE || map.tokens().name(token) == Tokens.NONE) {
            return NONE;
        }
        return functions.intern(map.names().get(map.tokens().name(token)));
    }

    private record Layout(FlatReader data, int tokens, FlatReader.Strings files, FlatReader.Strings functions) {
        private int field(int token, int offset) {
            return data.int32(HEADER_BYTES + (long) token * TOKEN_BYTES + offset);
        }

        private int compare(int token, int line, int column) {
            int byLine = Integer.compareUnsigned(field(token, 0), line);
            return byLine != 0 ? byLine : Integer.compareUnsigned(field(token, 4), column);
        }

        /** The last mapping on the same line at or before the column; the first of several at one position. */
        Optional<Frame> lookup(int line, int column) {
            int found = FlatReader.firstWhere(tokens, i -> compare(i, line, column) > 0) - 1;
            if (found < 0) {
                return Optional.empty();
            }
            while (found > 0 && compare(found - 1, field(found, 0), field(found, 4)) == 0) {
                found--;
            }
            if (field(found, 0) != line) {
                return Optional.empty();
            }
            int match = found;
            return files.get(field(match, 16)).map(file ->
                    new Frame(functions.get(field(match, 20)).orElse(""), file, field(match, 8), field(match, 12)));
        }
    }

    private static Optional<Layout> layout(ByteBuffer artifact) {
        FlatReader data = new FlatReader(artifact);
        if (!data.hasMagic(MAGIC, VERSION, HEADER_BYTES)) {
            return Optional.empty();
        }
        long tokens = data.unsigned(8);
        return data.strings(HEADER_BYTES + tokens * TOKEN_BYTES, data.unsigned(12))
                .flatMap(files -> data.strings(files.end(), data.unsigned(16))
                        .map(functions -> new Layout(data, (int) tokens, files, functions)));
    }

    public static boolean isValid(ByteBuffer artifact) {
        return layout(artifact).isPresent();
    }

    /** @param line counted from zero, as is {@code column} */
    public static Optional<Frame> lookup(ByteBuffer artifact, int line, int column) {
        return layout(artifact).flatMap(layout -> layout.lookup(line, column));
    }
}
