package com.tracewayapp.traceway.services.authserver;

import com.tracewayapp.traceway.config.Config;
import org.springframework.stereotype.Service;

/** The address this server signs its tokens and describes itself with. */
@Service
public class Issuer {
    private final Config config;

    Issuer(Config config) {
        this.config = config;
    }

    /** APP_BASE_URL without a slash at the end, {@code ""} when the operator did not set it. */
    public String baseUrl() {
        return config.server().baseUrl();
    }

    /** @param origin where the request came in, which counts when the operator did not set APP_BASE_URL */
    public String of(String origin) {
        String configured = baseUrl();
        return configured.isEmpty() ? origin : configured;
    }
}
