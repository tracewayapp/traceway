package com.tracewayapp.traceway.services.ingest.otlp;

import io.opentelemetry.proto.logs.v1.LogRecord;

/** The log event names the browser and mobile SDKs give a meaning, and how a record names its event. */
final class Events {
    static final String NAME = "event.name";
    static final String EXCEPTION = "exception";
    static final String MESSAGE = "traceway.message";
    static final String SESSION_START = "session.start";
    static final String SESSION_END = "session.end";
    static final String SESSION_UPDATE = "traceway.session.update";

    private Events() {}

    /** Producers on the older events convention name the event only in the event.name attribute. */
    static String nameOf(LogRecord record) {
        String name = record.getEventName();
        return name.isEmpty() ? Attributes.string(record.getAttributesList(), NAME) : name;
    }

    static boolean isSessionEvent(String name) {
        return switch (name) {
            case SESSION_START, SESSION_END, SESSION_UPDATE -> true;
            default -> false;
        };
    }
}
