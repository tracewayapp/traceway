package com.tracewayapp.traceway.services.contentflag;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/** Finds flagged terms in text by whole words, so a term never matches inside a longer word. */
public final class FlagMatcher {
    /** Bounds the work per text: conversation payloads can reach megabytes. */
    private static final int MAX_SCAN_BYTES = 256 * 1024;
    private static final int MAX_MATCHES = 20;

    private static final Map<List<String>, FlagMatcher> PACK_MATCHERS = new ConcurrentHashMap<>();

    private final Set<String> words = new HashSet<>();
    private final List<List<String>> phrases = new ArrayList<>();

    private FlagMatcher(List<String> languages, List<String> customTerms) {
        languages.forEach(language -> FlaggedTerms.of(language).forEach(this::add));
        customTerms.forEach(this::add);
    }

    /**
     * @param languages the packs to use; null is the default pack, an empty list none
     * @param customTerms the project's own terms, or null
     */
    public static FlagMatcher of(List<String> languages, List<String> customTerms) {
        List<String> packs = languages == null ? FlaggedTerms.DEFAULT_LANGUAGES : languages;
        if (customTerms == null || customTerms.isEmpty()) {
            return PACK_MATCHERS.computeIfAbsent(packs.stream().sorted().toList(), key -> new FlagMatcher(key, List.of()));
        }
        return new FlagMatcher(packs, customTerms);
    }

    private void add(String term) {
        List<String> tokens = tokenize(term, Integer.MAX_VALUE);
        if (tokens.size() == 1) {
            words.add(tokens.getFirst());
        } else if (!tokens.isEmpty()) {
            phrases.add(tokens);
        }
    }

    /** The terms found, sorted and without duplicates; phrases are joined with a space. */
    public List<String> scan(String... texts) {
        Set<String> found = new TreeSet<>();
        for (String text : texts) {
            List<String> tokens = tokenize(text, MAX_SCAN_BYTES);
            for (int i = 0; i < tokens.size() && found.size() < MAX_MATCHES; i++) {
                if (words.contains(tokens.get(i))) {
                    found.add(tokens.get(i));
                }
                for (List<String> phrase : phrases) {
                    if (i + phrase.size() <= tokens.size() && tokens.subList(i, i + phrase.size()).equals(phrase)) {
                        found.add(String.join(" ", phrase));
                    }
                }
            }
        }
        return found.stream().limit(MAX_MATCHES).toList();
    }

    private static List<String> tokenize(String text, int maxBytes) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int bytes = 0;
        for (int i = 0; i < text.length(); ) {
            int rune = text.codePointAt(i);
            i += Character.charCount(rune);
            bytes += rune < 0x80 ? 1 : rune < 0x800 ? 2 : rune < 0x10000 ? 3 : 4;
            if (bytes > maxBytes) {
                break;
            }
            if (Character.isLetter(rune) || Character.isDigit(rune)) {
                current.appendCodePoint(Character.toLowerCase(rune));
            } else if (!current.isEmpty()) {
                tokens.add(current.toString());
                current.setLength(0);
            }
        }
        if (!current.isEmpty()) {
            tokens.add(current.toString());
        }
        return tokens;
    }
}
