package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.promql.engine.FloatPoints;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** topk and bottomk: keeps the highest or lowest values at each sample time. */
final class SpanRanking {
    private record Ranked(int series, long time, double value) {}

    private SpanRanking() {}

    static List<SpanSeries> apply(TraceqlQuery.Ranking ranking, List<SpanSeries> all, Interruption interruption) {
        Map<Long, List<Ranked>> byTime = new HashMap<>();
        for (int i = 0; i < all.size(); i++) {
            interruption.check("ranking");
            FloatPoints points = all.get(i).points();
            for (int j = 0; j < points.size(); j++) {
                byTime.computeIfAbsent(points.time(j), _ -> new ArrayList<>()).add(new Ranked(i, points.time(j), points.value(j)));
            }
        }
        Comparator<Ranked> ascending = (a, b) -> a.value < b.value ? -1 : a.value > b.value ? 1 : 0;
        Comparator<Ranked> order = ranking.isTop() ? Collections.reverseOrder(ascending) : ascending;
        Set<Ranked> kept = new HashSet<>();
        for (List<Ranked> samples : byTime.values()) {
            interruption.check("ranking");
            samples.stream().sorted(order).limit(ranking.count()).forEach(kept::add);
        }
        List<SpanSeries> result = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            FloatPoints points = all.get(i).points();
            FloatPoints left = new FloatPoints(points.size());
            for (int j = 0; j < points.size(); j++) {
                if (kept.contains(new Ranked(i, points.time(j), points.value(j)))) {
                    left.add(points.time(j), points.value(j));
                }
            }
            if (!left.isEmpty()) {
                result.add(new SpanSeries(all.get(i).labels(), left));
            }
        }
        return result;
    }
}
