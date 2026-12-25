package com.tracewayapp.traceway.monitoring;

import com.tracewayapp.traceway.net.NetException;
import com.tracewayapp.traceway.net.ProxyEnv;
import com.tracewayapp.traceway.net.Url;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.metrics.DoubleGauge;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.instrumentation.runtimetelemetry.RuntimeTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.export.ProxyOptions;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.AggregationTemporalitySelector;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * The OpenTelemetry providers behind {@link Monitoring}. They are never registered as the OpenTelemetry globals: a
 * library that traces itself would start root spans of its own.
 */
final class Telemetry {
    /** The scope name of the Go server; dashboards and queries find the backend's own metrics by it. */
    static final String SCOPE = "github.com/tracewayapp/traceway/backend/v2";

    /**
     * Every reporter ticks at 10 s or slower. Collecting more often than that means an interval never holds two
     * recordings of one gauge, so each recorded value is exported exactly once.
     */
    private static final Duration EXPORT_INTERVAL = Duration.ofSeconds(5);
    private static final AttributeKey<String> SERVICE_NAME = AttributeKey.stringKey("service.name");

    private final OpenTelemetrySdk sdk;
    private final String serviceName;
    private final Tracer tracer;
    private final Meter meter;
    private final Logger logger;
    private final Map<String, DoubleGauge> gauges = new ConcurrentHashMap<>();
    private final Map<String, MaxGauge> maxGauges = new ConcurrentHashMap<>();
    private final Map<String, LongCounter> counters = new ConcurrentHashMap<>();

    Telemetry(OpenTelemetrySdk sdk, String serviceName) {
        this.sdk = sdk;
        this.serviceName = serviceName;
        this.tracer = sdk.getTracer(SCOPE);
        this.meter = sdk.getMeter(SCOPE);
        this.logger = sdk.getLogsBridge().get(SCOPE);
    }

    static Telemetry exportingTo(ConnectionString target, Map<String, String> env, String name, String version) {
        Resource resource = resource(env, name, version);
        String endpoint = target.base() + "/api/otel/v1/";
        String authorization = "Bearer " + target.token();

        var spans = OtlpHttpSpanExporter.builder().setEndpoint(endpoint + "traces")
                .addHeader("Authorization", authorization).setCompression("gzip");
        var metrics = OtlpHttpMetricExporter.builder().setEndpoint(endpoint + "metrics")
                .addHeader("Authorization", authorization).setCompression("gzip")
                // Traceway stores every data point as it arrives: a cumulative counter would chart its running total.
                .setAggregationTemporalitySelector(AggregationTemporalitySelector.deltaPreferred());
        var logs = OtlpHttpLogRecordExporter.builder().setEndpoint(endpoint + "logs")
                .addHeader("Authorization", authorization).setCompression("gzip");
        proxy(target.base()).ifPresent(proxy -> {
            spans.setProxy(proxy);
            metrics.setProxyOptions(proxy);
            logs.setProxyOptions(proxy);
        });

        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder()
                        .setResource(resource)
                        // A caller's traceparent may name the trace, but its sampled flag must not decide whether the
                        // server records its own errors.
                        .setSampler(Sampler.alwaysOn())
                        .addSpanProcessor(new TaskFilter(BatchSpanProcessor.builder(spans.build()).setScheduleDelay(EXPORT_INTERVAL).build()))
                        .build())
                .setMeterProvider(SdkMeterProvider.builder()
                        .setResource(resource)
                        .registerMetricReader(PeriodicMetricReader.builder(metrics.build()).setInterval(EXPORT_INTERVAL).build())
                        .build())
                .setLoggerProvider(SdkLoggerProvider.builder()
                        .setResource(resource)
                        .addLogRecordProcessor(BatchLogRecordProcessor.builder(logs.build()).setScheduleDelay(EXPORT_INTERVAL).build())
                        .build())
                .build();
        RuntimeTelemetry.create(sdk);
        return new Telemetry(sdk, resource.getAttribute(SERVICE_NAME));
    }

    static Resource resource(Map<String, String> env) {
        return resource(env, "", "");
    }

    /** The given name or the host's, then {@code OTEL_RESOURCE_ATTRIBUTES}, then {@code OTEL_SERVICE_NAME}. */
    static Resource resource(Map<String, String> env, String name, String version) {
        AttributesBuilder attributes = Attributes.builder().put(SERVICE_NAME, name.isEmpty() ? shortHostname() : name);
        if (!version.isEmpty()) {
            attributes.put("service.version", version);
        }
        for (String pair : env.getOrDefault("OTEL_RESOURCE_ATTRIBUTES", "").strip().split(",")) {
            int equals = pair.indexOf('=');
            // A malformed entry is skipped, not a reason to report nothing at all.
            if (equals > 0 && !pair.substring(0, equals).isBlank()) {
                attributes.put(pair.substring(0, equals).strip(), percentDecoded(pair.substring(equals + 1).strip()));
            }
        }
        String serviceName = env.getOrDefault("OTEL_SERVICE_NAME", "").strip();
        if (!serviceName.isEmpty()) {
            attributes.put(SERVICE_NAME, serviceName);
        }
        return Resource.getDefault().merge(Resource.create(attributes.build()));
    }

    private static String percentDecoded(String value) {
        try {
            return com.tracewayapp.traceway.util.UrlText.pathUnescape(value);
        } catch (com.tracewayapp.traceway.util.UrlText.EscapeException e) {
            return value;
        }
    }

    private static String shortHostname() {
        try {
            String host = InetAddress.getLocalHost().getHostName();
            int dot = host.indexOf('.');
            return dot > 0 ? host.substring(0, dot) : host;
        } catch (UnknownHostException e) {
            return "unknown";
        }
    }

    private static Optional<ProxyOptions> proxy(String base) {
        try {
            Url proxy = ProxyEnv.process().forUrl(Url.parse(base));
            if (proxy == null) {
                return Optional.empty();
            }
            int port = proxy.port().isEmpty() ? proxy.scheme().equals("https") ? 443 : 80 : Integer.parseInt(proxy.port());
            return Optional.of(ProxyOptions.create(new InetSocketAddress(proxy.hostname(), port)));
        } catch (Url.ParseException | NetException e) {
            return Optional.empty();
        }
    }

    String serviceName() {
        return serviceName;
    }

    Tracer tracer() {
        return tracer;
    }

    /** The tracer of an instrumentation that Go takes from a library, under that library's name. */
    Tracer tracer(String scope, String version) {
        return sdk.getTracerProvider().get(scope, version);
    }

    Logger logger() {
        return logger;
    }

    DoubleGauge gauge(String name) {
        return gauges.computeIfAbsent(name, n -> meter.gaugeBuilder(n).build());
    }

    LongCounter counter(String name) {
        return counters.computeIfAbsent(name, n -> meter.counterBuilder(n).build());
    }

    MaxGauge maxGauge(String name) {
        return maxGauges.computeIfAbsent(name, n -> {
            MaxGauge gauge = new MaxGauge();
            meter.gaugeBuilder(n).buildWithCallback(gauge::observe);
            return gauge;
        });
    }

    void flush(Duration limit) {
        CompletableResultCode.ofAll(List.of(
                sdk.getSdkTracerProvider().forceFlush(),
                sdk.getSdkMeterProvider().forceFlush(),
                sdk.getSdkLoggerProvider().forceFlush())).join(limit.toMillis(), TimeUnit.MILLISECONDS);
    }

    void shutdown(Duration limit) {
        sdk.shutdown().join(limit.toMillis(), TimeUnit.MILLISECONDS);
    }
}
