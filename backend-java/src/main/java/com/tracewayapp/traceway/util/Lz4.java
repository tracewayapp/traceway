package com.tracewayapp.traceway.util;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import org.jspecify.annotations.Nullable;

/**
 * Writes and reads the frames of LZ4 with the library of the system, for a server nearby: less is saved than with zstd, in a
 * third of the time. The container images have the library.
 */
public final class Lz4 {
    private static final String LIBRARY = "liblz4.so.1";
    /** Read and written in place. No garbage is collected meanwhile, which is one more reason to compress it in blocks. */
    private static final Linker.Option IN_PLACE = Linker.Option.critical(true);
    /** The magic number, then: version 1, blocks that need no other one, blocks of up to a megabyte, and the checksum of this. */
    private static final byte[] HEADER = {0x04, 0x22, 0x4d, 0x18, 0x60, 0x60, 0x51};
    private static final int MAX_BLOCK = 1 << 20;
    /** An empty block. */
    private static final int END = 4;
    private static final int NOT_COMPRESSED = 1 << 31;
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);

    /** Of the interface for frames. */
    private static final int VERSION = 100;
    private static final int INCOMING = 16 << 10;
    /** Decompression contexts that are kept, each with the last 64 KB and the block it is at. */
    private static final BlockingQueue<MemorySegment> CONTEXTS = new ArrayBlockingQueue<>(64);

    private static final @Nullable MethodHandle COMPRESS = function("LZ4_compress_default",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT), IN_PLACE);
    private static final @Nullable MethodHandle CREATE_CONTEXT = function("LZ4F_createDecompressionContext",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
    private static final @Nullable MethodHandle FREE_CONTEXT = function("LZ4F_freeDecompressionContext",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
    private static final @Nullable MethodHandle RESET_CONTEXT = function("LZ4F_resetDecompressionContext",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
    private static final @Nullable MethodHandle DECOMPRESS = function("LZ4F_decompress",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), IN_PLACE);

    private Lz4() {}

    private static @Nullable MethodHandle function(String name, FunctionDescriptor type, Linker.Option... options) {
        try {
            return Linker.nativeLinker().downcallHandle(
                    SymbolLookup.libraryLookup(LIBRARY, Arena.global()).findOrThrow(name), type, options);
        } catch (RuntimeException | UnsatisfiedLinkError e) {
            return null;
        }
    }

    /** Whether the system has the library. */
    public static boolean isAvailable() {
        return COMPRESS != null && DECOMPRESS != null;
    }

    /** One frame with the content of all parts, which are of arrays, one after the other. */
    public static ByteBuffer frame(List<ByteBuffer> parts) {
        long largest = HEADER.length + END;
        for (ByteBuffer part : parts) {
            largest += part.remaining() + 4L * (part.remaining() / MAX_BLOCK + 1);
        }
        byte[] frame = new byte[Math.toIntExact(largest)];
        System.arraycopy(HEADER, 0, frame, 0, HEADER.length);
        int size = HEADER.length;
        for (ByteBuffer part : parts) {
            for (int from = part.position(); from < part.limit(); from += MAX_BLOCK) {
                size = block(part.array(), part.arrayOffset() + from, Math.min(part.limit() - from, MAX_BLOCK), frame, size);
            }
        }
        return ByteBuffer.wrap(frame, 0, size + END);
    }

    /** Writes the block into the frame, as it is when compressed it would not be smaller. Returns the size of the frame. */
    private static int block(byte[] content, int from, int length, byte[] frame, int size) {
        int start = size + 4;
        int compressed;
        try {
            compressed = (int) COMPRESS.invokeExact(MemorySegment.ofArray(content).asSlice(from, length),
                    MemorySegment.ofArray(frame).asSlice(start, length - 1), length, length - 1);
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
        if (compressed > 0) {
            INT.set(frame, size, compressed);
            return start + compressed;
        }
        INT.set(frame, size, length | NOT_COMPRESSED);
        System.arraycopy(content, from, frame, start, length);
        return start + length;
    }

    /** The content of a frame, read while it arrives. */
    public static InputStream reader(InputStream frame) {
        return new Reader(frame);
    }

    private static MemorySegment newContext() throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment context = arena.allocate(ValueLayout.ADDRESS);
            long result = (long) CREATE_CONTEXT.invokeExact(context, VERSION);
            if (isError(result)) {
                throw new IOException("no memory to read LZ4");
            }
            return context.get(ValueLayout.ADDRESS, 0);
        } catch (IOException e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    /** Errors are small negative numbers of a type without a sign. */
    private static boolean isError(long result) {
        return result < 0;
    }

    private static final class Reader extends InputStream {
        private final InputStream frame;
        /** Null once it is closed. */
        private @Nullable MemorySegment context;
        private final byte[] incoming = new byte[INCOMING];
        private int at;
        private int end;
        /** Whether the frame is over, as far as it was read. */
        private boolean isOver = true;
        private boolean maybeMore;
        private final long[] written = new long[1];
        private final long[] read = new long[1];

        Reader(InputStream frame) {
            this.frame = frame;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] into, int from, int size) throws IOException {
            if (size == 0) {
                return 0;
            }
            while (true) {
                // Content that did not fit is still in the context when all that arrived was given to it.
                if (at == end && !maybeMore) {
                    at = 0;
                    end = Math.max(frame.read(incoming), 0);
                    if (end == 0) {
                        if (isOver) {
                            return -1;
                        }
                        throw new EOFException("an LZ4 frame without its end");
                    }
                }
                int count = decompress(into, from, size);
                maybeMore = count == size;
                if (count > 0) {
                    return count;
                }
            }
        }

        private int decompress(byte[] into, int from, int size) throws IOException {
            if (context == null) {
                MemorySegment kept = CONTEXTS.poll();
                context = kept == null ? newContext() : kept;
            }
            written[0] = size;
            read[0] = end - at;
            long result;
            try {
                result = (long) DECOMPRESS.invokeExact(context, MemorySegment.ofArray(into).asSlice(from, size),
                        MemorySegment.ofArray(written), MemorySegment.ofArray(incoming).asSlice(at, end - at),
                        MemorySegment.ofArray(read), MemorySegment.NULL);
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
            if (isError(result)) {
                throw new IOException("broken LZ4");
            }
            // After its end the next frame is expected, also by a call without input.
            isOver = result == 0 || isOver && read[0] == 0;
            at += (int) read[0];
            return (int) written[0];
        }

        @Override
        public void close() throws IOException {
            MemorySegment used = context;
            context = null;
            if (used != null) {
                giveBack(used);
            }
            frame.close();
        }

        private static void giveBack(MemorySegment context) {
            try {
                RESET_CONTEXT.invokeExact(context);
                if (!CONTEXTS.offer(context)) {
                    long _ = (long) FREE_CONTEXT.invokeExact(context);
                }
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
