package com.tracewayapp.traceway.http;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

/** Go's net.ParseIP, net.IP.String and CIDR matching. */
public final class IpAddresses {
    private IpAddresses() {}

    /** A network: address bytes (4 or 16) and prefix length. */
    public record Net(byte[] address, int prefix) {
        public boolean contains(byte[] ip) {
            byte[] a = address;
            byte[] b = ip;
            if (a.length != b.length) {
                if (a.length == 4 && b.length == 16 && isV4Mapped(b)) {
                    b = java.util.Arrays.copyOfRange(b, 12, 16);
                } else if (a.length == 16 && b.length == 4 && isV4Mapped(a)) {
                    return containsMapped(b);
                } else {
                    return false;
                }
            }
            int bits = prefix;
            for (int i = 0; i < a.length && bits > 0; i++) {
                int mask = bits >= 8 ? 0xff : (0xff << (8 - bits)) & 0xff;
                if ((a[i] & mask) != (b[i] & mask)) {
                    return false;
                }
                bits -= 8;
            }
            return true;
        }

        private boolean containsMapped(byte[] v4) {
            byte[] mapped = new byte[16];
            mapped[10] = (byte) 0xff;
            mapped[11] = (byte) 0xff;
            System.arraycopy(v4, 0, mapped, 12, 4);
            return contains(mapped);
        }
    }

    static boolean isV4Mapped(byte[] b) {
        if (b.length != 16) return false;
        for (int i = 0; i < 10; i++) if (b[i] != 0) return false;
        return b[10] == (byte) 0xff && b[11] == (byte) 0xff;
    }

    /** net.ParseIP: dotted IPv4 (no leading zeros) or IPv6 without a zone. Null when invalid. */
    public static byte[] parse(String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        if (s.indexOf(':') < 0) {
            return parseV4(s);
        }
        if (s.indexOf('%') >= 0 || s.indexOf('[') >= 0) {
            return null;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(Character.digit(c, 16) >= 0 || c == ':' || c == '.')) {
                return null;
            }
        }
        try {
            InetAddress a = InetAddress.ofLiteral(s);
            byte[] bytes = a.getAddress();
            if (bytes.length == 4) {
                byte[] mapped = new byte[16];
                mapped[10] = (byte) 0xff;
                mapped[11] = (byte) 0xff;
                System.arraycopy(bytes, 0, mapped, 12, 4);
                return mapped;
            }
            return bytes;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static byte[] parseV4(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3 || (p.length() > 1 && p.charAt(0) == '0')) {
                return null;
            }
            int v = 0;
            for (int j = 0; j < p.length(); j++) {
                char c = p.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                v = v * 10 + (c - '0');
            }
            if (v > 255) {
                return null;
            }
            out[i] = (byte) v;
        }
        return out;
    }

    /** net.IP.String. */
    public static String format(byte[] ip) {
        if (ip.length == 16 && isV4Mapped(ip)) {
            ip = java.util.Arrays.copyOfRange(ip, 12, 16);
        }
        if (ip.length == 4) {
            return (ip[0] & 0xff) + "." + (ip[1] & 0xff) + "." + (ip[2] & 0xff) + "." + (ip[3] & 0xff);
        }
        int[] words = new int[8];
        for (int i = 0; i < 8; i++) {
            words[i] = ((ip[2 * i] & 0xff) << 8) | (ip[2 * i + 1] & 0xff);
        }
        int bestStart = -1, bestLen = 0;
        for (int i = 0; i < 8; ) {
            if (words[i] == 0) {
                int j = i;
                while (j < 8 && words[j] == 0) j++;
                if (j - i > bestLen && j - i >= 2) {
                    bestStart = i;
                    bestLen = j - i;
                }
                i = j;
            } else {
                i++;
            }
        }
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == bestStart) {
                b.append("::");
                i += bestLen - 1;
                continue;
            }
            if (!b.isEmpty() && b.charAt(b.length() - 1) != ':') {
                b.append(':');
            }
            b.append(Integer.toHexString(words[i]));
        }
        return b.toString();
    }

    public static String format(InetAddress address) {
        return format(address.getAddress());
    }

    /** gin's SetTrustedProxies: each entry an IP (a host network) or a CIDR. */
    public static List<Net> parseNets(List<String> entries) {
        List<Net> nets = new ArrayList<>();
        for (String e : entries) {
            Net n = parseNet(e);
            if (n == null) {
                throw new IllegalArgumentException("\"" + e + "\" is not an IP address or CIDR range");
            }
            nets.add(n);
        }
        return nets;
    }

    public static Net parseNet(String e) {
        int slash = e.indexOf('/');
        if (slash >= 0) {
            byte[] ip = parse(e.substring(0, slash));
            if (ip == null) {
                return null;
            }
            String bits = e.substring(slash + 1);
            if (bits.isEmpty() || bits.length() > 3 || !bits.chars().allMatch(Character::isDigit)) {
                return null;
            }
            int prefix = Integer.parseInt(bits);
            boolean v4 = e.indexOf(':') < 0;
            if (v4) {
                ip = ip.length == 16 ? java.util.Arrays.copyOfRange(ip, 12, 16) : ip;
                if (prefix > 32) return null;
            } else if (prefix > 128) {
                return null;
            }
            return new Net(ip, prefix);
        }
        byte[] ip = parse(e);
        if (ip == null) {
            return null;
        }
        if (e.indexOf(':') < 0) {
            return new Net(ip, 32);
        }
        return new Net(ip, 128);
    }

    public static boolean containsAny(List<Net> nets, byte[] ip) {
        for (Net n : nets) {
            if (n.contains(ip)) {
                return true;
            }
        }
        return false;
    }
}
