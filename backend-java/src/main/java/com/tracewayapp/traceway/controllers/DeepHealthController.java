package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.health.DeepHealthResponse;
import com.tracewayapp.traceway.security.HealthToken;
import com.tracewayapp.traceway.services.health.HealthService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The state of the server for its operator. */
@RestController
class DeepHealthController {
    private final HealthService healthService;

    DeepHealthController(HealthService healthService) {
        this.healthService = healthService;
    }

    @GetMapping("/api/health/deep")
    @HealthToken
    ResponseEntity<DeepHealthResponse> deep() {
        DeepHealthResponse health = healthService.read();
        return ResponseEntity.status(healthService.isUp(health) ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(health);
    }
}
