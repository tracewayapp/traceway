package com.tracewayapp.traceway.services.synthetics.browser;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SandboxTest {
    private static final String HARNESS = "/opt/harness";
    private static final String RUN = HARNESS + "/.runs/run-1";
    private static final List<String> ARGUMENTS = Sandbox.arguments(new Sandbox.Paths(Path.of("/usr/local/bin/node"),
            Path.of(HARNESS), Path.of(RUN), Path.of("/opt/ms-playwright")));

    private static int at(String... words) {
        return Collections.indexOfSubList(ARGUMENTS, List.of(words));
    }

    private static int bind(String option, String path) {
        return at(option, path, path);
    }

    @Test
    void theHarnessIsReadOnlyAndSiblingRunsAreHidden() {
        int harness = bind("--ro-bind", HARNESS);
        int hidden = at("--tmpfs", HARNESS + "/.runs");
        int run = bind("--bind", RUN);
        assertTrue(0 <= harness && harness < hidden && hidden < run, ARGUMENTS::toString);
        assertEquals(-1, bind("--bind", HARNESS), "a script could change node_modules for the next tenant");
        assertEquals(-1, at("--tmpfs", HARNESS), "node_modules would be gone");
    }

    @Test
    void etcIsNeverBoundAsAWhole() {
        for (String option : List.of("--bind", "--ro-bind", "--ro-bind-try", "--dev-bind")) {
            assertEquals(-1, bind(option, "/etc"));
        }
        assertTrue(bind("--ro-bind-try", "/etc/resolv.conf") >= 0);
    }

    @Test
    void processesAreIsolatedAndTheNetworkIsNot() {
        assertTrue(ARGUMENTS.containsAll(List.of("--unshare-pid", "--die-with-parent")));
        assertTrue(at("--proc", "/proc") >= 0);
        assertFalse(ARGUMENTS.contains("--unshare-net"));
    }

    @Test
    void nodeAndTheBrowsersAreVisible() {
        assertTrue(bind("--ro-bind-try", "/usr/local/bin") >= 0);
        assertTrue(bind("--ro-bind-try", "/opt/ms-playwright") >= 0);
    }

    @Test
    void settings(@TempDir Path dir) throws BrowserException {
        assertEquals(Sandbox.OFF, Sandbox.resolve(" OFF ", dir));
        BrowserException unknown = assertThrows(BrowserException.class, () -> Sandbox.resolve("docker", dir));
        assertTrue(unknown.getMessage().contains("auto, bwrap, or off"), unknown.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "auto"})
    void autoNeverFails(String configured, @TempDir Path dir) {
        assertDoesNotThrow(() -> Sandbox.resolve(configured, dir));
    }
}
