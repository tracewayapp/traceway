package com.tracewayapp.traceway.net;

import com.tracewayapp.traceway.http.IpAddresses;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** {@code http.ProxyFromEnvironment}: HTTP_PROXY, HTTPS_PROXY and NO_PROXY in either case, with Go's matching rules. */
public final class ProxyEnv {
    private interface Rule {
        /** {@code ip} is null when the host is a name. */
        boolean matches(String host, String port, byte[] ip);
    }

    private final Url httpProxy;
    private final Url httpsProxy;
    private final boolean cgi;
    private final List<Rule> direct;

    private ProxyEnv(Map<String, String> env) {
        httpProxy = parse(first(env, "HTTP_PROXY", "http_proxy"));
        httpsProxy = parse(first(env, "HTTPS_PROXY", "https_proxy"));
        cgi = !env.getOrDefault("REQUEST_METHOD", "").isEmpty();
        direct = rules(first(env, "NO_PROXY", "no_proxy"));
    }

    public static ProxyEnv of(Map<String, String> env) {
        return new ProxyEnv(env);
    }

    private static final class Process {
        private static final ProxyEnv ENV = new ProxyEnv(System.getenv());
    }

    /** The proxies of this process, read once. */
    public static ProxyEnv process() {
        return Process.ENV;
    }

    private static String first(Map<String, String> env, String... names) {
        for (String name : names) {
            String value = env.getOrDefault(name, "");
            if (!value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    /** The proxy a request to {@code target} goes through, or null for a direct connection. */
    public Url forUrl(Url target) throws NetException {
        Url proxy = switch (target.scheme()) {
            case "https" -> httpsProxy;
            case "http" -> httpProxy;
            default -> null;
        };
        if (proxy == null) {
            return null;
        }
        if (cgi && target.scheme().equals("http")) {
            throw new NetException("refusing to use HTTP_PROXY value in CGI environment; see golang.org/s/cgihttpproxy");
        }
        return bypasses(target) ? null : proxy;
    }

    /** {@code parseProxy}: a value without a scheme or host is tried again as http; one that never parses is ignored. */
    private static Url parse(String raw) {
        if (raw.isEmpty()) {
            return null;
        }
        Url asWritten = null;
        try {
            asWritten = Url.parse(raw);
        } catch (Url.ParseException e) {
            // Tried again below.
        }
        if (asWritten == null || asWritten.scheme().isEmpty() || asWritten.host().isEmpty()) {
            try {
                return Url.parse("http://" + raw);
            } catch (Url.ParseException e) {
                return asWritten;
            }
        }
        return asWritten;
    }

    private boolean bypasses(Url target) {
        String host = ascii(target.hostname());
        if (host.equals("localhost")) {
            return true;
        }
        String port = target.port().isEmpty() ? target.scheme().equals("https") ? "443" : "80" : target.port();
        byte[] ip = IpAddresses.parse(host);
        if (ip != null && loopback(ip)) {
            return true;
        }
        String name = Url.lowerAscii(host.strip());
        return direct.stream().anyMatch(rule -> rule.matches(name, port, ip));
    }

    private static String ascii(String host) {
        String ascii = Idna.toAscii(host);
        return ascii == null ? host : ascii;
    }

    private static boolean loopback(byte[] ip) {
        try {
            return InetAddress.getByAddress(ip).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static List<Rule> rules(String noProxy) {
        List<Rule> rules = new ArrayList<>();
        for (String entry : noProxy.split(",")) {
            String p = entry.strip().toLowerCase(java.util.Locale.ROOT);
            if (p.equals("*")) {
                return List.of((host, port, ip) -> true);
            }
            Rule rule = p.isEmpty() ? null : rule(p);
            if (rule != null) {
                rules.add(rule);
            }
        }
        return rules;
    }

    private static Rule rule(String p) {
        IpAddresses.Net net = p.indexOf('/') < 0 ? null : IpAddresses.parseNet(p);
        if (net != null) {
            return (host, port, ip) -> ip != null && net.contains(ip);
        }
        HostPort split = HostPort.split(p);
        String host = split == null ? p : split.host();
        String onlyPort = split == null ? "" : split.port();
        if (host.isEmpty()) {
            return null;
        }
        byte[] address = IpAddresses.parse(host);
        if (address != null) {
            String wanted = IpAddresses.format(address);
            return (h, port, ip) -> ip != null && IpAddresses.format(ip).equals(wanted) && portMatches(onlyPort, port);
        }
        if (host.startsWith("*.")) {
            host = host.substring(1);
        }
        boolean matchesItself = !host.startsWith(".");
        String suffix = ascii(matchesItself ? "." + host : host);
        return (h, port, ip) -> ip == null && portMatches(onlyPort, port)
                && (h.endsWith(suffix) || matchesItself && h.equals(suffix.substring(1)));
    }

    private static boolean portMatches(String wanted, String port) {
        return wanted.isEmpty() || wanted.equals(port);
    }
}
