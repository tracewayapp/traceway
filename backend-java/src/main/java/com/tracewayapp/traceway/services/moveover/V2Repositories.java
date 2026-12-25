package com.tracewayapp.traceway.services.moveover;

import com.tracewayapp.traceway.repositories.telemetry.AiTraceRepository;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRepository;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionRepository;
import com.tracewayapp.traceway.repositories.telemetry.SpanRepository;
import com.tracewayapp.traceway.repositories.telemetry.TaskRepository;
import org.springframework.stereotype.Service;

/** Where the move-over writes. */
@Service
class V2Repositories {
    final EndpointRepository endpoints;
    final TaskRepository tasks;
    final AiTraceRepository aiTraces;
    final ExceptionRepository exceptions;
    final SpanRepository spans;

    V2Repositories(EndpointRepository endpoints, TaskRepository tasks, AiTraceRepository aiTraces, ExceptionRepository exceptions,
                   SpanRepository spans) {
        this.endpoints = endpoints;
        this.tasks = tasks;
        this.aiTraces = aiTraces;
        this.exceptions = exceptions;
        this.spans = spans;
    }
}
