package com.tracewayapp.traceway.ingest.hash;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.symbolication.JsStack;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** exception_hashes.json was written by the Go server's {@code ComputeExceptionHash} and {@code jsstack.Canonicalize}. */
class ExceptionHashTest {
    record Case(String trace, boolean isMessage, String hash, String canonical) {}

    private static Case[] cases() throws IOException {
        // A larger generated set can be checked with -Dtraceway.hashes=<file>.
        String override = System.getProperty("traceway.hashes");
        try (InputStream in = override != null ? Files.newInputStream(Path.of(override))
                : ExceptionHashTest.class.getResourceAsStream("/ingest/exception_hashes.json")) {
            return GoJson.decode(in.readAllBytes(), Case[].class);
        }
    }

    @Test
    void hashesEqualTheGoServers() throws IOException {
        for (Case c : cases()) {
            assertEquals(c.hash(), ExceptionHash.of(c.trace(), c.isMessage()), () -> GoJson.encodeString(c));
        }
    }

    @Test
    void canonicalizesJavaScriptStacksLikeTheGoServer() throws IOException {
        for (Case c : cases()) {
            assertEquals(c.canonical(), JsStack.canonicalize(c.trace()), () -> GoJson.encodeString(c));
        }
    }

    @Test
    void ignoresMessagesAddressesAndDirectories() {
        assertEquals(ExceptionHash.of("Error: user 12345 at 0xc0001\n\t/home/a/src/main.go:33", false),
                ExceptionHash.of("Error: user 99999 at 0xfe\n\t/build/src/main.go:33", false));
        assertNotEquals(ExceptionHash.of("Error: a\n\tmain.go:33", false), ExceptionHash.of("Error: a\n\tmain.go:34", false));
        assertNotEquals(ExceptionHash.of("AppHang: blocked for 3.2 s", true), ExceptionHash.of("AppHang: blocked for 5.0 s", true));
    }

    @Test
    void staysFastOnHostileTraces() {
        int size = 1_000_000;
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertAll(
                () -> ExceptionHash.of("x".repeat(size), false),
                () -> ExceptionHash.of("Error: a\n" + "/a".repeat(size / 2), false),
                () -> ExceptionHash.of("Error: a\n" + "\n".repeat(size), false),
                () -> ExceptionHash.of("Error: a\n" + " ".repeat(size) + "x", false),
                () -> ExceptionHash.of("Error: a\n" + "a-".repeat(size / 2) + ":/", false),
                () -> ExceptionHash.of("Error: a\n" + "1:".repeat(size / 2), false),
                () -> ExceptionHash.of("AppHang\n#1 " + " (".repeat(size / 2), false),
                () -> ExceptionHash.of("AppHang\n#00 pc 1 " + "a ".repeat(size / 2), false)));
    }
}
