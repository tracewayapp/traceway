package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;

import static com.tracewayapp.traceway.services.sdkconfig.document.Overlay.firstSet;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record SessionSettings(Boolean enabled, Double baselineSampleRate) {
    static SessionSettings overlay(SessionSettings base, SessionSettings top) {
        if (base == null || top == null) {
            return firstSet(top, base);
        }
        return new SessionSettings(firstSet(top.enabled, base.enabled),
                firstSet(top.baselineSampleRate, base.baselineSampleRate));
    }
}
