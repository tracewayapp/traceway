package com.tracewayapp.traceway.util;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import org.jspecify.annotations.Nullable;

/** Gzip that is in memory as a whole and is read or written in one go. */
public final class WholeGzip {
    private static final byte[] HEADER = {0x1f, (byte) 0x8b, Deflater.DEFLATED, 0, 0, 0, 0, 0, 0, (byte) 0xff};
    private static final int TRAILER = 8;
    /** Deflate cannot compress further, so a larger size at the end of the gzip is made up. */
    private static final int HIGHEST_RATIO = 1032;
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    /** Each has memory outside of the heap that is worth keeping. */
    private static final BlockingQueue<Inflater> INFLATERS = new ArrayBlockingQueue<>(64);
    private static final BlockingQueue<Deflater> DEFLATERS = new ArrayBlockingQueue<>(64);

    private WholeGzip() {}

    /**
     * The content of gzip as encoders write it, one member with a bare header. Null for any other, broken ones included, which
     * {@link GzipReader} reads and judges.
     *
     * @param max of the bytes to decompress to
     */
    public static byte @Nullable [] decompress(byte[] gzip, long max) {
        if (gzip.length <= HEADER.length + TRAILER || gzip[0] != HEADER[0] || gzip[1] != HEADER[1] || gzip[2] != HEADER[2]
                || gzip[3] != 0) {
            return null;
        }
        long size = Integer.toUnsignedLong((int) INT.get(gzip, gzip.length - 4));
        if (size == 0 || size > max || size > (long) gzip.length * HIGHEST_RATIO) {
            return null;
        }
        byte[] content = new byte[(int) size];
        LibDeflate fast = LibDeflate.forContent(size);
        return (fast == null ? inflate(gzip, content) : fast.decompress(gzip, content)) ? content : null;
    }

    static boolean inflate(byte[] gzip, byte[] content) {
        Inflater pooled = INFLATERS.poll();
        Inflater inflater = pooled == null ? new Inflater(true) : pooled;
        try {
            inflater.setInput(gzip, HEADER.length, gzip.length - HEADER.length - TRAILER);
            int done = 0;
            while (done < content.length) {
                int count = inflater.inflate(content, done, content.length - done);
                if (count == 0) {
                    return false;
                }
                done += count;
            }
            // The end is only noticed after the last byte, and there must not be another one.
            boolean isAll = (inflater.finished() || inflater.inflate(new byte[1]) == 0 && inflater.finished())
                    && inflater.getRemaining() == 0;
            return isAll && checksum(ByteBuffer.wrap(content)) == (int) INT.get(gzip, gzip.length - TRAILER);
        } catch (DataFormatException e) {
            return false;
        } finally {
            inflater.reset();
            if (!INFLATERS.offer(inflater)) {
                inflater.end();
            }
        }
    }

    private static int checksum(ByteBuffer content) {
        CRC32 checksum = new CRC32();
        checksum.update(content);
        return (int) checksum.getValue();
    }

    /** Compresses what is left of the content, as fast as possible rather than as far as possible. */
    public static ByteBuffer compress(ByteBuffer content) {
        LibDeflate fast = content.hasArray() ? LibDeflate.forContent(content.remaining()) : null;
        if (fast != null) {
            byte[] gzip = new byte[HEADER.length + TRAILER + 64 + content.remaining() / 2];
            int size = fast.compress(content.array(), content.arrayOffset() + content.position(), content.remaining(), gzip);
            if (size > 0) {
                content.position(content.limit());
                return ByteBuffer.wrap(gzip, 0, size);
            }
        }
        return deflate(content);
    }

    static ByteBuffer deflate(ByteBuffer content) {
        int length = content.remaining();
        int checksum = checksum(content.duplicate());
        byte[] gzip = Arrays.copyOf(HEADER, HEADER.length + TRAILER + 256 + length / 3);
        int size = HEADER.length;
        Deflater pooled = DEFLATERS.poll();
        Deflater deflater = pooled == null ? new Deflater(Deflater.BEST_SPEED, true) : pooled;
        try {
            deflater.setInput(content);
            deflater.finish();
            while (true) {
                size += deflater.deflate(gzip, size, gzip.length - TRAILER - size);
                if (deflater.finished()) {
                    break;
                }
                gzip = Arrays.copyOf(gzip, 2 * gzip.length);
            }
        } finally {
            deflater.reset();
            if (!DEFLATERS.offer(deflater)) {
                deflater.end();
            }
        }
        INT.set(gzip, size, checksum);
        INT.set(gzip, size + 4, length);
        return ByteBuffer.wrap(gzip, 0, size + TRAILER);
    }
}
