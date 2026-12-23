package com.tracewayapp.traceway.ops.lifecycle;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.ingest.client.ClientMetrics;
import com.tracewayapp.traceway.monitoring.Monitoring;
import sun.misc.Signal;
import sun.misc.SignalHandler;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shuts the server down on SIGTERM and SIGINT and then lets the signal end the process, as it would have without a handler: to
 * systemd and to a shell, a process that ends with exit code 143 failed.
 */
public final class Termination {
    private Termination() {}

    public static void install(App app, List<Module> modules) {
        AtomicBoolean begun = new AtomicBoolean();
        SignalHandler handler = signal -> {
            // Another signal does not cut the shutdown short; it has its own time limit.
            if (begun.compareAndSet(false, true)) {
                try {
                    shutdown(app, modules);
                } finally {
                    end(signal);
                }
            }
        };
        Signal.handle(new Signal("TERM"), handler);
        Signal.handle(new Signal("INT"), handler);
    }

    private static void shutdown(App app, List<Module> modules) {
        app.markShuttingDown();
        List<Runnable> parts = modules.stream().map(module -> (Runnable) () -> module.stop(app)).toList();
        new Shutdown(app::shutdownTimeLeft, parts, () -> ClientMetrics.pipeline().flush(),
                () -> Monitoring.flush(app.shutdownTimeLeft()), Monitoring::shutdown).run();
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
