package com.tracewayapp.traceway.clientmetrics;

import com.tracewayapp.traceway.telemetry.model.HistogramCell;
import com.tracewayapp.traceway.telemetry.model.MetricExemplar;
import com.tracewayapp.traceway.telemetry.model.MetricPoint;

import java.util.List;

/** Where a flush goes: the whole contract between the aggregator and storage. */
public interface MetricSink {
    void writeHistograms(List<HistogramCell> cells);

    void writePoints(List<MetricPoint> points);

    void writeExemplars(List<MetricExemplar> exemplars);
}
