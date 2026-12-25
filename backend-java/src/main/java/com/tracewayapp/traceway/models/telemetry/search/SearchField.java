package com.tracewayapp.traceway.models.telemetry.search;

/** A built-in field that a search can be narrowed by. */
public interface SearchField {
    /** The name it has in requests. */
    String key();

    String column();

    /** Whether it can be searched for a part of its text. */
    boolean takesSubstring();
}
