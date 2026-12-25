package com.tracewayapp.traceway.net;

import com.tracewayapp.traceway.util.IpAddresses;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.StandardConstants;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/** crypto/tls's client side: the handshake, with Go's verification and Go's error texts. */
public final class Tls {
    private Tls() {}

    /** The part of {@code tls.Config} the server uses. */
    public record Config(boolean skipVerify, List<String> protocols) {
        public static final Config DEFAULT = new Config(false, List.of());
    }

    /** A connection after its handshake and the certificate the server presented. */
    public record Connection(SSLSocket socket, X509Certificate peer) {}

    private static final String NOT_TLS = "tls: first record does not look like a TLS handshake";

    /** Whether a failed handshake is a server that answered in plain HTTP. */
    static boolean answeredInPlainHttp(NetException e, Socket raw) {
        return e.getMessage().equals(NOT_TLS) && raw instanceof WireSocket wire && wire.head().equals("HTTP/");
    }

    private static final Map<String, String> ALERTS = Map.ofEntries(
            Map.entry("close_notify", "close notify"), Map.entry("unexpected_message", "unexpected message"),
            Map.entry("bad_record_mac", "bad record MAC"), Map.entry("decryption_failed", "decryption failed"),
            Map.entry("record_overflow", "record overflow"), Map.entry("handshake_failure", "handshake failure"),
            Map.entry("bad_certificate", "bad certificate"), Map.entry("unsupported_certificate", "unsupported certificate"),
            Map.entry("certificate_revoked", "revoked certificate"), Map.entry("certificate_expired", "expired certificate"),
            Map.entry("certificate_unknown", "unknown certificate"), Map.entry("illegal_parameter", "illegal parameter"),
            Map.entry("unknown_ca", "unknown certificate authority"), Map.entry("access_denied", "access denied"),
            Map.entry("decode_error", "error decoding message"), Map.entry("decrypt_error", "error decrypting message"),
            Map.entry("export_restriction", "export restriction"),
            Map.entry("protocol_version", "protocol version not supported"),
            Map.entry("insufficient_security", "insufficient security level"), Map.entry("internal_error", "internal error"),
            Map.entry("inappropriate_fallback", "inappropriate fallback"), Map.entry("user_canceled", "user canceled"),
            Map.entry("no_renegotiation", "no renegotiation"), Map.entry("missing_extension", "missing extension"),
            Map.entry("unsupported_extension", "unsupported extension"),
            Map.entry("certificate_unobtainable", "certificate unobtainable"),
            Map.entry("unrecognized_name", "unrecognized name"),
            Map.entry("bad_certificate_status_response", "bad certificate status response"),
            Map.entry("bad_certificate_hash_value", "bad certificate hash value"),
            Map.entry("unknown_psk_identity", "unknown PSK identity"), Map.entry("certificate_required", "certificate required"),
            Map.entry("no_application_protocol", "no application protocol"));

    /**
     * For clients that do their own handshake: accepts what the system trusts, as every Go program does, and not what the
     * Java runtime brings along.
     */
    public static SSLContext systemContext() {
        return trusting(Roots.system());
    }

    static SSLContext trusting(List<X509Certificate> roots) {
        try {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            for (X509Certificate root : roots) {
                store.setCertificateEntry(Integer.toString(store.size()), root);
            }
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trust.getTrustManagers(), null);
            return context;
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("TLS is unavailable", e);
        }
    }

    /**
     * Runs the handshake over a connected socket. {@code serverName} is what the certificate must be valid for; it
     * is sent as SNI unless it is an IP address.
     */
    public static Connection handshake(CallContext ctx, Socket raw, String serverName, Config config) throws NetException {
        Verifier verifier = new Verifier(serverName, config.skipVerify());
        if (raw instanceof WireSocket wire) {
            wire.forgetHead();
        }
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {verifier}, null);
            SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(raw, serverName, raw.getPort(), true);
            SSLParameters params = socket.getSSLParameters();
            params.setServerNames(sni(serverName));
            if (!config.protocols().isEmpty()) {
                params.setApplicationProtocols(config.protocols().toArray(String[]::new));
            }
            socket.setSSLParameters(params);
            socket.startHandshake();
            return new Connection(socket, verifier.leaf);
        } catch (IOException e) {
            CallContext.closeQuietly(raw);
            throw new NetException(ctx.failure() != null ? ctx.failure() : describe(e), e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TLS is unavailable", e);
        }
    }

    private static List<SNIServerName> sni(String host) {
        String name = host.replaceAll("\\.+$", "");
        if (name.isEmpty() || name.indexOf(':') >= 0 || IpAddresses.parse(name) != null) {
            return List.of();
        }
        try {
            return List.of(new SNIHostName(name));
        } catch (IllegalArgumentException e) {
            // Names JSSE refuses, such as one with an underscore, still go out as Go sends them.
            return List.of(new RawHostName(name));
        }
    }

    private static final class RawHostName extends SNIServerName {
        RawHostName(String name) {
            super(StandardConstants.SNI_HOST_NAME, name.getBytes(StandardCharsets.US_ASCII));
        }
    }

    /** Go's text for a failure of the TLS layer, during or after the handshake. */
    static String describe(IOException e) {
        boolean truncated = false;
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof CertificateVerifier.RefusedException refused) {
                return "tls: failed to verify certificate: " + refused.getMessage();
            }
            if (t instanceof NetException n) {
                return n.getMessage();
            }
            truncated |= t instanceof EOFException;
        }
        String message = String.valueOf(e.getMessage());
        String alert = "Received fatal alert: ";
        if (message.contains(alert)) {
            String name = message.substring(message.indexOf(alert) + alert.length()).trim();
            return "remote error: tls: " + ALERTS.getOrDefault(name, name.replace('_', ' '));
        }
        if (message.contains("Unsupported or unrecognized SSL message")) {
            return NOT_TLS;
        }
        if (truncated || message.contains("terminated the handshake")) {
            return "EOF";
        }
        if (message.contains("not accepted by client preferences") || message.contains("protocol version")) {
            return "tls: server selected unsupported protocol version";
        }
        return "tls: " + message;
    }

    private static final class Verifier extends X509ExtendedTrustManager {
        private final String serverName;
        private final boolean skip;
        private volatile X509Certificate leaf;

        Verifier(String serverName, boolean skip) {
            this.serverName = serverName;
            this.skip = skip;
        }

        private void check(X509Certificate[] chain) throws CertificateException {
            leaf = chain[0];
            if (!skip) {
                new CertificateVerifier(Roots.system(), Instant.now()).verify(chain, serverName);
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            check(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            check(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            check(chain);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            throw new CertificateException("client certificates are not used");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            throw new CertificateException("client certificates are not used");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("client certificates are not used");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
