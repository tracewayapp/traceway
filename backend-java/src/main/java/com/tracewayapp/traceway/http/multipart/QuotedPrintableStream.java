package com.tracewayapp.traceway.http.multipart;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/** Decodes quoted-printable as Go's {@code mime/quotedprintable}: a {@code =} that escapes nothing stands for itself. */
final class QuotedPrintableStream extends InputStream {
    private static final int MAX_LINE = 4096;

    private final ByteScanner lines;
    private byte[] line = new byte[0];
    private int at;
    private boolean ended;

    QuotedPrintableStream(InputStream in) {
        this.lines = new ByteScanner(in);
    }

    @Override
    public int read() throws IOException {
        while (at == line.length) {
            if (ended) {
                return -1;
            }
            nextLine();
        }
        byte b = line[at];
        if (b == '=') {
            int escaped = Hex.pair(line, at + 1);
            if (escaped >= 0) {
                at += 3;
                return escaped;
            }
            if (at + 1 == line.length || line[at + 1] == '\r' || line[at + 1] == '\n') {
                throw new MultipartException("quotedprintable: invalid escape");
            }
        } else if (b >= 0 && (b < ' ' || b > '~') && b != '\t' && b != '\r' && b != '\n') {
            throw new MultipartException("quotedprintable: invalid unescaped byte");
        }
        at++;
        return b & 0xff;
    }

    @Override
    public int read(byte[] target, int offset, int length) throws IOException {
        int count = 0;
        for (int b; count < length && (b = read()) >= 0; count++) {
            target[offset + count] = (byte) b;
        }
        return count == 0 && length > 0 ? -1 : count;
    }

    private void nextLine() throws IOException {
        byte[] whole = lines.line(MAX_LINE);
        if (whole == null) {
            throw new MultipartException("quotedprintable: line too long");
        }
        ended = whole.length == 0 || whole[whole.length - 1] != '\n';
        int kept = whole.length;
        while (kept > 0 && " \t\r\n".indexOf(whole[kept - 1]) >= 0) {
            kept--;
        }
        at = 0;
        if (kept > 0 && whole[kept - 1] == '=') {
            requireLineEnd(whole, kept);
            line = Arrays.copyOf(whole, kept - 1);
            return;
        }
        String newline = ended ? "" : whole.length > 1 && whole[whole.length - 2] == '\r' ? "\r\n" : "\n";
        line = Arrays.copyOf(whole, kept + newline.length());
        for (int i = 0; i < newline.length(); i++) {
            line[kept + i] = (byte) newline.charAt(i);
        }
    }

    /** A {@code =} at the end of a line joins it with the next one; only spaces may come between it and the newline. */
    private void requireLineEnd(byte[] whole, int from) throws MultipartException {
        int end = from;
        while (end < whole.length && (whole[end] == ' ' || whole[end] == '\t')) {
            end++;
        }
        boolean joins = end < whole.length
                ? whole[end] == '\n' || (whole[end] == '\r' && end + 1 < whole.length && whole[end + 1] == '\n')
                : from > 1;
        if (!joins) {
            throw new MultipartException("quotedprintable: invalid bytes after =");
        }
    }
}
