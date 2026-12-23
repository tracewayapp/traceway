package com.tracewayapp.traceway.sdkconfig.document;

import com.tracewayapp.traceway.util.GoFloat;
import com.tracewayapp.traceway.util.GoQuote;
import com.tracewayapp.traceway.util.GoStrings;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** What a rule's settings may hold. The checks run in Go's order, since only the first problem is reported. */
final class SettingsValidator {
    private static final int MAX_TRIGGERS = 20;
    private static final int MAX_STEPS = 5;
    private static final int MAX_ACTIONS = 5;
    private static final int MAX_STEP_COUNT = 1000;
    private static final int MAX_SECONDS = 24 * 60 * 60;
    private static final Pattern TRIGGER_ID = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final Set<String> SEVERITIES = Set.of("trace", "debug", "info", "warn", "error", "fatal");

    private SettingsValidator() {}

    private static void require(boolean holds, String message) throws InvalidDocumentException {
        if (!holds) {
            throw new InvalidDocumentException(message);
        }
    }

    static void validate(Settings settings) throws InvalidDocumentException {
        require(settings.schemaVersion() == Settings.SCHEMA_VERSION, "schemaVersion must be " + Settings.SCHEMA_VERSION);
        require(settings.limits() == null, "limits come from the organization's plan and cannot be part of a rule");
        require(items(settings.captures()).isEmpty(),
                "captures are created from the dashboard and cannot be part of a rule");
        if (settings.signals() != null) {
            for (Map.Entry<String, SignalSettings> signal : settings.signals().byName().entrySet()) {
                if (signal.getValue() != null) {
                    validate("signals." + signal.getKey(), signal.getValue());
                }
            }
        }
        require(settings.sessions() == null || isRateOrUnset(settings.sessions().baselineSampleRate()),
                "sessions.baselineSampleRate must be between 0 and 1");
        if (settings.replay() != null) {
            validate(settings.replay());
        }
        if (settings.metrics() != null) {
            validate(settings.metrics());
        }
        if (settings.buffer() != null) {
            validate(settings.buffer());
        }
        validateTriggers(items(settings.triggers()));
    }

    private static void validate(String name, SignalSettings signal) throws InvalidDocumentException {
        require(Mode.isValidOrUnset(signal.mode()), name + ".mode must be off, buffer or stream");
        require(isRateOrUnset(signal.sampleRate()), name + ".sampleRate must be between 0 and 1");
        require(isOneOfOrUnset(signal.minSeverity(), SEVERITIES),
                name + ".minSeverity must be one of trace, debug, info, warn, error, fatal");
    }

    private static void validate(ReplaySettings replay) throws InvalidDocumentException {
        require(Mode.isValidOrUnset(replay.mode()), "replay.mode must be off, buffer or stream");
        require(isRateOrUnset(replay.sessionSampleRate()), "replay.sessionSampleRate must be between 0 and 1");
        require(isOneOfOrUnset(replay.captureMode(), ReplaySettings.CAPTURE_MODES),
                "replay.captureMode must be video or wireframe");
        require(isOneOfOrUnset(replay.images(), ReplaySettings.IMAGE_POLICIES),
                "replay.images must be off, wifi or always");
    }

    private static void validate(MetricsSettings metrics) throws InvalidDocumentException {
        Double rate = metrics.sampleRate();
        require(rate == null || rate == 0 || (rate >= MetricsSettings.MIN_SAMPLE_RATE && rate <= 1),
                "metrics.sampleRate must be 0 or between " + GoFloat.formatG(MetricsSettings.MIN_SAMPLE_RATE) + " and 1");
        Integer flush = metrics.flushSeconds();
        require(flush == null || (flush >= MetricsSettings.MIN_FLUSH_SECONDS && flush <= MetricsSettings.MAX_FLUSH_SECONDS),
                "metrics.flushSeconds must be between " + MetricsSettings.MIN_FLUSH_SECONDS + " and "
                        + MetricsSettings.MAX_FLUSH_SECONDS);
    }

    private static void validate(BufferSettings buffer) throws InvalidDocumentException {
        requireRange("buffer.maxBytes", buffer.maxBytes(), BufferSettings.MAX_BYTES);
        requireRange("buffer.replayMaxBytes", buffer.replayMaxBytes(), BufferSettings.MAX_BYTES);
        requireRange("buffer.maxAgeSeconds", buffer.maxAgeSeconds(), MAX_SECONDS);
    }

    private static void requireRange(String name, Long value, long max) throws InvalidDocumentException {
        require(value == null || (value >= 1 && value <= max), name + " must be between 1 and " + max);
    }

    private static void validateTriggers(List<Trigger> triggers) throws InvalidDocumentException {
        require(triggers.size() <= MAX_TRIGGERS, "a rule may define at most " + MAX_TRIGGERS + " triggers");
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < triggers.size(); i++) {
            Trigger trigger = triggers.get(i);
            String place = "triggers[" + i + "]";
            try {
                validate(trigger);
            } catch (InvalidDocumentException e) {
                throw e.within(place);
            }
            require(seen.add(trigger.id()), place + ": duplicate id " + GoQuote.quote(trigger.id()));
        }
    }

    private static void validate(Trigger trigger) throws InvalidDocumentException {
        require(TRIGGER_ID.matcher(trigger.id()).matches(), "id must be 1-64 letters, digits, '.', '_' or '-'");
        require(isRateOrUnset(trigger.sampleRate()), "sampleRate must be between 0 and 1");
        Double cooldown = trigger.cooldownSeconds();
        require(cooldown == null || (cooldown >= 0 && cooldown <= MAX_SECONDS),
                "cooldownSeconds must be between 0 and " + MAX_SECONDS);
        require(trigger.maxPerSession() == null || trigger.maxPerSession() >= 0, "maxPerSession must not be negative");
        List<TriggerStep> steps = items(trigger.steps());
        require(steps.size() <= MAX_STEPS, "at most " + MAX_STEPS + " steps");
        for (int i = 0; i < steps.size(); i++) {
            validate("steps[" + i + "]", steps.get(i));
        }
        List<TriggerAction> actions = items(trigger.actions());
        require(actions.size() <= MAX_ACTIONS, "at most " + MAX_ACTIONS + " actions");
        require(steps.isEmpty() == actions.isEmpty(),
                "steps and actions are given together, or neither to patch an existing trigger");
        for (int i = 0; i < actions.size(); i++) {
            try {
                validate(actions.get(i));
            } catch (InvalidDocumentException e) {
                throw e.within("actions[" + i + "]");
            }
        }
    }

    private static void validate(String place, TriggerStep step) throws InvalidDocumentException {
        require(step.match() != null, place + ".match is required");
        try {
            new MatcherValidator().validate(step.match());
        } catch (InvalidDocumentException e) {
            throw e.within(place + ".match");
        }
        require(step.withinSeconds() == null || isDuration(step.withinSeconds()),
                place + ".withinSeconds must be between 1 and " + MAX_SECONDS);
        require(step.count() == null || (step.count() >= 1 && step.count() <= MAX_STEP_COUNT),
                place + ".count must be between 1 and " + MAX_STEP_COUNT);
        require(step.periodSeconds() == null || (step.count() != null && isDuration(step.periodSeconds())),
                place + ".periodSeconds needs a count and must be between 1 and " + MAX_SECONDS);
    }

    private static void validate(TriggerAction action) throws InvalidDocumentException {
        require(Signals.areNames(items(action.signals())),
                "signals may name " + String.join(", ", Signals.NAMES) + " or " + Signals.EVERY);
        switch (action.type()) {
            case "flush" -> require(isDuration(action.lookbackSeconds()),
                    "flush needs lookbackSeconds between 1 and " + MAX_SECONDS);
            case "stream", "startReplay" -> requireDuration(action);
            case "capture" -> {
                requireDuration(action);
                require(action.lookbackSeconds() == null || isDuration(action.lookbackSeconds()),
                        "capture lookbackSeconds must be between 1 and " + MAX_SECONDS);
            }
            case "emit" -> require(!action.eventName().isEmpty()
                            && GoStrings.utf8Length(action.eventName()) <= ConditionValidator.MAX_KEY_BYTES,
                    "emit needs an eventName of at most " + ConditionValidator.MAX_KEY_BYTES + " characters");
            default -> throw new InvalidDocumentException("type must be flush, stream, startReplay, capture or emit");
        }
    }

    private static void requireDuration(TriggerAction action) throws InvalidDocumentException {
        require(isDuration(action.durationSeconds()),
                action.type() + " needs durationSeconds between 1 and " + MAX_SECONDS);
    }

    private static boolean isDuration(Double seconds) {
        return seconds != null && seconds > 0 && seconds <= MAX_SECONDS;
    }

    private static boolean isRateOrUnset(Double rate) {
        return rate == null || (rate >= 0 && rate <= 1);
    }

    private static boolean isOneOfOrUnset(String value, Set<String> allowed) {
        return value == null || allowed.contains(value);
    }

    private static <T> List<T> items(List<T> list) {
        return Objects.requireNonNullElse(list, List.of());
    }
}
