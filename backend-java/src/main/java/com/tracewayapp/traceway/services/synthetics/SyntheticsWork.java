package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.lifecycle.BackgroundWork;
import com.tracewayapp.traceway.lifecycle.ShutdownClock;
import org.springframework.stereotype.Component;

/** Runs the monitors. Runs that are under way on shutdown go to the next executor. */
@Component
class SyntheticsWork extends BackgroundWork {
    private final Synthetics synthetics;
    private final ShutdownClock clock;

    SyntheticsWork(Synthetics synthetics, ShutdownClock clock) {
        this.synthetics = synthetics;
        this.clock = clock;
    }

    @Override
    protected void begin() {
        synthetics.start();
    }

    @Override
    protected void end() {
        synthetics.stop(clock.timeLeft());
    }
}
