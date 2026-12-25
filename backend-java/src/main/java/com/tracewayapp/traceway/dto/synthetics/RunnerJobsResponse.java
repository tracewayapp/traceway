package com.tracewayapp.traceway.dto.synthetics;

import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** The runs a runner has claimed and is to execute now. */
public record RunnerJobsResponse(List<Job> jobs) {
    /** One run of a browser monitor, whose configuration may leave the environment out. */
    public record Job(int runId, int checkId, int timeoutSeconds, String script, @Nullable Map<String, String> env) {}
}
