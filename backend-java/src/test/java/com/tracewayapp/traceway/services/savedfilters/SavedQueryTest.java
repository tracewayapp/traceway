package com.tracewayapp.traceway.services.savedfilters;

import com.tracewayapp.traceway.error.ApiException;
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
        "spans, 'name=GET%20/&search=x ',              name=GET+%2F"})
    void keepsWhatThePageKnows(String page, String typed, String kept) {
        assertEquals(kept, SavedQuery.canonical(page, typed));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "?", "projectId=1", "search=", "search=a;b", "search=%zz"})
    void refusesWhatHasNoFilter(String typed) {
        assertEquals(422, assertThrows(ApiException.class, () -> SavedQuery.canonical("logs", typed)).status());
    }

    @Test
    void refusesWhatIsTooLong() {
        assertThrows(ApiException.class, () -> SavedQuery.canonical("logs", "search=" + "a".repeat(8 << 10)));
        assertFalse(SavedQuery.isPage("issues"));
    }
}
