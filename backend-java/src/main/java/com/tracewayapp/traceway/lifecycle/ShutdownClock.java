package com.tracewayapp.traceway.lifecycle;

import com.tracewayapp.traceway.config.Env;
import java.time.Duration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** Whether the server is shutting down, and how long that may take. */
@Component
public class ShutdownClock {
    private volatile Duration limit = limit();
    private volatile Long deadline;

    /** {@code SHUTDOWN_TIMEOUT_SECONDS}. */
    public static Duration limit() {
        try {
            int seconds = Integer.parseInt(Env.get("SHUTDOWN_TIMEOUT_SECONDS"));
            if (seconds >= 1 && seconds <= 3600) {
                return Duration.ofSeconds(seconds);
            }
        } catch (NumberFormatException e) {
            // The default applies.
        }
        return Duration.ofSeconds(25);
    }

    /** Another limit than the configured one, for an application that ends the server itself. */
    public void limitTo(Duration limit) {
        this.limit = limit;
    }

    @EventListener(ContextClosedEvent.class)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    void begin() {
        deadline = System.nanoTime() + limit.toNanos();
    }

    /** True from the start of the shutdown: a request that waits has to be answered now. */
    public boolean shuttingDown() {
        return deadline != null;
    }

    public Duration timeLeft() {
        Long end = deadline;
        return end == null ? limit : Duration.ofNanos(Math.max(0, end - System.nanoTime()));
    }
}
