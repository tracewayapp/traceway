package com.tracewayapp.traceway.query.promql.engine;

import com.tracewayapp.traceway.util.PortableMath;
import java.time.LocalDate;

/**
 * A UTC time of any number of seconds, with the calendar extended as Go extends it. {@link LocalDate} alone does not
 * reach the years a large sample value stands for.
 */
record Dates(LocalDate date, long year, long secondOfDay) {
    /** Computes a part of a time. */
    @FunctionalInterface
    interface Part {
        long of(Dates time);
    }

    private static final long SECONDS_PER_DAY = 86_400;
    /** The Gregorian calendar repeats after this many days, which is a whole number of weeks. */
    private static final long CYCLE_DAYS = 146_097;
    private static final long CYCLE_YEARS = 400;
    private static final long CYCLES_BEFORE_ZERO = 730_692_556;
    private static final long DAYS_TO_1970 = 719_468;
    /** The first day after a leap day that begins a cycle. */
    private static final LocalDate CYCLE_START = LocalDate.of(2000, 3, 1);

    static Dates ofSeconds(long seconds) {
        long shifted = seconds + (CYCLES_BEFORE_ZERO * CYCLE_DAYS + DAYS_TO_1970) * SECONDS_PER_DAY;
        long days = Long.divideUnsigned(shifted, SECONDS_PER_DAY);
        LocalDate date = CYCLE_START.plusDays(days % CYCLE_DAYS);
        long year = date.getYear() - CYCLE_START.getYear() + (days / CYCLE_DAYS - CYCLES_BEFORE_ZERO) * CYCLE_YEARS;
        return new Dates(date, year, Long.remainderUnsigned(shifted, SECONDS_PER_DAY));
    }

    /** A function of the times in a vector of seconds, or of the evaluation time without one. */
    static Step.Operation function(Part part) {
        return step -> {
            if (step.operands.isEmpty()) {
                step.emit(part.of(ofSeconds(step.time / 1000)));
                return;
            }
            for (Sample sample : step.vector(0)) {
                if (sample.histogram() == null) {
                    step.emitUnnamed(sample.metric(), part.of(ofSeconds(PortableMath.toLong(sample.value()))));
                }
            }
        };
    }
}
