package com.tracewayapp.traceway.ops.moveover;

import com.tracewayapp.traceway.telemetry.store.AiTraceRepository;
import com.tracewayapp.traceway.telemetry.store.EndpointRepository;
import com.tracewayapp.traceway.telemetry.store.ExceptionRepository;
import com.tracewayapp.traceway.telemetry.store.SpanRepository;
import com.tracewayapp.traceway.telemetry.store.TaskRepository;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/** Where the move-over writes. */
@Singleton
final class V2Repositories {
    final EndpointRepository endpoints;
    final TaskRepository tasks;
    final AiTraceRepository aiTraces;
    final ExceptionRepository exceptions;
    final SpanRepository spans;

    @Inject
    V2Repositories(EndpointRepository endpoints, TaskRepository tasks, AiTraceRepository aiTraces, ExceptionRepository exceptions,
                   SpanRepository spans) {
        this.endpoints = endpoints;
        this.tasks = tasks;
        this.aiTraces = aiTraces;
        this.exceptions = exceptions;
        this.spans = spans;
    }
}
