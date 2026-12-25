package com.tracewayapp.traceway.services.clientmetrics;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.tracewayapp.traceway.services.clientmetrics.Metric.counter;
import static com.tracewayapp.traceway.services.clientmetrics.Metric.distribution;

/** Every metric browsers and mobile apps may send without registering it. */
public final class MetricCatalog {
    private static final double MINUTE = 60_000;
    private static final double HOUR = 60 * MINUTE;
    private static final double GIB = 1L << 30;
    private static final double FRAMES_PER_SECOND = 60;
    private static final List<String> ANY = List.of();

    private static final List<String> RATINGS = List.of("good", "needs-improvement", "poor");
    private static final Map<String, List<String>> WEB_VITAL = Map.of("rating", RATINGS, "navigation_type",
            List.of("navigate", "reload", "back-forward", "back-forward-cache", "prerender", "restore"));
    private static final Map<String, List<String>> HOST = Map.of("host", ANY);
    private static final Map<String, List<String>> VIEW = Map.of("rating", RATINGS, "view_type", List.of("load", "soft"));

    private static final Pattern CUSTOM_NAME = Pattern.compile("[a-z][a-z0-9_.]{0,62}");
    private static final Pattern RESERVED = Pattern.compile("(browser|app|traceway|custom)\\..*");

    private static final Map<String, Metric> METRICS = Stream.of(
            distribution("browser.web_vital.lcp", "ms", 2 * MINUTE).with(WEB_VITAL).rated(2500, 4000),
            distribution("browser.web_vital.inp", "ms", MINUTE).with(WEB_VITAL).rated(200, 500),
            distribution("browser.web_vital.cls", "", 10).with(WEB_VITAL).rated(0.1, 0.25),
            distribution("browser.web_vital.fcp", "ms", 2 * MINUTE).with(WEB_VITAL).rated(1800, 3000),
            distribution("browser.web_vital.ttfb", "ms", 2 * MINUTE).with(WEB_VITAL).rated(800, 1800),
            distribution("browser.route_timing.duration", "ms", MINUTE).with(Map.of(
                    "outcome", List.of("settled", "timeout", "interrupted"), "type", List.of("push", "replace", "traverse"))),
            distribution("browser.long_task.duration", "ms", MINUTE)
                    .with(Map.of("type", List.of("long-animation-frame", "longtask"))),
            distribution("browser.long_task.blocking_time", "ms", 10 * MINUTE).rated(200, 600),
            distribution("browser.page_load.duration", "ms", 5 * MINUTE),
            distribution("browser.page_load.dom_content_loaded", "ms", 5 * MINUTE),
            distribution("browser.page.transfer_size", "By", GIB),
            distribution("browser.request.duration", "ms", 5 * MINUTE).with(HOST),
            counter("browser.request.failed").with(HOST),
            counter("browser.request.failed.total").with(HOST),
            counter("browser.js_error"),
            counter("browser.rage_click"),
            counter("browser.page_view"),
            counter("browser.session"),
            distribution("browser.view.inp", "ms", MINUTE).with(VIEW).rated(200, 500),
            distribution("browser.view.cls", "", 10).with(VIEW).rated(0.1, 0.25),
            // phase is INP's largest part: a slow interaction waiting on another task needs a different fix than a slow
            // handler or a slow render.
            counter("browser.web_vital.attribution").with(Map.of(
                    "vital", List.of("lcp", "inp", "cls"), "rating", List.of("needs-improvement", "poor"), "target", ANY,
                    "phase", List.of("input_delay", "processing", "presentation"))),
            distribution("browser.long_task.script_time", "ms", MINUTE).with(Map.of("script", ANY)),
            counter("browser.user").oncePerUser(),
            counter("browser.user.affected").oncePerUser().with(Map.of("issue",
                    List.of("js_error", "poor_lcp", "poor_inp", "poor_cls", "rage_click", "failed_request"))),

            distribution("app.start.duration", "ms", 2 * MINUTE).with(Map.of("start_type", List.of("cold", "warm", "hot"))),
            distribution("app.screen.ttid", "ms", 2 * MINUTE),
            distribution("app.screen.ttfd", "ms", 2 * MINUTE),
            counter("app.frames.slow").perSecondOf(FRAMES_PER_SECOND),
            counter("app.frames.slow.total").perSecondOf(FRAMES_PER_SECOND),
            counter("app.frames.frozen").perSecondOf(FRAMES_PER_SECOND),
            counter("app.frames.frozen.total").perSecondOf(FRAMES_PER_SECOND),
            counter("app.hang"),
            distribution("app.hang.duration", "ms", 10 * MINUTE),
            counter("app.anr"),
            counter("app.crash"),
            counter("app.oom"),
            counter("app.session"),
            counter("app.user").oncePerUser(),
            counter("app.user.affected").oncePerUser().with(Map.of("issue",
                    List.of("crash", "anr", "hang", "oom", "slow_start", "frozen_frames", "failed_request"))),
            distribution("app.memory.peak", "By", 64 * GIB),
            distribution("app.cpu.time", "ms", 24 * HOUR),
            distribution("app.energy", "", 1e9),
            distribution("app.request.duration", "ms", 5 * MINUTE).with(HOST),
            distribution("app.request.bytes", "By", 4 * GIB).with(HOST),
            counter("app.request.failed").with(HOST),
            counter("app.request.failed.total").with(HOST),
            distribution("app.size", "By", 64 * GIB),
            distribution("app.disk.used", "By", 1024 * GIB))
            .collect(Collectors.toUnmodifiableMap(Metric::name, Function.identity()));

    private MetricCatalog() {}

    /** Null for a metric that is not in the catalog. */
    public static Metric find(String name) {
        return METRICS.get(name);
    }

    public static Collection<Metric> all() {
        return METRICS.values();
    }

    static boolean isValidCustomName(String name) {
        return CUSTOM_NAME.matcher(name).matches() && !RESERVED.matcher(name).matches();
    }
}
