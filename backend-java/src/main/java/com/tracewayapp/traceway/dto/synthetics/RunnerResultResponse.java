package com.tracewayapp.traceway.dto.synthetics;

/** Whether the result was stored. A runner that lost the run to another one must not send it again. */
public record RunnerResultResponse(boolean accepted) {}
