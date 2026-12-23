package com.tracewayapp.traceway.monitors.runner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RunnerConfigTest {
    private static final Map<String, String> REQUIRED = Map.of("TRACEWAY_URL", "https://traceway.example//", "TRACEWAY_RUNNER_SECRET", "s");

    @Test
    void needsAnAddressAndTheSecret() {
        assertThrows(IllegalArgumentException.class, () -> RunnerConfig.from(Map.of("TRACEWAY_URL", "https://traceway.example")));
        assertThrows(IllegalArgumentException.class, () -> RunnerConfig.from(Map.of("TRACEWAY_RUNNER_SECRET", "s")));
    }

    @Test
    void defaults() {
        RunnerConfig config = RunnerConfig.from(REQUIRED);
        assertEquals("https://traceway.example", config.baseUrl());
        assertFalse(config.name().isEmpty());
        assertEquals(".", config.harness());
    }

    @ParameterizedTest
    @CsvSource({"'', 2", "0, 2", "1, 1", "16, 16", "17, 2", "many, 2"})
    void workers(String configured, int want) {
        Map<String, String> env = new HashMap<>(REQUIRED);
        env.put("RUNNER_WORKERS", configured);
        assertEquals(want, RunnerConfig.from(env).workers());
    }
}
