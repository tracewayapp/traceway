package com.tracewayapp.traceway.sdkconfig.document;

import static com.tracewayapp.traceway.sdkconfig.document.Overlay.firstSet;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.json.OmitEmpty;

import java.util.List;

/**
 * A sequence matched on the device and what it sets off. Without steps and actions it patches the trigger of that id an
 * earlier rule or the SDK defines: {@code {"id":"default-exception","enabled":false}} switches the built-in error clip off.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Trigger(
        String id,
        @Nullable String name,
        Boolean enabled,
        Double sampleRate,
        Double cooldownSeconds,
        Integer maxPerSession,
        @OmitEmpty List<TriggerStep> steps,
        @OmitEmpty List<TriggerAction> actions) {
    boolean isPatch() {
        return steps == null || steps.isEmpty();
    }

    Trigger overlaidWith(Trigger top) {
        return new Trigger(id, firstSet(top.name, name), firstSet(top.enabled, enabled), firstSet(top.sampleRate, sampleRate),
                firstSet(top.cooldownSeconds, cooldownSeconds), firstSet(top.maxPerSession, maxPerSession),
                top.isPatch() ? steps : top.steps, top.isPatch() ? actions : top.actions);
    }
}
