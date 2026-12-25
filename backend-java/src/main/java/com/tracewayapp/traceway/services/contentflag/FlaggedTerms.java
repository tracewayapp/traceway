package com.tracewayapp.traceway.services.contentflag;

import com.tracewayapp.traceway.util.Strings;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The built-in term lists, one per language that separates words, scanned for in AI conversations. */
public final class FlaggedTerms {
    /** What a project gets until it chooses packs. */
    public static final List<String> DEFAULT_LANGUAGES = List.of("en");

    private static final Map<String, List<String>> PACKS = load("de", "en", "es", "fr", "it", "pt", "sr");

    private FlaggedTerms() {}

    private static Map<String, List<String>> load(String... languages) {
        Map<String, List<String>> packs = new TreeMap<>();
        for (String language : languages) {
            String resource = "/contentflag/terms/" + language + ".txt";
            try (InputStream in = FlaggedTerms.class.getResourceAsStream(resource)) {
                if (in == null) {
                    throw new IllegalStateException("missing resource " + resource);
                }
                String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                packs.put(language, Arrays.stream(text.split("\n")).map(Strings::trimSpace).filter(t -> !t.isEmpty()).toList());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return packs;
    }

    /** The codes of the packs, sorted. */
    public static List<String> languages() {
        return List.copyOf(PACKS.keySet());
    }

    static List<String> of(String language) {
        return PACKS.getOrDefault(language, List.of());
    }
}
