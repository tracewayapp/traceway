package com.tracewayapp.traceway.web.frontend;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.synthetics.StatusPage;
import com.tracewayapp.traceway.services.synthetics.StatusDomains;
import com.tracewayapp.traceway.web.Redirects;
import com.tracewayapp.traceway.web.filter.SecurityHeadersFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.util.HtmlUtils;

import static org.springframework.web.bind.annotation.RequestMethod.DELETE;
import static org.springframework.web.bind.annotation.RequestMethod.GET;
import static org.springframework.web.bind.annotation.RequestMethod.HEAD;
import static org.springframework.web.bind.annotation.RequestMethod.OPTIONS;
import static org.springframework.web.bind.annotation.RequestMethod.PATCH;
import static org.springframework.web.bind.annotation.RequestMethod.POST;
import static org.springframework.web.bind.annotation.RequestMethod.PUT;
import static org.springframework.web.bind.annotation.RequestMethod.TRACE;

/**
 * Serves the dashboard on every path no other controller answers, and a customer's status page on its own domain. With
 * {@code API_ONLY} there is no dashboard.
 */
@Controller
class FrontendController {
    private static final String IMMUTABLE = "public, max-age=31536000, immutable";

    private final FrontendFiles files;
    private final StatusDomains statusDomains;
    private final boolean apiOnly;

    FrontendController(FrontendFiles files, StatusDomains statusDomains, Config config) {
        this.files = files;
        this.statusDomains = statusDomains;
        this.apiOnly = config.server().apiOnly();
    }

    /** The build names these after their content, except for its version file. */
    @GetMapping("/_app/**")
    ResponseEntity<byte[]> builtFile(HttpServletRequest request) {
        requireFrontend();
        String name = request.getServletPath().substring(1);
        return files.file(name)
                .map(file -> ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, FrontendFiles.typeOf(name))
                        .header(HttpHeaders.CACHE_CONTROL, name.startsWith("_app/immutable/") ? IMMUTABLE : "no-cache").body(file))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/embed/dashboard")
    ResponseEntity<byte[]> sharedDashboard() {
        requireFrontend();
        // The path may be framed, so it never falls back to the dashboard itself.
        return files.file("embed/dashboard.html").map(FrontendController::html).orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** A method that a path does not have is as unknown as the path. A slash too many at the end leads to the path without it. */
    @RequestMapping(path = "/api/**", method = {GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS, TRACE})
    ResponseEntity<byte[]> unknownApi(HttpServletRequest request) {
        if (!request.getServletPath().endsWith("/")) {
            throw ApiException.notFound("Not found");
        }
        return Redirects.to(request,
                request.getMethod().equals("GET") ? HttpStatus.MOVED_PERMANENTLY : HttpStatus.TEMPORARY_REDIRECT,
                withoutTrailingSlash(request));
    }

    private static String withoutTrailingSlash(HttpServletRequest request) {
        String query = request.getQueryString();
        return prefix(request) + StringUtils.trimTrailingCharacter(request.getRequestURI(), '/') + (query == null ? "" : "?" + query);
    }

    /** The path a proxy serves the server under, without anything that could turn the redirect into one to another host. */
    private static String prefix(HttpServletRequest request) {
        String sent = Objects.requireNonNullElse(request.getHeader("X-Forwarded-Prefix"), "");
        return StringUtils.trimTrailingCharacter(sent.replaceAll("[^A-Za-z0-9/-]", "").replaceAll("/{2,}", "/"), '/');
    }

    @RequestMapping("/**")
    ResponseEntity<byte[]> page(HttpServletRequest request, HttpServletResponse response,
            @RequestHeader(name = HttpHeaders.ACCEPT, defaultValue = "") String accept,
            @RequestHeader(name = HttpHeaders.HOST, defaultValue = "") String host) {
        requireFrontend();
        if (accept.contains("application/json") && !accept.contains("text/html") && !accept.contains("*/*")) {
            throw ApiException.notFound("Not found");
        }
        String name = request.getServletPath().substring(1);
        boolean isPage = name.isEmpty() || name.endsWith(".html");
        Optional<byte[]> file = files.file(name);
        if (!isPage && file.isPresent()) {
            return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, FrontendFiles.typeOf(name)).body(file.get());
        }
        Optional<StatusPage> statusPage = statusDomains.pageOn(host);
        if (statusPage.isPresent()) {
            // The dashboard never loads on a customer's domain.
            if (!name.isEmpty()) {
                return Redirects.to(request, HttpStatus.FOUND, "/");
            }
            SecurityHeadersFilter.allowFraming(response);
            return statusPage(statusPage.get());
        }
        return html(file.orElseGet(this::index));
    }

    private void requireFrontend() {
        if (apiOnly) {
            throw ApiException.notFound("Not found");
        }
    }

    private byte[] index() {
        return files.file("index.html").orElseThrow(() -> ApiException.notFound("Not found"));
    }

    private static ResponseEntity<byte[]> html(byte[] page) {
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, FrontendFiles.typeOf(".html")).body(page);
    }

    /** The dashboard's page with the name of the status page in its head, which is what tells it to show nothing else. */
    private ResponseEntity<byte[]> statusPage(StatusPage page) {
        String title = escape(page.name() + " status");
        StringBuilder head = new StringBuilder(meta("name", "traceway-status-slug", escape(page.slug())))
                .append(meta("property", "og:title", title));
        if (!page.description().isEmpty()) {
            String description = escape(page.description());
            head.append(meta("name", "description", description)).append(meta("property", "og:description", description));
        }
        String html = new String(index(), StandardCharsets.UTF_8)
                .replace("<title>Traceway</title>", "<title>" + title + "</title>")
                .replace("</head>", head + "</head>");
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, FrontendFiles.typeOf(".html"))
                .body(html.getBytes(StandardCharsets.UTF_8));
    }

    private static String escape(String text) {
        return HtmlUtils.htmlEscape(text, StandardCharsets.UTF_8.name());
    }

    private static String meta(String attribute, String name, String content) {
        return "<meta " + attribute + "=\"" + name + "\" content=\"" + content + "\">";
    }
}
