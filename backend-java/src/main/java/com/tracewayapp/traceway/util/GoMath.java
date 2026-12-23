package com.tracewayapp.traceway.util;

/**
 * Go's {@code math.Log}, {@code math.Exp} and {@code math.Pow} as its amd64 builds compute them. The last digit often
 * differs from Java's, and histogram bounds are stored and shown with all their digits.
 */
public final class GoMath {
    private static final double LN2_HIGH = 6.93147180369123816490e-01;
    private static final double LN2_LOW = 1.90821492927058770002e-10;
    private static final double LN2_UPPER = 0.69314718055966295651160180568695068359375;
    private static final double LN2_LOWER = 0.28235290563031577122588448175013436025525412068e-12;
    private static final double LOG2_E = 1.4426950408889634073599246810018920;
    private static final double MAX_EXPONENT = 7.09782712893384e+02;
    private static final double[] TAYLOR = {2.4801587301587301587e-5, 1.9841269841269841270e-4, 1.3888888888888888889e-3,
        8.3333333333333333333e-3, 4.1666666666666666667e-2, 1.6666666666666666667e-1, 0.5, 1.0};

    private GoMath() {}

    public static double log(double x) {
        if (x == 0) {
            return Double.NEGATIVE_INFINITY;
        }
        if (x < 0 || Double.isNaN(x) || Double.isInfinite(x) || x < Double.MIN_NORMAL) {
            return Math.log(x);
        }
        double k = Math.getExponent(x) + 1;
        double fraction = fraction(x);
        if (fraction <= 7.07106781186547524401e-01) {
            k--;
            fraction *= 2;
        }
        double f = fraction - 1;
        double s = f / (2 + f);
        double s2 = s * s;
        double s4 = s2 * s2;
        double odd = s2 * (6.666666666666735130e-01 + s4 * (2.857142874366239149e-01
                + s4 * (1.818357216161805012e-01 + s4 * 1.479819860511658591e-01)));
        double even = s4 * (3.999999999940941908e-01 + s4 * (2.222219843214978396e-01 + s4 * 1.531383769920937332e-01));
        double half = 0.5 * f * f;
        return k * LN2_HIGH - ((half - (s * (half + (odd + even)) + k * LN2_LOW)) - f);
    }

    public static double exp(double x) {
        if (Double.isNaN(x) || Double.isInfinite(x) || x > MAX_EXPONENT) {
            return Math.exp(x);
        }
        double k = Math.rint(LOG2_E * x);
        double r = Math.fma(-k, LN2_LOWER, Math.fma(-k, LN2_UPPER, x)) * 0.0625;
        double sum = TAYLOR[0];
        for (int i = 1; i < TAYLOR.length; i++) {
            sum = Math.fma(sum, r, TAYLOR[i]);
        }
        r *= sum;
        // Undoes the division by 16: (1 + r)^2 - 1 = r * (r + 2).
        for (int i = 0; i < 3; i++) {
            r *= r + 2;
        }
        return Math.scalb(Math.fma(r, r + 2, 1), (int) k);
    }

    public static double pow(double x, double y) {
        double whole = Math.floor(Math.abs(y));
        if (!(x > 0) || x == 1 || Double.isInfinite(x) || Double.isNaN(y) || y == 0 || y == 1 || whole >= 0x1p31) {
            return Math.pow(x, y);
        }
        if (Math.abs(y) == 0.5) {
            return y > 0 ? Math.sqrt(x) : 1 / Math.sqrt(x);
        }
        double part = Math.abs(y) - whole;
        double result = 1;
        if (part != 0) {
            if (part > 0.5) {
                part--;
                whole++;
            }
            result = exp(part * log(x));
        }
        int exponent = 0;
        double power = fraction(x);
        long powerExponent = Math.getExponent(x) + 1;
        for (long i = (long) whole; i != 0; i >>= 1) {
            if (Math.abs(powerExponent) > 1 << 12) {
                exponent += (int) powerExponent;
                break;
            }
            if ((i & 1) == 1) {
                result *= power;
                exponent += (int) powerExponent;
            }
            power *= power;
            powerExponent <<= 1;
            if (power < 0.5) {
                power += power;
                powerExponent--;
            }
        }
        return y < 0 ? Math.scalb(1 / result, -exponent) : Math.scalb(result, exponent);
    }

    /** What {@code Frexp} returns first: x scaled into [0.5, 1). */
    private static double fraction(double x) {
        return Math.scalb(x, -Math.getExponent(x) - 1);
    }
}
