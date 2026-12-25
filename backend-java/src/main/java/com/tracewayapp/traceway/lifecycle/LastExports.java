package com.tracewayapp.traceway.lifecycle;

import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.services.clientmetrics.ClientMetrics;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Saves the collected client metrics and the server's own telemetry on shutdown: at once, and again when the background work
 * has ended, since uploads finish meanwhile. The server still listens then: one that monitors itself has to take its own last
 * export.
 */
@Component
class LastExports implements SmartLifecycle {
    private final ClientMetrics clientMetrics;
    private final ShutdownClock clock;
    private final CountDownLatch workEnded = new CountDownLatch(1);
    private volatile boolean running;

    LastExports(ClientMetrics clientMetrics, ShutdownClock clock) {
        this.clientMetrics = clientMetrics;
        this.clock = clock;
    }

    @EventListener(ContextClosedEvent.class)
    void begin() {
        if (!running) {
            return;
        }
        Thread.ofVirtual().name("first-export").start(clientMetrics.pipeline()::flush);
        Thread.ofVirtual().name("midway-export").start(this::exportWhenSlow);
    }

    /** Telemetry must not be lost when work is still busy at the end of the limit. */
    private void exportWhenSlow() {
        Duration half = clock.timeLeft().dividedBy(2);
        try {
            if (!workEnded.await(half.toNanos(), TimeUnit.NANOSECONDS)) {
                Monitoring.flush(clock.timeLeft());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        workEnded.countDown();
        clientMetrics.pipeline().flush();
        Duration left = clock.timeLeft();
        Monitoring.shutdown(left.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : left);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** After {@link BackgroundWork} ended and before the web server stops. */
    @Override
    public int getPhase() {
        return DEFAULT_PHASE - 1;
    }
}
