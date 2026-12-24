package com.tracewayapp.traceway.ops.lifecycle;

import com.tracewayapp.traceway.config.Log;
import sun.misc.Signal;
import sun.misc.SignalHandler;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shuts the server down on SIGTERM and SIGINT and then lets the signal end the process, as it would have without a handler: to
 * systemd and to a shell, a process that ends with exit code 143 failed.
 */
public final class Termination {
    private Termination() {}

    /** @param shutdown saves what the server holds, within a time limit of its own */
    public static void install(Runnable shutdown) {
        AtomicBoolean begun = new AtomicBoolean();
        SignalHandler handler = signal -> {
            // Another signal does not cut the shutdown short; it has its own time limit.
            if (begun.compareAndSet(false, true)) {
                try {
                    shutdown.run();
                } finally {
                    end(signal);
                }
            }
        };
        Signal.handle(new Signal("TERM"), handler);
        Signal.handle(new Signal("INT"), handler);
    }

    private static void end(Signal signal) {
        // The signal skips the JVM's own clean up.
        ExtractedLibraries.delete();
        try {
            Signal.handle(signal, SignalHandler.SIG_DFL);
            raise(signal.getNumber());
            Thread.sleep(1000);
        } catch (Throwable e) {
            Log.localError("could not end with " + signal, e);
        } finally {
            Runtime.getRuntime().halt(128 + signal.getNumber());
        }
    }

    /** {@link Signal#raise} refuses a signal that has its default handler back. */
    private static void raise(int signal) throws Throwable {
        Linker linker = Linker.nativeLinker();
        MethodHandle raise = linker.downcallHandle(linker.defaultLookup().findOrThrow("raise"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        int _ = (int) raise.invokeExact(signal);
    }
}
