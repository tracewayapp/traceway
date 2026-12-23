package com.tracewayapp.traceway.mcp.tools;

/** The exception raised during a request, a task run or a trace. */
record LinkedException(
        String exceptionHash,
        String stackTrace,
        String recordedAt) {}
