package com.tracewayapp.traceway.net;

import com.tracewayapp.traceway.http.IpAddresses;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.util.GoQuote;

import java.security.GeneralSecurityException;
import java.security.SignatureException;
import java.security.cert.CertPathValidator;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateParsingException;
import java.security.cert.PKIXParameters;
import java.security.cert.PKIXReason;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** crypto/x509's {@code Certificate.Verify} for a server certificate: the same order of checks and the same texts. */
final class CertificateVerifier {
    private static final int MAX_SIGNATURE_CHECKS = 100;
    private static final String SERVER_AUTH = "1.3.6.1.5.5.7.3.1";
    private static final String ANY_USAGE = "2.5.29.37.0";

    /** A refused certificate; the message starts with {@code x509: }. */
    static final class RefusedException extends CertificateException {
        RefusedException(String message) {
            super("x509: " + message);
        }
    }

    private record Hint(String error, X509Certificate cert) {}

    private final List<X509Certificate> roots;
    private final Instant now;
    private int signatureChecks;

    CertificateVerifier(List<X509Certificate> roots, Instant now) {
        this.roots = roots;
        this.now = now;
    }

    void verify(X509Certificate[] presented, String serverName) throws RefusedException {
        X509Certificate leaf = presented[0];
        requireValid(leaf, Role.LEAF, List.of());
        verifyHostname(leaf, serverName);
        List<List<X509Certificate>> chains = roots.contains(leaf)
                ? List.of(List.of(leaf))
                : buildChains(leaf, List.of(leaf), Arrays.asList(presented).subList(1, presented.length));
        List<List<X509Certificate>> usable = chains.stream().filter(CertificateVerifier::allowsServerAuth).toList();
        if (usable.isEmpty()) {
            throw new RefusedException("certificate specifies an incompatible key usage");
        }
        if (usable.stream().allMatch(CertificateVerifier::violatesNameConstraints)) {
            throw new RefusedException("a root or intermediate certificate is not authorized to sign for this name: "
                    + GoQuote.quote(serverName) + " is not permitted by any constraint");
        }
    }

    // ---- validity --------------------------------------------------------------------------------------------

    private enum Role { LEAF, INTERMEDIATE, ROOT }

    private void requireValid(X509Certificate c, Role role, List<X509Certificate> chain) throws RefusedException {
        if (c.hasUnsupportedCriticalExtension()) {
            throw new RefusedException("unhandled critical extension");
        }
        Instant before = c.getNotBefore().toInstant();
        Instant after = c.getNotAfter().toInstant();
        if (now.isBefore(before) || now.isAfter(after)) {
            OffsetDateTime local = now.truncatedTo(ChronoUnit.SECONDS).atZone(ZoneId.systemDefault()).toOffsetDateTime();
            boolean early = now.isBefore(before);
            throw new RefusedException("certificate has expired or is not yet valid: current time " + GoJson.formatTime(local)
                    + (early ? " is before " : " is after ")
                    + GoJson.formatTime((early ? before : after).atOffset(ZoneOffset.UTC)));
        }
        if (role == Role.INTERMEDIATE && c.getBasicConstraints() < 0) {
            throw new RefusedException("certificate is not authorized to sign other certificates");
        }
        int pathLength = c.getBasicConstraints();
        if (pathLength >= 0 && chain.size() - 1 > pathLength) {
            throw new RefusedException("too many intermediates for path length constraint");
        }
    }

    // ---- chain -----------------------------------------------------------------------------------------------

    private List<List<X509Certificate>> buildChains(X509Certificate cert, List<X509Certificate> chain,
                                                    Collection<X509Certificate> intermediates) throws RefusedException {
        List<List<X509Certificate>> found = new ArrayList<>();
        Hint hint = null;
        RefusedException last = null;
        for (Role role : new Role[] {Role.ROOT, Role.INTERMEDIATE}) {
            for (X509Certificate parent : potentialParents(cert, role == Role.ROOT ? roots : intermediates)) {
                if (++signatureChecks > MAX_SIGNATURE_CHECKS) {
                    throw new RefusedException("signature check attempts limit reached while verifying certificate chain");
                }
                if (chain.contains(parent)) {
                    continue;
                }
                String unsigned = signatureProblem(cert, parent);
                if (unsigned != null) {
                    hint = hint == null ? new Hint(unsigned, parent) : hint;
                    continue;
                }
                last = null;
                try {
                    requireValid(parent, role, chain);
                } catch (RefusedException e) {
                    last = e;
                    hint = hint == null ? new Hint(e.getMessage(), parent) : hint;
                    continue;
                }
                List<X509Certificate> extended = new ArrayList<>(chain);
                extended.add(parent);
                if (role == Role.ROOT) {
                    found.add(extended);
                    continue;
                }
                try {
                    found.addAll(buildChains(parent, extended, intermediates));
                } catch (RefusedException e) {
                    last = e;
                }
            }
        }
        if (!found.isEmpty()) {
            return found;
        }
        if (last != null) {
            throw last;
        }
        throw new RefusedException("certificate signed by unknown authority" + (hint == null ? ""
                : " (possibly because of " + GoQuote.quote(hint.error())
                        + " while trying to verify candidate authority certificate " + GoQuote.quote(name(hint.cert())) + ")"));
    }

    private static List<X509Certificate> potentialParents(X509Certificate cert, Collection<X509Certificate> pool) {
        byte[] wanted = keyId(cert, "2.5.29.35");
        return pool.stream()
                .filter(p -> p.getSubjectX500Principal().equals(cert.getIssuerX500Principal()))
                .sorted(Comparator.comparingInt((X509Certificate p) -> {
                    byte[] offered = keyId(p, "2.5.29.14");
                    return Arrays.equals(offered, wanted) ? 0 : offered.length == 0 || wanted.length == 0 ? 1 : 2;
                }))
                .toList();
    }

    /** The key id bytes of a SubjectKeyIdentifier or AuthorityKeyIdentifier extension, empty when there is none. */
    private static byte[] keyId(X509Certificate cert, String oid) {
        byte[] octets = cert.getExtensionValue(oid);
        if (octets == null) {
            return new byte[0];
        }
        byte[] value = derContent(octets, 0);
        if (oid.equals("2.5.29.14")) {
            return derContent(value, 0);
        }
        byte[] sequence = derContent(value, 0);
        return sequence.length > 0 && (sequence[0] & 0xff) == 0x80 ? derContent(sequence, 0) : new byte[0];
    }

    private static byte[] derContent(byte[] der, int at) {
        if (der.length < at + 2) {
            return new byte[0];
        }
        int length = der[at + 1] & 0xff;
        int start = at + 2;
        if (length > 0x80) {
            int bytes = length - 0x80;
            length = 0;
            for (int i = 0; i < bytes && start < der.length; i++) {
                length = length << 8 | der[start++] & 0xff;
            }
        }
        return Arrays.copyOfRange(der, start, Math.min(der.length, start + length));
    }

    private static String signatureProblem(X509Certificate cert, X509Certificate parent) {
        boolean[] usage = parent.getKeyUsage();
        if (parent.getVersion() == 3 && parent.getBasicConstraints() < 0 || usage != null && !usage[5]) {
            return "x509: invalid signature: parent certificate cannot sign this kind of certificate";
        }
        String algorithm = cert.getSigAlgName().toUpperCase(Locale.ROOT);
        if (algorithm.startsWith("MD5") || algorithm.startsWith("MD2") || algorithm.startsWith("SHA1")) {
            int with = algorithm.indexOf("WITH");
            return "x509: cannot verify signature: insecure algorithm "
                    + (with < 0 ? algorithm : algorithm.substring(0, with) + "-" + algorithm.substring(with + 4));
        }
        try {
            cert.verify(parent.getPublicKey());
            return null;
        } catch (SignatureException | java.security.InvalidKeyException e) {
            return parent.getPublicKey().getAlgorithm().equals("RSA") ? "crypto/rsa: verification error"
                    : "x509: ECDSA verification failure";
        } catch (GeneralSecurityException e) {
            return "x509: cannot verify signature: algorithm unimplemented";
        }
    }

    private static String name(X509Certificate cert) {
        String common = attribute(cert, "CN");
        if (common.isEmpty()) {
            common = attribute(cert, "O");
        }
        return common.isEmpty() ? "serial:" + cert.getSerialNumber() : common;
    }

    private static String attribute(X509Certificate cert, String type) {
        try {
            return new javax.naming.ldap.LdapName(cert.getSubjectX500Principal().getName()).getRdns().stream()
                    .filter(r -> r.getType().equalsIgnoreCase(type)).map(r -> r.getValue().toString())
                    .findFirst().orElse("");
        } catch (javax.naming.InvalidNameException e) {
            return "";
        }
    }

    private static boolean allowsServerAuth(List<X509Certificate> chain) {
        for (X509Certificate c : chain) {
            try {
                List<String> usages = c.getExtendedKeyUsage();
                if (usages != null && !usages.contains(SERVER_AUTH) && !usages.contains(ANY_USAGE)) {
                    return false;
                }
            } catch (CertificateParsingException e) {
                return false;
            }
        }
        return true;
    }

    private static boolean violatesNameConstraints(List<X509Certificate> chain) {
        if (chain.stream().allMatch(c -> c.getExtensionValue("2.5.29.30") == null)) {
            return false;
        }
        X509Certificate root = chain.getLast();
        try {
            PKIXParameters params = new PKIXParameters(Set.of(new TrustAnchor(root, root.getExtensionValue("2.5.29.30") == null
                    ? null : derContent(root.getExtensionValue("2.5.29.30"), 0))));
            params.setRevocationEnabled(false);
            CertPathValidator.getInstance("PKIX").validate(
                    CertificateFactory.getInstance("X.509").generateCertPath(chain.subList(0, chain.size() - 1)), params);
            return false;
        } catch (CertPathValidatorException e) {
            return e.getReason() == PKIXReason.INVALID_NAME;
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    // ---- host name -------------------------------------------------------------------------------------------

    private static List<String> names(X509Certificate cert, int type) {
        try {
            Collection<List<?>> sans = cert.getSubjectAlternativeNames();
            return sans == null ? List.of() : sans.stream().filter(s -> (Integer) s.getFirst() == type)
                    .map(s -> s.get(1).toString()).toList();
        } catch (CertificateParsingException e) {
            return List.of();
        }
    }

    static void verifyHostname(X509Certificate cert, String host) throws RefusedException {
        String literal = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        int zone = literal.indexOf('%');
        byte[] ip = IpAddresses.parse(zone < 0 ? literal : literal.substring(0, zone));
        if (ip != null) {
            String wanted = IpAddresses.format(ip);
            List<String> ips = names(cert, 7).stream().map(s -> IpAddresses.format(IpAddresses.parse(s))).toList();
            if (!ips.contains(wanted)) {
                throw new RefusedException(ips.isEmpty()
                        ? "cannot validate certificate for " + wanted + " because it doesn't contain any IP SANs"
                        : ips.size() >= 100
                                ? "certificate is valid for " + ips.size() + " IP SANs, but none matched " + wanted
                                : "certificate is valid for " + String.join(", ", ips) + ", not " + wanted);
            }
            return;
        }
        String candidate = Url.lowerAscii(host);
        List<String> dns = names(cert, 2);
        for (String pattern : dns) {
            boolean matches = validHostname(candidate, false) && validHostname(pattern, true)
                    ? matchesPattern(pattern, candidate)
                    : !candidate.isEmpty() && !candidate.equals(".") && Url.lowerAscii(pattern).equals(candidate);
            if (matches) {
                return;
            }
        }
        if (cert.getExtensionValue("2.5.29.17") == null && matchesPattern(attribute(cert, "CN"), candidate)) {
            throw new RefusedException("certificate relies on legacy Common Name field, use SANs instead");
        }
        String valid = String.join(", ", dns);
        throw new RefusedException(valid.isEmpty() ? "certificate is not valid for any names, but wanted to match " + host
                : dns.size() >= 100 ? "certificate is valid for " + dns.size() + " names, but none matched " + host
                        : "certificate is valid for " + valid + ", not " + host);
    }

    private static boolean matchesPattern(String pattern, String host) {
        String name = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        String p = Url.lowerAscii(pattern);
        if (p.isEmpty() || name.isEmpty()) {
            return false;
        }
        if (!p.startsWith("*.")) {
            return p.equals(name);
        }
        int dot = name.indexOf('.');
        return dot >= 0 && name.substring(dot).equals(p.substring(1));
    }

    private static boolean validHostname(String host, boolean pattern) {
        String h = !pattern && host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        if (h.isEmpty() || h.equals("*")) {
            return false;
        }
        String[] labels = h.split("\\.", -1);
        for (int i = 0; i < labels.length; i++) {
            String label = labels[i];
            if (pattern && i == 0 && label.equals("*")) {
                continue;
            }
            if (!label.matches("[a-zA-Z0-9_][a-zA-Z0-9_-]*")) {
                return false;
            }
        }
        return true;
    }
}
