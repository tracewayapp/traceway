package com.tracewayapp.traceway.sdkconfig.opamp;

import com.google.protobuf.CodedOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** Writes one protobuf message field by field. As proto3 does, a scalar field holding its zero value is left out. */
final class ProtoWriter {
    private interface Field {
        void write(CodedOutputStream out) throws IOException;
    }

    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    private ProtoWriter append(Field field) {
        try {
            CodedOutputStream out = CodedOutputStream.newInstance(bytes);
            field.write(out);
            out.flush();
            return this;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    ProtoWriter number(int field, long value) {
        return value == 0 ? this : append(out -> out.writeUInt64(field, value));
    }

    ProtoWriter bytes(int field, byte[] value) {
        return value.length == 0 ? this : append(out -> out.writeByteArray(field, value));
    }

    ProtoWriter text(int field, String value) {
        return bytes(field, value.getBytes(StandardCharsets.UTF_8));
    }

    /** A nested message, written even when it is empty: its presence means something. */
    ProtoWriter message(int field, ProtoWriter value) {
        return append(out -> out.writeByteArray(field, value.toByteArray()));
    }

    byte[] toByteArray() {
        return bytes.toByteArray();
    }
}
