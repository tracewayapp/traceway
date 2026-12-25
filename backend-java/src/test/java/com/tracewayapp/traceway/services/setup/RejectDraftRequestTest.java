package com.tracewayapp.traceway.services.setup;

import com.tracewayapp.traceway.dto.setup.RejectDraftRequest;
import com.tracewayapp.traceway.json.Json;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RejectDraftRequestTest {
    @ParameterizedTest
    @CsvSource(quoteCharacter = '\'', textBlock = """
            '{}',                          ''
            '{"reason":"later"}',          later
            '{"reason":5,"Reason":"big"}', big
            '{"reason":"kept","reason":5}', kept
            '{"reason":null}',             ''
            '{"reason":["a"]}',            ''
            """)
    void onlyATextIsAReason(String body, String reason) {
        assertEquals(reason, Json.decode(body, RejectDraftRequest.class).reason());
    }
}
