package com.tracewayapp.traceway.services.symbolication;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SymbolicationConfigurationTest {
    private static void start(String parser) {
        Config config = new Config(Storage.SQLITE, name -> name.equals("SYMBOLICATOR_PARSER") ? parser : "");
        new SymbolicationConfiguration().uploadedSymbols(config, new MemoryObjects()).stop();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "scan", "goja"})
    void takesTheScanAndTheNameOfItsPredecessor(String parser) {
        start(parser);
    }

    @Test
    void refusesAParserItDoesNotHave() {
        assertEquals("symbolicator parser init failed: scopes: unknown bundle parser \"acorn\" (available: scan)",
                assertThrows(IllegalStateException.class, () -> start("acorn")).getMessage());
    }
}
