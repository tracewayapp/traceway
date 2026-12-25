package com.tracewayapp.traceway.services.synthetics.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.net.CallContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class CommandsTest {
    private static final int LIMIT = 100;

    @Test
    void keepsTheEndOfWhatAProgramPrints() throws Exception {
        try (CallContext ctx = CallContext.withTimeout(Duration.ofSeconds(20))) {
            Commands.Finished finished = Commands.run(ctx, shell("printf '%0200d' 7"), LIMIT);
            assertEquals(LIMIT, finished.output().length());
            assertTrue(finished.ok() && finished.output().endsWith("007"));
        }
    }

    @Test
    void anInterruptedRunIsDeadBeforeItReturns(@TempDir Path dir) throws Exception {
        Path started = dir.resolve("started");
        CompletableFuture<Boolean> outlived = new CompletableFuture<>();
        Thread run = Thread.ofPlatform().start(() -> {
            try (CallContext ctx = CallContext.withTimeout(Duration.ofSeconds(20))) {
                Commands.run(ctx, shell("echo $$ > '" + started + "'; exec sleep 25"), LIMIT);
            } catch (InterruptedException e) {
                outlived.complete(isAlive(started));
            } catch (Exception e) {
                outlived.completeExceptionally(e);
            }
        });
        while (!Files.exists(started) || Files.size(started) == 0) {
            Thread.sleep(10);
        }
        run.interrupt();
        assertFalse(outlived.get(10, TimeUnit.SECONDS));
    }

    private static ProcessBuilder shell(String script) {
        return new ProcessBuilder(Commands.leadingGroup(List.of("sh", "-c", script))).redirectErrorStream(true);
    }

    private static boolean isAlive(Path pid) {
        try {
            return ProcessHandle.of(Long.parseLong(Files.readString(pid).strip())).map(ProcessHandle::isAlive).orElse(false);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
