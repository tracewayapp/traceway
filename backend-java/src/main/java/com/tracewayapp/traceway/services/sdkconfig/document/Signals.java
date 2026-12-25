package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/** Per-signal settings. A new signal needs a component here, an entry in {@link #byName} and one in {@link #of}. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Signals(
        SignalSettings errors,
        SignalSettings messages,
        SignalSettings network,
        SignalSettings console,
        SignalSettings navigation,
        SignalSettings userActions,
        SignalSettings webVitals,
        SignalSettings resourceTiming,
        SignalSettings longTasks,
        SignalSettings routeTiming,
        SignalSettings custom) {
    static final Signals NONE = of(Map.of());
    static final Set<String> NAMES = NONE.byName().keySet();
    /** In a list of signals, every one the SDK collects by default. */
    static final String EVERY = "*";

    static boolean areNames(Iterable<String> signals) {
        for (String signal : signals) {
            if (!signal.equals(EVERY) && !NAMES.contains(signal)) {
                return false;
            }
        }
        return true;
    }

    /** Every signal in document order; the settings are null where unset. */
    Map<String, SignalSettings> byName() {
        Map<String, SignalSettings> all = new LinkedHashMap<>();
        all.put("errors", errors);
        all.put("messages", messages);
        all.put("network", network);
        all.put("console", console);
        all.put("navigation", navigation);
        all.put("userActions", userActions);
        all.put("webVitals", webVitals);
        all.put("resourceTiming", resourceTiming);
        all.put("longTasks", longTasks);
        all.put("routeTiming", routeTiming);
        all.put("custom", custom);
        return all;
    }

    private static Signals of(Map<String, SignalSettings> all) {
        return new Signals(all.get("errors"), all.get("messages"), all.get("network"), all.get("console"),
                all.get("navigation"), all.get("userActions"), all.get("webVitals"), all.get("resourceTiming"),
                all.get("longTasks"), all.get("routeTiming"), all.get("custom"));
    }

    Signals map(BiFunction<String, SignalSettings, SignalSettings> change) {
        Map<String, SignalSettings> all = byName();
        all.replaceAll(change);
        return of(all);
    }

    static Signals overlay(Signals base, Signals top) {
        if (base == null || top == null) {
            return Overlay.firstSet(top, base);
        }
        Map<String, SignalSettings> over = top.byName();
        return base.map((name, settings) -> SignalSettings.overlay(settings, over.get(name)));
    }
}
