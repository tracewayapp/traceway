package com.tracewayapp.traceway.ops.systemd;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.util.GoStrings;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

/**
 * Talks to the systemd unit the server runs in (Type=notify, WatchdogSec): asks for more time while migrations run, says when
 * the server is ready, and keeps the watchdog quiet. Without NOTIFY_SOCKET it does nothing.
 */
public final class Systemd {
    /** How often a running migration asks for more time, how much, and until when, so a stalled one still times out. */
    record Extension(Duration every, Duration window, Duration budget) {
        static final Extension MIGRATIONS = new Extension(Duration.ofSeconds(10), Duration.ofMinutes(1), Duration.ofMinutes(30));
    }

    interface Notifier {
        void send(String state) throws IOException;
    }

    private static final Duration LONGEST_HEARTBEAT = Duration.ofSeconds(5);

    private Systemd() {}

    /** Asks for more startup time until it is closed. */
    public static AutoCloseable extendStartup() {
        Notifier notifier = notifier();
        return notifier == null ? () -> {} : extendStartup(Extension.MIGRATIONS, notifier);
    }

    static AutoCloseable extendStartup(Extension extension, Notifier notifier) {
        CountDownLatch finished = new CountDownLatch(1);
        Thread thread = Thread.ofPlatform().daemon().name("systemd-startup").start(() -> {
            long deadline = System.nanoTime() + extension.budget().toNanos();
            Delivery delivery = new Delivery(notifier, "extend systemd migration timeout");
            for (long left = extension.budget().toNanos(); left >= 1000; left = deadline - System.nanoTime()) {
                // The last extension ends with the budget too.
                delivery.send("EXTEND_TIMEOUT_USEC=" + Math.min(left, extension.window().toNanos()) / 1000);
                if (ended(finished, extension.every())) {
                    return;
                }
            }
        });
        return () -> {
            finished.countDown();
            // systemd must not see an extension after it was told the server is ready.
            thread.join();
        };
    }

    /** Reports the server as started and begins the watchdog heartbeat the unit asks for. */
    public static void ready() {
        Notifier notifier = notifier();
        if (notifier != null) {
            try {
                notifier.send("READY=1");
                Log.logf("Notified systemd that service is ready");
            } catch (IOException e) {
                report("notify systemd that service is ready", e);
            }
        }
        Duration heartbeat;
        try {
            heartbeat = heartbeat(name -> {
                String value = System.getenv(name);
                return value == null ? "" : value;
            }, ProcessHandle.current().pid());
        } catch (IllegalArgumentException e) {
            report("read systemd watchdog configuration", e);
            return;
        }
        if (!heartbeat.isZero()) {
            Log.logf("Systemd watchdog heartbeat interval: %s", GoStrings.duration(heartbeat));
            keepAlive(heartbeat, notifier != null ? notifier : _ -> {
                throw new IOException("NOTIFY_SOCKET is unset");
            });
        }
    }

    /** Runs until the process ends or the returned latch opens. */
    static CountDownLatch keepAlive(Duration every, Notifier notifier) {
        CountDownLatch finished = new CountDownLatch(1);
        Thread.ofPlatform().daemon().name("systemd-watchdog").start(() -> {
            Delivery delivery = new Delivery(notifier, "send systemd watchdog heartbeat");
            while (!ended(finished, every)) {
                if (delivery.send("WATCHDOG=1")) {
                    Log.logf("Systemd watchdog heartbeat delivery recovered");
                }
            }
        });
        return finished;
    }

    /** How often to send a heartbeat: well inside the unit's timeout, for delays under load; zero for no watchdog. */
    static Duration heartbeat(UnaryOperator<String> environment, long pid) {
        String timeout = environment.apply("WATCHDOG_USEC");
        if (timeout.isEmpty()) {
            return Duration.ZERO;
        }
        long micros = number("WATCHDOG_USEC", timeout);
        if (micros <= 0) {
            throw new IllegalArgumentException("WATCHDOG_USEC must be a positive number");
        }
        String watched = environment.apply("WATCHDOG_PID");
        if (!watched.isEmpty() && number("WATCHDOG_PID", watched) != pid) {
            return Duration.ZERO;
        }
        Duration half = Duration.ofNanos(micros * 500);
        return half.compareTo(LONGEST_HEARTBEAT) < 0 ? half : LONGEST_HEARTBEAT;
    }

    private static long number(String name, String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("error converting " + name + ": \"" + value + "\"");
        }
    }

    private static Notifier notifier() {
        String path = System.getenv("NOTIFY_SOCKET");
        return path == null || path.isEmpty() ? null : new NotifySocket(path)::send;
    }

    /** Whether the work ended before the time was up. */
    private static boolean ended(CountDownLatch finished, Duration time) {
        try {
            return finished.await(time.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
    }

    private static void report(String what, Exception cause) {
        Log.logf("Systemd notification failed: %s: %s", what, cause.getMessage());
        Monitoring.captureException(cause);
    }

    /** A repeated notification; only the first of several failures in a row is reported. */
    private static final class Delivery {
        private final Notifier notifier;
        private final String what;
        private boolean failed;

        Delivery(Notifier notifier, String what) {
            this.notifier = notifier;
            this.what = what;
        }

        /** Returns whether this one arrived after a failure. */
        boolean send(String state) {
            try {
                notifier.send(state);
                boolean recovered = failed;
                failed = false;
                return recovered;
            } catch (IOException e) {
                if (!failed) {
                    report(what, e);
                }
                failed = true;
                return false;
            }
        }
    }
}
