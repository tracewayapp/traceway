package com.tracewayapp.traceway.monitoring;

import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.testing.exporter.InMemoryLogRecordExporter;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;

import java.util.List;

/** Self-monitoring into memory for the length of a test. */
public final class Recorder implements AutoCloseable {
    final InMemorySpanExporter spanExporter = InMemorySpanExporter.create();
    final InMemoryMetricReader metrics = InMemoryMetricReader.createDelta();
    final InMemoryLogRecordExporter logs = InMemoryLogRecordExporter.create();
    private final AutoCloseable installed;

    public Recorder() {
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder()
                        .addSpanProcessor(new TaskFilter(SimpleSpanProcessor.create(spanExporter))).build())
                .setMeterProvider(SdkMeterProvider.builder().registerMetricReader(metrics).build())
                .setLoggerProvider(SdkLoggerProvider.builder()
                        .addLogRecordProcessor(SimpleLogRecordProcessor.create(logs)).build())
                .build();
        installed = Monitoring.install(new Telemetry(sdk, "test"));
    }

    public List<SpanData> spans() {
        return spanExporter.getFinishedSpanItems();
    }

    public List<String> spanNames() {
        return spans().stream().map(SpanData::getName).toList();
    }

    public SpanData span(String name) {
        return spans().stream().filter(s -> s.getName().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("no span " + name + " in " + spanNames()));
    }

    @Override
    public void close() throws Exception {
        installed.close();
    }
}
