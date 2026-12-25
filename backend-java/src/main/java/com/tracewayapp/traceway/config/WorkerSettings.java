package com.tracewayapp.traceway.config;

import java.time.Duration;

/**
 * How often the background workers look for work, and how much of it they do at once.
 *
 * @param sloTimeout       how long one objective may take
 * @param recordingUploads segments of session recordings that are stored at the same time, 0 to drop them all
 * @param recordingQueue   segments that may wait for that
 * @param repairRollups    whether metric rollups of older versions are merged
 */
public record WorkerSettings(Duration notificationPoll, Duration outboxPoll, Duration escalationPoll, Duration sloPoll,
        int sloThreads, Duration sloTimeout, int recordingUploads, int recordingQueue, boolean repairRollups) {
    static WorkerSettings of(Variables env) {
        return new WorkerSettings(
                env.poll("NOTIFICATION_POLL_SECONDS", 60),
                env.poll("OUTBOX_POLL_SECONDS", 15),
                env.poll("ONCALL_POLL_SECONDS", 30),
                env.poll("SLO_POLL_SECONDS", 60),
                Math.min(env.number("SLO_COMPUTE_WORKERS", 1, 4), 64),
                Duration.ofSeconds(Math.min(env.number("SLO_COMPUTE_TIMEOUT_SECONDS", 1, 30), 3600)),
                env.number("SESSION_RECORDING_UPLOAD_WORKERS", 0, 32),
                env.number("SESSION_RECORDING_UPLOAD_QUEUE_SIZE", 1, 2048),
                env.isOn("METRIC_ROLLUP_REPAIR"));
    }
}
