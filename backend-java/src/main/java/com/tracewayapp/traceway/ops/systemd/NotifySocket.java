package com.tracewayapp.traceway.ops.systemd;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/** Sends states to systemd's notification socket. It takes datagrams, which Java's own Unix sockets do not offer. */
final class NotifySocket {
    // Linux values: systemd runs nowhere else.
    private static final short AF_UNIX = 1;
    private static final int DATAGRAM_CLOSE_ON_EXEC = 0x80002;
    private static final int DONT_WAIT_NO_SIGNAL = 0x4040;
    private static final int EAGAIN = 11;
    private static final int PATH_LENGTH = 108;

    /** A full socket must not hold up the startup. */
    private static final Duration PATIENCE = Duration.ofMillis(250);

    private static final StructLayout ERRNO_STATE = Linker.Option.captureStateLayout();
    private static final VarHandle ERRNO = ERRNO_STATE.varHandle(MemoryLayout.PathElement.groupElement("errno"));
    private static final MethodHandle SOCKET = function("socket", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT));
    private static final MethodHandle SEND = function("sendto",
            FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT, ADDRESS, JAVA_INT));
    private static final MethodHandle CLOSE = function("close", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
    private static final MethodHandle ERROR_TEXT = Linker.nativeLinker().downcallHandle(
            Linker.nativeLinker().defaultLookup().findOrThrow("strerror"), FunctionDescriptor.of(ADDRESS, JAVA_INT));

    private final byte[] path;

    /** @param path a file, or a name in the abstract namespace when it starts with @ */
    NotifySocket(String path) {
        this.path = path.getBytes(StandardCharsets.UTF_8);
        if (path.startsWith("@")) {
            this.path[0] = 0;
        }
    }

    private static MethodHandle function(String name, FunctionDescriptor type) {
        Linker linker = Linker.nativeLinker();
        return linker.downcallHandle(linker.defaultLookup().findOrThrow(name), type, Linker.Option.captureCallState("errno"));
    }

    void send(String state) throws IOException {
        if (path.length >= PATH_LENGTH) {
            throw new IOException("the socket path is too long");
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment errno = arena.allocate(ERRNO_STATE);
            int socket = (int) SOCKET.invokeExact(errno, (int) AF_UNIX, DATAGRAM_CLOSE_ON_EXEC, 0);
            if (socket < 0) {
                throw failure("socket", errno);
            }
            try {
                send(arena, errno, socket, state.getBytes(StandardCharsets.UTF_8));
            } finally {
                int _ = (int) CLOSE.invokeExact(errno, socket);
            }
        } catch (IOException | RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IOException(e);
        }
    }

    private void send(Arena arena, MemorySegment errno, int socket, byte[] state) throws Throwable {
        MemorySegment address = arena.allocate(Short.BYTES + PATH_LENGTH, Short.BYTES);
        address.set(JAVA_SHORT, 0, AF_UNIX);
        MemorySegment.copy(path, 0, address, JAVA_BYTE, Short.BYTES, path.length);
        // The length tells an abstract name from its padding; a file name ends with a zero byte.
        int length = Short.BYTES + path.length + (path[0] == 0 ? 0 : 1);
        MemorySegment message = arena.allocateFrom(JAVA_BYTE, state);
        long deadline = System.nanoTime() + PATIENCE.toNanos();
        while ((long) SEND.invokeExact(errno, socket, message, (long) state.length, DONT_WAIT_NO_SIGNAL, address, length) < 0) {
            if ((int) ERRNO.get(errno, 0L) != EAGAIN || System.nanoTime() >= deadline) {
                throw failure("send", errno);
            }
            Thread.sleep(10);
        }
    }

    private static IOException failure(String call, MemorySegment errno) throws Throwable {
        MemorySegment text = (MemorySegment) ERROR_TEXT.invokeExact((int) ERRNO.get(errno, 0L));
        return new IOException(call + ": " + text.reinterpret(256).getString(0));
    }
}
