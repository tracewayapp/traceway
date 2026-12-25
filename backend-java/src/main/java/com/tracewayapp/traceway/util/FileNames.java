package com.tracewayapp.traceway.util;

/** Go's {@code path/filepath} on slash-separated paths. */
public final class FileNames {
    private FileNames() {}

    /** {@code filepath.Base}: the last element, "." for an empty path and "/" for one of slashes only. */
    public static String base(String path) {
        if (path.isEmpty()) {
            return ".";
        }
        String trimmed = Strings.trimRight(path, '/');
        return trimmed.isEmpty() ? "/" : trimmed.substring(trimmed.lastIndexOf('/') + 1);
    }

    /** {@code filepath.Ext}: from the last dot of the last element, "" without one. */
    public static String extension(String path) {
        int dot = path.lastIndexOf('.');
        return dot <= path.lastIndexOf('/') ? "" : path.substring(dot);
    }
}
