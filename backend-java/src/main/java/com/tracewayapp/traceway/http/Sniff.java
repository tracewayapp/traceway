package com.tracewayapp.traceway.http;

import java.nio.charset.StandardCharsets;

/** A reduced {@code http.DetectContentType} for responses a handler wrote without a Content-Type. */
public final class Sniff {
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};

    private Sniff() {}

    public static String contentType(byte[] data) {
        int n = Math.min(data.length, 512);
        int i = 0;
        while (i < n && (data[i] == '\t' || data[i] == '\n' || data[i] == '\f' || data[i] == '\r' || data[i] == ' ')) {
            i++;
        }
        String head = new String(data, i, Math.min(n - i, 16), StandardCharsets.ISO_8859_1).toLowerCase();
        for (String tag : new String[] {"<!doctype html", "<html", "<head", "<script", "<iframe", "<h1", "<div", "<font",
                "<table", "<a", "<style", "<title", "<b", "<body", "<br", "<p", "<!--"}) {
            if (head.startsWith(tag) && head.length() > tag.length()
                    && (head.charAt(tag.length()) == ' ' || head.charAt(tag.length()) == '>')) {
                return "text/html; charset=utf-8";
            }
        }
        if (head.startsWith("<?xml")) {
            return "text/xml; charset=utf-8";
        }
        if (head.startsWith("%pdf-")) {
            return "application/pdf";
        }
        if (data.length >= 8 && java.util.Arrays.equals(data, 0, 8, PNG, 0, 8)) {
            return "image/png";
        }
        if (data.length >= 3 && (data[0] & 0xff) == 0xff && (data[1] & 0xff) == 0xd8 && (data[2] & 0xff) == 0xff) {
            return "image/jpeg";
        }
        if (data.length >= 2 && (data[0] & 0xff) == 0x1f && (data[1] & 0xff) == 0x8b) {
            return "application/x-gzip";
        }
        for (int j = 0; j < n; j++) {
            int b = data[j] & 0xff;
            if (b <= 0x08 || b == 0x0b || (b >= 0x0e && b <= 0x1a) || (b >= 0x1c && b <= 0x1f)) {
                return "application/octet-stream";
            }
        }
        return "text/plain; charset=utf-8";
    }
}
