package com.tracewayapp.traceway.dto.synthetics;

/** Asks for as many runs as the runner has free workers. */
public record RunnerPollRequest(int maxJobs) {}
