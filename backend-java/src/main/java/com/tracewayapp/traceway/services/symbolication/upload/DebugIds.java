package com.tracewayapp.traceway.services.symbolication.upload;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.util.Strings;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;

/** ECMA-426 debug ids: the UUID a bundler writes into a bundle and its source map to tie them together. */
public final class DebugIds {
    /** Where the copies stored under a debug id live, below the project's source maps. */
    public static final String DIRECTORY = "by-debug-id/";

    private static final int COMMENT_TAIL_BYTES = 4096;
    private static final Pattern UUID =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern BUNDLE_COMMENT = Pattern.compile("//[#@] debugId=([0-9a-fA-F-]{36})");

    private DebugIds() {}

    private record MapFields(@JsonProperty("debugId") String debugId, @JsonProperty("debug_id") String legacyDebugId) {}

    /** The id in lowercase, or "" when it is not a UUID. */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String id = Strings.trimSpace(raw).toLowerCase(Locale.ROOT);
        return UUID.matcher(id).matches() ? id : "";
    }

    public static String mapName(String debugId) {
        return DIRECTORY + debugId + ".js.map";
    }

    public static String bundleName(String debugId) {
        return DIRECTORY + debugId + ".js";
    }

    /** The id an uploaded map (its {@code debugId} field) or bundle (its last {@code //# debugId=} comment) carries, or "". */
    public static String extract(String fileName, byte[] data) {
        return fileName.endsWith(".map") ? fromMap(data) : fromBundle(data);
    }

    private static String fromMap(byte[] data) {
        try {
            MapFields fields = Json.decode(data, MapFields.class);
            if (fields == null) {
                return "";
            }
            String id = normalize(fields.debugId());
            return id.isEmpty() ? normalize(fields.legacyDebugId()) : id;
        } catch (JacksonException e) {
            return "";
        }
    }

    private static String fromBundle(byte[] data) {
        int from = Math.max(0, data.length - COMMENT_TAIL_BYTES);
        Matcher comment = BUNDLE_COMMENT.matcher(new String(data, from, data.length - from, StandardCharsets.ISO_8859_1));
        String last = "";
        while (comment.find()) {
            last = comment.group(1);
        }
        return normalize(last);
    }
}
