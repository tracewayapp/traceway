package com.tracewayapp.traceway.services.contentflag;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class FlagMatcherTest {
    private final FlagMatcher english = FlagMatcher.of(null, null);

    @Test
    void findsWholeTokensWhateverTheirCase() {
        assertEquals(List.of("fuck", "shit"), english.scan("What the FUCK", "this is Shit"));
        assertEquals(List.of("bitch", "son of a bitch"), english.scan("you son of a bitch, I'm in"));
        assertEquals(List.of(), english.scan("the Scunthorpe assessment covered classic hancock analysis",
                "the shipment passed inspection", "a cocktail of assumptions"));
        assertEquals(List.of(), english.scan());
        assertEquals(List.of(), english.scan("", ""));
    }

    @Test
    void customTermsAddToThePacks() {
        FlagMatcher matcher = FlagMatcher.of(null, List.of("acmecorp", "Secret Project"));
        assertEquals(List.of("acmecorp", "secret project"), matcher.scan("mentioning AcmeCorp and the secret project here"));
        assertEquals(List.of("acmecorp", "shit"), matcher.scan("acmecorp is shit"));
        assertEquals(List.of("acmecorp"), FlagMatcher.of(List.of(), List.of("acmecorp")).scan("bullshit about acmecorp"));
    }

    @Test
    void eachLanguageHasItsPack() {
        FlagMatcher spanish = FlagMatcher.of(List.of("es"), null);
        assertEquals(List.of("hijo de puta", "mierda", "puta"), spanish.scan("esto es una mierda, hijo de puta"));
        assertEquals(List.of(), spanish.scan("this is bullshit"));
        assertEquals(List.of("arschloch", "scheiße"), FlagMatcher.of(List.of("de"), null).scan("so eine Scheiße, du Arschloch"));
        assertEquals(List.of("jebote", "sranje"), FlagMatcher.of(List.of("sr"), null).scan("kakvo sranje, jebote"));
        assertEquals(List.of("bullshit"), FlagMatcher.of(List.of("xx", "en"), null).scan("this is bullshit"));
        assertSame(english, FlagMatcher.of(List.of("en"), null));
    }

    @Test
    void theScanIsBounded() {
        assertEquals(List.of(), english.scan("clean ".repeat(256 * 1024 / 6 + 1) + " bullshit"));
        List<String> terms = IntStream.range(0, 30).mapToObj(i -> "customterm" + "x".repeat(i + 1)).toList();
        assertEquals(20, FlagMatcher.of(null, terms).scan(terms.stream().collect(Collectors.joining(" "))).size());
    }
}
