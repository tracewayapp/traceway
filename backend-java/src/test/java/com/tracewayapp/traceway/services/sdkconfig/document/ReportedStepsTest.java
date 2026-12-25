package com.tracewayapp.traceway.services.sdkconfig.document;

import com.tracewayapp.traceway.json.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The scenarios of {@code session_recording_reasons_test.go}. */
class ReportedStepsTest {
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{'event':{'type':'click','value':'#pay'}} | click(#pay)",
        "{'key':'event.name','op':'eq','value':'exception'} | exception",
        "{'key':'http.status','op':'gte','value':1000000} | http.status gte 1e+06",
        "{'key':'http.status','op':'in','values':[500,502.5,'x',true]} | http.status in [500 502.5 x true]",
        "{'key':'body','op':'exists'} | body exists",
        "{'all':[{'key':'a','op':'exists'},{'not':{'key':'b','op':'exists'}}]} | (a exists and not b exists)",
        "{'any':[{'key':'a','op':'exists'},{'key':'b','op':'exists'}]} | (a exists or b exists)"})
    void namesAStep(String match, String label) throws Exception {
        assertEquals(label, Trigger.parseReportedSteps("t", ("[{'match':" + match + "}]").replace('\'', '"')).getFirst().match().label());
    }

    @Test
    void skipsWhatOnlyNewerClientsKnow() throws Exception {
        assertEquals("[{\"match\":{\"key\":\"a\",\"op\":\"exists\"},\"count\":2}]", Json.encodeString(Trigger.parseReportedSteps("t",
                "[{\"new\":{\"x\":[1]},\"match\":{\"op\":\"exists\",\"key\":\"a\",\"weight\":1},\"count\":2}]")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "bad", "null", "[]", "{}", "[null]", "[{}]", "[{\"match\":{\"key\":\"a\",\"op\":\"exists\"}}] x",
            "[{\"match\":{\"key\":\"a\",\"op\":\"exists\"}}] []", "[{\"match\":{\"key\":1}}]", "[{\"match\":{\"key\":\"a\",\"op\":\"like\"}}]"})
    void refusesWhatNoRuleCouldHold(String steps) {
        assertThrows(InvalidDocumentException.class, () -> Trigger.parseReportedSteps("t", steps));
    }

    @Test
    void refusesAnInvalidId() {
        assertThrows(InvalidDocumentException.class,
                () -> Trigger.parseReportedSteps("a b", "[{\"match\":{\"key\":\"a\",\"op\":\"exists\"}}]"));
    }
}
