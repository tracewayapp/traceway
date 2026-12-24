package com.tracewayapp.traceway.json;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** An int or long read from JSON whose Go field is narrower than 64 bits: a number outside of it is a decode error. */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.RECORD_COMPONENT, ElementType.PARAMETER})
public @interface IntSize {
    Type value();

    enum Type {
        INT32(Integer.MIN_VALUE, Integer.MAX_VALUE),
        UINT8(0, 0xFF),
        UINT32(0, 0xFFFFFFFFL);

        private final long min;
        private final long max;

        Type(long min, long max) {
            this.min = min;
            this.max = max;
        }

        boolean holds(long value) {
            return value >= min && value <= max;
        }

        public String goName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }
}
