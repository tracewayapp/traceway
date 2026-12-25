package com.tracewayapp.traceway.services.loki;

import com.tracewayapp.traceway.dto.loki.EntryLabels;
import com.tracewayapp.traceway.dto.loki.LogStream;
import com.tracewayapp.traceway.dto.loki.LokiQueryData;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.api.ClientWatch;
import com.tracewayapp.traceway.query.api.QueryForm;
import com.tracewayapp.traceway.query.api.ResultJson;
import com.tracewayapp.traceway.query.logql.DetectedField;
import com.tracewayapp.traceway.query.logql.IndexStats;
import com.tracewayapp.traceway.query.logql.LogLookup;
import com.tracewayapp.traceway.query.logql.LogQuery;
import com.tracewayapp.traceway.query.logql.LoggedLines;
import com.tracewayapp.traceway.query.logql.LogsRequest;
import com.tracewayapp.traceway.query.logql.LogsResult;
import com.tracewayapp.traceway.query.logql.MetricQuery;
import com.tracewayapp.traceway.query.logql.MetricRequest;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.promql.labels.Labels;
import com.tracewayapp.traceway.query.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.query.text.ByteText;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import org.springframework.stereotype.Service;

/**
 * Answers the read side of Loki's HTTP API from the logs of one project. Every query ends when its client is gone, and what
 * goes wrong is a {@link QueryError}.
 */
@Service
public class LokiService {
    private static final String QUERY = "query";

    private final LogQuery logQuery;

    LokiService(LogQuery logQuery) {
        this.logQuery = logQuery;
    }

    public LokiQueryData query(UUID projectId, QueryForm form, BooleanSupplier clientGone) {
        LokiParameters parameters = new LokiParameters(form);
        Instant at = parameters.time();
        String text = parameters.query();
        return switch (LogQuery.parse(text)) {
            case LoggedLines _ -> throw QueryError.badData("log queries are not supported as an instant query type, please"
                    + " change your query to a range query type");
            case MetricQuery query -> measure(new MetricRequest(projectId, query, text, at, at, null, Map.of(),
                    Interruption.after(LogQuery.TIMEOUT)), clientGone);
        };
    }

    /** @param categorize keeps metadata and parsed labels apart from the labels of the stream */
    public LokiQueryData queryRange(UUID projectId, QueryForm form, boolean categorize, BooleanSupplier clientGone) {
        LokiParameters parameters = new LokiParameters(form);
        LokiParameters.Range range = parameters.queryRange();
        String text = parameters.query();
        return switch (LogQuery.parse(text)) {
            case LoggedLines query -> {
                int limit = parameters.limit();
                boolean forward = parameters.isForward();
                yield search(new LogsRequest(projectId, query, range.start(), range.end(), limit, parameters.interval(),
                        forward, Interruption.after(LogQuery.TIMEOUT)), categorize, clientGone);
            }
            case MetricQuery query -> measure(new MetricRequest(projectId, query, text, range.start(), range.end(),
                    parameters.step(range), Map.of(), Interruption.after(LogQuery.TIMEOUT)), clientGone);
        };
    }

    private LokiQueryData measure(MetricRequest request, BooleanSupplier clientGone) {
        try (var _ = Monitoring.startSpan("logql metric query")) {
            return LokiQueryData.of(ClientWatch.during(clientGone, request.interruption(), () -> logQuery.measure(request)));
        }
    }

    private LokiQueryData search(LogsRequest request, boolean categorize, BooleanSupplier clientGone) {
        LogsResult result;
        try (var _ = Monitoring.startSpan("logql log query")) {
            result = ClientWatch.during(clientGone, request.interruption(), () -> logQuery.search(request));
        }
        return LokiQueryData.of(streams(result.entries(), categorize), categorize, result.entries().size(), result.stats());
    }

    private static List<LogStream> streams(List<LogsResult.Entry> entries, boolean categorize) {
        Map<Labels, LogStream> streams = new LinkedHashMap<>();
        for (LogsResult.Entry entry : entries) {
            Labels key = categorize ? entry.stream() : allLabels(entry);
            List<Object> value = new ArrayList<>(List.of(Long.toString(entry.nanos()), ByteText.toValidUtf8(entry.line())));
            // Grafana reads a third element of every categorized line, whether or not there are labels in it.
            if (categorize) {
                value.add(new EntryLabels(ResultJson.object(entry.metadata()), ResultJson.object(entry.parsed())));
            }
            streams.computeIfAbsent(key, labels -> new LogStream(ResultJson.object(labels), new ArrayList<>())).values()
                    .add(value);
        }
        return List.copyOf(streams.values());
    }

    private static Labels allLabels(LogsResult.Entry entry) {
        LabelsBuilder all = new LabelsBuilder(entry.stream());
        entry.metadata().forEach(label -> all.set(label.name(), label.value()));
        entry.parsed().forEach(label -> all.set(label.name(), label.value()));
        return all.build();
    }

    public List<String> labels(UUID projectId, QueryForm form, BooleanSupplier clientGone) {
        return printable(look(new LokiParameters(form).lookup(projectId, QUERY), logQuery::labelNames, clientGone));
    }

    public List<String> labelValues(UUID projectId, String label, QueryForm form, BooleanSupplier clientGone) {
        return printable(look(new LokiParameters(form).lookup(projectId, QUERY), lookup -> logQuery.labelValues(lookup, label),
                clientGone));
    }

    private static List<String> printable(List<String> texts) {
        return texts.stream().map(ByteText::toValidUtf8).toList();
    }

    /** The label sets of the streams that a selector picks. */
    public List<Map<String, String>> series(UUID projectId, QueryForm form, BooleanSupplier clientGone) {
        return look(new LokiParameters(form).lookup(projectId, "match[]", "match"), logQuery::series, clientGone).stream()
                .map(ResultJson::object).toList();
    }

    /** Estimates what a query reads. */
    public IndexStats indexStats(UUID projectId, QueryForm form, BooleanSupplier clientGone) {
        return look(new LokiParameters(form).lookup(projectId, QUERY), logQuery::estimate, clientGone);
    }

    /** The fields of the lines a query picks. */
    public List<DetectedField> detectedFields(UUID projectId, QueryForm form, BooleanSupplier clientGone) {
        return look(new LokiParameters(form).lookup(projectId, QUERY), logQuery::detectedFields, clientGone);
    }

    private static <T> T look(LogLookup lookup, Function<LogLookup, T> read, BooleanSupplier clientGone) {
        return ClientWatch.during(clientGone, lookup.interruption(), () -> read.apply(lookup));
    }
}
