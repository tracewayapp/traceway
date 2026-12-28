package com.tracewayapp.traceway.web.server;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import jdk.management.VirtualThreadSchedulerMXBean;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;

/**
 * Gives the virtual threads that handle requests as many platform threads as they need, and no more.
 *
 * <p>A request that computes or is in native code, as SQLite and DuckDB are, does not let go of the platform thread that carries
 * it. With one of those per CPU, as the JVM has, a few such requests would keep all others waiting. With many, the CPUs are busy
 * switching between them: on one CPU, seventeen answer a third as many small requests as two. So there are few, and one more for
 * each request that holds on to its own, much as Go's runtime does for a goroutine in a system call.
 */
final class Carriers extends Handler.Wrapper {
    private static final int MOST_EXTRA = 16;
    private static final Duration PAUSE = Duration.ofMillis(10);
    /** Longer than small requests take when the server is busy. */
    private static final Duration LONG = Duration.ofMillis(20);

    private final VirtualThreadSchedulerMXBean scheduler = ManagementFactory.getPlatformMXBean(VirtualThreadSchedulerMXBean.class);
    private final int fewest = Runtime.getRuntime().availableProcessors() + 1;
    private final Map<Thread, Long> begun = new ConcurrentHashMap<>();
    private int before;
    private Thread watcher;

    Carriers(Handler handler) {
        super(handler);
    }

    /** The handler alone when the JVM was given a number of carriers. */
    static Handler around(Handler handler) {
        boolean fixed = Stream.of("parallelism", "maxPoolSize")
                .anyMatch(name -> System.getProperty("jdk.virtualThreadScheduler." + name) != null);
        return fixed ? handler : new Carriers(handler);
    }

    @Override
    protected void doStart() throws Exception {
        before = scheduler.getParallelism();
        scheduler.setParallelism(fewest);
        watcher = Thread.ofPlatform().daemon().name("carriers").start(this::watch);
        super.doStart();
    }

    @Override
    protected void doStop() throws Exception {
        super.doStop();
        watcher.interrupt();
        watcher.join();
        scheduler.setParallelism(before);
    }

    @Override
    public boolean handle(Request request, Response response, Callback callback) throws Exception {
        Thread thread = Thread.currentThread();
        begun.put(thread, System.nanoTime());
        try {
            return super.handle(request, response, callback);
        } finally {
            begun.remove(thread);
        }
    }

    private void watch() {
        int extra = 0;
        try {
            while (true) {
                Thread.sleep(PAUSE);
                int needed = Math.min(MOST_EXTRA, Math.max(holding(), extra - 1));
                if (scheduler.getParallelism() != fewest + needed) {
                    scheduler.setParallelism(fewest + needed);
                }
                if (needed > extra) {
                    // The scheduler starts a carrier when it is given a thread.
                    Thread.startVirtualThread(() -> {});
                }
                extra = needed;
            }
        } catch (InterruptedException e) {
            // stopped
        }
    }

    private int holding() {
        long now = System.nanoTime();
        return (int) begun.entrySet().stream()
                .filter(request -> now - request.getValue() > LONG.toNanos() && request.getKey().getState() == Thread.State.RUNNABLE)
                .count();
    }
}
