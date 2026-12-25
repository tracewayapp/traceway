package com.tracewayapp.traceway.services.ingest;

import com.tracewayapp.traceway.config.Log;
import java.time.Duration;
import java.util.List;
import org.springframework.stereotype.Service;

/** Tells the rest of the server and the application around it about stored uploads. */
@Service
public class ReportListeners {
    private final List<ReportListener> listeners;

    ReportListeners(List<ReportListener> listeners) {
        this.listeners = listeners;
    }

    public void stored(ReportEvent event) {
        listeners.forEach(listener -> listener.stored(event));
    }

    void lastStored(Duration timeLeft) {
        for (ReportListener listener : listeners) {
            try {
                listener.lastStored(timeLeft);
            } catch (RuntimeException | Error e) {
                Log.error("saving what was counted", e);
            }
        }
    }
}
