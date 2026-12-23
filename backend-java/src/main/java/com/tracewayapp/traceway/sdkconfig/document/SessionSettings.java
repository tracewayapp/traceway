package com.tracewayapp.traceway.sdkconfig.document;

import static com.tracewayapp.traceway.sdkconfig.document.Overlay.firstSet;

import com.fasterxml.jackson.annotation.JsonInclude;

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
