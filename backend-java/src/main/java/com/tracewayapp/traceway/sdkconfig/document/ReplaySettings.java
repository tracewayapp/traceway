package com.tracewayapp.traceway.sdkconfig.document;

import static com.tracewayapp.traceway.sdkconfig.document.Overlay.firstSet;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.Nullable;

import java.util.Set;

/**
 * @param captureMode how the Flutter SDK records the screen; it takes effect with the next session when the current one has
 *                    already uploaded replay in the other mode. Other SDKs ignore it.
 * @param images      when a replay may carry pictures; the app's own {@code replayImages} option is a ceiling
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReplaySettings(
        Mode mode,
        Double sessionSampleRate,
        Boolean maskAllInputs,
        @Nullable String captureMode,
        @Nullable String images) {
    static final Set<String> CAPTURE_MODES = Set.of("video", "wireframe");
    static final Set<String> IMAGE_POLICIES = Set.of("off", "wifi", "always");

    static ReplaySettings overlay(ReplaySettings base, ReplaySettings top) {
        if (base == null || top == null) {
            return firstSet(top, base);
        }
        return new ReplaySettings(firstSet(top.mode, base.mode), firstSet(top.sessionSampleRate, base.sessionSampleRate),
                firstSet(top.maskAllInputs, base.maskAllInputs), firstSet(top.captureMode, base.captureMode),
                firstSet(top.images, base.images));
    }

    static ReplaySettings switchedOff(ReplaySettings base) {
        return overlay(base, new ReplaySettings(Mode.OFF, null, null, null, null));
    }
}
