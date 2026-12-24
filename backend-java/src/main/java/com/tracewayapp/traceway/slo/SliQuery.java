package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.ingest.registry.MetricRegistryRepository;
import com.tracewayapp.traceway.ingest.registry.RegisteredMetric;
import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.logquery.LogQuery;
import com.tracewayapp.traceway.queries.logquery.MetricRequest;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.promql.engine.QueryValue;
import com.tracewayapp.traceway.queries.promql.engine.Series;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.ValueType;
import com.tracewayapp.traceway.queries.promquery.PromQuery;
import com.tracewayapp.traceway.queries.promquery.PromRequest;
import com.tracewayapp.traceway.queries.widget.WidgetQueries;
import com.tracewayapp.traceway.telemetry.read.DeadlineExceededException;
import com.tracewayapp.traceway.telemetry.read.ReadDeadline;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * An indicator that is a PromQL or LogQL query with one number per slice.
 *
 * <p>The worker computes the same slices again in ranges of different lengths. So the slice alone decides what the
 * variables of a query stand for, and a selector must not refer to the ends of the range.
 */
@Singleton
final class SliQuery {
    private final LogQuery logQuery;
    private final PromQuery promQuery;
    private final Db db;
    private final MetricRegistryRepository metricRegistryRepository;

    @Inject
    SliQuery(LogQuery logQuery, PromQuery promQuery, Db db, MetricRegistryRepository metricRegistryRepository) {
        this.logQuery = logQuery;
        this.promQuery = promQuery;
        this.db = db;
        this.metricRegistryRepository = metricRegistryRepository;
    }

    /** A query without an answer, in words its author can act on. */
    static final class ProblemException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ProblemException(String message) {
            super(message);
        }
    }

    /** Refuses a query that cannot be saved. */
    static void check(SliConfig.Metric config, Duration slice) {
        boolean logs = config.type().equals(WidgetQueries.LOGQL);
        try {
            if (logs) {
                if (LogQuery.parseDashboard(config.query(), slice, slice).looksAhead()) {
                    throw HttpException.invalid("SLO queries cannot look ahead with a negative offset");
                }
            } else {
                check(PromQuery.parseDashboard(config.query(), slice, slice));
            }
        } catch (QueryError e) {
            throw HttpException.invalid((logs ? "LogQL: " : "PromQL: ") + e.getMessage());
        }
    }

    private static void check(Expr query) {
        if (query.type() != ValueType.VECTOR && query.type() != ValueType.SCALAR) {
            throw HttpException.invalid("an SLO needs a number per slice");
        }
        query.walk(node -> {
            boolean relative = switch (node) {
                case Expr.VectorSelector s -> s.startOrEnd != null || s.originalOffset < 0;
                case Expr.Subquery s -> s.startOrEnd != null || s.originalOffset < 0;
                default -> false;
            };
            if (relative) {
                throw HttpException.invalid("SLO queries cannot use @ start(), @ end() or a negative offset");
            }
        });
    }

    /** The finite values by the start of their slice, in Unix seconds. */
    Map<Long, Double> slices(Slo slo, SliConfig.Metric config, Instant from, Instant to) {
        if (!from.isBefore(to)) {
            return Map.of();
        }
        return ReadDeadline.within(PromQuery.TIMEOUT, () -> {
            try {
                return values(evaluate(slo, config, from.plus(slo.slice()), to), slo.slice());
            } catch (QueryError e) {
                throw switch (e.type()) {
                    case BAD_DATA, EXECUTION -> new ProblemException(e.getMessage());
                    case TIMEOUT -> new DeadlineExceededException(e);
                    default -> e;
                };
            }
        });
    }

    private QueryValue evaluate(Slo slo, SliConfig.Metric config, Instant start, Instant end) {
        Duration slice = slo.slice();
        Interruption timeout = ReadDeadline.interruption(PromQuery.TIMEOUT);
        if (config.type().equals(WidgetQueries.LOGQL)) {
            return logQuery.runMetric(new MetricRequest(slo.projectId(), LogQuery.parseDashboard(config.query(), slice, slice),
                    config.query(), start, end, slice, Map.of(), timeout)).value();
        }
        Set<String> counters = counters(slo.projectId());
        // The total of counters that share a label set depends on where the read starts, and these values are stored.
        return promQuery.run(new PromRequest(slo.projectId(), PromQuery.expandVariables(config.query(), slice, slice),
                PromQuery.parseDashboard(config.query(), slice, slice), start, end, slice, Map.of(), counters, true, null,
                timeout)).value();
    }

    private Set<String> counters(UUID projectId) {
        try {
            return db.transaction(tx -> metricRegistryRepository.findByProject(tx, projectId)).stream()
                    .filter(metric -> metric.metricType().equals("counter")).map(RegisteredMetric::name)
                    .collect(Collectors.toSet());
        } catch (RuntimeException e) {
            throw Failed.at("load SLO metric registry", e);
        }
    }

    /** The engines evaluate at the end of a slice. */
    private static Map<Long, Double> values(QueryValue result, Duration slice) {
        if (!(result instanceof QueryValue.Matrix matrix)) {
            throw new ProblemException("expected a range query result");
        }
        Map<Long, Double> values = new HashMap<>();
        for (Series series : matrix.series()) {
            if (series.histograms().size() > 0) {
                throw new ProblemException("reduce histograms to numbers with histogram_quantile or histogram_avg");
            }
            for (int i = 0; i < series.floats().size(); i++) {
                long start = Math.floorDiv(series.floats().time(i) - slice.toMillis(), 1000L);
                if (values.put(start, series.floats().value(i)) != null) {
                    throw new ProblemException("the query returned multiple values in one slice; aggregate to one value with"
                            + " sum, avg, min or max");
                }
            }
        }
        values.values().removeIf(value -> !Double.isFinite(value));
        return values;
    }
}
