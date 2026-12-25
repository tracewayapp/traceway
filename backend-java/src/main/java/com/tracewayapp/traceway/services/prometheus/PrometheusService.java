package com.tracewayapp.traceway.services.prometheus;

import com.tracewayapp.traceway.dto.prometheus.MetricMetadata;
import com.tracewayapp.traceway.dto.prometheus.PrometheusQueryData;
import com.tracewayapp.traceway.dto.prometheus.PrometheusResponse;
import com.tracewayapp.traceway.models.metrics.RegisteredMetric;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.api.ClientWatch;
import com.tracewayapp.traceway.query.api.EscapedName;
import com.tracewayapp.traceway.query.api.QueryForm;
import com.tracewayapp.traceway.query.api.ResultJson;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.promql.engine.QueryValue;
import com.tracewayapp.traceway.query.promquery.MetricLookup;
import com.tracewayapp.traceway.query.promquery.MetricNames;
import com.tracewayapp.traceway.query.promquery.PromQuery;
import com.tracewayapp.traceway.query.promquery.PromRequest;
import com.tracewayapp.traceway.query.promquery.PromResult;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.repositories.transactional.MetricRegistryRepository;
import com.tracewayapp.traceway.services.metrics.MetricRegistration;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * Answers the read side of the Prometheus HTTP API from the metrics of one project. Every query ends when its client is gone,
 * and what goes wrong is a {@link QueryError}.
 */
@Service
public class PrometheusService {
    private static final String TRUNCATED = "results truncated due to limit";
    private static final Set<String> KNOWN_TYPES =
            Set.of(MetricRegistration.COUNTER, MetricRegistration.GAUGE, MetricRegistration.HISTOGRAM);

    private final MetricRegistryRepository metricRegistryRepository;
    private final PromQuery promQuery;

    PrometheusService(MetricRegistryRepository metricRegistryRepository, PromQuery promQuery) {
        this.metricRegistryRepository = metricRegistryRepository;
        this.promQuery = promQuery;
    }

    public PrometheusResponse<PrometheusQueryData> query(UUID projectId, QueryForm form, BooleanSupplier clientGone) {
        PrometheusParameters parameters = new PrometheusParameters(form);
        return run(projectId, parameters, parameters.instant(), clientGone);
    }

    public PrometheusResponse<PrometheusQueryData> queryRange(UUID projectId, QueryForm form, BooleanSupplier clientGone) {
        PrometheusParameters parameters = new PrometheusParameters(form);
        return run(projectId, parameters, parameters.range(), clientGone);
    }

    private PrometheusResponse<PrometheusQueryData> run(UUID projectId, PrometheusParameters parameters,
            PrometheusParameters.Evaluation at, BooleanSupplier clientGone) {
        String query = parameters.query();
        int limit = parameters.limit();
        Duration lookback = parameters.lookback();
        Interruption interruption = Interruption.after(parameters.timeout());
        Set<String> counters = registry(projectId, interruption).stream()
                .filter(metric -> metric.metricType().equals(MetricRegistration.COUNTER)).map(RegisteredMetric::name)
                .collect(Collectors.toSet());
        PromRequest request = new PromRequest(projectId, query, null, at.start(), at.end(), at.step(), Map.of(), counters, false,
                lookback, interruption);
        PromResult result;
        try (var _ = Monitoring.startSpan("promql query")) {
            result = ClientWatch.during(clientGone, interruption, () -> promQuery.run(request));
        }
        QueryValue value = first(result.value(), limit);
        List<String> warnings = new ArrayList<>(result.warnings());
        if (value != result.value()) {
            warnings.add(TRUNCATED);
        }
        return PrometheusResponse.success(PrometheusQueryData.of(value), warnings, result.infos());
    }

    /** The value itself unless it has more series than the limit. */
    private static QueryValue first(QueryValue value, int limit) {
        if (limit == 0) {
            return value;
        }
        return switch (value) {
            case QueryValue.Matrix(var series) when series.size() > limit -> new QueryValue.Matrix(series.subList(0, limit));
            case QueryValue.Vector(var samples) when samples.size() > limit -> new QueryValue.Vector(samples.subList(0, limit));
            default -> value;
        };
    }

    private List<RegisteredMetric> registry(UUID projectId, Interruption interruption) {
        try {
            List<RegisteredMetric> registry = metricRegistryRepository.findByProject(projectId);
            if (!interruption.isExpired()) {
                return registry;
            }
        } catch (RuntimeException e) {
            if (!interruption.isExpired()) {
                throw new QueryError(QueryError.Type.INTERNAL, "failed to load the metric registry: " + e.getMessage(), e);
            }
        }
        throw new QueryError(QueryError.Type.TIMEOUT, "the query timed out after " + PromQuery.TIMEOUT.toSeconds()
                + "s; shorten the range or add label matchers");
    }

    /** The label sets of the series that a selector picks. */
    public PrometheusResponse<List<Map<String, String>>> series(UUID projectId, QueryForm form, BooleanSupplier clientGone) {
        PrometheusParameters parameters = new PrometheusParameters(form);
        return look(parameters.lookupWithSelector(projectId), promQuery::series, parameters.limit(), ResultJson::object,
                clientGone);
    }

    public PrometheusResponse<List<String>> labels(UUID projectId, QueryForm form, BooleanSupplier clientGone) {
        PrometheusParameters parameters = new PrometheusParameters(form);
        return look(parameters.lookup(projectId), promQuery::labelNames, parameters.limit(), ByteText::toValidUtf8, clientGone);
    }

    /** @param label its name, which may be escaped as Prometheus does for one that is no classic name */
    public PrometheusResponse<List<String>> labelValues(UUID projectId, String label, QueryForm form,
            BooleanSupplier clientGone) {
        PrometheusParameters parameters = new PrometheusParameters(form);
        String name = EscapedName.decode(label);
        return look(parameters.lookup(projectId), lookup -> promQuery.labelValues(lookup, name), parameters.limit(),
                ByteText::toValidUtf8, clientGone);
    }

    private static <T, R> PrometheusResponse<List<R>> look(MetricLookup lookup,
            Function<MetricLookup, MetricLookup.Answer<T>> read, int limit, Function<T, R> shown, BooleanSupplier clientGone) {
        MetricLookup.Answer<T> answer = ClientWatch.during(clientGone, lookup.interruption(), () -> read.apply(lookup));
        List<T> values = answer.values();
        List<String> warnings = new ArrayList<>(answer.warnings());
        if (limit > 0 && values.size() > limit) {
            values = values.subList(0, limit);
            warnings.add(TRUNCATED);
        }
        return PrometheusResponse.success(values.stream().map(shown).toList(), warnings, List.of());
    }

    /** What is known about the metrics, by the name the client knows them under. */
    public Map<String, List<MetricMetadata>> metadata(UUID projectId, QueryForm form) {
        PrometheusParameters parameters = new PrometheusParameters(form);
        int limit = parameters.limit();
        String only = parameters.metric();
        List<RegisteredMetric> registry = registry(projectId, Interruption.after(PromQuery.TIMEOUT)).stream()
                .sorted(Comparator.comparing(RegisteredMetric::name, ByteText::compare)).toList();
        Map<String, List<MetricMetadata>> metadata = new TreeMap<>(ByteText::compare);
        if (only.isEmpty()) {
            registry.stream().limit(limit == 0 ? Long.MAX_VALUE : limit)
                    .forEach(metric -> metadata.put(metric.name(), describe(metric)));
        } else {
            named(registry, only).ifPresent(metric -> metadata.put(only, describe(metric)));
        }
        return metadata;
    }

    /** The metric stored under the name asked for wins over one whose name only escapes to it, as in a query. */
    private static Optional<RegisteredMetric> named(List<RegisteredMetric> registry, String name) {
        return registry.stream().filter(metric -> metric.name().equals(name)).findFirst()
                .or(() -> registry.stream().filter(metric -> MetricNames.matches(metric.name(), name)).findFirst());
    }

    private static List<MetricMetadata> describe(RegisteredMetric metric) {
        String type = KNOWN_TYPES.contains(metric.metricType()) ? metric.metricType() : "unknown";
        return List.of(new MetricMetadata(type, metric.description(), metric.unit()));
    }

    /** The query as Prometheus would write it. */
    public String format(QueryForm form) {
        try {
            return PromQuery.format(form.get(PrometheusParameters.QUERY));
        } catch (QueryError e) {
            throw PrometheusParameters.invalid(PrometheusParameters.QUERY, e.getMessage());
        }
    }
}
