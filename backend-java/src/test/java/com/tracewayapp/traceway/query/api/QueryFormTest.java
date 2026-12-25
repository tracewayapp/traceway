package com.tracewayapp.traceway.query.api;

import com.tracewayapp.traceway.query.QueryError;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QueryFormTest {
    @Test
    void theBodyComesFirst() {
        QueryForm form = QueryForm.of("query=sum%28x%29&match[]=a", "query=up&match%5B%5D=b&limit");
        assertEquals("sum(x)", form.get("query"));
        assertEquals(List.of("a", "b"), form.all("match[]"));
        assertFalse(form.has("limit"));
        assertFalse(QueryForm.of("", null).has("query"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"query=a;b", "query=%zz", "%=1"})
    void refusesWhatCannotBeRead(String query) {
        QueryError refusal = assertThrows(QueryError.class, () -> QueryForm.of("", query));
        assertEquals(QueryError.Type.BAD_DATA, refusal.type());
    }

    @Test
    void countsTheParameters() {
        QueryForm.of("&".repeat(9_999), "");
        assertThrows(QueryError.class, () -> QueryForm.of("", "&".repeat(10_000)));
    }
}
