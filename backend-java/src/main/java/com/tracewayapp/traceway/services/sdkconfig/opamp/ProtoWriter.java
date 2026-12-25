package com.tracewayapp.traceway.services.sdkconfig.opamp;

import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** Writes one protobuf message field by field. As proto3 does, a scalar field holding its zero value is left out. */
public final class ProtoWriter {
    private interface Field {
        void write(CodedOutputStream out) throws IOException;
    }

    private static final int BUFFER_BYTES = 128;

    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final CodedOutputStream out = CodedOutputStream.newInstance(bytes, BUFFER_BYTES);

    private ProtoWriter append(Field field) {
        try {
            field.write(out);
            return this;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public ProtoWriter number(int field, long value) {
        return value == 0 ? this : append(out -> out.writeUInt64(field, value));
    }

    /** A repeated number, packed. */
    public ProtoWriter numbers(int field, long... values) {
        ProtoWriter packed = new ProtoWriter();
        for (long value : values) {
            packed.append(out -> out.writeUInt64NoTag(value));
        }
        return bytes(field, packed.toByteArray());
    }

    public ProtoWriter bytes(int field, byte[] value) {
        return value.length == 0 ? this : append(out -> out.writeByteArray(field, value));
    }

    public ProtoWriter text(int field, String value) {
        return bytes(field, value.getBytes(StandardCharsets.UTF_8));
    }

    /** One of a repeated text field, where an empty text counts too. */
    public ProtoWriter repeatedText(int field, String value) {
        return append(out -> out.writeString(field, value));
    }

    /** A nested message, written even when it is empty: its presence means something. */
    public ProtoWriter message(int field, ProtoWriter value) {
        return append(out -> out.writeByteArray(field, value.toByteArray()));
    }

    public byte[] toByteArray() {
        append(CodedOutputStream::flush);
        return bytes.toByteArray();
    }
}
