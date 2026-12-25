package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.oncall.AckPageResponse;
import com.tracewayapp.traceway.dto.oncall.AcknowledgedResponse;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.services.oncall.AckService;
import com.tracewayapp.traceway.web.limits.RateLimited;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Acknowledging a page from its message without signing in. Reading never does it, because mail scanners follow links. */
@RestController
@RequestMapping("/api/ack/{token}")
@Anyone
class AckController {
    private final AckService ackService;

    AckController(AckService ackService) {
        this.ackService = ackService;
    }

    @GetMapping
    @RateLimited(calls = 30)
    AckPageResponse get(@PathVariable String token) {
        return ackService.get(token);
    }

    @PostMapping
    @RateLimited(calls = 10)
    AcknowledgedResponse acknowledge(@PathVariable String token) {
        return ackService.acknowledge(token);
    }
}
