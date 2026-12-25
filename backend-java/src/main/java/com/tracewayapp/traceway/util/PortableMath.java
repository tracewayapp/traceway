package com.tracewayapp.traceway.util;

/**
 * Go's {@code math} functions where they round differently from Java's: a query answered by either backend shows the
 * same digits. Constants and polynomials are those of Go's sources (Cephes and FreeBSD msun).
 */
public final class PortableMath {
    private static final double LN2 = 0.693147180559945309417232121458176568;
    private static final double LN2_HI = 6.93147180369123816490e-01;
    private static final double LN2_LO = 1.90821492927058770002e-10;
    private static final double SQRT2_HALF = 7.07106781186547524401e-01;
    private static final double PI = Math.PI;

    private PortableMath() {}

    /** The fraction of {@code frexp}, in [0.5, 1); {@link #exponent} is its power of two. */
    private static double fraction(double x) {
        return Math.scalb(x, -exponent(x));
    }

    /** The power of two of {@code frexp}: the smallest above the absolute value, or the value itself doubled when it is one. */
    public static int exponent(double x) {
        if (x == 0) {
            return 0;
        }
        int e = Math.getExponent(x);
        return e < Double.MIN_EXPONENT ? Math.getExponent(x * 0x1p60) - 59 : e + 1;
    }

    /** {@code math.Ldexp}, rounding a subnormal result once. */
    public static double ldexp(double fraction, int exp) {
        if (exp < -2000) {
            return Math.copySign(0, fraction);
        }
        return Math.scalb(fraction, exp);
    }

    public static double log(double x) {
        if (Double.isNaN(x) || x == Double.POSITIVE_INFINITY) {
            return x;
        }
        if (x < 0) {
            return Double.NaN;
        }
        if (x == 0) {
            return Double.NEGATIVE_INFINITY;
        }
        double f1 = fraction(x);
        double k = exponent(x);
        if (f1 < SQRT2_HALF) {
            f1 *= 2;
            k--;
        }
        double f = f1 - 1;
        double s = f / (2 + f);
        double s2 = s * s;
        double s4 = s2 * s2;
        double t1 = s2 * (6.666666666666735130e-01
            + s4 * (2.857142874366239149e-01 + s4 * (1.818357216161805012e-01 + s4 * 1.479819860511658591e-01)));
        double t2 = s4 * (3.999999999940941908e-01 + s4 * (2.222219843214978396e-01 + s4 * 1.531383769920937332e-01));
        double r = t1 + t2;
        double hfsq = 0.5 * f * f;
        return k * LN2_HI - ((hfsq - (s * (hfsq + r) + k * LN2_LO)) - f);
    }

    public static double log2(double x) {
        if (Double.isNaN(x) || Double.isInfinite(x) || x <= 0) {
            return log(x);
        }
        double fraction = fraction(x);
        int exp = exponent(x);
        return fraction == 0.5 ? exp - 1 : log(fraction) * (1 / LN2) + exp;
    }

    public static double log10(double x) {
        return log(x) * 0.43429448190325182765;
    }

    /** The Taylor series of Go's amd64 assembly. */
    public static double exp(double x) {
        if (Double.isNaN(x) || x == Double.POSITIVE_INFINITY) {
            return x;
        }
        if (x == Double.NEGATIVE_INFINITY) {
            return 0;
        }
        if (x > 7.09782712893384e+02) {
            return Double.POSITIVE_INFINITY;
        }
        double k = Math.rint(1.4426950408889634073599246810018920 * x);
        if (k < -1100) {
            return 0;
        }
        double r = Math.fma(-k, 0.69314718055966295651160180568695068359375, x);
        r = Math.fma(-k, 0.28235290563031577122588448175013436025525412068e-12, r);
        r *= 0.0625;
        double p = 2.4801587301587301587e-5;
        p = Math.fma(p, r, 1.9841269841269841270e-4);
        p = Math.fma(p, r, 1.3888888888888888889e-3);
        p = Math.fma(p, r, 8.3333333333333333333e-3);
        p = Math.fma(p, r, 4.1666666666666666667e-2);
        p = Math.fma(p, r, 1.6666666666666666667e-1);
        p = Math.fma(p, r, 0.5);
        p = Math.fma(p, r, 1.0);
        r *= p;
        r *= r + 2;
        r *= r + 2;
        r *= r + 2;
        r = Math.fma(r, r + 2, 1.0);
        int e = (int) k;
        if (e + 1023 < -52) {
            return 0;
        }
        return ldexp(r, e);
    }

    public static double exp2(double x) {
        if (Double.isNaN(x)) {
            return x;
        }
        if (x > 1.0239999999999999e+03) {
            return Double.POSITIVE_INFINITY;
        }
        if (x < -1.0740e+03) {
            return 0;
        }
        int k = (int) (x > 0 ? x + 0.5 : x < 0 ? x - 0.5 : 0);
        double t = x - k;
        double hi = t * LN2_HI;
        double lo = -t * LN2_LO;
        double r = hi - lo;
        double rr = r * r;
        double c = r - rr * (1.66666666666666657415e-01 + rr * (-2.77777777770155933842e-03
            + rr * (6.61375632143793436117e-05 + rr * (-1.65339022054652515390e-06 + rr * 4.13813679705723846039e-08))));
        return ldexp(1 - ((lo - (r * c) / (2 - c)) - hi), k);
    }

    public static double pow(double x, double y) {
        if (y == 0 || x == 1) {
            return 1;
        }
        if (y == 1) {
            return x;
        }
        if (Double.isNaN(x) || Double.isNaN(y)) {
            return Double.NaN;
        }
        if (x == 0 || Double.isInfinite(x)) {
            return Math.pow(x, y);
        }
        if (Double.isInfinite(y)) {
            return x == -1 ? 1 : Math.pow(x, y);
        }
        if (y == 0.5) {
            return Math.sqrt(x);
        }
        if (y == -0.5) {
            return 1 / Math.sqrt(x);
        }
        double whole = Math.floor(Math.abs(y));
        double part = Math.abs(y) - whole;
        if (part != 0 && x < 0) {
            return Double.NaN;
        }
        if (whole >= 0x1p63) {
            if (x == -1) {
                return 1;
            }
            return Math.abs(x) < 1 == y > 0 ? 0 : Double.POSITIVE_INFINITY;
        }
        double result = 1;
        long exp = 0;
        if (part != 0) {
            if (part > 0.5) {
                part--;
                whole++;
            }
            result = exp(part * log(x));
        }
        double base = fraction(x);
        long baseExp = exponent(x);
        for (long i = (long) whole; i != 0; i >>= 1) {
            if (baseExp < -4096 || baseExp > 4096) {
                exp += baseExp;
                break;
            }
            if ((i & 1) == 1) {
                result *= base;
                exp += baseExp;
            }
            base *= base;
            baseExp <<= 1;
            if (base < 0.5) {
                base += base;
                baseExp--;
            }
        }
        if (y < 0) {
            result = 1 / result;
            exp = -exp;
        }
        return ldexp(result, (int) Math.clamp(exp, -5000, 5000));
    }

    /** Like {@link Math#max(double, double)}, except that infinity wins over NaN. */
    public static double max(double x, double y) {
        return x == Double.POSITIVE_INFINITY || y == Double.POSITIVE_INFINITY ? Double.POSITIVE_INFINITY : Math.max(x, y);
    }

    /** Like {@link Math#min(double, double)}, except that negative infinity wins over NaN. */
    public static double min(double x, double y) {
        return x == Double.NEGATIVE_INFINITY || y == Double.NEGATIVE_INFINITY ? Double.NEGATIVE_INFINITY : Math.min(x, y);
    }

    /** To the nearest whole number, halves away from zero. */
    public static double round(double x) {
        double whole = x < 0 ? Math.ceil(x) : Math.floor(x);
        return Math.abs(x - whole) >= 0.5 ? whole + Math.copySign(1, x) : whole;
    }

    /** A conversion to int64 as amd64 does it: what does not fit becomes the smallest value. */
    public static long toLong(double x) {
        return x >= -0x1p63 && x < 0x1p63 ? (long) x : Long.MIN_VALUE;
    }

    public static double mod(double x, double y) {
        return x % y;
    }

    private static final double[] SIN = {
        1.58962301576546568060e-10, -2.50507477628578072866e-8, 2.75573136213857245213e-6,
        -1.98412698295895385996e-4, 8.33333333332211858878e-3, -1.66666666666666307295e-1,
    };
    private static final double[] COS = {
        -1.13585365213876817300e-11, 2.08757008419747316778e-9, -2.75573141792967388112e-7,
        2.48015872888517045348e-5, -1.38888888888730564116e-3, 4.16666666666665929218e-2,
    };
    /** From here on Go switches to Payne-Hanek reduction, as StrictMath does. */
    private static double polynomial(double[] c, double zz) {
        double p = c[0] * zz + c[1];
        for (int i = 2; i < c.length; i++) {
            p = p * zz + c[i];
        }
        return p;
    }

    private static double sinSeries(double z) {
        double zz = z * z;
        return z + z * zz * polynomial(SIN, zz);
    }

    private static double cosSeries(double z) {
        double zz = z * z;
        return 1.0 - 0.5 * zz + zz * zz * polynomial(COS, zz);
    }

    /**
     * What is left of a positive number after an even count of pi/4.
     *
     * @param index the count modulo 8
     */
    private record Octant(long index, double rest) {
        private static final double QUARTER_PI = PI / 4;
        /** From here on the plain reduction loses too many bits. */
        private static final double LARGE = 1 << 29;
        /** The binary digits of 4/pi. */
        private static final long[] DIGITS = {
            0x0000000000000001L, 0x45f306dc9c882a53L, 0xf84eafa3ea69bb81L, 0xb6c52b3278872083L,
            0xfca2c757bd778ac3L, 0x6e48dc74849ba5c0L, 0x0c925dd413a32439L, 0xfc3bd63962534e7dL,
            0xd1046bea5d768909L, 0xd338e04d68befc82L, 0x7323ac7306a673e9L, 0x3908bf177bf25076L,
            0x3ff12fffbc0b301fL, 0xde5e2316b414da3eL, 0xda6cfd9e4f96136eL, 0x9e8c7ecd3cbfd45aL,
            0xea4f758fd7cbe2f6L, 0x7a0e73ef14a525d4L, 0xd7f6bf623f1aba10L, 0xac06608df8f6d757L
        };

        static Octant of(double x) {
            if (x >= LARGE) {
                return ofLarge(x);
            }
            long count = (long) (x * (4 / PI));
            count += count & 1;
            double rest = ((x - count * 7.85398125648498535156e-1) - count * 3.77489470793079817668e-8) - count * 2.69515142907905952645e-15;
            return new Octant(count & 7, rest);
        }

        /** The Payne-Hanek reduction: multiplies with only those digits of 4/pi that can change the result. */
        private static Octant ofLarge(double x) {
            long mantissa = Double.doubleToRawLongBits(x) & (1L << 52) - 1 | 1L << 52;
            int position = Math.getExponent(x) - 52 + 61;
            int digit = position / 64;
            int shift = position % 64;
            long middle = digits(digit + 1, shift);
            long low = Math.unsignedMultiplyHigh(digits(digit + 2, shift), mantissa);
            long lower = middle * mantissa + low;
            long carry = Long.compareUnsigned(lower, low) < 0 ? 1 : 0;
            long upper = digits(digit, shift) * mantissa + Math.unsignedMultiplyHigh(middle, mantissa) + carry;
            long count = upper >>> 61;
            long fraction = upper << 3 | lower >>> 61;
            int zeros = Long.numberOfLeadingZeros(fraction);
            // The implicit first bit is shifted out.
            long bits = (zeros == 63 ? 0 : fraction << zeros + 1) | (lower >>> 63 - zeros);
            double rest = Double.longBitsToDouble(1023L - (zeros + 1) << 52 | bits >>> 12);
            return (count & 1) == 0 ? new Octant(count, rest * QUARTER_PI) : new Octant(count + 1 & 7, (rest - 1) * QUARTER_PI);
        }

        private static long digits(int index, int shift) {
            return shift == 0 ? DIGITS[index] : DIGITS[index] << shift | DIGITS[index + 1] >>> 64 - shift;
        }
    }

    public static double sin(double x) {
        if (x == 0 || Double.isNaN(x)) {
            return x;
        }
        if (Double.isInfinite(x)) {
            return Double.NaN;
        }
        double abs = Math.abs(x);
        Octant octant = Octant.of(abs);
        long j = octant.index;
        double z = octant.rest;
        boolean negative = x < 0 ^ j > 3;
        double y = (j & 3) == 2 ? cosSeries(z) : sinSeries(z);
        return negative ? -y : y;
    }

    public static double cos(double x) {
        if (Double.isNaN(x) || Double.isInfinite(x)) {
            return Double.NaN;
        }
        double abs = Math.abs(x);
        Octant octant = Octant.of(abs);
        long j = octant.index;
        double z = octant.rest;
        boolean negative = j > 3 ^ (j & 3) > 1;
        double y = (j & 3) == 2 ? sinSeries(z) : cosSeries(z);
        return negative ? -y : y;
    }

    public static double tan(double x) {
        if (x == 0 || Double.isNaN(x)) {
            return x;
        }
        if (Double.isInfinite(x)) {
            return Double.NaN;
        }
        double abs = Math.abs(x);
        Octant octant = Octant.of(abs);
        long j = octant.index;
        double z = octant.rest;
        double zz = z * z;
        double y = z;
        if (zz > 1e-14) {
            double p = (-1.30936939181383777646e4 * zz + 1.15351664838587416140e6) * zz - 1.79565251976484877988e7;
            double q = (((zz + 1.36812963470692954678e4) * zz - 1.32089234440210967447e6) * zz + 2.50083801823357915839e7)
                * zz - 5.38695755929454629881e7;
            y = z + z * (zz * p / q);
        }
        if ((j & 2) == 2) {
            y = -1 / y;
        }
        return x < 0 ? -y : y;
    }

    private static double atanSeries(double x) {
        double z = x * x;
        double p = (((-8.750608600031904122785e-01 * z - 1.615753718733365076637e+01) * z - 7.500855792314704667340e+01) * z
            - 1.228866684490136173410e+02) * z - 6.485021904942025371773e+01;
        double q = ((((z + 2.485846490142306297962e+01) * z + 1.650270098316988542046e+02) * z
            + 4.328810604912902668951e+02) * z + 4.853903996359136964868e+02) * z + 1.945506571482613964425e+02;
        return x * (z * p / q) + x;
    }

    private static double positiveAtan(double x) {
        double moreBits = 6.123233995736765886130e-17;
        if (x <= 0.66) {
            return atanSeries(x);
        }
        if (x > 2.41421356237309504880) {
            return PI / 2 - atanSeries(1 / x) + moreBits;
        }
        return PI / 4 + atanSeries((x - 1) / (x + 1)) + 0.5 * moreBits;
    }

    public static double atan(double x) {
        if (x == 0) {
            return x;
        }
        return x > 0 ? positiveAtan(x) : -positiveAtan(-x);
    }

    public static double asin(double x) {
        if (x == 0) {
            return x;
        }
        double abs = Math.abs(x);
        if (!(abs <= 1)) {
            return Double.NaN;
        }
        double root = Math.sqrt(1 - abs * abs);
        double result = abs > 0.7 ? PI / 2 - positiveAtan(root / abs) : positiveAtan(abs / root);
        return x < 0 ? -result : result;
    }

    public static double acos(double x) {
        return PI / 2 - asin(x);
    }

    public static double atan2(double y, double x) {
        if (Double.isNaN(y) || Double.isNaN(x) || y == 0 || x == 0 || Double.isInfinite(x) || Double.isInfinite(y)) {
            return StrictMath.atan2(y, x);
        }
        double q = atan(y / x);
        if (x < 0) {
            return q <= 0 ? q + PI : q - PI;
        }
        return q;
    }

    public static double sinh(double x) {
        double abs = Math.abs(x);
        double result;
        if (abs > 21) {
            result = exp(abs) * 0.5;
        } else if (abs > 0.5) {
            double e = exp(abs);
            result = (e - 1 / e) * 0.5;
        } else {
            double sq = abs * abs;
            result = (((-0.2630563213397497062819489e+2 * sq - 0.2894211355989563807284660366e+4) * sq
                - 0.8991272022039509355398013511e+5) * sq - 0.6307673640497716991184787251e+6) * abs;
            result /= ((sq - 0.173678953558233699533450911e+3) * sq + 0.1521517378790019070696485176e+5) * sq
                - 0.6307673640497716991212077277e+6;
        }
        return x < 0 ? -result : result;
    }

    public static double cosh(double x) {
        double abs = Math.abs(x);
        if (abs > 21) {
            return exp(abs) * 0.5;
        }
        double e = exp(abs);
        return (e + 1 / e) * 0.5;
    }

    public static double tanh(double x) {
        double abs = Math.abs(x);
        if (abs > 0.5 * 8.8029691931113054295988e+01) {
            return x < 0 ? -1 : 1;
        }
        if (abs >= 0.625) {
            double z = 1 - 2 / (exp(2 * abs) + 1);
            return x < 0 ? -z : z;
        }
        if (x == 0) {
            return x;
        }
        double s = x * x;
        return x + x * s * ((-9.64399179425052238628e-1 * s - 9.92877231001918586564e1) * s - 1.61468768441708447952e3)
            / (((s + 1.12811678491632931402e2) * s + 2.23548839060100448583e3) * s + 4.84406305325125486048e3);
    }

    public static double acosh(double x) {
        if (!(x >= 1)) {
            return Double.NaN;
        }
        if (x == 1) {
            return 0;
        }
        if (x >= 1 << 28) {
            return log(x) + LN2;
        }
        if (x > 2) {
            return log(2 * x - 1 / (x + Math.sqrt(x * x - 1)));
        }
        double t = x - 1;
        return StrictMath.log1p(t + Math.sqrt(2 * t + t * t));
    }

    public static double asinh(double x) {
        if (Double.isNaN(x) || Double.isInfinite(x)) {
            return x;
        }
        double abs = Math.abs(x);
        double result;
        if (abs > 1 << 28) {
            result = log(abs) + LN2;
        } else if (abs > 2) {
            result = log(2 * abs + 1 / (Math.sqrt(abs * abs + 1) + abs));
        } else if (abs < 0x1p-28) {
            result = abs;
        } else {
            result = StrictMath.log1p(abs + abs * abs / (1 + Math.sqrt(1 + abs * abs)));
        }
        return x < 0 ? -result : result;
    }

    public static double atanh(double x) {
        if (!(x >= -1 && x <= 1)) {
            return Double.NaN;
        }
        if (Math.abs(x) == 1) {
            return x > 0 ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY;
        }
        double abs = Math.abs(x);
        double result;
        if (abs < 0x1p-28) {
            result = abs;
        } else if (abs < 0.5) {
            double twice = abs + abs;
            result = 0.5 * StrictMath.log1p(twice + twice * abs / (1 - abs));
        } else {
            result = 0.5 * StrictMath.log1p((abs + abs) / (1 - abs));
        }
        return x < 0 ? -result : result;
    }
}
