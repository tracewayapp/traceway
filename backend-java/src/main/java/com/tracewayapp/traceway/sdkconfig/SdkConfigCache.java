package com.tracewayapp.traceway.sdkconfig;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.PgListener;
import com.tracewayapp.traceway.db.PgNotify;
import com.tracewayapp.traceway.sdkconfig.document.RuleSet;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;

/**
 * The compiled rules and captures of every polled project, so a poll does not touch the database. A write invalidates the
 * project here and, on PostgreSQL, on every other replica.
 */
@Singleton
public final class SdkConfigCache {
    /** Bounds how stale a replica can be when a change notification is lost. */
    private static final Duration TTL = Duration.ofMinutes(2);

    private record Entry(RuleSet rules, Instant loadedAt) {}

    private record Load(UUID projectId, long generation) {}

    private final PgListener pgListener;
    private final Function<UUID, RuleSet> loader;
    private final Clock clock;
    private final Map<UUID, Entry> entries = new HashMap<>();
    private final Map<Load, CompletableFuture<RuleSet>> loading = new HashMap<>();
    /** Moves with every invalidation: a load that began before one must not be kept after it, nor joined by a later poll. */
    private long generation;

    @Inject
    SdkConfigCache(PgListener pgListener, Db db, SdkConfigRepository repository) {
        this(pgListener, projectId -> load(db, repository, projectId), Clock.systemUTC());
    }

    SdkConfigCache(PgListener pgListener, Function<UUID, RuleSet> loader, Clock clock) {
        this.pgListener = pgListener;
        this.loader = loader;
        this.clock = clock;
    }

    /** What the project's clients are evaluated against. Concurrent calls share one load. */
    public RuleSet get(UUID projectId) {
        CompletableFuture<RuleSet> result;
        Load load;
        boolean isLoader = false;
        synchronized (this) {
            Entry entry = entries.get(projectId);
            if (entry != null && clock.instant().isBefore(entry.loadedAt.plus(TTL))) {
                return entry.rules;
            }
            load = new Load(projectId, generation);
            result = loading.get(load);
            if (result == null) {
                isLoader = true;
                result = new CompletableFuture<>();
                loading.put(load, result);
            }
        }
        if (isLoader) {
            run(load, result);
        }
        try {
            return result.join();
        } catch (CompletionException e) {
            throw e.getCause() instanceof RuntimeException failure ? failure : e;
        }
    }

    private void run(Load load, CompletableFuture<RuleSet> result) {
        RuleSet rules = null;
        Throwable failure = null;
        try {
            rules = loader.apply(load.projectId);
        } catch (RuntimeException | Error e) {
            failure = e;
        }
        synchronized (this) {
            loading.remove(load);
            if (failure == null && generation == load.generation) {
                entries.put(load.projectId, new Entry(rules, clock.instant()));
            }
        }
        if (failure == null) {
            result.complete(rules);
        } else {
            result.completeExceptionally(failure);
        }
    }

    public synchronized void invalidate(UUID projectId) {
        entries.remove(projectId);
        generation++;
    }

    synchronized void invalidateAll() {
        entries.clear();
        generation++;
    }

    /** Follows the changes other replicas make. A reconnect may have missed some, so it drops everything. */
    Thread listen() {
        return pgListener.start(PgNotify.SDK_CONFIG_CHANNEL, payload -> {
            UUID projectId = Uuids.parse(payload);
            if (projectId == null) {
                Log.warn("invalid SDK config notification payload: %s", payload);
                invalidateAll();
            } else {
                invalidate(projectId);
            }
        }, this::invalidateAll);
    }

    private static RuleSet load(Db db, SdkConfigRepository repository, UUID projectId) {
        record Rows(List<SdkConfigRule> rules, List<SdkCapture> captures) {}
        Rows rows = db.transaction(tx -> new Rows(repository.listRules(tx, projectId),
                repository.listActiveCaptures(tx, projectId, Instant.now())));
        return SdkConfigCompiler.compile(rows.rules, rows.captures, Instant.now());
    }
}
