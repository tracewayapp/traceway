package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.config.Log;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Tells the rest of the server about stored uploads. Hooks run on the request, so they hand longer work to a thread. */
public final class ReportHooks {
    private static final List<Consumer<ReportEvent>> HOOKS = new CopyOnWriteArrayList<>();

    private static final List<Consumer<Duration>> LAST = new CopyOnWriteArrayList<>();

    private ReportHooks() {}

    public static void register(Consumer<ReportEvent> hook) {
        HOOKS.add(hook);
    }

    /**
     * Runs the hook on shutdown, once no upload can be reported any more, so it can save its last counts. It gets the time
     * that is left. Recordings are still being stored meanwhile: slow storage must not take that time away.
     */
    public static void afterLastReport(Consumer<Duration> hook) {
        LAST.add(hook);
    }

    static void ended(Duration timeLeft) {
        for (Consumer<Duration> hook : LAST) {
            try {
                hook.accept(timeLeft);
            } catch (RuntimeException | Error e) {
                Log.error("shutdown hook", e);
            }
        }
    }

    public static void broadcast(ReportEvent event) {
        HOOKS.forEach(hook -> hook.accept(event));
    }
}
