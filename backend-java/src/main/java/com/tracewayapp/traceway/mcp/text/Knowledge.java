package com.tracewayapp.traceway.mcp.text;

import com.tracewayapp.traceway.db.ResourceFiles;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The operator playbooks of {@code cli/pkg/mcpserver/knowledge}, packaged from there, in the flavor the MCP servers
 * serve: the instructions, the {@code traceway://knowledge} resources and the prompt bodies.
 */
public final class Knowledge {
    private Knowledge() {}

    private static final String ROOT = "mcp/knowledge/";
    private static final String OVERVIEW = "learn/overview.md";

    /** Served as they are: the server instructions, and the tool map, whose subject is the CLI commands themselves. */
    private static final Set<String> VERBATIM = Set.of("instructions.md", "write-instructions.md", "tool-map.md");

    private static final Pattern MD_LINK = Pattern.compile("\\[([^\\]\\n]*)\\]\\(([a-z0-9-]+\\.md)(#[^)\\s]*)?\\)");
    private static final Pattern CHUNK_NAME = Pattern.compile("(^|[^A-Za-z0-9/_.-])([a-z0-9-]+\\.md)\\b");

    /** A chunk's file name ({@code rum.md}) to its path ({@code learn/rum.md}). */
    private static final Map<String, String> CHUNK_PATHS = chunkPaths();
    private static final CliTranslator TRANSLATOR = new CliTranslator(Knowledge::linkChunks);
    private static final Map<String, String> RENDERED = new ConcurrentHashMap<>();

    /** The chunk in the MCP flavor. A missing chunk or malformed markers are build defects and throw. */
    public static String chunk(String name) {
        return RENDERED.computeIfAbsent(name, Knowledge::render);
    }

    private static String render(String name) {
        String text;
        try {
            text = Flavor.MCP.select(source(ROOT + name));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("mcp knowledge: " + name + ": " + e.getMessage(), e);
        }
        return VERBATIM.contains(name) ? text : translate(text);
    }

    static String source(String resource) {
        byte[] data = ResourceFiles.read(resource);
        if (data == null) {
            throw new IllegalStateException("missing packaged MCP text " + resource);
        }
        return new String(data, StandardCharsets.UTF_8);
    }

    /** A chunk or template, written for Traceway alone: a bare {@code --flag} span is a Traceway CLI flag. */
    static String translate(String text) {
        return TRANSLATOR.toMcp(text, true);
    }

    /** A setup file, which also documents other tools' flags, so bare flag spans are left alone. */
    static String translateHandWritten(String text) {
        return TRANSLATOR.toMcp(text, false);
    }

    /** The resource that serves a chunk. */
    public static String resourceUri(String chunk) {
        return "traceway://knowledge/" + (chunk.equals(OVERVIEW) ? "learn" : chunk.substring(0, chunk.length() - ".md".length()));
    }

    private static Map<String, String> chunkPaths() {
        Map<String, String> paths = new HashMap<>();
        for (String directory : new String[] {"", "learn/"}) {
            for (String file : ResourceFiles.list(ROOT + directory)) {
                String path = directory + file;
                if (file.endsWith(".md") && !VERBATIM.contains(path) && !path.equals(OVERVIEW)) {
                    paths.put(file, path);
                }
            }
        }
        return Map.copyOf(paths);
    }

    private static String linkChunks(String line) {
        line = MD_LINK.matcher(line).replaceAll(link -> {
            String path = CHUNK_PATHS.get(link.group(2));
            if (path == null) {
                return Matcher.quoteReplacement(link.group());
            }
            String uri = resourceUri(path);
            return Matcher.quoteReplacement(link.group(1).equals(link.group(2)) ? "`" + uri + "`" : "[" + link.group(1) + "](" + uri + ")");
        });
        return CHUNK_NAME.matcher(line).replaceAll(name -> {
            String path = CHUNK_PATHS.get(name.group(2));
            return Matcher.quoteReplacement(path == null ? name.group() : name.group(1) + resourceUri(path));
        });
    }
}
