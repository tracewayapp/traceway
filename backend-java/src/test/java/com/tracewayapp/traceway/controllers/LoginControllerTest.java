package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.web.BodyErrors;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.HttpMessageNotReadableException;
import tools.jackson.core.exc.StreamReadException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LoginControllerTest {
    private static int statusAfter(Exception problem) {
        return LoginController.refusal(new HttpMessageNotReadableException("", problem, null)).status();
    }

    @Test
    void credentialsThatMakeNoSenseAreWrongOnes() {
        assertEquals(401, statusAfter(new StreamReadException(null, "unexpected character")));
        assertEquals(401, LoginController.refusal(new HttpMessageNotReadableException("no body", null)).status());
    }

    @Test
    void aBodyThatDidNotArriveIsNoAttemptToSignIn() {
        assertEquals(400, statusAfter(new BodyErrors.BodyCutOffException("unexpected EOF", new IOException())));
        assertEquals(413, statusAfter(new BodyErrors.MaxBytesException(1)));
        assertEquals(408, statusAfter(new BodyErrors.BodyTooSlowException("request body timed out")));
    }
}
