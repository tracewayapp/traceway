package com.tracewayapp.traceway.ingest;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Tells the rest of the server about stored uploads. Hooks run on the request, so they hand longer work to a thread. */
public final class ReportHooks {
    private static final List<Consumer<ReportEvent>> HOOKS = new CopyOnWriteArrayList<>();

    private ReportHooks() {}

    public static void register(Consumer<ReportEvent> hook) {
        HOOKS.add(hook);
    }

    public static void broadcast(ReportEvent event) {
        HOOKS.forEach(hook -> hook.accept(event));
    }
}
