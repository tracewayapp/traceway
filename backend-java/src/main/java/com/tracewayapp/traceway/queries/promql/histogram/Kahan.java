package com.tracewayapp.traceway.queries.promql.histogram;

/** Neumaier's variant of Kahan summation. {@code sum + compensation} is the total. */
public final class Kahan {
    public double sum;
    public double compensation;

    public Kahan() {}

    public Kahan(double sum, double compensation) {
        this.sum = sum;
        this.compensation = compensation;
    }

    public Kahan add(double value) {
        double total = sum + value;
        if (Double.isInfinite(total)) {
            compensation = 0;
        } else if (Math.abs(sum) >= Math.abs(value)) {
            compensation += (sum - total) + value;
        } else {
            compensation += (value - total) + sum;
        }
        sum = total;
        return this;
    }

    public double total() {
        return sum + compensation;
    }
}
