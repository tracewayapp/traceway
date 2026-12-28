package com.tracewayapp.traceway.web.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import jdk.management.VirtualThreadSchedulerMXBean;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class CarriersTest {
    private static final Duration LIMIT = Duration.ofSeconds(20);

    private final VirtualThreadSchedulerMXBean scheduler = ManagementFactory.getPlatformMXBean(VirtualThreadSchedulerMXBean.class);
    private final int fewest = Runtime.getRuntime().availableProcessors() + 1;
    private final AtomicBoolean done = new AtomicBoolean();
    private final CountDownLatch released = new CountDownLatch(1);
    private Carriers carriers;

    private interface Work {
        void run() throws InterruptedException;
    }

    private void start(Work work) throws Exception {
        carriers = new Carriers(new Handler.Abstract() {
            @Override
            public boolean handle(Request request, Response response, Callback callback) throws Exception {
                work.run();
                return true;
            }
        });
        carriers.start();
        for (int i = 0; i < fewest + 3; i++) {
            Thread.startVirtualThread(() -> {
                try {
                    carriers.handle(null, null, null);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
        }
    }

    @AfterEach
    void stop() throws Exception {
        done.set(true);
        released.countDown();
        carriers.stop();
    }

    @Test
    void othersGetTheirTurnWhileRequestsHoldOnToAllCarriers() throws Exception {
        start(() -> {
            while (!done.get()) {
                Thread.onSpinWait();
            }
        });
        Thread.sleep(200);
        assertTrue(Thread.startVirtualThread(() -> {}).join(LIMIT));
        assertTrue(scheduler.getParallelism() > fewest);

        done.set(true);
        long end = System.nanoTime() + LIMIT.toNanos();
        while (scheduler.getParallelism() > fewest && System.nanoTime() < end) {
            Thread.sleep(10);
        }
        assertEquals(fewest, scheduler.getParallelism());
    }

    @Test
    void requestsThatWaitNeedNoCarrier() throws Exception {
        start(released::await);
        Thread.sleep(200);
        assertEquals(fewest, scheduler.getParallelism());
    }
}
