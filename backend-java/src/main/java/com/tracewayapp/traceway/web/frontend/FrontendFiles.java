package com.tracewayapp.traceway.web.frontend;

import com.tracewayapp.traceway.db.ResourceFiles;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/** The prebuilt dashboard, packaged from {@code backend/static/frontend}. */
@Component
class FrontendFiles {
    private static final String BINARY = "application/octet-stream";
    private static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("html", "text/html; charset=utf-8"),
            Map.entry("css", "text/css; charset=utf-8"),
            Map.entry("js", "application/javascript; charset=utf-8"),
            Map.entry("txt", "text/plain; charset=utf-8"),
            Map.entry("json", "application/json"),
            Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("svg", "image/svg+xml"),
            Map.entry("ico", "image/x-icon"),
            Map.entry("woff", "font/woff"),
            Map.entry("woff2", "font/woff2"));

    private final Map<String, Optional<byte[]>> read = new ConcurrentHashMap<>();

    /** Paths that try to leave the bundle name no file. */
    Optional<byte[]> file(String name) {
        if (name.isEmpty() || name.contains("..") || name.contains("//") || name.endsWith("/")) {
            return Optional.empty();
        }
        Optional<byte[]> known = read.get(name);
        if (known != null) {
            return known;
        }
        Optional<byte[]> file = Optional.ofNullable(ResourceFiles.read("frontend/" + name));
        if (file.isPresent()) {
            read.put(name, file);
        }
        return file;
    }

    static String typeOf(String name) {
        return TYPES.getOrDefault(name.substring(name.lastIndexOf('.') + 1), BINARY);
    }
}
