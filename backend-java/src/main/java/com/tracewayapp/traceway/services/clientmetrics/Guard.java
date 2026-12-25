package com.tracewayapp.traceway.services.clientmetrics;

import com.tracewayapp.traceway.models.clientmetrics.GuardEntry;
import com.tracewayapp.traceway.models.telemetry.MetricSeriesSet;
import com.tracewayapp.traceway.util.Strings;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Keeps the number of series bounded: which metric names a project may record, which dimensions they take, how many values
 * a dimension has per day and how many series a metric has per day.
 */
final class Guard {
    static final int MAX_DIMENSION_LENGTH = 64;
    static final int DEFAULT_SERIES_BUDGET = 5000;
    /** Replaces a value that is too long, outside its closed set or past the cap of its dimension. */
    static final String OTHER = "other";

    private static final long SECONDS_PER_DAY = 86_400;
    private static final long PERSISTENT_DAY = 0;
    private static final int MAX_CUSTOM_METRICS = 50;
    private static final int MAX_CUSTOM_DIMENSIONS = 2;
    private static final int MAX_GLOBAL_DIMENSIONS = 2;
    /** Bounds what waits for the store while it is down. */
    private static final int MAX_PENDING = 4096;

    private static final String SCOPE_DIMENSION = "dim:";
    private static final String SCOPE_METRIC = "metric";
    private static final String SCOPE_METRIC_KEY = "metric_key:";
    private static final String SCOPE_GLOBAL_KEY = "global_key";

    /** Set by the server from the request, never taken from the client. */
    private static final String COUNTRY = "country";
    private static final String GLOBAL_PREFIX = "custom.";
    private static final Pattern GLOBAL_DIMENSION = Pattern.compile("custom\\.[a-z][a-z0-9_]{0,31}");
    private static final Pattern COUNTRY_CODE = Pattern.compile("[A-Z]{2}");

    /** How values of a dimension are bounded: a closed set, or a number of distinct values per project and day. */
    private record Rule(int cap, List<String> values, boolean path) {
        static Rule cap(int cap) {
            return new Rule(cap, List.of(), false);
        }

        static Rule oneOf(List<String> values) {
            return new Rule(0, values, false);
        }
    }

    // The fixed dimension set. Never a session, user, device or instance id, and never a full URL.
    private static final Map<String, Rule> RESOURCE = Map.of(
            "service.version", Rule.cap(50),
            "deployment.environment.name", Rule.cap(10),
            "os.name", Rule.cap(10),
            "os.major", Rule.cap(30),
            "browser.name", Rule.cap(20),
            "browser.major", Rule.cap(60),
            "browser.mobile", Rule.oneOf(List.of("true", "false")),
            "device.form_factor", Rule.oneOf(List.of("phone", "tablet", "desktop")),
            "device.class", Rule.oneOf(List.of("low", "mid", "high")),
            "server_name", Rule.cap(20));
    private static final Map<String, Rule> POINT = Map.of(
            "url.path", new Rule(200, List.of(), true),
            "screen", Rule.cap(200),
            "network.type", Rule.cap(8));
    /** Accepted only on the metrics that list them. */
    private static final Map<String, Rule> METRIC =
            Map.of("host", Rule.cap(50), "target", Rule.cap(200), "script", Rule.cap(100));
    private static final Rule CUSTOM = Rule.cap(50);
    /** What a metric over its series budget loses first. */
    private static final List<String> FOLD_ORDER = List.of("target", "script", "url.path", "screen", "host");

    /**
     * @param dims null when the observation is refused, with the {@code reason}
     * @param folded how many values became {@code other}
     */
    record Resolved(TreeMap<String, String> dims, int folded, DropReason reason) {
        static Resolved refused(DropReason reason) {
            return new Resolved(null, 0, reason);
        }
    }

    private static final class ProjectState {
        private long day = -1;
        private Map<String, Set<String>> values = new HashMap<>();
        private Map<String, Set<Long>> series = new HashMap<>();
        // Registrations, not daily budgets, so they are kept across days.
        private final Map<String, List<String>> customMetrics = new HashMap<>();
        private final List<String> globalKeys = new ArrayList<>();
        private final List<GuardEntry> pending = new ArrayList<>();

        ProjectState on(long today) {
            if (day != today) {
                day = today;
                values = new HashMap<>();
                series = new HashMap<>();
            }
            return this;
        }
    }

    private final int seriesBudget;
    private final Map<UUID, ProjectState> projects = new ConcurrentHashMap<>();

    Guard(int seriesBudget) {
        this.seriesBudget = seriesBudget;
    }

    int seriesBudget() {
        return seriesBudget;
    }

    static long day(Instant now) {
        return now.getEpochSecond() / SECONDS_PER_DAY;
    }

    static Instant startOf(long day) {
        return Instant.ofEpochSecond(day * SECONDS_PER_DAY);
    }

    private ProjectState project(UUID projectId) {
        return projects.computeIfAbsent(projectId, id -> new ProjectState());
    }

    /** Hands over what was admitted since the last call. */
    List<GuardEntry> takePending() {
        List<GuardEntry> out = new ArrayList<>();
        for (ProjectState state : projects.values()) {
            synchronized (state) {
                out.addAll(state.pending);
                state.pending.clear();
            }
        }
        return out;
    }

    /**
     * Adds what other instances, or this one before a restart, admitted. A value that arrives this way is kept even past its
     * cap: the cap was applied where it was admitted, and refusing it here would split one series in two.
     */
    void merge(List<GuardEntry> entries, Instant now) {
        long today = day(now);
        for (GuardEntry entry : entries) {
            if (entry.day() != PERSISTENT_DAY && entry.day() != today) {
                continue;
            }
            ProjectState state = project(entry.projectId());
            synchronized (state) {
                state.on(today);
                String scope = entry.scope();
                if (scope.equals(SCOPE_METRIC)) {
                    state.customMetrics.computeIfAbsent(entry.value(), name -> new ArrayList<>());
                } else if (scope.equals(SCOPE_GLOBAL_KEY)) {
                    addOnce(state.globalKeys, entry.value());
                } else if (scope.startsWith(SCOPE_METRIC_KEY)) {
                    addOnce(state.customMetrics.computeIfAbsent(scope.substring(SCOPE_METRIC_KEY.length()),
                            name -> new ArrayList<>()), entry.value());
                } else if (scope.startsWith(SCOPE_DIMENSION)) {
                    state.values.computeIfAbsent(scope.substring(SCOPE_DIMENSION.length()), key -> new HashSet<>())
                            .add(entry.value());
                }
            }
        }
    }

    private static void addOnce(List<String> list, String value) {
        if (!list.contains(value)) {
            list.add(value);
        }
    }

    /**
     * Adds the stored series of the metrics near their budget, so the budget counts what every instance wrote and a restart
     * does not start it again.
     */
    void mergeSeries(List<MetricSeriesSet> sets, Instant now) {
        long today = day(now);
        for (MetricSeriesSet set : sets) {
            ProjectState state = project(set.projectId());
            synchronized (state) {
                Set<Long> series = state.on(today).series.computeIfAbsent(set.name(), name -> new HashSet<>());
                set.dims().forEach(dims -> series.add(Dimensions.hash(Dimensions.canonical(new TreeMap<>(dims)))));
            }
        }
    }

    /**
     * Decides whether the project may record the metric and reduces its attributes to the bounded dimension set.
     *
     * @param metric null for a custom metric
     */
    Resolved resolve(UUID projectId, String name, Metric metric, Map<String, String> resource, Map<String, String> attributes,
            String country, Instant now) {
        ProjectState state = project(projectId);
        synchronized (state) {
            return new Resolution(projectId, state.on(day(now)), name).resolve(metric, resource, attributes, country);
        }
    }

    /** One call of {@link #resolve}, under the project's lock. */
    private final class Resolution {
        private final UUID projectId;
        private final ProjectState state;
        private final String name;
        private final TreeMap<String, String> dims = new TreeMap<>();
        private int folded;

        Resolution(UUID projectId, ProjectState state, String name) {
            this.projectId = projectId;
            this.state = state;
            this.name = name;
        }

        Resolved resolve(Metric metric, Map<String, String> resource, Map<String, String> attributes, String country) {
            if (metric == null && !registerCustomMetric()) {
                return Resolved.refused(DropReason.UNKNOWN_METRIC);
            }
            RESOURCE.forEach((key, rule) -> set(key, key, rule, resource.get(key)));
            if (COUNTRY_CODE.matcher(country).matches()) {
                dims.put(COUNTRY, country);
            }
            new TreeMap<>(resource).forEach(this::setGlobal);
            new TreeMap<>(attributes).forEach((key, value) -> {
                if (metric == null) {
                    setCustom(key, value);
                } else {
                    setCatalog(metric, key, value);
                }
            });
            return fitsBudget() ? new Resolved(dims, folded, null) : Resolved.refused(DropReason.CARDINALITY);
        }

        private boolean registerCustomMetric() {
            if (state.customMetrics.containsKey(name)) {
                return true;
            }
            if (!MetricCatalog.isValidCustomName(name) || state.customMetrics.size() >= MAX_CUSTOM_METRICS) {
                return false;
            }
            state.customMetrics.put(name, new ArrayList<>());
            remember(PERSISTENT_DAY, SCOPE_METRIC, name);
            return true;
        }

        private void setGlobal(String key, String value) {
            if (!GLOBAL_DIMENSION.matcher(key).matches()) {
                return;
            }
            if (!state.globalKeys.contains(key)) {
                if (state.globalKeys.size() >= MAX_GLOBAL_DIMENSIONS) {
                    return;
                }
                state.globalKeys.add(key);
                remember(PERSISTENT_DAY, SCOPE_GLOBAL_KEY, key);
            }
            set(key, key, CUSTOM, value);
        }

        private void setCatalog(Metric metric, String key, String value) {
            List<String> allowed = metric.dims().get(key);
            if (allowed != null) {
                Rule rule = allowed.isEmpty() ? POINT.getOrDefault(key, METRIC.get(key)) : Rule.oneOf(allowed);
                set(key, key, rule, value);
            } else if (!metric.perUser() && POINT.containsKey(key)) {
                set(key, key, POINT.get(key), value);
            }
        }

        private void setCustom(String key, String value) {
            // What the server or the resource decides is not the metric's to restate.
            if (RESOURCE.containsKey(key) || key.equals(COUNTRY) || key.startsWith(GLOBAL_PREFIX)) {
                return;
            }
            List<String> keys = state.customMetrics.get(name);
            if (!keys.contains(key)) {
                if (keys.size() >= MAX_CUSTOM_DIMENSIONS || Strings.utf8Length(key) > MAX_DIMENSION_LENGTH) {
                    return;
                }
                keys.add(key);
                remember(PERSISTENT_DAY, SCOPE_METRIC_KEY + name, key);
            }
            set(key, name + "/" + key, CUSTOM, value);
        }

        private void set(String key, String scope, Rule rule, String value) {
            if (value == null || value.isEmpty()) {
                return;
            }
            String admitted = admit(scope, rule, rule.path() ? RoutePath.normalize(value) : value);
            if (admitted == null) {
                folded++;
            }
            dims.put(key, admitted == null ? OTHER : admitted);
        }

        /** Null for a value that has to be folded. */
        private String admit(String scope, Rule rule, String value) {
            if (Strings.utf8Length(value) > MAX_DIMENSION_LENGTH) {
                return null;
            }
            if (!rule.values().isEmpty()) {
                return rule.values().contains(value) ? value : null;
            }
            Set<String> seen = state.values.computeIfAbsent(scope, key -> new HashSet<>());
            if (!seen.contains(value)) {
                if (seen.size() >= rule.cap()) {
                    return null;
                }
                seen.add(value);
                remember(state.day, SCOPE_DIMENSION + scope, value);
            }
            return value;
        }

        private void remember(long day, String scope, String value) {
            if (state.pending.size() < MAX_PENDING) {
                state.pending.add(new GuardEntry(projectId, day, scope, value));
            }
        }

        /**
         * Folds dimensions one by one until the series is a known one. Folded series are few by construction, so they get
         * room of their own; past twice the budget nothing new is admitted.
         */
        private boolean fitsBudget() {
            Set<Long> series = state.series.computeIfAbsent(name, metric -> new HashSet<>());
            int used = series.size();
            long hash = Dimensions.hash(Dimensions.canonical(dims));
            if (used >= seriesBudget && !series.contains(hash)) {
                for (String key : FOLD_ORDER) {
                    if (dims.getOrDefault(key, OTHER).equals(OTHER)) {
                        continue;
                    }
                    dims.put(key, OTHER);
                    folded++;
                    hash = Dimensions.hash(Dimensions.canonical(dims));
                    if (series.contains(hash)) {
                        break;
                    }
                }
                if (!series.contains(hash) && used >= 2 * seriesBudget) {
                    return false;
                }
            }
            series.add(hash);
            return true;
        }
    }
}
