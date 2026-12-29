package com.tracewayapp.traceway.util;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import org.jspecify.annotations.Nullable;

/**
 * The libdeflate of the system, which needs less than half the time of the JDK's zlib for gzip that is in memory as a whole. The
 * container images have it. Without it zlib does the work.
 */
final class LibDeflate {
    private static final String LIBRARY = "libdeflate.so.0";
    /** The arrays are read and written in place, and no garbage is collected meanwhile. */
    private static final Linker.Option IN_PLACE = Linker.Option.critical(true);
    /** Takes a few milliseconds, which is as long as others may have to wait for a collection. */
    private static final int MAX_BYTES = 4 << 20;
    private static final int SUCCESS = 0;
    private static final int KEPT = 64;

    private static final @Nullable LibDeflate INSTANCE = load();

    private final MethodHandle allocDecompressor;
    private final MethodHandle freeDecompressor;
    private final MethodHandle decompress;
    private final MethodHandle allocCompressor;
    private final MethodHandle freeCompressor;
    private final MethodHandle compress;
    private final BlockingQueue<MemorySegment> decompressors = new ArrayBlockingQueue<>(KEPT);
    private final BlockingQueue<MemorySegment> compressors = new ArrayBlockingQueue<>(KEPT);

    private LibDeflate(SymbolLookup library) {
        this.allocDecompressor = handle(library, "libdeflate_alloc_decompressor", FunctionDescriptor.of(ValueLayout.ADDRESS));
        this.freeDecompressor =
                handle(library, "libdeflate_free_decompressor", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        this.decompress = handle(library, "libdeflate_gzip_decompress_ex", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS, ValueLayout.ADDRESS), IN_PLACE);
        this.allocCompressor = handle(library, "libdeflate_alloc_compressor",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        this.freeCompressor = handle(library, "libdeflate_free_compressor", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        this.compress = handle(library, "libdeflate_gzip_compress", FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG),
                IN_PLACE);
    }

    private static MethodHandle handle(SymbolLookup library, String name, FunctionDescriptor type, Linker.Option... options) {
        return Linker.nativeLinker().downcallHandle(library.findOrThrow(name), type, options);
    }

    private static @Nullable LibDeflate load() {
        try {
            return new LibDeflate(SymbolLookup.libraryLookup(LIBRARY, Arena.global()));
        } catch (RuntimeException | UnsatisfiedLinkError e) {
            return null;
        }
    }

    /** Null on a system without the library, and for more than it should be asked to do at once. */
    static @Nullable LibDeflate forContent(long bytes) {
        return bytes > MAX_BYTES ? null : INSTANCE;
    }

    /** Whether the gzip is one member that decompresses to exactly as many bytes as there is space for them. */
    boolean decompress(byte[] gzip, byte[] content) {
        try {
            MemorySegment kept = decompressors.poll();
            MemorySegment decompressor = kept == null ? (MemorySegment) allocDecompressor.invokeExact() : kept;
            if (decompressor.equals(MemorySegment.NULL)) {
                return false;
            }
            long[] read = new long[1];
            int result = (int) decompress.invokeExact(decompressor, MemorySegment.ofArray(gzip), (long) gzip.length,
                    MemorySegment.ofArray(content), (long) content.length, MemorySegment.ofArray(read), MemorySegment.NULL);
            if (!decompressors.offer(decompressor)) {
                freeDecompressor.invokeExact(decompressor);
            }
            return result == SUCCESS && read[0] == gzip.length;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    /** Compresses as fast as it can. Returns the size of the gzip, 0 when it is larger than {@code target}. */
    int compress(byte[] content, int offset, int length, byte[] target) {
        try {
            MemorySegment kept = compressors.poll();
            MemorySegment compressor = kept == null ? (MemorySegment) allocCompressor.invokeExact(1) : kept;
            if (compressor.equals(MemorySegment.NULL)) {
                return 0;
            }
            long size = (long) compress.invokeExact(compressor, MemorySegment.ofArray(content).asSlice(offset, length),
                    (long) length, MemorySegment.ofArray(target), (long) target.length);
            if (!compressors.offer(compressor)) {
                freeCompressor.invokeExact(compressor);
            }
            return (int) size;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }
}
