package com.tracewayapp.traceway.http;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A Go {@code http.Header}: canonical keys ({@code textproto.CanonicalMIMEHeaderKey}), ordered values. */
public final class Headers {
    private final LinkedHashMap<String, List<String>> values = new LinkedHashMap<>();

    public String get(String name) {
        List<String> v = values.get(canonical(name));
        return v == null || v.isEmpty() ? "" : v.getFirst();
    }

    public List<String> values(String name) {
        List<String> v = values.get(canonical(name));
        return v == null ? List.of() : List.copyOf(v);
    }

    public boolean has(String name) {
        return values.containsKey(canonical(name));
    }

    public void set(String name, String value) {
        List<String> list = new ArrayList<>(1);
        list.add(value);
        values.put(canonical(name), list);
    }

    public void add(String name, String value) {
        values.computeIfAbsent(canonical(name), k -> new ArrayList<>(1)).add(value);
    }

    public void del(String name) {
        values.remove(canonical(name));
    }

    public void clear() {
        values.clear();
    }

    public Headers copy() {
        Headers h = new Headers();
        values.forEach((k, v) -> h.values.put(k, new ArrayList<>(v)));
        return h;
    }

    public void replaceWith(Headers other) {
        values.clear();
        other.values.forEach((k, v) -> values.put(k, new ArrayList<>(v)));
    }

    public Map<String, List<String>> asMap() {
        return values;
    }

    /** Go's textproto.CanonicalMIMEHeaderKey. */
    public static String canonical(String s) {
        boolean upper = true;
        boolean changed = false;
        char[] chars = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ' ' || c > 127 || !validHeaderFieldByte(c)) {
                return s;
            }
            char want = c;
            if (upper && c >= 'a' && c <= 'z') {
                want = (char) (c - 32);
            } else if (!upper && c >= 'A' && c <= 'Z') {
                want = (char) (c + 32);
            }
            if (want != c) {
                if (chars == null) {
                    chars = s.toCharArray();
                }
                chars[i] = want;
                changed = true;
            }
            upper = c == '-';
        }
        return changed ? new String(chars) : s;
    }

    private static boolean validHeaderFieldByte(char c) {
        return c > 32 && c < 127 && "\"(),/:;<=>?@[\\]{}".indexOf(c) < 0;
    }
}
