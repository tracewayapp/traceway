package com.tracewayapp.traceway.web;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RedirectsTest {
    @ParameterizedTest
    @CsvSource(textBlock = """
            https://id.example/login?a=%20b, https://id.example/login?a=%20b
            https://id.example/sign in,      https://id.example/sign%20in
            https://id.example/é,            https://id.example/%c3%a9
            """)
    void escapesOnlyWhatAHeaderCannotCarry(String location, String sent) {
        assertEquals(sent, Redirects.encoded(location));
    }

    @ParameterizedTest
    @CsvSource({"'/a\r\nSet-Cookie: x', '/a  Set-Cookie:%20x'"})
    void aLineBreakDoesNotStartAnotherHeader(String location, String sent) {
        assertEquals(sent, Redirects.encoded(location));
    }
}
