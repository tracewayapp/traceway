package com.tracewayapp.traceway.projects;

import com.tracewayapp.traceway.agentauth.Issuer;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.http.Ctx;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code instanceUrl} / {@code withInstanceUrl}: the address SDKs, upload tools and the CLI reach this server at,
 * APP_BASE_URL or the origin of the request, normalised by the SDKs' own rules ({@code traceway.NormalizeBaseURL}).
 */
@Singleton
public final class InstanceUrl {
    private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*://");
    private static final Set<String> PLAIN_HTTP = Set.of("localhost", "127.0.0.1", "10.0.2.2", "[::1]");
    private static final String CLOUD = "https://cloud.tracewayapp.com";

    private final Issuer issuer;
    private final Config config;

    @Inject
    InstanceUrl(Issuer issuer, Config config) {
        this.issuer = issuer;
        this.config = config;
    }

    public String of(Ctx c) {
        String url = issuer.baseUrl(c);
        if (url.isEmpty()) {
            url = config.appBaseURL.isEmpty() ? CLOUD : config.appBaseURL;
        }
        String normalized = normalize(url);
        return normalized == null ? url : normalized;
    }

    public List<ProjectView> apply(Ctx c, List<ProjectView> views) {
        String url = of(c);
        List<ProjectView> out = new ArrayList<>(views.size());
        for (ProjectView v : views) {
            out.add(v.withBackendUrl(url));
        }
        return out;
    }

    /** {@code traceway.NormalizeBaseURL}; null when the value is not an http(s) URL with a host. */
    public static String normalize(String raw) {
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        if (!SCHEME.matcher(s).find()) {
            s = (PLAIN_HTTP.contains(hostWithoutPort(s).toLowerCase()) ? "http://" : "https://") + s;
        }
        int q = indexOfAny(s, "?#");
        if (q >= 0) {
            s = s.substring(0, q);
        }
        try {
            URI u = new URI(s);
            if (!("http".equals(u.getScheme()) || "https".equals(u.getScheme())) || u.getHost() == null || u.getHost().isEmpty()) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
        int schemeEnd = s.indexOf("://") + 3;
        String rest = s.substring(schemeEnd);
        int slash = rest.indexOf('/');
        String host = slash < 0 ? rest : rest.substring(0, slash);
        String tail = slash < 0 ? "" : rest.substring(slash + 1);
        String authority = s.substring(0, schemeEnd) + host;
        String path = trimRight("/" + tail);
        if (path.endsWith("/api/report")) {
            path = path.substring(0, path.length() - "/api/report".length());
        } else if (path.endsWith("/api")) {
            path = path.substring(0, path.length() - 4);
        }
        return authority + trimRight(path);
    }

    private static String trimRight(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') {
            end--;
        }
        return s.substring(0, end);
    }

    private static int indexOfAny(String s, String chars) {
        for (int i = 0; i < s.length(); i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) {
                return i;
            }
        }
        return -1;
    }

    private static String hostWithoutPort(String s) {
        int i = indexOfAny(s, "/?#");
        if (i >= 0) {
            s = s.substring(0, i);
        }
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            return end >= 0 ? s.substring(0, end + 1) : s;
        }
        int colon = s.lastIndexOf(':');
        return colon >= 0 ? s.substring(0, colon) : s;
    }
}
