package com.tracewayapp.traceway.dto.loki;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.query.api.ResultJson;
import com.tracewayapp.traceway.query.logql.LogMetrics;
import com.tracewayapp.traceway.query.logql.LogStats;
import com.tracewayapp.traceway.query.promql.engine.QueryValue;
import java.time.Duration;
import java.util.List;

/**
 * The result of a query and its kind.
 *
 * @param encodingFlags stay in front of the result: Grafana reads the answer as a stream and decides by the flags it has seen
 *     how to read what follows
 * @param result {@link LogStream}s or a {@link ResultJson}
 */
public record LokiQueryData(@OmitEmpty List<String> encodingFlags, String resultType, Object result, LokiStats stats) {
    /** The flag of a result that keeps metadata and parsed labels apart from the labels of the stream. */
    public static final String CATEGORIZE = "categorize-labels";

    /** @param lines how many lines the streams have together */
    public static LokiQueryData of(List<LogStream> streams, boolean categorized, int lines, LogStats stats) {
        return new LokiQueryData(categorized ? List.of(CATEGORIZE) : List.of(), "streams", streams, LokiStats.of(stats, lines));
    }

    public static LokiQueryData of(LogMetrics metrics) {
        QueryValue value = metrics.result().value();
        int returned = switch (value) {
            case QueryValue.Matrix matrix -> matrix.series().size();
            case QueryValue.Vector vector -> vector.samples().size();
            default -> 0;
        };
        return new LokiQueryData(List.of(), value.type().toString(), new ResultJson(value),
                LokiStats.of(metrics.stats(), returned));
    }

    public static LokiQueryData empty(String resultType) {
        return new LokiQueryData(List.of(), resultType, List.of(), LokiStats.of(new LogStats(0, 0, Duration.ZERO), 0));
    }
}
