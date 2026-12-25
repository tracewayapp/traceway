package com.tracewayapp.traceway.query.logql;

import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.repositories.telemetry.LogStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Evaluates a log query: the first lines from the end of the range backwards, or from its start forwards, that pass the
 * pipeline. It reads in windows, each four times as long as the last, so a query whose lines are recent reads little and an
 * old one takes few reads.
 */
final class LogSearch {
    private static final Duration FIRST_WINDOW = Duration.ofMinutes(5);

    private final LogStore store;
    private final LogsRequest request;
    private final Interruption interruption;
    private final LogExpr expr;
    private final QueryPlan plan;
    private final int limit;
    private final long interval;
    private final ReadCounter counter;
    private final ResponseBudget budget;
    private final List<LogsResult.Entry> entries = new ArrayList<>();

    LogSearch(LogStore store, LogLimits limits, LogsRequest request, Interruption interruption) {
        this.store = store;
        this.request = request;
        this.interruption = interruption;
        this.expr = request.query().expr();
        this.plan = QueryPlan.of(expr);
        this.limit = request.limit() <= 0 ? LogQuery.DEFAULT_LIMIT : request.limit();
        this.interval = request.interval() == null ? 0 : request.interval().toNanos();
        this.counter = new ReadCounter(limits.lines());
        this.budget = new ResponseBudget(limits.resultBytes());
    }

    LogsResult run() {
        Instant start = request.start();
        Instant end = request.end();
        plan.requireNarrowSearch(Duration.between(start, end));
        Duration window = FIRST_WINDOW;
        while (entries.size() < limit && start.isBefore(end)) {
            Instant from = start;
            Instant to = end;
            // The last window may start before the first time there is.
            if (window.compareTo(Duration.between(start, end)) < 0) {
                if (request.forward()) {
                    to = start.plus(window);
                } else {
                    from = end.minus(window);
                }
            }
            read(from, to);
            if (request.forward()) {
                start = to;
            } else {
                end = from;
            }
            window = window.multipliedBy(4);
        }
        interruption.check("log search");
        return new LogsResult(entries, counter.stats());
    }

    private void read(Instant from, Instant to) {
        LogFilter filter = plan.filter(request.projectId(), from.minusNanos(1), to.minusNanos(1));
        LogSelect.Order order = request.forward() ? LogSelect.Order.OLDEST_FIRST : LogSelect.Order.NEWEST_FIRST;
        int missing = plan.isExact() && interval == 0 ? limit - entries.size() : 0;
        store.stream(new LogSelect(filter, order, missing), interruption, this::accept);
    }

    private boolean accept(LogLine line) {
        counter.add(line);
        if (interval > 0 && !entries.isEmpty() && Math.abs(line.nanos() - entries.getLast().nanos()) < interval) {
            return true;
        }
        LineLabels labels = LineLabels.of(line);
        String text = labels.matches(expr.matchers()) ? expr.process(line, labels) : null;
        if (text == null) {
            return true;
        }
        budget.charge(text, labels);
        entries.add(new LogsResult.Entry(line.nanos(), text, labels.ofKind(LineLabels.Kind.STREAM),
            labels.ofKind(LineLabels.Kind.METADATA), labels.ofKind(LineLabels.Kind.PARSED)));
        return entries.size() < limit;
    }
}
