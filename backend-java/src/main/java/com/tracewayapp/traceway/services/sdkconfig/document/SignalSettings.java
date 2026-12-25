package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.KeepNull;

import static com.tracewayapp.traceway.services.sdkconfig.document.Overlay.firstSet;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record SignalSettings(Mode mode, Double sampleRate, @KeepNull String minSeverity) {
    static SignalSettings overlay(SignalSettings base, SignalSettings top) {
        if (base == null || top == null) {
            return firstSet(top, base);
        }
        return new SignalSettings(firstSet(top.mode, base.mode), firstSet(top.sampleRate, base.sampleRate),
                firstSet(top.minSeverity, base.minSeverity));
    }

    static SignalSettings switchedOff(SignalSettings base) {
        return overlay(base, new SignalSettings(Mode.OFF, null, null));
    }
}
