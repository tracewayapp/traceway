package com.tracewayapp.traceway.services.savedfilters;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.util.UrlText;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SavedQueryTest {
    @ParameterizedTest
    @CsvSource({
        "logs,  ?search=a+b&projectId=1&attr=y&attr=x, attr=y&attr=x&search=a+b",
        "logs,  body=&chart=count,                     chart=count",
        "spans, 'name=GET%20/&search=x ',              name=GET+%2F",
        "logs,  service=payments&serviceOp=%21%3D&scopeOp=%7E%3D&scopeName=api&field=serviceName%21%3Dapi, "
                + "field=serviceName%21%3Dapi&scopeName=api&scopeOp=~%3D&service=payments&serviceOp=%21%3D",
        "spans, service=api&attr=log.region%3Deu&filterOrder=attr0%2Cservice, "
                + "attr=log.region%3Deu&filterOrder=attr0%2Cservice&service=api"})
    void keepsWhatThePageKnows(String page, String typed, String kept) {
        assertEquals(kept, SavedQuery.canonical(page, typed));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "?", "projectId=1", "search=", "filterOrder=attr0%2Cservice", "search=a;b", "search=%zz"})
    void refusesWhatHasNoFilter(String typed) {
        assertEquals(422, assertThrows(ApiException.class, () -> SavedQuery.canonical("logs", typed)).status());
    }

    @Test
    void refusesWhatIsTooLong() {
        assertThrows(ApiException.class, () -> SavedQuery.canonical("logs", "search=" + "a".repeat(8 << 10)));
        assertFalse(SavedQuery.isPage("not-a-page"));
    }

    private static String chips(String... chips) {
        return Stream.of(chips).map(chip -> "chip=" + UrlText.queryEscape(chip)).collect(Collectors.joining("&"));
    }

    @Test
    void keepsTheChipsOfOtherPagesInTheirOrder() {
        String attribute = """
                {"kind":"attr","key":"client.id","value":"","op":"!?="}""";
        String text = """
                {"kind":"text","key":"text","value":"abc"}""";
        String field = """
                {"kind":"field","key":"ruleId","value":"7"}""";
        assertEquals(chips(attribute, text, field, attribute),
                SavedQuery.canonical("sessions", "projectId=1&preset=1h&" + chips(attribute, " " + text, field, attribute)));
        assertThrows(ApiException.class, () -> SavedQuery.canonical("sessions", chips(field, field)), "a field is set once");
        assertThrows(ApiException.class, () -> SavedQuery.canonical("sessions", "preset=1h"));
        assertThrows(ApiException.class, () -> SavedQuery.canonical("endpoints", chips(field)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "{\"kind\":\"attr\",\"key\":\" \",\"op\":\"=\"}",
        "{\"kind\":\"attr\",\"key\":\"x\",\"op\":\"bad\",\"value\":\"y\"}",
        "{\"kind\":\"attr\",\"key\":\"x\",\"op\":\"?=\",\"value\":\"y\"}",
        "{\"kind\":\"text\",\"key\":\"text\",\"value\":\" \"}",
        "{\"kind\":\"text\",\"key\":\"text\",\"value\":\"x\",\"op\":\"=\"}",
        "{\"kind\":\"field\",\"key\":\"text\",\"value\":\"x\"}", "{\"kind\":\"field\",\"key\":\"@\",\"value\":\"x\"}",
        "{\"kind\":\"field\",\"key\":\"projectId\",\"value\":\"x\"}", "{\"kind\":\"other\",\"key\":\"text\",\"value\":\"x\"}"})
    void refusesChipsThePageCannotShow(String chip) {
        ApiException refusal = assertThrows(ApiException.class, () -> SavedQuery.canonical("sessions", chips(chip)));
        assertEquals("Invalid condition for this page", refusal.getMessage());
    }
}
