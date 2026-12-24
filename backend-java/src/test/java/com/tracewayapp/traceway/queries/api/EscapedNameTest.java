package com.tracewayapp.traceway.queries.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class EscapedNameTest {
    @ParameterizedTest
    @CsvSource({
        "room, room", "host.name, host.name", "U__host_2e_name, host.name", "U__a__b, a_b", "U___e9_t_1F600_, é't😀'",
        // Not an encoding.
        "U__a_b, U__a_b", "U__a_zz_b, U__a_zz_b", "U__a_d800_, U__a_d800_", "U__a_1234567_, U__a_1234567_",
    })
    void decodes(String name, String decoded) {
        assertEquals(decoded.replace("'", ""), EscapedName.decode(name));
    }
}
