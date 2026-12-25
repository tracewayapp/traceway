package com.tracewayapp.traceway.services.sso;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SealerTest {
    /** Sealed by gorilla/securecookie v1.1.2 for this secret at this time: the id of a session and the session. */
    private static final String GO_COOKIE =
            "MTc5ODIwNjg4OHxwSC0weVN1TUV0MVk0ekUxMG9RTlhLN0RoOFVuWE5vPXzQkCEDiAshaQMgPpvOhB4Mcvd-nwp7tydW5d6NZsi68g==";
    private static final String GO_ROW =
            "MTc5ODIwNjg4OHw0QnVLakc1N2FyTW52YkNTREZuNWh4MWZ4cWdReXJ4emxkaUFfZno1b3JGaXprVkdNcndxRTRnd1B4UTZhSGYwX29yR0JQTVVPdGF2QkJfajlX"
            + "X3VYWHZnQ3l5NlFDdmROc3p0VXVoUVFPMl9MYmJTWU1LbEJBTG1UT3pfOFp0TF9oWnRlMFpoV1hqRkdxeEJhSlRZQWxKMzRiQkFCd05yaEtuNV9XM1ljcEdI"
            + "NW11aEF4X3hnNzBHc3N0cVo1QUVCWkpsejYtbE1oQS11RjBvVEVLNTA0dkt5TmlXV1BLQzZDdl9JM0xHOGRiekVzTWh5RWU1cTRTbVgtcEZ3UUd1QlBlUTlH"
            + "cnZ1dEdLMXp6TnViUlJQVUYtaUw5eWZBPT18Z_6QpI2RfSi5aaiGgbSpdf15JMPTfPoVjGM2dLj2idk=";
    private static final Instant SEALED = Instant.ofEpochSecond(1_798_206_888);

    private final Sealer sealer = new Sealer(SsoSessions.COOKIE, "a secret for the tests");

    @Test
    void opensWhatTheGoServerSealed() {
        assertEquals("ID7", Gob.decodeText(sealer.open(GO_COOKIE, SEALED).orElseThrow()));
        Map<String, byte[]> started = Gob.decodeMap(sealer.open(GO_ROW, SEALED).orElseThrow());
        assertEquals("one==", SsoSessions.state(started.get("openid-connect")).orElseThrow());
    }

    @Test
    void opensNothingElse() {
        byte[] value = "text".getBytes(StandardCharsets.UTF_8);
        String sealed = sealer.seal(value, SEALED);
        assertArrayEquals(value, sealer.open(sealed, SEALED).orElseThrow());
        assertTrue(sealer.open(sealed, SEALED.plus(Duration.ofDays(31))).isEmpty());
        assertTrue(new Sealer("other", "a secret for the tests").open(sealed, SEALED).isEmpty());
        assertTrue(new Sealer(SsoSessions.COOKIE, "another secret").open(sealed, SEALED).isEmpty());
        assertTrue(sealer.open("", SEALED).isEmpty());
        assertTrue(sealer.open("!", SEALED).isEmpty());
        byte[] bytes = Base64.getUrlDecoder().decode(sealed);
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] ^= 1;
            assertTrue(sealer.open(Base64.getUrlEncoder().encodeToString(bytes), SEALED).isEmpty(), "byte " + i);
            bytes[i] ^= 1;
        }
    }
}
