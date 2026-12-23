package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.util.GoFormat;
import java.util.Locale;

/** {@code repositories/telemetry/shared/impact.go}: how badly an endpoint hurts, 0 to 1, and why. */
public final class Impact {
    private Impact() {}

    /** The counts of one endpoint over a window. {@code p99Ns} is unadjusted, {@code offsetMs} its slow threshold. */
    public record Input(String endpoint, long total, long satisfied, long tolerating, long bad, long clientErrors,
                        double p99Ns, long offsetMs) {}

    private record Scores(double apdex, double errorRate, double p99, double clientError, double volume) {
        double max() {
            return Math.max(apdex, Math.max(errorRate, Math.max(p99, Math.max(clientError, volume))));
        }
    }

    private static Scores scores(Input in) {
        double total = in.total;
        double apdex = 1.0 - (in.satisfied + in.tolerating * 0.5) / total;
        double badRate = in.bad / total;
        double p99 = in.p99Ns - in.offsetMs * 1_000_000.0;
        return new Scores(apdex, errorRateFloor(badRate), p99 > 8e9 ? 0.75 : p99 > 6e9 ? 0.50 : p99 > 3e9 ? 0.25 : 0,
                clientErrorFloor(in.endpoint, in.total, in.clientErrors / total), volumeFloor(badRate, in.bad));
    }

    public static double score(Input in) {
        return in.total == 0 ? 0 : scores(in).max();
    }

    public static String reason(Input in) {
        if (in.total == 0) {
            return "Endpoint is healthy";
        }
        Scores s = scores(in);
        double max = s.max();
        if (max < 0.25) {
            return "Endpoint is healthy";
        }
        double total = in.total;
        double badRate = in.bad / total;
        // Priority when tied: P99 > Volume > Client Error > Error Rate > Apdex
        if (s.p99 >= max) {
            return "P99 latency is " + duration(in.p99Ns);
        }
        if (s.volume >= max) {
            return count(in.bad) + " slow or failing requests (" + fixed(badRate * 100, 1) + "%)";
        }
        if (s.clientError >= max) {
            return fixed(in.clientErrors / total * 100, 0) + "% of requests returning 4xx errors";
        }
        if (s.errorRate >= max) {
            return fixed(badRate * 100, 0) + "% of requests are slow or failing";
        }
        return fixed((1 - in.satisfied / total) * 100, 0) + "% of requests are slow or failing";
    }

    public static double streamScore(String endpoint, long total, long serverErrors, long clientErrors) {
        if (total == 0) {
            return 0;
        }
        double badRate = serverErrors / (double) total;
        return Math.max(errorRateFloor(badRate), Math.max(clientErrorFloor(endpoint, total, clientErrors / (double) total),
                volumeFloor(badRate, serverErrors)));
    }

    public static String streamReason(String endpoint, long total, long serverErrors, long clientErrors) {
        double max = streamScore(endpoint, total, serverErrors, clientErrors);
        if (max < 0.25) {
            return "Streaming endpoint is healthy";
        }
        double badRate = serverErrors / (double) total;
        double clientRate = clientErrors / (double) total;
        // Priority when tied: Volume > Client Error > Error Rate
        if (volumeFloor(badRate, serverErrors) >= max) {
            return count(serverErrors) + " server errors with " + fixed(badRate * 100, 1) + "% error rate";
        }
        if (clientErrorFloor(endpoint, total, clientRate) >= max) {
            return fixed(clientRate * 100, 0) + "% of stream requests returning 4xx errors";
        }
        return fixed(badRate * 100, 0) + "% of stream requests returning 5xx errors";
    }

    private static double errorRateFloor(double badRate) {
        return badRate > 0.33 ? 0.75 : badRate > 0.20 ? 0.50 : badRate > 0.10 ? 0.25 : 0;
    }

    private static double clientErrorFloor(String endpoint, long total, double clientRate) {
        if (endpoint.equals("UNMATCHED") || total <= 10) {
            return 0;
        }
        return clientRate > 0.50 ? 0.75 : clientRate > 0.25 ? 0.50 : 0;
    }

    private static double volumeFloor(double badRate, long bad) {
        if (badRate > 0.10) {
            return bad >= 500 ? 0.75 : bad >= 50 ? 0.50 : 0;
        }
        if (badRate > 0.05) {
            return bad >= 2000 ? 0.75 : bad >= 500 ? 0.50 : bad >= 50 ? 0.25 : 0;
        }
        if (badRate > 0.01) {
            return bad >= 10000 ? 0.75 : bad >= 2000 ? 0.50 : bad >= 500 ? 0.25 : 0;
        }
        return 0;
    }

    private static String fixed(double v, int digits) {
        return GoFormat.fixed(v, digits);
    }

    private static String duration(double ns) {
        double nanos = (long) ns;
        if (nanos >= 1e9) {
            double seconds = nanos / 1e9;
            return fixed(seconds, seconds >= 10 ? 0 : 1) + "s";
        }
        return fixed(nanos / 1e6, 0) + "ms";
    }

    private static String count(long n) {
        return n >= 1_000_000 ? fixed(n / 1e6, 1) + "M" : String.format(Locale.ROOT, "%,d", n);
    }
}
