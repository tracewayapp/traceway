package com.tracewayapp.traceway.symbolication.binary;

/** The xxHash64 checksum with seed 0, which Zstandard frames end with. */
final class XxHash64 {
    private static final long P1 = 0x9E3779B185EBCA87L;
    private static final long P2 = 0xC2B2AE3D27D4EB4FL;
    private static final long P3 = 0x165667B19E3779F9L;
    private static final long P4 = 0x85EBCA77C2B2AE63L;
    private static final long P5 = 0x27D4EB2F165667C5L;

    private XxHash64() {}

    static long hash(Bytes data) {
        int length = data.length();
        int at = 0;
        long hash;
        if (length < 32) {
            hash = P5;
        } else {
            long a = P1 + P2;
            long b = P2;
            long c = 0;
            long d = -P1;
            for (; length - at >= 32; at += 32) {
                a = round(a, data.int64(at));
                b = round(b, data.int64(at + 8));
                c = round(c, data.int64(at + 16));
                d = round(d, data.int64(at + 24));
            }
            hash = Long.rotateLeft(a, 1) + Long.rotateLeft(b, 7) + Long.rotateLeft(c, 12) + Long.rotateLeft(d, 18);
            hash = merge(merge(merge(merge(hash, a), b), c), d);
        }
        hash += length;
        for (; length - at >= 8; at += 8) {
            hash = Long.rotateLeft(hash ^ round(0, data.int64(at)), 27) * P1 + P4;
        }
        if (length - at >= 4) {
            hash = Long.rotateLeft(hash ^ data.uint32(at) * P1, 23) * P2 + P3;
            at += 4;
        }
        for (; at < length; at++) {
            hash = Long.rotateLeft(hash ^ data.uint8(at) * P5, 11) * P1;
        }
        hash = (hash ^ hash >>> 33) * P2;
        hash = (hash ^ hash >>> 29) * P3;
        return hash ^ hash >>> 32;
    }

    private static long round(long accumulator, long input) {
        return Long.rotateLeft(accumulator + input * P2, 31) * P1;
    }

    private static long merge(long hash, long accumulator) {
        return (hash ^ round(0, accumulator)) * P1 + P4;
    }
}
