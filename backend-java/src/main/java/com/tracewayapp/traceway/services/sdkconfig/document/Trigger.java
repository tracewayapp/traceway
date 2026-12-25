package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.KeepNull;
import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.List;

import static com.tracewayapp.traceway.services.sdkconfig.document.Overlay.firstSet;

/**
 * A sequence matched on the device and what it sets off. Without steps and actions it patches the trigger of that id an
 * earlier rule or the SDK defines: {@code {"id":"default-exception","enabled":false}} switches the built-in error clip off.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Trigger(
        String id,
        @KeepNull String name,
        Boolean enabled,
        Double sampleRate,
        Double cooldownSeconds,
        Integer maxPerSession,
        @OmitEmpty List<TriggerStep> steps,
        @OmitEmpty List<TriggerAction> actions) {
    /** Steps are only valid next to an action. */
    private static final TriggerAction ANY_ACTION = new TriggerAction("startReplay", null, 1.0, null, null, "", null);

    /** Reads the steps a client says made a trigger fire; they must be steps a rule could give that trigger. */
    public static List<TriggerStep> parseReportedSteps(String id, String json) throws InvalidDocumentException {
        List<TriggerStep> steps = DocumentDecoder.decodeReported(json, TriggerStep.class);
        SettingsValidator.validate(new Trigger(id, null, null, null, null, null, steps, List.of(ANY_ACTION)));
        return steps;
    }

    boolean isPatch() {
        return steps == null || steps.isEmpty();
    }

    Trigger overlaidWith(Trigger top) {
        return new Trigger(id, firstSet(top.name, name), firstSet(top.enabled, enabled), firstSet(top.sampleRate, sampleRate),
                firstSet(top.cooldownSeconds, cooldownSeconds), firstSet(top.maxPerSession, maxPerSession),
                top.isPatch() ? steps : top.steps, top.isPatch() ? actions : top.actions);
    }
}
