package com.tracewayapp.traceway.ext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmbeddedTest {
    private static final Pattern OVERRIDE = Pattern.compile("\\{\"([A-Z0-9_]+)\", &cfg\\.");

    @Test
    void readsTheSameEnvironmentAsGo() throws Exception {
        Set<String> go = new TreeSet<>();
        OVERRIDE.matcher(Files.readString(Path.of("../backend/cmd/run.go"))).results().forEach(m -> go.add(m.group(1)));
        assertEquals(go, new TreeSet<>(Embedded.FROM_ENVIRONMENT));
    }

    @Test
    void neverTakesTheSecretOfTheHost() {
        assertEquals("operator", Traceway.embedded().secret(name -> name.equals("TRACEWAY_JWT_SECRET") ? "operator" : "host"));
        assertEquals("", Traceway.embedded().secret(name -> name.equals("TRACEWAY_JWT_SECRET") ? "" : null));
        assertEquals("option", Traceway.embedded().jwtSecret("option").secret(_ -> "environment"));
        String first = Traceway.embedded().secret(name -> name.equals("JWT_SECRET") ? "host" : null);
        assertTrue(first.matches("[0-9a-f]{64}"), first);
        assertNotEquals(first, Traceway.embedded().secret(_ -> null));
    }

    /** In a process of its own, since the server can only be started once in one. */
    @Test
    void runsInsideAnotherApplication(@TempDir Path directory) throws Exception {
        String said = run(directory, "example.HostApplication");
        assertTrue(said.contains("signed in: 200\n"), said);
        assertTrue(said.contains("dashboards: Mobile Performance, Mobile Performance · iOS App\n"), said);
        assertTrue(said.contains("stopped: true\n"), said);
    }

    @Test
    void answersWhileARequestKeepsTheOnlyCpuBusy(@TempDir Path directory) throws Exception {
        String said = run(directory, BusyApplication.class.getName(), "-XX:ActiveProcessorCount=1");
        assertTrue(said.contains("health: 200\n"), said);
    }

    private static String run(Path directory, String application, String... options) throws Exception {
        Path output = directory.resolve("output");
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx512m", "--enable-native-access=ALL-UNNAMED", "-cp", absolute(System.getProperty("java.class.path"))));
        command.addAll(List.of(options));
        command.add(application);
        Process host = new ProcessBuilder(command)
                .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(host.waitFor(Duration.ofSeconds(90).toMillis(), TimeUnit.MILLISECONDS), "did not end");
        } finally {
            host.destroyForcibly().waitFor();
        }
        String said = Files.readString(output);
        assertEquals(0, host.exitValue(), said);
        return said;
    }

    private static String absolute(String classPath) {
        return String.join(java.io.File.pathSeparator, Pattern.compile(java.io.File.pathSeparator).splitAsStream(classPath)
                .map(entry -> Path.of(entry).toAbsolutePath().toString()).toList());
    }
}
