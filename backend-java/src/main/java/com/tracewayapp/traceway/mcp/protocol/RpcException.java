package com.tracewayapp.traceway.mcp.protocol;

import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.json.OmitEmpty;

import java.util.List;

/** A request that is answered with a JSON-RPC error. */
final class RpcException extends Exception {
    static final int INVALID_REQUEST = -32600;
    static final int METHOD_NOT_FOUND = -32601;
    static final int INVALID_PARAMS = -32602;
    static final int INTERNAL = -32603;
    static final int HEADER_MISMATCH = -32020;
    static final int UNSUPPORTED_VERSION = -32022;

    /** What accompanies {@link #UNSUPPORTED_VERSION}. */
    record VersionData(List<String> supported, String requested) {}

    record Error(long code, String message, @OmitEmpty @Nullable Object data) {}

    private final transient Error error;

    RpcException(int code, String message) {
        this(code, message, null);
    }

    RpcException(int code, String message, Object data) {
        super(message, null, false, false);
        this.error = new Error(code, message, data);
    }

    Error error() {
        return error;
    }
}
