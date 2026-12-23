package com.tracewayapp.traceway.net;

/** A dial address: {@code net.JoinHostPort(host, port)}. An empty port is written as it is and dials port 0. */
public record HostPort(String host, String port) {
    public HostPort(String host, int port) {
        this(host, String.valueOf(port));
    }

    int portNumber() {
        return port.isEmpty() ? 0 : Integer.parseInt(port);
    }

    /** {@code net.SplitHostPort}, or null when the text is not a host and a port. */
    public static HostPort split(String s) {
        int colon = s.lastIndexOf(':');
        if (colon < 0) {
            return null;
        }
        String host = s.substring(0, colon);
        String port = s.substring(colon + 1);
        if (s.startsWith("[")) {
            if (s.indexOf(']') != colon - 1) {
                return null;
            }
            host = host.substring(1, host.length() - 1);
        } else if (host.indexOf(':') >= 0) {
            return null;
        }
        boolean bracketed = (host + port).chars().anyMatch(c -> c == '[' || c == ']');
        return bracketed ? null : new HostPort(host, port);
    }

    @Override
    public String toString() {
        return host.indexOf(':') >= 0 || host.indexOf('%') >= 0 ? "[" + host + "]:" + port : host + ":" + port;
    }
}
