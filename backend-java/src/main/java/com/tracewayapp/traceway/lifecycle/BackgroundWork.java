package com.tracewayapp.traceway.lifecycle;

import org.springframework.context.SmartLifecycle;

/**
 * Work that goes on beside the requests. It begins once the server listens and ends before it stops listening. All of it ends
 * at the same time, so a slow part cannot keep another from saving what it holds.
 */
public abstract class BackgroundWork implements SmartLifecycle {
    private volatile boolean running;

    protected abstract void begin() throws Exception;

    /** May take what is left of {@link ShutdownClock}. */
    protected abstract void end();

    @Override
    public final void start() {
        try {
            begin();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(getClass().getSimpleName() + " could not begin", e);
        }
        running = true;
    }

    @Override
    public final void stop() {
        if (running) {
            running = false;
            end();
        }
    }

    @Override
    public final void stop(Runnable done) {
        Thread.ofVirtual().name("stop-" + getClass().getSimpleName()).start(() -> {
            try {
                stop();
            } finally {
                done.run();
            }
        });
    }

    @Override
    public final boolean isRunning() {
        return running;
    }
}
