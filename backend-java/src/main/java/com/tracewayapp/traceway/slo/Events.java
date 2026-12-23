package com.tracewayapp.traceway.slo;

/** The events of a time window, and what they say about an objective. A target is a share, such as 0.999. */
public record Events(long good, long total) {
    Events plus(Events other) {
        return new Events(good + other.good, total + other.total);
    }

    Events minus(Events other) {
        return new Events(good - other.good, total - other.total);
    }

    /** The share of good events, null without events. */
    Double sli() {
        return total <= 0 ? null : (double) good / total;
    }

    /** The percentage of the error budget that is left, negative once it is overspent; null without events. */
    Double budgetRemaining(double target) {
        Double sli = sli();
        return sli == null || target >= 1 ? null : (Double) (100 * (1 - (1 - sli) / (1 - target)));
    }

    /** How many times faster than allowed the budget is being spent. */
    double burnRate(double target) {
        return total <= 0 || target >= 1 ? 0 : (double) (total - good) / total / (1 - target);
    }

    String status(double target) {
        Double sli = sli();
        return sli == null ? Slo.NO_DATA : sli < target ? Slo.BREACHED : Slo.OK;
    }
}
