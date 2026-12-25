package com.tracewayapp.traceway.services.clientmetrics;

import com.tracewayapp.traceway.models.telemetry.HistogramCell;
import com.tracewayapp.traceway.models.telemetry.MetricExemplar;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import java.util.List;

/** Where a flush goes: the whole contract between the aggregator and storage. */
interface MetricSink {
    void writeHistograms(List<HistogramCell> cells);

    void writePoints(List<MetricPoint> points);

    void writeExemplars(List<MetricExemplar> exemplars);
}
