package com.tracewayapp.traceway.services.synthetics.browser;

import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.util.Quoting;
import com.tracewayapp.traceway.util.Utf8;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Starting programs and collecting what they print. */
final class Commands {
    private Commands() {}

    private static final Pattern ANSI = Pattern.compile("\u001b\\[[0-9;]*m");
    private static final int MAX_MESSAGE_BYTES = 2000;
    /** How long a program that has ended may keep its output open through a child it left behind. */
    private static final Duration OUTPUT_GRACE = Duration.ofSeconds(10);

    /** Looks a program up in the PATH. */
    static Path find(String program) throws BrowserException {
        String path = System.getenv("PATH");
        for (String dir : (path == null ? "" : path).split(":")) {
            Path file = Path.of(dir.isEmpty() ? "." : dir, program);
            if (Files.isRegularFile(file) && Files.isExecutable(file)) {
                return file.toAbsolutePath();
            }
        }
        throw new BrowserException("exec: " + Quoting.quote(program) + ": executable file not found in $PATH");
    }

    private static Path findOrNull(String program) {
        try {
            return find(program);
        } catch (BrowserException e) {
            return null;
        }
    }

    /** A command that leads a process group, so its whole family can be ended with {@link #killGroup}. */
    static List<String> leadingGroup(List<String> command) {
        Path setsid = findOrNull("setsid");
        return setsid == null ? command : Stream.concat(Stream.of(setsid.toString()), command.stream()).toList();
    }

    /** Ends a running process and everything it started, including children that were orphaned to init. */
    static void killGroup(Process process) {
        if (!process.isAlive()) {
            return;
        }
        List<ProcessHandle> family = process.descendants().toList();
        Path kill = findOrNull("kill");
        if (kill != null) {
            try {
                new ProcessBuilder(kill.toString(), "-KILL", "--", "-" + process.pid())
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            } catch (IOException e) {
                // The handles below still reach everything that has not been orphaned.
            }
        }
        process.destroyForcibly();
        family.forEach(ProcessHandle::destroyForcibly);
    }

    /** The last {@code limit} bytes a process prints, and whether it ended well. */
    record Finished(String output, boolean ok) {}

    /** Runs a program that leads a process group. The end of the context and an interrupt kill it with its whole family. */
    static Finished run(CallContext ctx, ProcessBuilder program, int limit) throws IOException, InterruptedException {
        Process process = program.start();
        process.getOutputStream().close();
        Closeable kill = ctx.closeOnEnd(() -> killGroup(process));
        try {
            return collect(process, limit);
        } catch (InterruptedException e) {
            killGroup(process);
            // The caller may end this process next, or delete the directory the program writes to.
            process.onExit().join();
            throw e;
        } finally {
            ctx.release(kill);
        }
    }

    /** Waits for the process; its output is cut off shortly after it ended, whoever still holds it. */
    static Finished collect(Process process, int limit) throws InterruptedException {
        ByteArrayOutputStream kept = new ByteArrayOutputStream();
        Thread reader = Thread.ofVirtual().start(() -> keepTail(process.getInputStream(), kept, limit));
        int exit = process.waitFor();
        boolean closed = reader.join(OUTPUT_GRACE);
        if (!closed) {
            try {
                process.getInputStream().close();
            } catch (IOException e) {
                // Nobody reads it anymore.
            }
        }
        byte[] all;
        synchronized (kept) {
            all = kept.toByteArray();
        }
        int from = Math.max(0, all.length - limit);
        return new Finished(new String(all, from, all.length - from, StandardCharsets.UTF_8), exit == 0 && closed);
    }

    private static void keepTail(InputStream in, ByteArrayOutputStream kept, int limit) {
        byte[] buffer = new byte[8192];
        try {
            for (int n; (n = in.read(buffer)) >= 0; ) {
                synchronized (kept) {
                    kept.write(buffer, 0, n);
                    if (kept.size() > 64 * limit) {
                        byte[] all = kept.toByteArray();
                        kept.reset();
                        kept.write(all, all.length - limit, limit);
                    }
                }
            }
        } catch (IOException e) {
            // The process was killed or its output closed: what was read is kept.
        }
    }

    static boolean ended(Process process, Duration within) throws InterruptedException {
        return process.waitFor(within.toMillis(), TimeUnit.MILLISECONDS);
    }

    static String withoutAnsi(String text) {
        return Utf8.head(ANSI.matcher(text).replaceAll(""), MAX_MESSAGE_BYTES);
    }

    static String firstLines(String output, int count) {
        List<String> lines = List.of(output.strip().split("\n", -1));
        return withoutAnsi(String.join(" | ", lines.subList(0, Math.min(count, lines.size()))));
    }
}
