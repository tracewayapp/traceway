package com.tracewayapp.traceway.services.clientmetrics;

import java.util.Map;
import java.util.SortedMap;

/** The identity of a dimension set: its entries in key order. */
final class Dimensions {
    private Dimensions() {}

    static String canonical(SortedMap<String, String> dims) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> dim : dims.entrySet()) {
            if (!out.isEmpty()) {
                out.append('\u001f');
            }
            out.append(dim.getKey()).append('=').append(dim.getValue());
        }
        return out.toString();
    }

    /** 64-bit FNV-1a, so a series set holds one long per series and not its text. */
    static long hash(String canonical) {
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < canonical.length(); i++) {
            hash = (hash ^ canonical.charAt(i)) * 0x100000001b3L;
        }
        return hash;
    }
}
