package com.tracewayapp.traceway.models.notifications;

/**
 * What a metric rule measured on one series.
 *
 * @param key          the values of the rule's grouping tags, joined by {@link #KEY_SEPARATOR}
 * @param insufficient the distribution reported, but too little to be judged
 * @param name         the series as notifications show it, which is also its dedup token
 */
public record SeriesValue(String key, double value, boolean insufficient, String name) {
    public static final String KEY_SEPARATOR = "\u001f";
    /** Series are read in key order; a metric with more has the rest left unevaluated. */
    public static final int MAX_SCANNED = 5000;

    public SeriesValue(String key, double value) {
        this(key, value, false, "");
    }
}
