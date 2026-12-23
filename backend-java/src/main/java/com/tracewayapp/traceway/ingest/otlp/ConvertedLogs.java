package com.tracewayapp.traceway.ingest.otlp;

import com.tracewayapp.traceway.clientmetrics.Observation;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import com.tracewayapp.traceway.telemetry.model.LogRecord;
import com.tracewayapp.traceway.telemetry.model.SessionUpsert;

import java.util.List;

/** The rows of one log export; {@code observations} are the client metrics read from a browser SDK's performance events. */
record ConvertedLogs(
        List<LogRecord> records,
        List<ExceptionStackTrace> exceptions,
        List<SessionUpsert> sessions,
        List<Observation> observations) {}
