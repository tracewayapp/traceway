package com.tracewayapp.traceway.query.logql;

import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.promql.labels.Matcher;
import com.tracewayapp.traceway.repositories.telemetry.LogStore;
import com.tracewayapp.traceway.util.Strings;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * What a lookup answers from. Traceway keeps no index of labels, so it reads the newest lines of each of a few slices of
 * the range, and a label seen only early in it is still found.
 */
final class LogSample {
    private static final int SLICES = 8;
    private static final int LINES_PER_SLICE = 500;
    /** Lines a slice reads looking for matches when SQL cannot apply the selector itself. */
    private static final int READS_PER_SLICE = 50_000;

    private final LogStore store;
    private final LogLookup lookup;
    private final Interruption interruption;
    private final Stage json;
    private final Stage logfmt;
    private final ResponseBudget budget;
    private final List<LineLabels> lines = new ArrayList<>();

    /** @param detectFields also reads the fields of JSON and logfmt lines */
    LogSample(LogStore store, LogLimits limits, LogLookup lookup, boolean detectFields, Interruption interruption) {
        this.store = store;
        this.lookup = lookup;
        this.interruption = interruption;
        this.json = detectFields ? JsonParser.of(List.of()) : null;
        this.logfmt = detectFields ? new LogfmtParser(List.of(), false, false) : null;
        this.budget = new ResponseBudget(limits.resultBytes());
    }

    List<LineLabels> read() {
        List<List<Matcher>> selectors = lookup.selectors().isEmpty() ? List.of(List.of()) : lookup.selectors();
        for (List<Matcher> selector : selectors) {
            read(selector);
        }
        return lines;
    }

    private void read(List<Matcher> selector) {
        QueryPlan plan = QueryPlan.of(new LogExpr(selector, List.of(), null, List.of()));
        Duration slice = Duration.between(lookup.start(), lookup.end()).dividedBy(SLICES);
        for (int i = 0; i < SLICES; i++) {
            Instant until = lookup.end().minus(slice.multipliedBy(i));
            Instant from = i == SLICES - 1 ? lookup.start() : until.minus(slice);
            if (!until.isAfter(from)) {
                continue;
            }
            LogFilter filter = plan.filter(lookup.projectId(), from.minusNanos(1), until.minusNanos(1));
            int limit = plan.isExact() ? LINES_PER_SLICE : 0;
            int[] counts = new int[2];
            store.stream(new LogSelect(filter, LogSelect.Order.NEWEST_FIRST, limit), interruption, line -> {
                if (++counts[0] > READS_PER_SLICE) {
                    return false;
                }
                LineLabels labels = LineLabels.of(line);
                if (labels.matches(selector)) {
                    detectFields(line, labels);
                    budget.charge("", labels);
                    lines.add(labels);
                    counts[1]++;
                }
                return counts[1] < LINES_PER_SLICE;
            });
        }
    }

    private void detectFields(LogLine line, LineLabels labels) {
        if (json == null) {
            return;
        }
        String body = line.body();
        if (Strings.trimSpace(body).startsWith("{")) {
            json.apply(body, line.nanos(), labels);
        } else if (body.contains("=")) {
            logfmt.apply(body, line.nanos(), labels);
        }
    }
}
