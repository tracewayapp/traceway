package com.tracewayapp.traceway.services.clientmetrics;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Remembers which payloads were received, so one a device sends again (its page died before the answer came) counts once.
 * A Bloom filter in two generations of a day each: memory is fixed, and every payload id of the last 24 to 48 hours is
 * found. It is consulted for resends only, so a first upload is never refused by a false positive.
 */
final class BatchFilter {
    private static final int HASHES = 4;
    private static final Duration GENERATION = Duration.ofHours(24);
    private static final int DEFAULT_MEGABYTES = 16;

    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private final int words;
    private AtomicLongArray current;
    private AtomicLongArray old;
    private Instant rotated;

    BatchFilter(int megabytes, Instant now) {
        words = Math.toIntExact((megabytes > 0 ? (long) megabytes : DEFAULT_MEGABYTES) << 20 >> 4);
        current = new AtomicLongArray(words);
        old = new AtomicLongArray(1);
        rotated = now;
    }

    /** Records the payload and reports whether it was already there. */
    boolean seen(UUID projectId, String id, Instant now) {
        rotate(now);
        long[] positions = positions(projectId, id);
        lock.readLock().lock();
        try {
            boolean known = has(current, positions) || (old.length() == words && has(old, positions));
            for (long position : positions) {
                long bit = 1L << position;
                current.getAndAccumulate((int) (position >>> 6), bit, (word, mask) -> word | mask);
            }
            return known;
        } finally {
            lock.readLock().unlock();
        }
    }

    private static boolean has(AtomicLongArray words, long[] positions) {
        for (long position : positions) {
            if ((words.get((int) (position >>> 6)) & (1L << position)) == 0) {
                return false;
            }
        }
        return true;
    }

    private long[] positions(UUID projectId, String id) {
        ByteBuffer hash = digest(projectId, id);
        long first = hash.getLong();
        long step = hash.getLong() | 1;
        long[] out = new long[HASHES];
        for (int i = 0; i < HASHES; i++) {
            out[i] = Long.remainderUnsigned(first + i * step, (long) words * Long.SIZE);
        }
        return out;
    }

    private static ByteBuffer digest(UUID projectId, String id) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(ByteBuffer.allocate(16).putLong(projectId.getMostSignificantBits())
                    .putLong(projectId.getLeastSignificantBits()).flip());
            return ByteBuffer.wrap(digest.digest(id.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void rotate(Instant now) {
        lock.readLock().lock();
        try {
            if (!isDue(now)) {
                return;
            }
        } finally {
            lock.readLock().unlock();
        }
        lock.writeLock().lock();
        try {
            if (isDue(now)) {
                old = current;
                current = new AtomicLongArray(words);
                rotated = now;
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    private boolean isDue(Instant now) {
        return Duration.between(rotated, now).compareTo(GENERATION) >= 0;
    }
}
