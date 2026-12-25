package com.tracewayapp.traceway;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.ext.Traceway;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;

/** The standalone server. {@link Traceway} starts the same one inside another application. */
@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
public class TracewayApplication {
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
