package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.List;

/** Tells a reader whether the spans beside it are the whole graph ({@code models.SpanGraphStatus}). */
public record GraphStatus(String state, @OmitEmpty List<String> reasons, @OmitEmpty int omittedAttributes) {
    public static final String COMPLETE = "complete";
    public static final String PARTIAL = "partial";
    public static final String UNAVAILABLE = "unavailable";

    public static final String ROW_LIMIT = "row_limit";
    public static final String ATTRIBUTE_SIZE = "attribute_size";
    public static final String ATTRIBUTE_BUDGET = "attribute_budget";
    public static final String ATTRIBUTES_UNAVAILABLE = "attributes_unavailable";
    public static final String READ_LIMIT = "read_limit";
    /** Beside {@link #ROW_LIMIT} on a whole trace: the spans kept are errors, entry points and the slowest, not the earliest. */
    public static final String MOST_IMPORTANT = "most_important";
}
