package com.tracewayapp.traceway.ingest.otlp;

import com.tracewayapp.traceway.ingest.registry.MetricRegistration;
import com.tracewayapp.traceway.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.telemetry.model.MetricPoint;

import java.time.Instant;
import java.util.List;
import java.util.SortedMap;

/** The points and distributions of one metric export, and the metrics to register. */
record ConvertedMetrics(List<MetricPoint> points, List<MetricRegistration> registrations, List<SeriesSample> histograms) {
    /** One upload of a distribution series; a cumulative one still has to be differenced against the upload before it. */
    record SeriesSample(String name, Instant at, SortedMap<String, String> tags, Histogram histogram, boolean cumulative) {}
}
