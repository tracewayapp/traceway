package com.tracewayapp.traceway.web.limits;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** The largest body an endpoint takes, in bytes. Without it that is {@link #DEFAULT}; a longer one answers 413. */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface MaxBody {
    long DEFAULT = 8 << 20;
    /** Enough for a form anybody can send without signing in. */
    long FORM = 64 << 10;
    /** The endpoint limits the body itself. */
    long OWN = Long.MAX_VALUE;

    long value();
}
