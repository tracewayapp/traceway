package com.tracewayapp.traceway.net;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;

/**
 * A connected socket whose failed reads and writes are reported as Go's {@code *net.OpError} writes them, with both
 * endpoints. It keeps the first bytes it received, because net/http tells a plain HTTP answer on a TLS connection
 * apart from any other failed handshake. TLS and tunnels are layered on top of it.
 */
public final class WireSocket extends Socket {
    private static final int HEAD = 5;

    private final Socket socket;
    private final CallContext ctx;
    private final byte[] head = new byte[HEAD];
    private int headLength;

    WireSocket(Socket socket, CallContext ctx) {
        this.socket = socket;
        this.ctx = ctx;
    }

    /** The first bytes received, at most five. */
    String head() {
        return new String(head, 0, headLength, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** Starts over with the next bytes: what follows belongs to another protocol layer. */
    void forgetHead() {
        headLength = 0;
    }

    private NetException failure(String op, IOException e) {
        if (e instanceof NetException n) {
            return n;
        }
        String reason = ctx.failure() != null ? "i/o timeout" : NetException.errno(e);
        String detail = reason.equals("i/o timeout") || reason.startsWith("use of closed") ? reason : op + ": " + reason;
        return new NetException(op + " tcp " + endpoint(getLocalSocketAddress()) + "->" + endpoint(getRemoteSocketAddress())
                + ": " + detail, e);
    }

    private static String endpoint(SocketAddress a) {
        return a instanceof InetSocketAddress i && i.getAddress() != null
                ? new HostPort(Dialer.display(i.getAddress()), i.getPort()).toString()
                : "";
    }

    @Override
    public InputStream getInputStream() throws IOException {
        return new FilterInputStream(socket.getInputStream()) {
            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n;
                try {
                    n = in.read(b, off, len);
                } catch (IOException e) {
                    throw failure("read", e);
                }
                for (int i = 0; i < n && headLength < HEAD; i++) {
                    head[headLength++] = b[off + i];
                }
                return n;
            }

            @Override
            public void close() throws IOException {
                WireSocket.this.close();
            }
        };
    }

    @Override
    public OutputStream getOutputStream() throws IOException {
        return new FilterOutputStream(socket.getOutputStream()) {
            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                try {
                    out.write(b, off, len);
                } catch (IOException e) {
                    throw failure("write", e);
                }
            }

            @Override
            public void close() throws IOException {
                WireSocket.this.close();
            }
        };
    }

    @Override
    public void close() throws IOException {
        ctx.release(socket);
        socket.close();
    }

    @Override
    public InetAddress getInetAddress() {
        return socket.getInetAddress();
    }

    @Override
    public InetAddress getLocalAddress() {
        return socket.getLocalAddress();
    }

    @Override
    public int getPort() {
        return socket.getPort();
    }

    @Override
    public int getLocalPort() {
        return socket.getLocalPort();
    }

    @Override
    public SocketAddress getRemoteSocketAddress() {
        return socket.getRemoteSocketAddress();
    }

    @Override
    public SocketAddress getLocalSocketAddress() {
        return socket.getLocalSocketAddress();
    }

    @Override
    public boolean isConnected() {
        return socket.isConnected();
    }

    @Override
    public boolean isBound() {
        return socket.isBound();
    }

    @Override
    public boolean isClosed() {
        return socket.isClosed();
    }

    @Override
    public boolean isInputShutdown() {
        return socket.isInputShutdown();
    }

    @Override
    public boolean isOutputShutdown() {
        return socket.isOutputShutdown();
    }

    @Override
    public void shutdownInput() throws IOException {
        socket.shutdownInput();
    }

    @Override
    public void shutdownOutput() throws IOException {
        socket.shutdownOutput();
    }

    @Override
    public void setSoTimeout(int timeout) throws SocketException {
        socket.setSoTimeout(timeout);
    }

    @Override
    public int getSoTimeout() throws SocketException {
        return socket.getSoTimeout();
    }

    @Override
    public void setSoLinger(boolean on, int linger) throws SocketException {
        socket.setSoLinger(on, linger);
    }

    @Override
    public int getSoLinger() throws SocketException {
        return socket.getSoLinger();
    }

    @Override
    public void setTcpNoDelay(boolean on) throws SocketException {
        socket.setTcpNoDelay(on);
    }

    @Override
    public boolean getTcpNoDelay() throws SocketException {
        return socket.getTcpNoDelay();
    }
}
