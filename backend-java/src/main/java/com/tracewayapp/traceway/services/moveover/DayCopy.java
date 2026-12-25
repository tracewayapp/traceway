package com.tracewayapp.traceway.services.moveover;

import com.tracewayapp.traceway.models.moveover.LegacyException;
import com.tracewayapp.traceway.models.moveover.LegacySpan;
import com.tracewayapp.traceway.models.moveover.Slice;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.repositories.telemetry.LegacyRepository;
import com.tracewayapp.traceway.repositories.telemetry.LegacyRepository.MovedRow;
import com.tracewayapp.traceway.repositories.telemetry.LegacyRepository.MovedSpan;
import com.tracewayapp.traceway.repositories.telemetry.LegacyRepository.Page;
import com.tracewayapp.traceway.repositories.telemetry.LegacyTable;
import com.tracewayapp.traceway.repositories.telemetry.SpanWrite;
import com.tracewayapp.traceway.services.moveover.LegacyMapper.Moved;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.Uuids;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Copies one day of one table, in slices narrow enough to hold in memory. A slice that comes back full is halved and read
 * again, so no read sorts a day. Only a single second that is still too full is paged, in a stable order.
 */
final class DayCopy {
    private static final Duration DAY = Duration.ofDays(1);
    private static final Duration SECOND = Duration.ofSeconds(1);
    static final Duration REPORT_INTERVAL = Duration.ofSeconds(10);
    /** An owner is recorded near its spans and exceptions, not at the same instant: an old OTel task at its end. */
    private static final Duration OWNER_WINDOW = DAY;

    private final LegacyRepository legacy;
    private final V2Repositories target;
    private final MoveOverProgress progress;
    private final Cancellation cancellation;
    private final Clock clock;
    private final int pageSize;
    private final LegacyTable table;
    private final LocalDate day;
    private final boolean resumed;
    private final Instant began;
    private Instant reported;
    private long total;

    DayCopy(MoveOver pass, Cancellation cancellation, LegacyTable table, LocalDate day, boolean resumed) {
        this.legacy = pass.legacy();
        this.target = pass.target();
        this.progress = pass.progress();
        this.cancellation = cancellation;
        this.clock = pass.clock();
        this.pageSize = pass.pageSize();
        this.table = table;
        this.day = day;
        this.resumed = resumed;
        this.began = clock.instant();
        this.reported = began;
    }

    /** Returns how many source rows the day had. */
    long run() {
        Instant cursor = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant end = cursor.plus(DAY);
        Duration width = Duration.ofHours(1);
        while (cursor.isBefore(end)) {
            cancellation.check();
            Instant to = cursor.plus(width).isAfter(end) ? end : cursor.plus(width);
            Slice slice = new Slice(cursor, to);
            long before = total;
            if (slice.width().compareTo(SECOND) <= 0) {
                copyPages(slice);
            } else if (copy(new Page(slice, pageSize, null)) >= pageSize) {
                // A full page may have left rows out, so nothing of it was written.
                width = max(slice.width().dividedBy(2), SECOND).truncatedTo(ChronoUnit.SECONDS);
                continue;
            }
            cursor = to;
            report();
            // A sparse stretch widens the slice again, or one busy second would leave the rest of the day read second by second.
            if ((total - before) * 2 <= pageSize) {
                width = min(width.multipliedBy(2), DAY);
            }
        }
        return total;
    }

    private void copyPages(Slice second) {
        int offset = 0;
        int rows;
        do {
            cancellation.check();
            rows = copy(new Page(second, pageSize, offset));
            offset += rows;
            report();
        } while (rows >= pageSize);
    }

    private void report() {
        Instant now = clock.instant();
        if (Duration.between(reported, now).compareTo(REPORT_INTERVAL) < 0) {
            return;
        }
        progress.save(new MoveOverProgress.Day(table.source(), day, MoveOverProgress.State.STARTED, total));
        MoveOver.log("%s %s: in progress, %d source rows processed in %s", day, table.source(), total, Strings.duration(Duration.between(began, now)));
        reported = now;
    }

    private int copy(Page page) {
        return switch (table) {
            case ENDPOINTS -> copy(page, legacy.findEndpoints(page), rows -> copyEntities(page.slice(), rows, LegacyMapper::endpoint,
                    this::movedRow, target.endpoints::insert));
            case TASKS -> copy(page, legacy.findTasks(page), rows -> copyEntities(page.slice(), rows, LegacyMapper::task,
                    this::movedRow, target.tasks::insert));
            case AI_TRACES -> copy(page, legacy.findAiTraces(page), rows -> copyEntities(page.slice(), rows, LegacyMapper::aiTrace,
                    this::movedRow, target.aiTraces::insert));
            case EXCEPTIONS -> copy(page, legacy.findExceptions(page), rows -> copyExceptions(page.slice(), rows));
            case SPANS -> copy(page, legacy.findSpans(page), rows -> copySpans(page.slice(), rows));
        };
    }

    /** Writes a page, unless it is a full one read in no order; returns how many rows it held. */
    private <T> int copy(Page page, List<T> rows, Consumer<List<T>> write) {
        boolean partial = rows.size() >= pageSize && page.offset() == null;
        if (!rows.isEmpty() && !partial) {
            write.accept(rows);
            total += rows.size();
        }
        return rows.size();
    }

    private <T> void copyEntities(Slice slice, List<T> rows, Function<T, Moved<T>> map, Function<T, MovedRow> identity,
            Consumer<List<T>> insert) {
        List<Moved<T>> moved = rows.stream().map(map).toList();
        Set<MovedRow> done = alreadyMoved(slice, moved.stream().map(row -> identity.apply(row.entity())).toList());
        List<Moved<T>> missing = moved.stream().filter(row -> !done.contains(identity.apply(row.entity()))).toList();
        insertSpans(slice, missing.stream().map(Moved::span).toList());
        if (!missing.isEmpty()) {
            insert.accept(missing.stream().map(Moved::entity).toList());
        }
    }

    private void copyExceptions(Slice slice, List<LegacyException> rows) {
        OwnerIndex owners = owners(slice, rows.stream().map(exception -> Uuids.parse(exception.row().traceId())));
        List<ExceptionStackTrace> moved = rows.stream().map(exception -> LegacyMapper.exception(exception, owners)).toList();
        Set<MovedRow> done = alreadyMoved(slice, moved.stream().map(this::movedRow).toList());
        List<ExceptionStackTrace> missing = moved.stream().filter(row -> !done.contains(movedRow(row))).toList();
        if (!missing.isEmpty()) {
            target.exceptions.insert(missing);
        }
    }

    private void copySpans(Slice slice, List<LegacySpan> rows) {
        OwnerIndex owners = owners(slice, rows.stream().map(LegacySpan::ownerId));
        insertSpans(slice, rows.stream().map(span -> LegacyMapper.span(span, owners)).toList());
    }

    private OwnerIndex owners(Slice slice, Stream<UUID> ids) {
        Set<UUID> distinct = ids.filter(Objects::nonNull).collect(Collectors.toSet());
        return distinct.isEmpty() ? new OwnerIndex() : OwnerIndex.of(legacy.findOwners(distinct, slice.widened(OWNER_WINDOW)));
    }

    /** The rows of a page that the run this one resumes had already written. */
    private Set<MovedRow> alreadyMoved(Slice slice, List<MovedRow> rows) {
        if (!resumed || rows.isEmpty()) {
            return Set.of();
        }
        // An OTel task is filed at its start in V2, which may lie long before the slice its end is in.
        Slice stored = rows.stream().map(MovedRow::recordedAt).reduce(slice, Slice::including, (_, last) -> last);
        return legacy.findMovedRows(table, rows.stream().map(MovedRow::id).toList(), stored.wholeSeconds());
    }

    private void insertSpans(Slice slice, List<SpanWrite> spans) {
        List<SpanWrite> missing = spans;
        if (resumed && !spans.isEmpty()) {
            Slice stored = spans.stream().map(SpanWrite::startTime).reduce(slice, Slice::including, (_, last) -> last);
            Set<MovedSpan> done = legacy.findMovedSpans(spans.stream().map(SpanWrite::traceId).collect(Collectors.toSet()),
                    stored.wholeSeconds());
            missing = spans.stream()
                    .filter(span -> !done.contains(new MovedSpan(span.projectId(), span.traceId(), span.spanId()))).toList();
        }
        if (!missing.isEmpty()) {
            target.spans.insertNative(missing);
        }
    }

    private MovedRow movedRow(Endpoint row) {
        return movedRow(row.projectId(), row.id(), row.traceId(), row.spanId(), row.recordedAt());
    }

    private MovedRow movedRow(Task row) {
        return movedRow(row.projectId(), row.id(), row.traceId(), row.spanId(), row.recordedAt());
    }

    private MovedRow movedRow(AiTrace row) {
        return movedRow(row.projectId(), row.id(), row.traceId(), row.spanId(), row.recordedAt());
    }

    private MovedRow movedRow(ExceptionStackTrace row) {
        return movedRow(row.projectId(), row.id(), row.traceId(), row.spanId(), row.recordedAt());
    }

    private MovedRow movedRow(UUID projectId, UUID id, String traceId, String spanId, Instant recordedAt) {
        return new MovedRow(projectId, id, traceId, spanId, legacy.stored(table, recordedAt));
    }

    private static Duration max(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }
}
