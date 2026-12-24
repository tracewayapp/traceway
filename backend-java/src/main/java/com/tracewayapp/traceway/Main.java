package com.tracewayapp.traceway;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.ext.Traceway;

/** The standalone server. */
public final class Main {
    private Main() {}

    public static void main(String[] args) {
        try {
            Traceway.standalone();
        } catch (Exception | Error e) {
            // Threads that are already running would keep a server alive that never opened its port.
            Log.localError("FATAL: the server could not start", e);
            System.exit(2);
        }
    }
}
