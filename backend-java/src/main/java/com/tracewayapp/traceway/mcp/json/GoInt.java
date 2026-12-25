package com.tracewayapp.traceway.mcp.json;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Locale;

/** An integer of another type than Go's {@code int}: its schema carries the bounds, and decoding enforces them. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.RECORD_COMPONENT)
public @interface GoInt {
    Width value();

    enum Width {
        INT(null, null),
        INT64(null, null),
        INT16((long) Short.MIN_VALUE, (long) Short.MAX_VALUE),
        INT32((long) Integer.MIN_VALUE, (long) Integer.MAX_VALUE),
        UINT8(0L, 255L),
        UINT32(0L, 4294967295L),
        UINT64(0L, null);

        /** Null when the schema has no bound: Go gives none to 64-bit limits. */
        public final Long minimum;
        public final Long maximum;

        Width(Long minimum, Long maximum) {
            this.minimum = minimum;
            this.maximum = maximum;
        }

        String goName() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
