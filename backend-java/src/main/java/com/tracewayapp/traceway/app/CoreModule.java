package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.db.ResourceFiles;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.json.GoJson;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The origin-root routes of {@code cmd/run.go}: {@code /health}, {@code /version}, the prebuilt dashboard
 * ({@code /assets}, {@code /_app}, favicon, robots) and NoRoute ({@code createSPAHandler}, or a JSON 404 with
 * API_ONLY=true). The dashboard files are packaged from {@code backend/static/frontend}.
 */
@Singleton
public final class CoreModule implements Module {
    static final String IMMUTABLE_CACHE_CONTROL = "public, max-age=31536000, immutable";
    private static final Map<String, byte[]> CACHE = new ConcurrentHashMap<>();
    private static final byte[] MISSING = new byte[0];

    private final StatusDomains statusDomains;

    @Inject
    CoreModule(StatusDomains statusDomains) {
        this.statusDomains = statusDomains;
    }

    @Override
    public String name() {
        return "core";
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        root.get("/health", c -> c.string(200, "OK"));
        root.get("/version", c -> c.json(200, GoJson.h("version", "0.0.1")));
        Router router = app.router();
        if (app.config().apiOnlyMode()) {
            router.noRoute(c -> c.json(404, GoJson.error("Not found")));
            return;
        }
        Handler spa = this::spa;
        root.match(List.of("GET", "HEAD"), "/assets/*filepath", c -> {
            byte[] data = file("assets" + c.param("filepath"));
            if (data == null) {
                c.status(404);
                spa.handle(c);
                return;
            }
            c.data(200, mimeType(c.param("filepath")), data);
        });
        root.match(List.of("GET", "HEAD"), "/_app/*filepath", c -> {
            String name = c.param("filepath").substring(1);
            byte[] data = file("_app/" + name);
            if (data == null) {
                c.status(404);
                return;
            }
            c.header("Cache-Control", name.startsWith("immutable/") ? IMMUTABLE_CACHE_CONTROL : "no-cache");
            c.data(200, detectContentType(name), data);
        });
        root.get("/favicon.ico", staticFile("favicon.ico", "image/x-icon"));
        root.get("/robots.txt", staticFile("robots.txt", "text/plain"));
        router.noRoute(spa);
    }

    /** A file of the dashboard bundle, or null. Paths that try to leave the bundle are refused. */
    static byte[] file(String name) {
        if (name.isEmpty() || name.contains("..") || name.contains("//") || name.endsWith("/")) {
            return null;
        }
        byte[] data = CACHE.computeIfAbsent(name, n -> {
            byte[] d = ResourceFiles.read("frontend/" + n);
            return d == null ? MISSING : d;
        });
        return data == MISSING ? null : data;
    }

    private static Handler staticFile(String name, String type) {
        return c -> {
            byte[] data = file(name);
            if (data == null) {
                c.status(404);
                return;
            }
            c.data(200, type, data);
        };
    }

    /** {@code createSPAHandler}. */
    void spa(Ctx c) throws Exception {
        String path = c.path();
        String accept = c.header("Accept");
        if (path.startsWith("/api")) {
            throw HttpException.notFound("Not found");
        }
        if (accept.contains("application/json") && !accept.contains("text/html") && !accept.contains("*/*")) {
            throw HttpException.notFound("Not found");
        }
        String clean = path.startsWith("/") ? path.substring(1) : path;
        boolean isPage = clean.isEmpty() || clean.endsWith(".html");
        if (!isPage) {
            byte[] data = file(clean);
            if (data != null) {
                c.data(200, detectContentType(clean), data);
                return;
            }
        }
        StatusDomains.StatusPage statusPage;
        try {
            statusPage = statusDomains.forHost(c, c.host());
        } catch (Exception e) {
            c.abortWithError(500, new IllegalStateException("failed to resolve status page host: " + e.getMessage(), e));
            return;
        }
        if (statusPage == null && !clean.isEmpty() && isPage) {
            byte[] data = file(clean);
            if (data != null) {
                c.data(200, detectContentType(clean), data);
                return;
            }
        }
        if (statusPage != null && !path.equals("/")) {
            c.redirect(302, "/");
            return;
        }
        if (path.equals("/embed/dashboard")) {
            byte[] data = file("embed/dashboard.html");
            if (data == null) {
                c.status(404);
                return;
            }
            c.data(200, "text/html; charset=utf-8", data);
            return;
        }
        byte[] index = file("index.html");
        if (index == null) {
            throw HttpException.notFound("Not found");
        }
        if (statusPage != null) {
            String html = new String(index, StandardCharsets.UTF_8);
            String title = htmlEscape(statusPage.name() + " status");
            String head = "<meta name=\"traceway-status-slug\" content=\"" + htmlEscape(statusPage.slug()) + "\">"
                    + "<meta property=\"og:title\" content=\"" + title + "\">";
            if (!statusPage.description().isEmpty()) {
                String description = htmlEscape(statusPage.description());
                head += "<meta name=\"description\" content=\"" + description + "\">"
                        + "<meta property=\"og:description\" content=\"" + description + "\">";
            }
            html = html.replaceFirst(java.util.regex.Pattern.quote("<title>Traceway</title>"),
                    java.util.regex.Matcher.quoteReplacement("<title>" + title + "</title>"));
            html = html.replaceFirst("</head>", java.util.regex.Matcher.quoteReplacement(head + "</head>"));
            index = html.getBytes(StandardCharsets.UTF_8);
            c.header("Content-Security-Policy", "base-uri 'self'; form-action 'self'");
            c.responseHeaders().del("X-Frame-Options");
        }
        c.data(200, "text/html; charset=utf-8", index);
    }

    /** html.EscapeString (the status-page head). */
    static String htmlEscape(String s) {
        return GoUrl.htmlEscape(s);
    }

    /** {@code detectContentType} in run.go. */
    static String detectContentType(String name) {
        if (name.endsWith(".html")) return "text/html; charset=utf-8";
        if (name.endsWith(".css")) return "text/css; charset=utf-8";
        if (name.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (name.endsWith(".json")) return "application/json";
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) return "image/jpeg";
        if (name.endsWith(".svg")) return "image/svg+xml";
        if (name.endsWith(".ico")) return "image/x-icon";
        if (name.endsWith(".woff")) return "font/woff";
        if (name.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    /** mime.TypeByExtension's built-in table, as http.FileServer uses it. */
    static String mimeType(String name) {
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot).toLowerCase();
        return switch (ext) {
            case ".js", ".mjs" -> "text/javascript; charset=utf-8";
            case ".css" -> "text/css; charset=utf-8";
            case ".html", ".htm" -> "text/html; charset=utf-8";
            case ".json" -> "application/json";
            case ".png" -> "image/png";
            case ".jpg", ".jpeg" -> "image/jpeg";
            case ".gif" -> "image/gif";
            case ".svg" -> "image/svg+xml";
            case ".webp" -> "image/webp";
            case ".wasm" -> "application/wasm";
            case ".woff" -> "font/woff";
            case ".woff2" -> "font/woff2";
            case ".pdf" -> "application/pdf";
            case ".xml" -> "text/xml; charset=utf-8";
            case ".txt" -> "text/plain; charset=utf-8";
            default -> "application/octet-stream";
        };
    }
}
