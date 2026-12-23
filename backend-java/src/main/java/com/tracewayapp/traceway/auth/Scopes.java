package com.tracewayapp.traceway.auth;

/** {@code models.ScopeRead / ScopeWrite}. */
public final class Scopes {
    private Scopes() {}

    public static final String READ = "traceway:read";
    public static final String WRITE = "traceway:write";

    /** {@code models.ParseRequestedScope}: write when any space-separated entry is the write scope, else read. */
    public static String parseRequested(String raw) {
        for (String s : raw.trim().split("\\s+")) {
            if (s.equals(WRITE)) {
                return WRITE;
            }
        }
        return READ;
    }
}
