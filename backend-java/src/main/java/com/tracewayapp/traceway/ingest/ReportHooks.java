package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.config.Log;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Tells the rest of the server about stored uploads. Hooks run on the request, so they hand longer work to a thread. */
@Singleton
public final class ReportHooks {
    private final List<Consumer<ReportEvent>> hooks = new CopyOnWriteArrayList<>();

    private final List<Consumer<Duration>> last = new CopyOnWriteArrayList<>();

    @Inject
    ReportHooks() {
}

    public void register(Consumer<ReportEvent> hook) {
        hooks.add(hook);
    }

    /**
     * Runs the hook on shutdown, once no upload can be reported any more, so it can save its last counts. It gets the time
     * that is left. Recordings are still being stored meanwhile: slow storage must not take that time away.
     */
    public void afterLastReport(Consumer<Duration> hook) {
        last.add(hook);
    }

    void ended(Duration timeLeft) {
        for (Consumer<Duration> hook : last) {
            try {
                hook.accept(timeLeft);
            } catch (RuntimeException | Error e) {
                Log.error("shutdown hook", e);
            }
        }
    }

    public void broadcast(ReportEvent event) {
        hooks.forEach(hook -> hook.accept(event));
    }
}
