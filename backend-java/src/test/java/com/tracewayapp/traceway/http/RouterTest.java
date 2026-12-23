package com.tracewayapp.traceway.http;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RouterTest {
    static final Handler H = c -> {};

    static Router router() {
        Router r = new Router();
        Router.Group api = r.group("/api");
        api.get("/projects", H);
        api.get("/dashboards/library", H);
        api.get("/dashboards/:id", H);
        api.get("/dashboards/:id/export", H);
        api.post("/exception-stack-traces/by-id/:exceptionId", H);
        api.post("/exception-stack-traces/:hash", H);
        api.get("/organizations/:organizationId/members/:userId/project-roles", H);
        r.root().match(List.of("GET", "HEAD"), "/_app/*filepath", H);
        r.root().get("/mcp", H);
        r.root().get("/mcp/", H);
        return r;
    }

    @Test
    void staticBeatsParamWithBacktracking() {
        Router r = router();
        assertEquals("/api/dashboards/library", r.match("GET", "/api/dashboards/library").route().path());
        Router.Match m = r.match("GET", "/api/dashboards/42/export");
        assertEquals("/api/dashboards/:id/export", m.route().path());
        assertEquals(Map.of("id", "42"), m.params());
        assertEquals("/api/exception-stack-traces/by-id/:exceptionId",
                r.match("POST", "/api/exception-stack-traces/by-id/x").route().path());
        assertEquals("/api/exception-stack-traces/:hash", r.match("POST", "/api/exception-stack-traces/by-id").route().path());
        Router.Match roles = r.match("GET", "/api/organizations/1/members/2/project-roles");
        assertEquals("1", roles.params().get("organizationId"));
        assertEquals("2", roles.params().get("userId"));
    }

    @Test
    void catchAllKeepsTheLeadingSlash() {
        Router r = router();
        assertEquals("/immutable/a.js", r.match("GET", "/_app/immutable/a.js").params().get("filepath"));
        assertEquals("/", r.match("HEAD", "/_app/").params().get("filepath"));
        assertTrue(r.match("GET", "/_app").trailingSlashRedirect());
    }

    @Test
    void trailingSlashAndMethods() {
        Router r = router();
        Router.Match m = r.match("GET", "/api/projects/");
        assertNull(m.route());
        assertTrue(m.trailingSlashRedirect());
        assertFalse(r.match("POST", "/api/projects").trailingSlashRedirect());
        assertNull(r.match("POST", "/api/projects").route());
        assertNull(r.match("GET", "/api/dashboards//export").route());
        assertEquals("/mcp/", r.match("GET", "/mcp/").route().path());
    }

    @Test
    void duplicateRoutesAreRefused() {
        Router r = router();
        assertThrows(IllegalArgumentException.class, () -> r.root().get("/api/projects", H));
    }

    @Test
    void goUrlHelpers() throws Exception {
        assertEquals("/a/b", GoUrl.cleanPath("/a//b/./c/.."));
        assertEquals("/", GoUrl.cleanPath("/"));
        assertEquals("a b+", GoUrl.pathUnescape("a%20b+"));
        assertThrows(GoUrl.EscapeException.class, () -> GoUrl.pathUnescape("%zz"));
        assertEquals(Map.of("a", List.of("1", "2"), "b c", List.of("")), GoUrl.parseQuery("a=1&a=2&b+c"));
        assertEquals("%20x/y", GoUrl.escapePath(" x/y"));
        assertEquals("Content-Type", Headers.canonical("content-type"));
        assertEquals("X-Forwarded-For", Headers.canonical("x-FORWARDED-for"));
    }

    @Test
    void ipAddressesLikeGo() {
        assertEquals("::1", IpAddresses.format(IpAddresses.parse("::1")));
        assertEquals("10.0.0.1", IpAddresses.format(IpAddresses.parse("::ffff:10.0.0.1")));
        assertNull(IpAddresses.parse("010.0.0.1"));
        assertNull(IpAddresses.parse("1.2.3"));
        var nets = IpAddresses.parseNets(List.of("10.0.0.0/8", "::1"));
        assertTrue(IpAddresses.containsAny(nets, IpAddresses.parse("10.20.30.40")));
        assertTrue(IpAddresses.containsAny(nets, IpAddresses.parse("::1")));
        assertFalse(IpAddresses.containsAny(nets, IpAddresses.parse("11.0.0.1")));
        assertThrows(IllegalArgumentException.class, () -> IpAddresses.parseNets(List.of("nope")));
    }
}
