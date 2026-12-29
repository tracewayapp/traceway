package com.tracewayapp.traceway.monitoring;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import java.time.Instant;
import java.util.Optional;

/**
 * The spans of the statements of one database connection ({@code app/db/dbtrace}). A statement is only traced under a
 * request or a task.
 *
 * <p>Inside a transaction, consecutive runs of the same statement fold into one span: an insert per row would
 * otherwise be thousands of spans. The folded span lasts as long as its statements spent in the driver together, so the
 * work between them is not counted as database time.
 *
 * <p>A connection is used by one thread at a time, so nothing here is synchronized.
 */
public final class StatementSpans {
    private static final int MAX_QUERY_TEXT_BYTES = 2048;

    /** @param system {@code db.system.name}; @param namespace {@code db.namespace} */
    public record Target(String system, String namespace) {
        /** One statement outside any connection's transaction (ClickHouse has none). */
        public Execution start(String query) {
            return Monitoring.statementParent()
                    .<Execution>map(parent -> new Single(open(this, parent, query, Instant.now()), 1))
                    .orElse(UNTRACED);
        }
    }

    /** One run of a statement. Call {@link #executed}, or {@link #opened} and then {@link #closed} for a read. */
    public interface Execution {
        /** The statement finished without rows to read, or failed. */
        default void executed(Throwable error) {}

        /** The statement returned rows; its span lasts until they are {@link #closed}. */
        default void opened() {}

        default void closed(Throwable error) {}

        default boolean traced() {
            return true;
        }
    }

    public static final Execution UNTRACED = new Execution() {
        @Override
        public boolean traced() {
            return false;
        }
    };

    private final Target target;
    private boolean inTransaction;
    private Optional<Context> transactionParent = Optional.empty();
    private Batch batch;

    public StatementSpans(Target target) {
        this.target = target;
    }

    /** A transaction began; its statements belong to the span that is current now. */
    public void beginTransaction() {
        endTransaction();
        inTransaction = true;
        transactionParent = Monitoring.statementParent();
    }

    /** The transaction ended, or the connection was given back. */
    public void endTransaction() {
        endBatch();
        inTransaction = false;
        transactionParent = Optional.empty();
    }

    private Optional<Context> parent() {
        return inTransaction ? transactionParent : Monitoring.statementParent();
    }

    /** Whether a statement that starts now has a span. */
    public boolean isTraced() {
        return parent().isPresent();
    }

    /** @param rows how often the statement runs in this call: the rows of a JDBC batch */
    public Execution start(String query, int rows) {
        Optional<Context> parent = parent();
        if (parent.isEmpty()) {
            return UNTRACED;
        }
        if (!inTransaction) {
            return new Single(open(target, parent.get(), query, Instant.now()), rows);
        }
        if (batch == null || batch.reading || !batch.query.equals(query)) {
            endBatch();
            Instant now = Instant.now();
            batch = new Batch(open(target, parent.get(), query, now), query, now);
        }
        batch.size += rows;
        return batch.new Run();
    }

    private void endBatch() {
        Batch ending = batch;
        batch = null;
        if (ending == null) {
            return;
        }
        // Rows still being read end the span themselves.
        if (ending.reading) {
            ending.detached = true;
        } else {
            ending.end();
        }
    }

    private static Span open(Target target, Context parent, String query, Instant start) {
        StatementSummary summary = StatementSummary.of(query);
        var span = Monitoring.telemetry().tracer().spanBuilder(summary.spanName())
                .setParent(parent)
                .setSpanKind(SpanKind.CLIENT)
                .setStartTimestamp(start)
                .setAttribute("db.system.name", target.system)
                .setAttribute("db.namespace", target.namespace)
                .setAttribute("db.operation.name", summary.operation())
                .setAttribute("db.query.text", StatementSummary.truncate(query, MAX_QUERY_TEXT_BYTES));
        if (!summary.collection().isEmpty()) {
            span.setAttribute("db.collection.name", summary.collection());
        }
        return span.startSpan();
    }

    /**
     * A failed statement marks its span but is no exception event: those become issues, and the caller handles most
     * query errors (a unique violation answered with 422).
     */
    private static void recordFailure(Span span, Throwable error) {
        if (error != null) {
            span.setStatus(StatusCode.ERROR, StackTraces.message(error));
        }
    }

    private static void describeSize(Span span, int size) {
        if (size > 1) {
            span.setAttribute("db.operation.batch.size", size);
        }
    }

    private record Single(Span span, int size) implements Execution {
        @Override
        public void executed(Throwable error) {
            describeSize(span, size);
            recordFailure(span, error);
            span.end();
        }

        @Override
        public void closed(Throwable error) {
            executed(error);
        }
    }

    private static final class Batch {
        private final Span span;
        private final String query;
        private final Instant start;
        private int size;
        private long busyNanos;
        private boolean reading;
        private boolean detached;

        Batch(Span span, String query, Instant start) {
            this.span = span;
            this.query = query;
            this.start = start;
        }

        void end() {
            describeSize(span, size);
            span.end(start.plusNanos(busyNanos));
        }

        private final class Run implements Execution {
            private final long began = System.nanoTime();

            @Override
            public void executed(Throwable error) {
                busyNanos += System.nanoTime() - began;
                recordFailure(span, error);
            }

            @Override
            public void opened() {
                reading = true;
            }

            @Override
            public void closed(Throwable error) {
                reading = false;
                executed(error);
                if (detached) {
                    end();
                }
            }
        }
    }
}
