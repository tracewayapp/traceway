package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.models.telemetry.SessionUpsert;
import com.tracewayapp.traceway.services.clientmetrics.Observation;
import java.util.List;

/** The rows of one log export; {@code observations} are the client metrics read from a browser SDK's performance events. */
record ConvertedLogs(
        List<LogRecord> records,
        List<ExceptionStackTrace> exceptions,
        List<SessionUpsert> sessions,
        List<Observation> observations) {}
