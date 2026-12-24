package com.tracewayapp.traceway.mcp.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tracewayapp.traceway.mcp.json.GoStruct;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The messages the MCP server of Go answers with, for the same documents. */
class SegmentJsonTest {
    @GoStruct("main.A")
    record Ids(List<Long> ids) {}

    @GoStruct("main.B")
    record Outer(List<Ids> x, Long n) {}

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
        "{\"n\":1.5}|json: cannot unmarshal \"1.5\" into Go struct field main.B.n of type int",
        "{\"x\":[{\"ids\":[1,1.5]}]}|json: cannot unmarshal \"1.5\" into main.B[]main.Amain.A[]int.x.0.ids.1 of type int",
    })
    void aValueOfAnotherTypeIsNamedByItsPath(String document, String message) {
        JsonReadException refused = assertThrows(JsonReadException.class,
                () -> SegmentJson.decode(document.getBytes(StandardCharsets.UTF_8), Outer.class));
        assertEquals(message, refused.getMessage());
    }
}
