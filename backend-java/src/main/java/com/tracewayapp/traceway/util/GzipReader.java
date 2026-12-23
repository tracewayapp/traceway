package com.tracewayapp.traceway.util;

import java.io.IOException;
import java.io.InputStream;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Reads a gzip stream of one or more members, with the error texts of Go's {@code compress/gzip}. The JDK's stream asks
 * {@code available()} whether another member follows, which a network stream cannot answer.
 */
public final class GzipReader extends InputStream {
    private static final int HEADER_CRC = 1 << 1;
    private static final int EXTRA = 1 << 2;
    private static final int NAME = 1 << 3;
    private static final int COMMENT = 1 << 4;

    /** Bytes that are not gzip, or do not match their checksum. */
    public static final class GzipException extends IOException {
        GzipException(String message) {
            super(message);
        }
    }

    private final InputStream in;
    private final byte[] input = new byte[8 << 10];
    private int position;
    private int end;
    private final Inflater inflater = new Inflater(true);
    private final CRC32 checksum = new CRC32();
    private boolean finished;

    /** Reads the first header, so a body that is not gzip fails here. */
    public GzipReader(InputStream in) throws IOException {
        this.in = in;
        if (!readHeader()) {
            throw new GzipException("EOF");
        }
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] target, int offset, int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        while (!finished) {
            int count = inflate(target, offset, length);
            if (count > 0) {
                checksum.update(target, offset, count);
                return count;
            }
            if (inflater.finished()) {
                position = end - inflater.getRemaining();
                checkTrailer();
                finished = !readHeader();
            } else if (inflater.needsInput()) {
                if (!fill()) {
                    throw new GzipException("unexpected EOF");
                }
                inflater.setInput(input, position, end - position);
            } else {
                throw corrupt();
            }
        }
        return -1;
    }

    private int inflate(byte[] target, int offset, int length) throws IOException {
        try {
            return inflater.inflate(target, offset, length);
        } catch (DataFormatException e) {
            throw corrupt();
        }
    }

    private GzipException corrupt() {
        return new GzipException("flate: corrupt input before offset " + inflater.getBytesRead());
    }

    private void checkTrailer() throws IOException {
        if (readInt() != (int) checksum.getValue() || readInt() != (int) inflater.getBytesWritten()) {
            throw new GzipException("gzip: invalid checksum");
        }
    }

    private int readInt() throws IOException {
        return next() | next() << 8 | next() << 16 | next() << 24;
    }

    /** False at the end of the stream. */
    private boolean readHeader() throws IOException {
        if (position == end && !fill()) {
            return false;
        }
        if (next() != 0x1f || next() != 0x8b || next() != 8) {
            throw new GzipException("gzip: invalid header");
        }
        int flags = next();
        skip(6);
        if ((flags & EXTRA) != 0) {
            skip(next() | next() << 8);
        }
        if ((flags & NAME) != 0) {
            skipText();
        }
        if ((flags & COMMENT) != 0) {
            skipText();
        }
        if ((flags & HEADER_CRC) != 0) {
            skip(2);
        }
        checksum.reset();
        inflater.reset();
        inflater.setInput(input, position, end - position);
        return true;
    }

    private void skip(int count) throws IOException {
        for (int i = 0; i < count; i++) {
            next();
        }
    }

    private void skipText() throws IOException {
        while (next() != 0) {
            // Up to and including the terminating zero.
        }
    }

    private int next() throws IOException {
        if (position == end && !fill()) {
            throw new GzipException("unexpected EOF");
        }
        return input[position++] & 0xff;
    }

    private boolean fill() throws IOException {
        position = 0;
        end = 0;
        int count = in.read(input, 0, input.length);
        if (count <= 0) {
            return false;
        }
        end = count;
        return true;
    }

    @Override
    public void close() {
        inflater.end();
    }
}
