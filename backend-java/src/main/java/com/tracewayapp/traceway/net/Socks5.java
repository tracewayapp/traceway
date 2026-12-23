package com.tracewayapp.traceway.net;

import com.tracewayapp.traceway.http.IpAddresses;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** net/http's SOCKS5 client. The proxy resolves the destination name, for {@code socks5} and {@code socks5h} alike. */
final class Socks5 {
    private Socks5() {}

    private static final int VERSION = 5;
    private static final int NO_AUTH = 0;
    private static final int USER_PASSWORD = 2;
    private static final int NONE_ACCEPTABLE = 0xff;

    static void connect(Socket proxy, Url.User user, HostPort target) throws NetException {
        try {
            negotiate(proxy.getInputStream(), proxy.getOutputStream(), user, target);
        } catch (IOException e) {
            throw new NetException("socks connect tcp " + new HostPort(Dialer.display(proxy.getInetAddress()), proxy.getPort())
                    + "->" + target + ": " + NetException.text(e), e);
        }
    }

    private static void negotiate(InputStream in, OutputStream out, Url.User user, HostPort target) throws IOException {
        out.write(user == null ? new byte[] {VERSION, 1, NO_AUTH} : new byte[] {VERSION, 2, NO_AUTH, USER_PASSWORD});
        byte[] choice = read(in, 2);
        requireVersion(choice[0]);
        int method = choice[1] & 0xff;
        if (method == NONE_ACCEPTABLE) {
            throw new NetException("no acceptable authentication methods");
        }
        if (user != null && method == USER_PASSWORD) {
            authenticate(in, out, user);
        } else if (user != null && method != NO_AUTH) {
            throw new NetException("unsupported authentication method " + method);
        }
        out.write(request(target));

        byte[] reply = read(in, 4);
        requireVersion(reply[0]);
        if (reply[1] != 0) {
            throw new NetException("unknown error " + reason(reply[1] & 0xff));
        }
        if (reply[2] != 0) {
            throw new NetException("non-zero reserved field");
        }
        int kind = reply[3] & 0xff;
        int bound = switch (kind) {
            case 1 -> 4;
            case 4 -> 16;
            case 3 -> read(in, 1)[0] & 0xff;
            default -> throw new NetException("unknown address type " + kind);
        };
        read(in, bound + 2);
    }

    private static void requireVersion(byte version) throws NetException {
        if (version != VERSION) {
            throw new NetException("unexpected protocol version " + (version & 0xff));
        }
    }

    private static void authenticate(InputStream in, OutputStream out, Url.User user) throws IOException {
        byte[] name = user.name().getBytes(StandardCharsets.UTF_8);
        byte[] password = (user.password() == null ? "" : user.password()).getBytes(StandardCharsets.UTF_8);
        if (name.length == 0 || name.length > 255 || password.length > 255) {
            throw new NetException("invalid username/password");
        }
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(1);
        b.write(name.length);
        b.writeBytes(name);
        b.write(password.length);
        b.writeBytes(password);
        out.write(b.toByteArray());
        byte[] answer = read(in, 2);
        if (answer[0] != 1) {
            throw new NetException("invalid username/password version");
        }
        if (answer[1] != 0) {
            throw new NetException("username/password authentication failed");
        }
    }

    private static byte[] request(HostPort target) throws NetException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.writeBytes(new byte[] {VERSION, 1, 0});
        byte[] ip = IpAddresses.parse(target.host());
        if (ip != null) {
            b.write(ip.length == 4 ? 1 : 4);
            b.writeBytes(ip);
        } else {
            byte[] name = target.host().getBytes(StandardCharsets.UTF_8);
            if (name.length > 255) {
                throw new NetException("FQDN too long");
            }
            b.write(3);
            b.write(name.length);
            b.writeBytes(name);
        }
        b.write(target.portNumber() >> 8);
        b.write(target.portNumber());
        return b.toByteArray();
    }

    private static byte[] read(InputStream in, int n) throws IOException {
        byte[] b = in.readNBytes(n);
        if (b.length < n) {
            if (b.length == 0) {
                throw new NetException("EOF");
            }
            throw new EOFException();
        }
        return b;
    }

    private static String reason(int code) {
        return switch (code) {
            case 1 -> "general SOCKS server failure";
            case 2 -> "connection not allowed by ruleset";
            case 3 -> "network unreachable";
            case 4 -> "host unreachable";
            case 5 -> "connection refused";
            case 6 -> "TTL expired";
            case 7 -> "command not supported";
            case 8 -> "address type not supported";
            default -> "unknown code: " + code;
        };
    }
}
