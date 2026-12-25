package com.tracewayapp.traceway.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * The environment of the process, and {@code .env} in the working directory for what the environment does not set.
 */
public final class Env {
    private Env() {}

    private static final Map<String, String> DOTENV = new HashMap<>();

    /** Loads ./.env if present. A file that is missing, cannot be read or has a mistake in it counts as empty. */
    public static void loadDotEnv() {
        Path file = Path.of(".env");
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            DOTENV.putAll(DotEnv.parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)));
        } catch (IOException | DotEnv.SyntaxException e) {
            // The environment may well hold everything.
        }
    }

    /** {@code ""} when unset. */
    public static String get(String name) {
        String v = System.getenv(name);
        if (v != null) {
            return v;
        }
        return DOTENV.getOrDefault(name, "");
    }

    /** Null when unset. */
    public static String lookup(String name) {
        String v = System.getenv(name);
        return v != null ? v : DOTENV.get(name);
    }
}
