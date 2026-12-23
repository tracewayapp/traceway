package com.tracewayapp.traceway.symbolication.sourcemap;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * An ECMA-426 source map, regular or indexed. Reads as a stream: {@code sourcesContent} is most of a map, and is skipped.
 *
 * @param tokens sorted by generated position
 */
record SourceMap(List<String> sources, List<String> names, Tokens tokens) {
    /** Map files are capped by the upload, so only the nesting needs a limit: the one of Go's encoding/json. */
    private static final JsonFactory JSON = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(10_000).maxStringLength(Integer.MAX_VALUE).maxNumberLength(Integer.MAX_VALUE)
                    .maxNameLength(Integer.MAX_VALUE).build())
            .build();
    /** Go allows any nesting of indexed maps, which nothing produces. */
    private static final int MAX_SECTION_DEPTH = 64;

    static SourceMap parse(byte[] data) throws SourceMapException {
        try (JsonParser json = JSON.createParser(
                new InputStreamReader(new ByteArrayInputStream(data), StandardCharsets.UTF_8))) {
            json.nextToken();
            SourceMap map = new Reader(json).map(0);
            if (json.nextToken() != null) {
                throw new SourceMapException("sourcemap: invalid JSON: data after the top-level value");
            }
            return map;
        } catch (JsonProcessingException e) {
            throw new SourceMapException("sourcemap: invalid JSON: " + e.getOriginalMessage(), e);
        } catch (SourceMapException e) {
            throw e;
        } catch (IOException e) {
            throw new SourceMapException("sourcemap: " + e.getMessage(), e);
        }
    }

    private static final class Reader {
        private final JsonParser json;

        Reader(JsonParser json) {
            this.json = json;
        }

        /** Reads the map whose first token is the current one. */
        SourceMap map(int depth) throws IOException {
            if (depth > MAX_SECTION_DEPTH) {
                throw new SourceMapException("sourcemap: sections nested too deeply");
            }
            String sourceRoot = "";
            String mappings = "";
            List<String> sources = List.of();
            List<String> names = List.of();
            SourceMap sections = null;
            if (json.currentToken() != JsonToken.VALUE_NULL) {
                expect(JsonToken.START_OBJECT);
                while (json.nextToken() == JsonToken.FIELD_NAME) {
                    String field = json.currentName().toLowerCase(Locale.ROOT);
                    json.nextToken();
                    switch (field) {
                        case "version" -> {
                            if (json.currentToken() != JsonToken.VALUE_NULL) {
                                expect(JsonToken.VALUE_NUMBER_INT);
                                json.getLongValue();
                            }
                        }
                        case "sourceroot" -> sourceRoot = string(sourceRoot);
                        case "mappings" -> mappings = string(mappings);
                        case "sources" -> sources = sources();
                        case "names" -> names = names();
                        case "sections" -> sections = sections(depth);
                        default -> json.skipChildren();
                    }
                }
                expect(JsonToken.END_OBJECT);
            }
            if (sections != null) {
                return sections;
            }
            String root = sourceRoot;
            sources = sources.stream().map(source -> source == null ? "" : join(root, source)).toList();
            Tokens tokens = decode(mappings, sources.size(), names.size());
            tokens.sort();
            return new SourceMap(sources, names, tokens);
        }

        private void expect(JsonToken wanted) throws SourceMapException {
            if (json.currentToken() != wanted) {
                throw new SourceMapException("sourcemap: invalid JSON: unexpected " + json.currentToken()
                        + " at " + json.currentLocation().getCharOffset());
            }
        }

        /** Go leaves the field alone for null. */
        private String string(String current) throws IOException {
            if (json.currentToken() == JsonToken.VALUE_NULL) {
                return current;
            }
            expect(JsonToken.VALUE_STRING);
            return json.getText();
        }

        private List<String> sources() throws IOException {
            List<String> sources = new ArrayList<>();
            if (json.currentToken() == JsonToken.VALUE_NULL) {
                return sources;
            }
            expect(JsonToken.START_ARRAY);
            while (json.nextToken() != JsonToken.END_ARRAY) {
                sources.add(string(null));
            }
            return sources;
        }

        private List<String> names() throws IOException {
            List<String> names = new ArrayList<>();
            if (json.currentToken() == JsonToken.VALUE_NULL) {
                return names;
            }
            expect(JsonToken.START_ARRAY);
            while (json.nextToken() != JsonToken.END_ARRAY) {
                names.add(name());
            }
            return names;
        }

        /** Some generators write names that are not strings; null reads as an empty one, as in Go. */
        private String name() throws IOException {
            if (json.currentToken() == JsonToken.VALUE_NULL) {
                return "";
            }
            if (json.currentToken().isScalarValue()) {
                return json.getText();
            }
            boolean array = json.currentToken() == JsonToken.START_ARRAY;
            json.skipChildren();
            return array ? "[]" : "{}";
        }

        /** The maps of all sections as one, or null for a null list. */
        private SourceMap sections(int depth) throws IOException {
            if (json.currentToken() == JsonToken.VALUE_NULL) {
                return null;
            }
            expect(JsonToken.START_ARRAY);
            List<String> sources = new ArrayList<>();
            List<String> names = new ArrayList<>();
            Tokens tokens = new Tokens();
            for (int i = 0; json.nextToken() != JsonToken.END_ARRAY; i++) {
                Section section = section(depth);
                if (section.map == null) {
                    throw new SourceMapException("sourcemap: section " + i + " has no embedded map");
                }
                section.appendTo(tokens, sources.size(), names.size());
                sources.addAll(section.map.sources);
                names.addAll(section.map.names);
            }
            tokens.sort();
            return new SourceMap(sources, names, tokens);
        }

        private Section section(int depth) throws IOException {
            int line = 0;
            int column = 0;
            SourceMap map = null;
            if (json.currentToken() == JsonToken.VALUE_NULL) {
                return new Section(0, 0, null);
            }
            expect(JsonToken.START_OBJECT);
            while (json.nextToken() == JsonToken.FIELD_NAME) {
                String field = json.currentName().toLowerCase(Locale.ROOT);
                json.nextToken();
                if (field.equals("map")) {
                    map = json.currentToken() == JsonToken.VALUE_NULL ? null : map(depth + 1);
                } else if (field.equals("offset") && json.currentToken() != JsonToken.VALUE_NULL) {
                    expect(JsonToken.START_OBJECT);
                    while (json.nextToken() == JsonToken.FIELD_NAME) {
                        String axis = json.currentName().toLowerCase(Locale.ROOT);
                        json.nextToken();
                        switch (axis) {
                            case "line" -> line = unsigned(line);
                            case "column" -> column = unsigned(column);
                            default -> json.skipChildren();
                        }
                    }
                } else {
                    json.skipChildren();
                }
            }
            return new Section(line, column, map);
        }

        private int unsigned(int current) throws IOException {
            if (json.currentToken() == JsonToken.VALUE_NULL) {
                return current;
            }
            expect(JsonToken.VALUE_NUMBER_INT);
            long value = json.getLongValue();
            if (value < 0 || value > 0xFFFFFFFFL) {
                throw new SourceMapException("sourcemap: invalid JSON: section offset " + value + " is out of range");
            }
            return (int) value;
        }
    }

    /** Where a map of an indexed map starts in the generated file. */
    private record Section(int line, int column, SourceMap map) {
        void appendTo(Tokens all, int sourceBase, int nameBase) {
            Tokens own = map.tokens;
            for (int i = 0; i < own.size(); i++) {
                int source = own.source(i);
                int name = own.name(i);
                all.add(own.line(i) + line, own.line(i) == 0 ? own.column(i) + column : own.column(i),
                        source == Tokens.NONE ? Tokens.NONE : source + sourceBase, own.sourceLine(i), own.sourceColumn(i),
                        name == Tokens.NONE ? Tokens.NONE : name + nameBase);
            }
        }
    }

    private static String join(String root, String source) {
        if (root.isEmpty() || source.contains("://") || source.startsWith("/")) {
            return source;
        }
        return (root.endsWith("/") ? root.substring(0, root.length() - 1) : root) + "/" + source;
    }

    private static Tokens decode(String mappings, int sourceCount, int nameCount) throws SourceMapException {
        Tokens tokens = new Tokens();
        long[] segment = new long[5];
        int line = 0;
        long column = 0;
        long source = 0;
        long sourceLine = 0;
        long sourceColumn = 0;
        long name = 0;
        for (int from = 0; from < mappings.length(); ) {
            char c = mappings.charAt(from);
            if (c == ';' || c == ',') {
                if (c == ';') {
                    line++;
                    column = 0;
                }
                from++;
                continue;
            }
            int to = from + 1;
            while (to < mappings.length() && mappings.charAt(to) != ';' && mappings.charAt(to) != ',') {
                to++;
            }
            int fields = Vlq.decode(mappings, from, to, segment);
            from = to;
            column += segment[0];
            int tokenSource = Tokens.NONE;
            int tokenName = Tokens.NONE;
            if (fields >= 4) {
                source += segment[1];
                sourceLine += segment[2];
                sourceColumn += segment[3];
                tokenSource = source >= 0 && source < sourceCount ? (int) source : Tokens.NONE;
            }
            if (fields >= 5) {
                name += segment[4];
                tokenName = name >= 0 && name < nameCount ? (int) name : Tokens.NONE;
            }
            tokens.add(line, (int) column, tokenSource, (int) sourceLine, (int) sourceColumn, tokenName);
        }
        return tokens;
    }
}
