package com.tracewayapp.traceway.http;

import com.tracewayapp.traceway.json.JsonSyntax;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Request;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The request body with Go's progress guard ({@code middleware.GuardBodyRead}) and {@code http.MaxBytesReader}.
 *
 * <p>The guard's clock starts at the first read. A read fails with {@link BodyErrors.BodyTooSlowException} when no
 * byte arrived for the idle window, the total window ran out, or, after a 20-second grace period, the average rate
 * is under 1 KB/s. Once the body was buffered ({@link #buffer}) it is served from memory.
 */
public final class RequestBody {
    static final long MIN_THROUGHPUT_BYTES_PER_SEC = 1 << 10;
    static final Duration THROUGHPUT_GRACE = Duration.ofSeconds(20);
    public static final Duration DEFAULT_IDLE = Duration.ofSeconds(30);
    public static final Duration DEFAULT_TOTAL = Duration.ofMinutes(10);

    private final Request request;
    private final long declared;
    private Duration idle = DEFAULT_IDLE;
    private Duration total = DEFAULT_TOTAL;
    private boolean started;
    private long startNanos;
    private long deadlineNanos;
    private long lastProgressNanos;
    private long readSinceStart;
    private boolean eof;
    private boolean failed;
    private BodyErrors.BodyCutOffException cutOff;
    private long limit = Long.MAX_VALUE;
    private long consumed;
    private byte[] buffered;
    private byte[] beforeFailure;
    private boolean decided;
    private int bufferedPos;
    private ByteBuffer pending;
    private Content.Chunk pendingChunk;
    private boolean tooLarge;
    private long readNanos;

    RequestBody(Request request) {
        this.request = request;
        this.declared = request.getLength();
    }

    /** True when the request has no body at all (Go's {@code http.NoBody}). */
    public boolean empty() {
        return declared == 0 || (buffered != null && buffered.length == 0);
    }

    /** Whether everything the client sends for this request has been read. */
    public boolean ended() {
        return declared == 0 || buffered != null || eof;
    }

    public long declaredLength() {
        return declared;
    }

    /** Re-arms the guard with a route's own budget ({@code GuardBodyRead} called again). */
    public void guard(Duration idle, Duration total) {
        this.idle = idle;
        this.total = total;
        if (started && !eof) {
            restart();
        }
    }

    /** Restarts the guard clocks, so time spent parked before the handler reads is not held against the client. */
    public void restart() {
        if (eof || buffered != null) {
            return;
        }
        long now = System.nanoTime();
        startNanos = now;
        lastProgressNanos = now;
        deadlineNanos = now + total.toNanos();
        readSinceStart = 0;
        started = true;
    }

    /** {@code http.MaxBytesReader}: reading past {@code max} bytes fails with {@link BodyErrors.MaxBytesException}. */
    public void limit(long max) {
        if (max < limit) {
            limit = max;
        }
    }

    public boolean cutOff() {
        return cutOff != null;
    }

    public boolean tooLarge() {
        return tooLarge;
    }

    /** Bytes taken off the wire, discarded ones included. */
    public long wireBytes() {
        return consumed;
    }

    /** Time spent reading them, which is mostly waiting for the client to send. */
    public long readNanos() {
        return readNanos;
    }

    public boolean buffered() {
        return buffered != null;
    }

    /** Reads the whole body (subject to the current limit) and keeps it in memory for later reads. */
    public byte[] buffer() throws IOException {
        if (buffered != null) {
            if (buffered.length > limit) {
                tooLarge = true;
                beforeFailure = Arrays.copyOf(buffered, (int) limit);
                throw new BodyErrors.MaxBytesException(limit);
            }
            return buffered;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(declared > 0 && declared < (8 << 20) ? (int) declared : 1024);
        byte[] chunk = new byte[16 * 1024];
        int n;
        try {
            while ((n = read(chunk, 0, chunk.length)) >= 0) {
                out.write(chunk, 0, n);
            }
        } catch (IOException e) {
            if (beforeFailure == null) {
                beforeFailure = out.toByteArray();
            }
            throw e;
        }
        buffered = out.toByteArray();
        bufferedPos = buffered.length;
        return buffered;
    }

    /**
     * As {@link #buffer}, for a body that is one JSON value. Go decodes while it reads, so it stops at the end of the value
     * or at the first mistake and never learns that the rest is too large or cannot be read.
     */
    public byte[] bufferJson() throws IOException {
        try {
            return buffer();
        } catch (IOException e) {
            if (JsonSyntax.isDecided(beforeFailure)) {
                decided = true;
                return beforeFailure;
            }
            throw e;
        }
    }

    /** Replaces the body, like {@code c.Request.Body = io.NopCloser(bytes.NewReader(data))}. */
    public void replace(byte[] data) {
        buffered = data;
        bufferedPos = 0;
    }

    /** A stream over what is left of the body. */
    public InputStream stream() {
        if (buffered != null) {
            bufferedPos = 0;
        }
        return new InputStream() {
            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                int n = RequestBody.this.read(one, 0, 1);
                return n < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                return RequestBody.this.read(b, off, len);
            }
        };
    }

    int read(byte[] b, int off, int len) throws IOException {
        if (buffered != null) {
            if (bufferedPos >= buffered.length) {
                return -1;
            }
            int n = Math.min(len, buffered.length - bufferedPos);
            if (consumedCheck(bufferedPos + n)) {
                throw new BodyErrors.MaxBytesException(limit);
            }
            System.arraycopy(buffered, bufferedPos, b, off, n);
            bufferedPos += n;
            return n;
        }
        long start = System.nanoTime();
        try {
            return readWire(b, off, len);
        } finally {
            readNanos += System.nanoTime() - start;
        }
    }

    private int readWire(byte[] b, int off, int len) throws IOException {
        if (failed) {
            throw new BodyErrors.BodyTooSlowException("request body timed out");
        }
        if (cutOff != null) {
            throw cutOff;
        }
        if (eof) {
            return -1;
        }
        if (!started) {
            restart();
        }
        while (pending == null || !pending.hasRemaining()) {
            releasePending();
            Content.Chunk chunk = request.read();
            if (chunk == null) {
                await();
                continue;
            }
            if (Content.Chunk.isFailure(chunk)) {
                Throwable failure = chunk.getFailure();
                chunk.release();
                cutOff = new BodyErrors.BodyCutOffException(GoConnection.of(request).bodyError(), failure);
                throw cutOff;
            }
            pending = chunk.getByteBuffer();
            pendingChunk = chunk;
            if (!pending.hasRemaining() && chunk.isLast()) {
                releasePending();
                eof = true;
                return -1;
            }
            if (chunk.isLast() && !pending.hasRemaining()) {
                eof = true;
                return -1;
            }
            if (!pending.hasRemaining()) {
                continue;
            }
        }
        int n = Math.min(len, pending.remaining());
        if (consumed + n > limit) {
            tooLarge = true;
            int allowed = (int) Math.max(0, limit - consumed);
            n = allowed;
            if (n == 0) {
                throw new BodyErrors.MaxBytesException(limit);
            }
        }
        pending.get(b, off, n);
        consumed += n;
        readSinceStart += n;
        long now = System.nanoTime();
        lastProgressNanos = now;
        boolean last = pendingChunk != null && pendingChunk.isLast() && !pending.hasRemaining();
        if (last) {
            releasePending();
            eof = true;
        } else if (declared >= 0 && consumed >= declared) {
            eof = true;
        }
        if (!eof) {
            long elapsed = now - startNanos;
            if (elapsed > THROUGHPUT_GRACE.toNanos()
                    && (double) readSinceStart / (elapsed / 1e9) < MIN_THROUGHPUT_BYTES_PER_SEC) {
                failed = true;
                throw new BodyErrors.BodyTooSlowException("request body delivered too slowly");
            }
        }
        return n;
    }

    private boolean consumedCheck(long upTo) {
        if (upTo > limit) {
            tooLarge = true;
            return true;
        }
        return false;
    }

    private void releasePending() {
        if (pendingChunk != null) {
            pendingChunk.release();
            pendingChunk = null;
        }
        pending = null;
    }

    private void await() throws IOException {
        long now = System.nanoTime();
        long until = Math.min(lastProgressNanos + idle.toNanos(), deadlineNanos);
        long wait = until - now;
        if (wait <= 0) {
            failed = true;
            throw new BodyErrors.BodyTooSlowException("request body timed out");
        }
        CompletableFuture<Void> ready = new CompletableFuture<>();
        request.demand(() -> ready.complete(null));
        try {
            ready.get(wait, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            failed = true;
            throw new BodyErrors.BodyTooSlowException("request body timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while reading the request body", e);
        } catch (ExecutionException e) {
            throw new IOException(e.getCause());
        }
    }

    /**
     * After the handler: reads and discards up to {@code max} unread bytes so the connection can be reused, as Go's
     * server does before it writes a response. Returns false when more is left or the body cannot be read.
     */
    public boolean drain(long max) {
        if (buffered != null || eof) {
            releasePending();
            return true;
        }
        if (cutOff != null) {
            // A handler that has read a body of a declared length to its early end leaves nothing to read after it.
            return declared >= 0 && !decided;
        }
        if (failed) {
            return false;
        }
        if (declared >= 0 && declared - consumed > max) {
            return false;
        }
        long saved = limit;
        limit = Long.MAX_VALUE;
        try {
            byte[] sink = new byte[16 * 1024];
            long discarded = 0;
            int n;
            while ((n = read(sink, 0, sink.length)) >= 0) {
                discarded += n;
                if (discarded > max) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            limit = saved;
            releasePending();
        }
    }
}
