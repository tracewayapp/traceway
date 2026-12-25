package com.tracewayapp.traceway.services.sdkconfig.opamp;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.ExtensionRegistryLite;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.WireFormat;
import io.opentelemetry.proto.common.v1.KeyValue;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The fields of an OpAMP {@code AgentToServer} message a poll is answered from; the rest is skipped. The attributes have
 * the wire shape of OTLP's, so they are read with those classes.
 */
final class AgentPoll {
    private static final long FLAG_REQUEST_INSTANCE_UID = 1;
    private static final long CAPABILITY_ACCEPTS_REMOTE_CONFIG = 2;
    private static final int STATUS_APPLIED = 1;

    /** The attributes a client describes itself with. */
    record Description(List<KeyValue> identifying, List<KeyValue> other) {}

    private byte[] instanceUid = {};
    private @Nullable Description description;
    private long capabilities;
    private long flags;
    private boolean disconnects;
    private byte[] appliedHash = {};
    private int remoteConfigStatus;

    private AgentPoll() {}

    static AgentPoll parse(byte[] message) throws IOException {
        AgentPoll poll = new AgentPoll();
        CodedInputStream in = CodedInputStream.newInstance(message);
        for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
            switch (tag) {
                case 1 << 3 | WireFormat.WIRETYPE_LENGTH_DELIMITED -> poll.instanceUid = in.readByteArray();
                case 3 << 3 | WireFormat.WIRETYPE_LENGTH_DELIMITED -> poll.readDescription(nested(in));
                case 4 << 3 | WireFormat.WIRETYPE_VARINT -> poll.capabilities = in.readUInt64();
                case 7 << 3 | WireFormat.WIRETYPE_LENGTH_DELIMITED -> poll.readRemoteConfigStatus(nested(in));
                case 9 << 3 | WireFormat.WIRETYPE_LENGTH_DELIMITED -> {
                    skipAll(nested(in));
                    poll.disconnects = true;
                }
                case 10 << 3 | WireFormat.WIRETYPE_VARINT -> poll.flags = in.readUInt64();
                default -> skip(in, tag);
            }
        }
        return poll;
    }

    private void readDescription(CodedInputStream in) throws IOException {
        if (description == null) {
            description = new Description(new ArrayList<>(), new ArrayList<>());
        }
        for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
            switch (tag) {
                case 1 << 3 | WireFormat.WIRETYPE_LENGTH_DELIMITED -> description.identifying.add(attribute(in));
                case 2 << 3 | WireFormat.WIRETYPE_LENGTH_DELIMITED -> description.other.add(attribute(in));
                default -> skip(in, tag);
            }
        }
    }

    private void readRemoteConfigStatus(CodedInputStream in) throws IOException {
        for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
            switch (tag) {
                case 1 << 3 | WireFormat.WIRETYPE_LENGTH_DELIMITED -> appliedHash = in.readByteArray();
                case 2 << 3 | WireFormat.WIRETYPE_VARINT -> remoteConfigStatus = in.readEnum();
                default -> skip(in, tag);
            }
        }
    }

    private static KeyValue attribute(CodedInputStream in) throws IOException {
        return in.readMessage(KeyValue.parser(), ExtensionRegistryLite.getEmptyRegistry());
    }

    private static CodedInputStream nested(CodedInputStream in) throws IOException {
        return CodedInputStream.newInstance(in.readByteArray());
    }

    private static void skipAll(CodedInputStream in) throws IOException {
        for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
            skip(in, tag);
        }
    }

    private static void skip(CodedInputStream in, int tag) throws IOException {
        if (!in.skipField(tag)) {
            throw new InvalidProtocolBufferException("proto: end group without a start");
        }
    }

    byte[] instanceUid() {
        return instanceUid;
    }

    /** Null when the client left it out, which OpAMP allows for what has not changed. */
    @Nullable Description description() {
        return description;
    }

    boolean asksForInstanceUid() {
        return (flags & FLAG_REQUEST_INSTANCE_UID) != 0;
    }

    boolean acceptsRemoteConfig() {
        return (capabilities & CAPABILITY_ACCEPTS_REMOTE_CONFIG) != 0;
    }

    boolean disconnects() {
        return disconnects;
    }

    /** The hash of the last document the client got. */
    byte[] lastConfigHash() {
        return appliedHash;
    }

    boolean hasAppliedConfig() {
        return remoteConfigStatus == STATUS_APPLIED;
    }
}
