package com.tracewayapp.traceway.queries.promql.histogram;

/** Bucket boundaries of the exponential schemas (-4 to 8) and of custom buckets. */
public final class Bounds {
    public static final int CUSTOM_BUCKETS = -53;
    static final int MIN_SCHEMA = -4;
    static final int MAX_SCHEMA = 8;

    /** The lower bounds, in [0.5, 1), of the buckets between two powers of two, per schema. */
    private static final double[][] FRACTIONS = fractions();

    private Bounds() {}

    private static double[][] fractions() {
        double[][] all = new double[MAX_SCHEMA + 1][];
        for (int schema = 0; schema <= MAX_SCHEMA; schema++) {
            all[schema] = new double[1 << schema];
            for (int i = 0; i < all[schema].length; i++) {
                all[schema][i] = root(i, schema);
            }
        }
        return all;
    }

    /** {@code 2^(i/2^schema) / 2}, correctly rounded. */
    private static double root(int i, int schema) {
        java.math.MathContext precision = new java.math.MathContext(40);
        java.math.BigDecimal value = java.math.BigDecimal.ONE;
        java.math.BigDecimal step = java.math.BigDecimal.TWO;
        for (int bit = schema - 1; bit >= 0; bit--) {
            step = step.sqrt(precision);
            if ((i >> bit & 1) == 1) {
                value = value.multiply(step, precision);
            }
        }
        return value.divide(java.math.BigDecimal.TWO, precision).doubleValue();
    }

    static boolean isCustom(int schema) {
        return schema == CUSTOM_BUCKETS;
    }

    static boolean isExponential(int schema) {
        return schema >= MIN_SCHEMA && schema <= MAX_SCHEMA;
    }

    /** The bucket a bucket falls into at a lower resolution. */
    static int targetIndex(int index, int fromSchema, int toSchema) {
        return (index - 1 >> fromSchema - toSchema) + 1;
    }

    /** The upper bound of a bucket on the positive side. */
    static double upper(int index, int schema, double[] custom) {
        if (!isCustom(schema)) {
            return exponential(index, schema);
        }
        if (index > custom.length || index < -1) {
            throw new HistogramException("index " + index + " out of bounds for custom bounds of length " + custom.length);
        }
        if (index == custom.length) {
            return Double.POSITIVE_INFINITY;
        }
        return index == -1 ? Double.NEGATIVE_INFINITY : custom[index];
    }

    static double exponential(int index, int schema) {
        if (schema < 0) {
            int exp = index << -schema;
            return exp == 1024 ? Double.MAX_VALUE : ldexp(1, exp);
        }
        double fraction = FRACTIONS[schema][index & (1 << schema) - 1];
        int exp = (index >> schema) + 1;
        return fraction == 0.5 && exp == 1025 ? Double.MAX_VALUE : ldexp(fraction, exp);
    }

    private static double ldexp(double fraction, int exp) {
        return Math.scalb(fraction, Math.clamp(exp, -2000, 2000));
    }
}
