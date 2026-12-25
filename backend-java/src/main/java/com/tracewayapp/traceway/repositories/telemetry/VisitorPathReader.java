package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.telemetry.VisitorPaths;
import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import tools.jackson.core.type.TypeReference;

/**
 * Follows every session through its events, which must be added in time order. A session that started or viewed a page
 * before the range did not enter in it and is left out. A view after an end takes the end back; only a recorded end draws
 * an exit.
 */
public final class VisitorPathReader {
    /** The most events one read loads; a store is asked for one more, to tell. */
    public static final int ROW_LIMIT = 200_000;
    private static final int TEXT_LIMIT = 16 << 20;
    private static final int ROUTES_PER_STEP = 6;
    private static final int MAX_SUGGESTIONS = 100;
    private static final Comparator<String> BYTE_ORDER = (a, b) -> Arrays.compareUnsigned(
            a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));

    private static final class Path {
        private final List<String> routes = new ArrayList<>();
        private final Set<AttributeFilter> matched = new HashSet<>();
        private final Set<String> suggestions = new HashSet<>();
        private boolean startedBefore;
        private boolean ended;
    }

    private final VisitorPathQuery query;
    private final Map<String, Path> paths = new HashMap<>();
    private int rows;
    private long textBytes;

    public VisitorPathReader(VisitorPathQuery query) {
        this.query = query;
    }

    public void add(String session, String event, String route, boolean before, String attributes) {
        textBytes += Stream.of(session, event, route, attributes)
                .mapToInt(text -> text.getBytes(StandardCharsets.UTF_8).length).sum();
        if (++rows > ROW_LIMIT || textBytes > TEXT_LIMIT) {
            throw new VisitorPathQuery.TooMuchDataException();
        }
        Path path = paths.computeIfAbsent(session, id -> new Path());
        if (!before && (!query.filters().isEmpty() || query.suggest() != null)) {
            match(path, event, decode(attributes));
        }
        switch (event) {
            case "page_view" -> view(path, route.strip(), before);
            case "session.start" -> path.startedBefore |= before;
            case "session.end" -> path.ended = !before;
            default -> { }
        }
    }

    private void view(Path path, String route, boolean before) {
        if (route.isEmpty()) {
            return;
        }
        path.startedBefore |= before;
        if (!path.startedBefore && path.routes.size() < query.maxSteps()) {
            path.routes.add(route);
        }
        path.ended = false;
    }

    private static Map<String, String> decode(String attributes) {
        if (attributes.isEmpty()) {
            return Map.of();
        }
        return Json.decode(attributes.getBytes(StandardCharsets.UTF_8), new TypeReference<Map<String, String>>() {});
    }

    private void match(Path path, String event, Map<String, String> attributes) {
        for (AttributeFilter filter : query.filters()) {
            String value = filter.key().equals(VisitorPathQuery.EVENT_NAME) ? (event.isEmpty() ? null : event)
                    : attributes.get(filter.key());
            if (value != null && (filter.contains() ? lower(value).contains(lower(filter.value())) : value.equals(filter.value()))) {
                path.matched.add(filter);
            }
        }
        if (query.suggest() == null) {
            return;
        }
        String key = query.suggest().key();
        if (key.isEmpty()) {
            attributes.forEach((name, value) -> {
                if (value != null && !value.isEmpty()) {
                    path.suggestions.add(name);
                }
            });
            return;
        }
        String value = attributes.get(key);
        if (value != null && !value.isEmpty() && lower(value).contains(query.suggest().search())) {
            path.suggestions.add(value);
        }
    }

    private static String lower(String text) {
        return text.toLowerCase(Locale.ROOT);
    }

    public VisitorPaths result() {
        // A negated filter holds only when no event of the session matched it.
        List<Path> cohort = paths.values().stream().filter(path -> !path.startedBefore && !path.routes.isEmpty()
                && query.filters().stream().allMatch(filter -> path.matched.contains(filter) != filter.exclude())).toList();
        return query.suggest() == null ? diagram(cohort) : new VisitorPaths(0, null, null, suggestions(cohort));
    }

    private List<String> suggestions(List<Path> cohort) {
        String key = query.suggest().key();
        Set<String> chosen = new HashSet<>();
        for (AttributeFilter filter : query.filters()) {
            if (key.isEmpty() && !filter.key().equals(VisitorPathQuery.EVENT_NAME)) {
                chosen.add(filter.key());
            } else if (filter.key().equals(key) && !filter.contains() && !filter.exclude()) {
                chosen.add(filter.value());
            }
        }
        List<String> values = new ArrayList<>(cohort.stream().map(path -> path.suggestions).flatMap(Collection::stream)
                .filter(value -> !chosen.contains(value)).distinct().sorted(BYTE_ORDER).toList());
        if (key.isEmpty()) {
            for (String preferred : List.of("user.id", VisitorPathQuery.EVENT_NAME)) {
                if (values.remove(preferred)) {
                    values.addFirst(preferred);
                }
            }
        }
        return List.copyOf(values.subList(0, Math.min(values.size(), MAX_SUGGESTIONS)));
    }

    /** One column of the diagram. */
    private static final class Step {
        private final Map<String, Integer> routes = new HashMap<>();
        private final Map<String, Integer> nodes = new HashMap<>();
        private int exits;
        private int other;
        private int exit;
    }

    private boolean drawsExit(Path path) {
        return path.ended && path.routes.size() < query.maxSteps();
    }

    private VisitorPaths diagram(List<Path> cohort) {
        List<Step> steps = Stream.generate(Step::new).limit(cohort.stream()
                .mapToInt(path -> path.routes.size() + (drawsExit(path) ? 1 : 0)).max().orElse(0)).toList();
        for (Path path : cohort) {
            for (int i = 0; i < path.routes.size(); i++) {
                steps.get(i).routes.merge(path.routes.get(i), 1, Integer::sum);
            }
            if (drawsExit(path)) {
                steps.get(path.routes.size()).exits++;
            }
        }
        List<VisitorPaths.Node> nodes = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) {
            addNodes(nodes, i + 1, steps.get(i));
        }
        return new VisitorPaths(cohort.size(), nodes, links(cohort, steps), null);
    }

    private static void addNodes(List<VisitorPaths.Node> nodes, int number, Step step) {
        List<Map.Entry<String, Integer>> ranked = step.routes.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey(BYTE_ORDER))).toList();
        for (Map.Entry<String, Integer> route : ranked.subList(0, Math.min(ranked.size(), ROUTES_PER_STEP))) {
            step.nodes.put(route.getKey(), nodes.size());
            nodes.add(new VisitorPaths.Node(number, "route", route.getKey(), route.getValue()));
        }
        int rest = ranked.stream().skip(ROUTES_PER_STEP).mapToInt(Map.Entry::getValue).sum();
        if (rest > 0) {
            step.other = nodes.size();
            nodes.add(new VisitorPaths.Node(number, "other", "", rest));
        }
        if (step.exits > 0) {
            step.exit = nodes.size();
            nodes.add(new VisitorPaths.Node(number, "exit", "", step.exits));
        }
    }

    private List<VisitorPaths.Link> links(List<Path> cohort, List<Step> steps) {
        Map<Integer, Map<Integer, Integer>> counts = new TreeMap<>();
        for (Path path : cohort) {
            int previous = -1;
            for (int i = 0; i < path.routes.size(); i++) {
                Step step = steps.get(i);
                int node = step.nodes.getOrDefault(path.routes.get(i), step.other);
                if (i > 0) {
                    counts.computeIfAbsent(previous, source -> new TreeMap<>()).merge(node, 1, Integer::sum);
                }
                previous = node;
            }
            if (drawsExit(path)) {
                counts.computeIfAbsent(previous, source -> new TreeMap<>())
                        .merge(steps.get(path.routes.size()).exit, 1, Integer::sum);
            }
        }
        return counts.entrySet().stream().flatMap(source -> source.getValue().entrySet().stream()
                .map(target -> new VisitorPaths.Link(source.getKey(), target.getKey(), target.getValue()))).toList();
    }
}
