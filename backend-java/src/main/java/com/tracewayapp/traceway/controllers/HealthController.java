package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.security.Anyone;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** What load balancers and clients ask before anything else. */
@RestController
@Anyone
class HealthController {
    record Version(String version) {}

    @GetMapping(path = "/health", produces = MediaType.TEXT_PLAIN_VALUE + ";charset=utf-8")
    String health() {
        return "OK";
    }

    @GetMapping("/version")
    Version version() {
        return new Version("0.0.1");
    }
}
