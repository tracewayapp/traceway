package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.SliBucket;
import com.tracewayapp.traceway.models.telemetry.search.SpanSearch;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.time.Duration;
import java.util.List;

/**
 * Good and total events per slice, for the SLOs whose events are rows. The start of a slice counts from the epoch; one that
 * starts before the range is reported at the start of the range, one that starts at its end is left out.
 */
public interface SliReads {
    /** How long after a task its exceptions may still arrive. */
    Duration TASK_EXCEPTION_SLACK = Duration.ofHours(6);
    /** How long after the start of a session its exceptions still count against it. */
    Duration SESSION_EXCEPTION_SLACK = Duration.ofHours(2);

    /**
     * Requests: good without a server error, or no slower than {@code maxDuration} (streams have no latency).
     *
     * @param endpoint    empty for all of them
     * @param maxDuration in nanoseconds, null to measure availability
     */
    List<SliBucket> endpoints(Window window, String endpoint, Long maxDuration, int bucketMinutes);

    /** Spans: good without an error status, or no slower than {@code maxDuration}. */
    List<SliBucket> spans(SpanSearch search, Long maxDuration, int bucketMinutes);

    /** Runs: good without an exception. {@code task} is empty for all of them. */
    List<SliBucket> tasks(Window window, String task, int bucketMinutes);

    /**
     * Sessions: good without an exception.
     *
     * @param appVersion      empty for all of them
     * @param includeMessages whether a captured message counts as one
     */
    List<SliBucket> sessions(Window window, String appVersion, boolean includeMessages, int bucketMinutes);
}
