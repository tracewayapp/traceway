package com.tracewayapp.traceway.web.limits;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Lets only so many requests of a kind in at a time, so a burst of fat batches cannot hold decoded copies of all of them in
 * memory. One that gets no place in time answers 503 with {@code Retry-After}, which SDKs and OTLP collectors retry.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Admission {
    enum Queue {
        /** Batches of telemetry. */
        TELEMETRY,
        /** Metrics, of which those of browsers and apps are so small that they get a queue of their own. */
        METRICS,
        /** Polls for the configuration of an SDK. */
        REMOTE_CONFIG,
        /** Source maps and symbols. */
        SYMBOLS
    }

    /** What is read of the body before the request queues up, so a slow client waits outside. */
    enum Prefetch { NONE, OTLP, REPORT }

    Queue value();

    Prefetch prefetch() default Prefetch.NONE;
}
