package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.synthetics.RunnerJobsResponse;
import com.tracewayapp.traceway.dto.synthetics.RunnerPollRequest;
import com.tracewayapp.traceway.dto.synthetics.RunnerResultRequest;
import com.tracewayapp.traceway.dto.synthetics.RunnerResultResponse;
import com.tracewayapp.traceway.models.synthetics.SyntheticRunner;
import com.tracewayapp.traceway.security.RunnerSecret;
import com.tracewayapp.traceway.services.synthetics.RunnerService;
import com.tracewayapp.traceway.web.argument.ClientConnection;
import com.tracewayapp.traceway.web.argument.PathId;
import com.tracewayapp.traceway.web.limits.MaxBody;
import jakarta.validation.Valid;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The queue of browser runs, for the remote runners of the operator. */
@RestController
@RequestMapping("/api/runners")
@RunnerSecret
class SyntheticRunnerController {
    /** Room for a screenshot in Base64. */
    private static final long MAX_RESULT_BYTES = 6 << 20;

    private final RunnerService runnerService;

    SyntheticRunnerController(RunnerService runnerService) {
        this.runnerService = runnerService;
    }

    /** Holds the request while there is nothing to do. A runner that sends no body wants one run. */
    @PostMapping("/poll")
    RunnerJobsResponse poll(SyntheticRunner runner, @RequestBody(required = false) @Nullable RunnerPollRequest request,
            ClientConnection client) throws InterruptedException {
        int wanted = request == null ? 1 : request.maxJobs();
        return new RunnerJobsResponse(runnerService.poll(runner, wanted, client::isGone));
    }

    @PostMapping("/results/{runId}")
    @MaxBody(MAX_RESULT_BYTES)
    RunnerResultResponse result(SyntheticRunner runner, @PathId(value = "run id", min = 1) int runId,
            @Valid @RequestBody RunnerResultRequest request) throws Exception {
        return new RunnerResultResponse(runnerService.finish(runner, runId, request));
    }
}
