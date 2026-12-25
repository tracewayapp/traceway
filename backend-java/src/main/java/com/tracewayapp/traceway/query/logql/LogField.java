package com.tracewayapp.traceway.query.logql;

/**
 * A label SQL can filter and group on.
 *
 * @param key of an attribute: the first of the resource, log and scope attributes with a value that is not empty. It is
 *     alphanumeric; null for the other kinds
 */
public record LogField(Kind kind, String key) {
    public enum Kind {
        /** The service_name label. */
        SERVICE,
        /** The detected_level label, whose values are the names of {@link LogLevel}. */
        LEVEL,
        ATTRIBUTE
    }

    public static final LogField SERVICE = new LogField(Kind.SERVICE, null);
    public static final LogField LEVEL = new LogField(Kind.LEVEL, null);

    /**
     * The one field a label is read from, null when it can have more. A label without an underscore can only be the
     * attribute of that very name, since escaping turns every other character into one.
     */
    public static LogField of(String label) {
        if (label.equals(LineLabels.SERVICE_NAME)) {
            return SERVICE;
        }
        if (label.equals(LineLabels.DETECTED_LEVEL)) {
            return LEVEL;
        }
        boolean isPlain = !label.isEmpty() && (label.charAt(0) < '0' || label.charAt(0) > '9')
            && label.chars().allMatch(c -> LogLexer.isAlphanumeric((char) c));
        return isPlain ? new LogField(Kind.ATTRIBUTE, label) : null;
    }

    /** The label value a value of the column stands for. */
    String label(String stored) {
        return switch (kind) {
            case SERVICE -> stored.isEmpty() ? LineLabels.UNKNOWN_SERVICE : stored;
            case LEVEL -> LogLevel.LABELS.get(Integer.parseInt(stored));
            case ATTRIBUTE -> stored;
        };
    }
}
