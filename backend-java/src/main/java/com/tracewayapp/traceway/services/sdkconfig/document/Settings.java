package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.util.Strings;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import static com.tracewayapp.traceway.services.sdkconfig.document.Overlay.firstSet;

/**
 * A partial settings document: what is null inherits from earlier rules and finally from the SDK's defaults. The order of
 * the components is the order they are written in, which the config hash covers.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Settings(
        int schemaVersion,
        Boolean enabled,
        Signals signals,
        SessionSettings sessions,
        ReplaySettings replay,
        MetricsSettings metrics,
        BufferSettings buffer,
        @OmitEmpty List<Trigger> triggers,
        @OmitEmpty List<Capture> captures,
        Limits limits) {
    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_DOCUMENT_BYTES = 16 << 10;
    public static final Settings EMPTY = new Settings(SCHEMA_VERSION, null, null, null, null, null, null, null, null, null);

    /** Reads and checks the settings part of a rule. */
    public static Settings parse(RawJson raw) throws InvalidDocumentException {
        String text = raw == null ? "" : raw.text();
        if (Strings.utf8Length(text) > MAX_DOCUMENT_BYTES) {
            throw new InvalidDocumentException("settings must be at most " + MAX_DOCUMENT_BYTES + " bytes");
        }
        if (Strings.trimSpace(text).isEmpty()) {
            return EMPTY;
        }
        Settings settings;
        try {
            settings = DocumentDecoder.decode(text, Settings.class);
        } catch (InvalidDocumentException e) {
            throw new InvalidDocumentException("settings are not a valid document: " + e.getMessage());
        }
        if (settings.schemaVersion == 0) {
            settings = settings.withSchemaVersion();
        }
        SettingsValidator.validate(settings);
        return settings;
    }

    private Settings withSchemaVersion() {
        return new Settings(SCHEMA_VERSION, enabled, signals, sessions, replay, metrics, buffer, triggers, captures, limits);
    }

    /** Lays {@code top} over this document: set fields replace, triggers merge by id, captures append. */
    public Settings overlaidWith(Settings top) {
        return new Settings(SCHEMA_VERSION, firstSet(top.enabled, enabled), Signals.overlay(signals, top.signals),
                SessionSettings.overlay(sessions, top.sessions), ReplaySettings.overlay(replay, top.replay),
                MetricsSettings.overlay(metrics, top.metrics), BufferSettings.overlay(buffer, top.buffer),
                mergeTriggers(triggers, top.triggers), concat(captures, top.captures), limits);
    }

    private static List<Trigger> mergeTriggers(List<Trigger> base, List<Trigger> top) {
        List<Trigger> merged = new ArrayList<>(Objects.requireNonNullElse(base, List.of()));
        for (Trigger trigger : Objects.requireNonNullElse(top, List.<Trigger>of())) {
            int known = 0;
            while (known < merged.size() && !merged.get(known).id().equals(trigger.id())) {
                known++;
            }
            if (known < merged.size()) {
                merged.set(known, merged.get(known).overlaidWith(trigger));
            } else {
                merged.add(trigger);
            }
        }
        return merged;
    }

    private static <T> List<T> concat(List<T> first, List<T> second) {
        List<T> all = new ArrayList<>(Objects.requireNonNullElse(first, List.of()));
        all.addAll(Objects.requireNonNullElse(second, List.of()));
        return all;
    }

    Settings withCaptures(List<Capture> more) {
        return new Settings(schemaVersion, enabled, signals, sessions, replay, metrics, buffer, triggers,
                concat(captures, more), limits);
    }

    /**
     * Switches off what the plan would drop at ingest, so clients stop sending it. The same goes into {@link Limits},
     * because a capture brings back signals that rules switched off and must not bring these back.
     */
    public Settings limitedTo(boolean exceptions, boolean data, boolean replays) {
        if (exceptions && data && replays) {
            return this;
        }
        Map<String, Mode> off = new TreeMap<>();
        Signals limited = signals;
        if (!exceptions || !data) {
            limited = firstSet(signals, Signals.NONE).map((name, settings) -> {
                boolean isIssue = name.equals("errors") || name.equals("messages");
                if (isIssue ? exceptions : data) {
                    return settings;
                }
                off.put(name, Mode.OFF);
                return SignalSettings.switchedOff(settings);
            });
        }
        Limits plan = new Limits(off, replays ? null : Mode.OFF, data ? null : Mode.OFF);
        return new Settings(schemaVersion, enabled, limited, sessions, replays ? replay : ReplaySettings.switchedOff(replay),
                data ? metrics : MetricsSettings.switchedOff(metrics), buffer, triggers, captures, plan);
    }

    public RawJson toJson() {
        return new RawJson(Json.encodeString(this));
    }
}
