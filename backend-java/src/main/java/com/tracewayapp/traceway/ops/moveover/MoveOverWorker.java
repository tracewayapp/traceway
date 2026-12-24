package com.tracewayapp.traceway.ops.moveover;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.ops.Periodic;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.concurrent.CancellationException;

/**
 * Repeats the move-over an hour after each pass, since a failed pass is continued and a finished one costs little. It is off
 * unless an operator turns it on, on one instance: copying history competes with live ingest.
 */
@Singleton
public final class MoveOverWorker {
    private static final Duration PAUSE = Duration.ofHours(1);
    private static final int MAX_WORKERS = 16;

    private final LegacyRepository legacyRepository;
    private final V2Repositories v2Repositories;
    private final Db db;

    @Inject
    MoveOverWorker(LegacyRepository legacyRepository, V2Repositories v2Repositories, Db db) {
        this.legacyRepository = legacyRepository;
        this.v2Repositories = v2Repositories;
        this.db = db;
    }

    /**
     * @param retentionDays how long the embedded store keeps rows, 0 for ever; older history is not worth copying
     * @return null when the move-over is off
     */
    public Periodic start(Config cfg, int retentionDays) {
        if (!GoStrings.parseBool(cfg.v2MoveOver.trim())) {
            return null;
        }
        String text = cfg.v2MoveOverOldest.trim();
        LocalDate oldest;
        try {
            oldest = text.isEmpty() ? null : LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            MoveOver.log("V2_MOVE_OVER_OLDEST \"%s\" is not a YYYY-MM-DD date, not starting", text);
            return null;
        }
        int workers = workers(cfg.v2MoveOverWorkers);
        return Periodic.startSpaced("move-over", PAUSE, worker -> {
            try {
                new MoveOver(legacyRepository, v2Repositories, new MoveOverProgress.Sql(db), Clock.systemUTC(),
                        MoveOver.PAGE_SIZE, workers, oldest(oldest, retentionDays, Clock.systemUTC())).run(worker::stopping);
            } catch (CancellationException e) {
                // The server is stopping.
            } catch (RuntimeException e) {
                Log.error("move-over: stopped, retrying in 1h0m0s", e);
            }
        });
    }

    static int workers(String value) {
        try {
            return Math.clamp(Integer.parseInt(value.trim()), 1, MAX_WORKERS);
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    /** Worked out anew for every pass: a failing move-over can outlive the retention window it started with. */
    static LocalDate oldest(LocalDate asked, int retentionDays, Clock clock) {
        if (retentionDays == 0) {
            return asked;
        }
        LocalDate kept = LocalDate.now(clock).minusDays(retentionDays);
        return asked == null || kept.isAfter(asked) ? kept : asked;
    }
}
