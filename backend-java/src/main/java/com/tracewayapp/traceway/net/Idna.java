package com.tracewayapp.traceway.net;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code idna.Lookup.ToASCII}: UTS 46 nontransitional processing (so ß and ς stay themselves, unlike
 * {@link java.net.IDN}) with STD3 rules, hyphen, joiner and bidi checks, then Punycode.
 */
public final class Idna {
    private Idna() {}

    private static final String ACE = "xn--";
    private static final int ZWNJ = 0x200C;
    private static final int ZWJ = 0x200D;
    /** Combining marks of class Virama, after which a joiner is allowed. */
    private static final String VIRAMAS = "\u094D\u09CD\u0A4D\u0ACD\u0B4D\u0BCD\u0C4D\u0CCD\u0D4D\u0DCA\u0E3A\u0F84\u1039\u17D2";

    /** The ASCII name, or null when the name is not a valid host name. ASCII input is returned as it is. */
    public static String toAscii(String host) {
        if (host.chars().allMatch(c -> c < 0x80)) {
            return host;
        }
        List<String> labels = new ArrayList<>();
        boolean bidi = false;
        for (String label : map(host).split("\\.", -1)) {
            if (label.startsWith(ACE)) {
                label = decode(label.substring(ACE.length()));
                if (label == null || label.chars().allMatch(c -> c < 0x80)) {
                    return null;
                }
            }
            if (!label.isEmpty() && !validLabel(label)) {
                return null;
            }
            bidi |= label.codePoints().anyMatch(Idna::rightToLeft);
            labels.add(label);
        }
        if (bidi && !labels.stream().allMatch(Idna::bidiRule)) {
            return null;
        }
        StringBuilder out = new StringBuilder();
        for (String label : labels) {
            if (!out.isEmpty()) {
                out.append('.');
            }
            out.append(label.chars().allMatch(c -> c < 0x80) ? label : ACE + encode(label));
        }
        return out.toString();
    }

    private static String map(String s) {
        StringBuilder folded = new StringBuilder(s.length());
        Normalizer.normalize(s, Normalizer.Form.NFKC).codePoints()
                .filter(c -> c != 0x00AD && c != 0x034F && c != 0x200B && c != 0x2060 && c != 0xFEFF && !(c >= 0xFE00 && c <= 0xFE0F))
                .map(c -> c == 0x3002 || c == 0xFF61 ? '.' : c == 0x1E9E ? 0xDF : Character.toLowerCase(c))
                .forEach(folded::appendCodePoint);
        return Normalizer.normalize(folded, Normalizer.Form.NFKC);
    }

    private static boolean validLabel(String label) {
        if (label.length() > 4 && label.startsWith("--", 2) || label.startsWith("-") || label.endsWith("-")) {
            return false;
        }
        int[] points = label.codePoints().toArray();
        if (combining(points[0])) {
            return false;
        }
        for (int i = 0; i < points.length; i++) {
            int c = points[i];
            if (c == ZWJ || c == ZWNJ) {
                boolean afterVirama = i > 0 && VIRAMAS.indexOf(points[i - 1]) >= 0;
                boolean betweenArabic = c == ZWNJ && i > 0 && i < points.length - 1 && arabic(points[i - 1]) && arabic(points[i + 1]);
                if (!afterVirama && !betweenArabic) {
                    return false;
                }
            } else if (!allowed(c)) {
                return false;
            }
        }
        return true;
    }

    private static boolean allowed(int c) {
        if (c < 0x80) {
            return c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-';
        }
        return switch (Character.getType(c)) {
            case Character.UNASSIGNED, Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE, Character.SURROGATE,
                 Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> false;
            default -> true;
        };
    }

    private static boolean combining(int c) {
        int type = Character.getType(c);
        return type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK || type == Character.ENCLOSING_MARK;
    }

    private static boolean arabic(int c) {
        return Character.getDirectionality(c) == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC;
    }

    private static boolean rightToLeft(int c) {
        byte d = Character.getDirectionality(c);
        return d == Character.DIRECTIONALITY_RIGHT_TO_LEFT || d == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
                || d == Character.DIRECTIONALITY_ARABIC_NUMBER;
    }

    /** RFC 5893 section 2, applied to every label of a name that holds a right-to-left character. */
    private static boolean bidiRule(String label) {
        if (label.isEmpty()) {
            return true;
        }
        byte[] classes = new byte[label.codePointCount(0, label.length())];
        int n = 0;
        for (int c : label.codePoints().toArray()) {
            classes[n++] = Character.getDirectionality(c);
        }
        boolean rtl = classes[0] == Character.DIRECTIONALITY_RIGHT_TO_LEFT
                || classes[0] == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC;
        if (!rtl && classes[0] != Character.DIRECTIONALITY_LEFT_TO_RIGHT) {
            return false;
        }
        boolean european = false;
        boolean arabicNumber = false;
        byte last = classes[0];
        for (byte d : classes) {
            boolean strongLtr = d == Character.DIRECTIONALITY_LEFT_TO_RIGHT;
            boolean strongRtl = d == Character.DIRECTIONALITY_RIGHT_TO_LEFT || d == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC;
            boolean an = d == Character.DIRECTIONALITY_ARABIC_NUMBER;
            if (rtl ? strongLtr : strongRtl || an) {
                return false;
            }
            european |= d == Character.DIRECTIONALITY_EUROPEAN_NUMBER;
            arabicNumber |= an;
            if (d != Character.DIRECTIONALITY_NONSPACING_MARK) {
                last = d;
            }
        }
        if (rtl && european && arabicNumber) {
            return false;
        }
        return rtl
                ? last == Character.DIRECTIONALITY_RIGHT_TO_LEFT || last == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
                        || last == Character.DIRECTIONALITY_EUROPEAN_NUMBER || last == Character.DIRECTIONALITY_ARABIC_NUMBER
                : last == Character.DIRECTIONALITY_LEFT_TO_RIGHT || last == Character.DIRECTIONALITY_EUROPEAN_NUMBER;
    }

    // ---- Punycode (RFC 3492) -----------------------------------------------------------------------------------

    private static final int BASE = 36;
    private static final int T_MIN = 1;
    private static final int T_MAX = 26;

    private static int threshold(int k, int bias) {
        return Math.clamp((long) k - bias, T_MIN, T_MAX);
    }

    private static int adapt(int delta, int points, boolean first) {
        delta = first ? delta / 700 : delta / 2;
        delta += delta / points;
        int k = 0;
        while (delta > (BASE - T_MIN) * T_MAX / 2) {
            delta /= BASE - T_MIN;
            k += BASE;
        }
        return k + (BASE - T_MIN + 1) * delta / (delta + 38);
    }

    private static char digit(int d) {
        return (char) (d < 26 ? 'a' + d : '0' + d - 26);
    }

    static String encode(String label) {
        int[] points = label.codePoints().toArray();
        StringBuilder out = new StringBuilder();
        for (int c : points) {
            if (c < 0x80) {
                out.append((char) c);
            }
        }
        int basic = out.length();
        int handled = basic;
        if (basic > 0) {
            out.append('-');
        }
        int n = 0x80;
        int delta = 0;
        int bias = 72;
        while (handled < points.length) {
            int next = Integer.MAX_VALUE;
            for (int c : points) {
                if (c >= n && c < next) {
                    next = c;
                }
            }
            delta += (next - n) * (handled + 1);
            n = next;
            for (int c : points) {
                if (c < n) {
                    delta++;
                } else if (c == n) {
                    int q = delta;
                    for (int k = BASE; ; k += BASE) {
                        int t = threshold(k, bias);
                        if (q < t) {
                            break;
                        }
                        out.append(digit(t + (q - t) % (BASE - t)));
                        q = (q - t) / (BASE - t);
                    }
                    out.append(digit(q));
                    bias = adapt(delta, handled + 1, handled == basic);
                    delta = 0;
                    handled++;
                }
            }
            delta++;
            n++;
        }
        return out.toString();
    }

    private static String decode(String s) {
        List<Integer> out = new ArrayList<>();
        int hyphen = s.lastIndexOf('-');
        for (int i = 0; i < hyphen; i++) {
            out.add((int) s.charAt(i));
        }
        long i = 0;
        int n = 0x80;
        int bias = 72;
        int at = hyphen > 0 ? hyphen + 1 : 0;
        while (at < s.length()) {
            long before = i;
            long weight = 1;
            for (int k = BASE; ; k += BASE) {
                if (at == s.length()) {
                    return null;
                }
                char c = s.charAt(at++);
                int d = c >= 'a' && c <= 'z' ? c - 'a' : c >= '0' && c <= '9' ? c - '0' + 26 : -1;
                if (d < 0) {
                    return null;
                }
                i += d * weight;
                int t = threshold(k, bias);
                if (d < t) {
                    break;
                }
                weight *= BASE - t;
                if (i > Integer.MAX_VALUE || weight > Integer.MAX_VALUE) {
                    return null;
                }
            }
            int size = out.size() + 1;
            bias = adapt((int) (i - before), size, before == 0);
            n += (int) (i / size);
            i %= size;
            if (n > Character.MAX_CODE_POINT) {
                return null;
            }
            out.add((int) i++, n);
        }
        StringBuilder b = new StringBuilder();
        out.forEach(b::appendCodePoint);
        return b.toString();
    }
}
