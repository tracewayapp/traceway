package com.tracewayapp.traceway.net;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The roots crypto/x509 trusts on Linux: SSL_CERT_FILE or the first bundle that exists, plus every file of
 * SSL_CERT_DIR (colon separated) or of the usual directories.
 */
final class Roots {
    private Roots() {}

    private static final List<String> BUNDLES = List.of("/etc/ssl/certs/ca-certificates.crt",
            "/etc/pki/tls/certs/ca-bundle.crt", "/etc/ssl/ca-bundle.pem", "/etc/pki/tls/cacert.pem",
            "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem", "/etc/ssl/cert.pem");
    private static final String DIRECTORIES = "/etc/ssl/certs:/etc/pki/tls/certs";
    private static final String BEGIN = "-----BEGIN CERTIFICATE-----";
    private static final String END = "-----END CERTIFICATE-----";

    private static final class System {
        private static final List<X509Certificate> CERTIFICATES =
                load(java.lang.System.getenv("SSL_CERT_FILE"), java.lang.System.getenv("SSL_CERT_DIR"));
    }

    static List<X509Certificate> system() {
        return System.CERTIFICATES;
    }

    static List<X509Certificate> load(String file, String directories) {
        Set<X509Certificate> roots = new LinkedHashSet<>();
        for (String bundle : file == null || file.isEmpty() ? BUNDLES : List.of(file)) {
            byte[] pem = read(Path.of(bundle));
            if (pem != null) {
                roots.addAll(parse(pem));
                break;
            }
        }
        for (String dir : (directories == null || directories.isEmpty() ? DIRECTORIES : directories).split(":")) {
            for (Path p : files(Path.of(dir))) {
                byte[] pem = read(p);
                if (pem != null) {
                    roots.addAll(parse(pem));
                }
            }
        }
        return List.copyOf(roots);
    }

    /** The directory's entries, without the hash links OpenSSL makes to files of the same directory. */
    private static List<Path> files(Path dir) {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path p : entries) {
                boolean sameDirectoryLink = Files.isSymbolicLink(p) && !Files.readSymbolicLink(p).toString().contains("/");
                if (!sameDirectoryLink) {
                    files.add(p);
                }
            }
        } catch (IOException e) {
            return files;
        }
        return files;
    }

    private static byte[] read(Path p) {
        try {
            return Files.readAllBytes(p);
        } catch (IOException e) {
            return null;
        }
    }

    /** {@code AppendCertsFromPEM}: every certificate that parses. */
    static List<X509Certificate> parse(byte[] pem) {
        List<X509Certificate> out = new ArrayList<>();
        String text = new String(pem, StandardCharsets.ISO_8859_1);
        for (int at = text.indexOf(BEGIN); at >= 0; at = text.indexOf(BEGIN, at)) {
            int end = text.indexOf(END, at);
            if (end < 0) {
                break;
            }
            try {
                byte[] der = Base64.getMimeDecoder().decode(text.substring(at + BEGIN.length(), end));
                out.add((X509Certificate) CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(der)));
            } catch (CertificateException | IllegalArgumentException e) {
                // One bad block does not take the rest of the bundle with it.
            }
            at = end;
        }
        return out;
    }
}
