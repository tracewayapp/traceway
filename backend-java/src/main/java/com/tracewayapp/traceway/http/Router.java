package com.tracewayapp.traceway.http;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * gin's engine routing: one tree per method, static segments before {@code :param} before {@code *catchall}, with
 * backtracking; the trailing-slash redirect ({@code RedirectTrailingSlash}) on a miss; no fixed-path redirect and
 * no 405 (a miss in every tree runs the NoRoute chain). Global middleware ({@link #use}) runs before every route and
 * before NoRoute.
 */
public final class Router {
    /** A registered route: its method, pattern and complete handler chain (group middleware included). */
    public record Route(String method, String path, List<Handler> handlers) {}

    /** The outcome of a lookup. */
    public record Match(Route route, Map<String, String> params, boolean trailingSlashRedirect) {}

    private final Map<String, Node> trees = new HashMap<>();
    private final List<Handler> global = new ArrayList<>();
    private final List<Route> routes = new ArrayList<>();
    private List<Handler> noRoute = List.of();

    /** {@code router.Use}: middleware for every request, routed or not. */
    public void use(Handler... middleware) {
        global.addAll(List.of(middleware));
    }

    List<Handler> globalMiddleware() {
        return global;
    }

    /** {@code router.NoRoute}. */
    public void noRoute(Handler... handlers) {
        noRoute = List.of(handlers);
    }

    List<Handler> noRouteHandlers() {
        return noRoute;
    }

    public List<Route> routes() {
        return routes;
    }

    /** The root group (no prefix, no middleware). */
    public Group root() {
        return new Group(this, "", List.of());
    }

    /** {@code router.Group(prefix, middleware...)}. */
    public Group group(String prefix, Handler... middleware) {
        return root().group(prefix, middleware);
    }

    public void handle(String method, String path, Handler... handlers) {
        root().handle(method, path, handlers);
    }

    void add(String method, String path, List<Handler> handlers) {
        if (!path.startsWith("/")) {
            throw new IllegalArgumentException("path must begin with '/' in path '" + path + "'");
        }
        Route route = new Route(method, path, List.copyOf(handlers));
        Node root = trees.computeIfAbsent(method, m -> new Node());
        Node node = root;
        String[] segments = segments(path);
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i];
            if (seg.startsWith(":")) {
                String name = seg.substring(1);
                if (node.param == null) {
                    node.param = new Node();
                    node.paramName = name;
                } else if (!node.paramName.equals(name)) {
                    throw new IllegalArgumentException("':" + name + "' in new path '" + path
                            + "' conflicts with existing wildcard ':" + node.paramName + "'");
                }
                node = node.param;
            } else if (seg.startsWith("*")) {
                if (i != segments.length - 1) {
                    throw new IllegalArgumentException("catch-all routes are only allowed at the end of the path in path '" + path + "'");
                }
                if (node.catchAll != null) {
                    throw new IllegalArgumentException("handlers are already registered for path '" + path + "'");
                }
                node.catchAllName = seg.substring(1);
                node.catchAll = route;
                routes.add(route);
                return;
            } else {
                node = node.children.computeIfAbsent(seg, s -> new Node());
            }
        }
        if (node.route != null) {
            throw new IllegalArgumentException("handlers are already registered for path '" + path + "'");
        }
        node.route = route;
        routes.add(route);
    }

    /** Looks a request up the way gin's handleHTTPRequest does. */
    public Match match(String method, String path) {
        Node root = trees.get(method);
        if (root == null) {
            return new Match(null, Map.of(), false);
        }
        String[] segments = segments(path);
        Map<String, String> params = new LinkedHashMap<>();
        Route route = find(root, segments, 0, params);
        if (route != null) {
            return new Match(route, params, false);
        }
        boolean tsr = false;
        if (!method.equals("CONNECT") && !path.equals("/")) {
            String alternative = path.endsWith("/") ? path.substring(0, path.length() - 1) : path + "/";
            if (!alternative.isEmpty() && find(root, segments(alternative), 0, new HashMap<>()) != null) {
                tsr = true;
            }
        }
        return new Match(null, Map.of(), tsr);
    }

    private static Route find(Node node, String[] segments, int i, Map<String, String> params) {
        if (i == segments.length) {
            if (node.route != null) {
                return node.route;
            }
            return null;
        }
        String seg = segments[i];
        Node child = node.children.get(seg);
        if (child != null) {
            Route r = find(child, segments, i + 1, params);
            if (r != null) {
                return r;
            }
        }
        if (node.param != null && !seg.isEmpty()) {
            Route r = find(node.param, segments, i + 1, params);
            if (r != null) {
                params.put(node.paramName, seg);
                return r;
            }
        }
        if (node.catchAll != null) {
            StringBuilder rest = new StringBuilder();
            for (int j = i; j < segments.length; j++) {
                rest.append('/').append(segments[j]);
            }
            params.put(node.catchAllName, rest.toString());
            return node.catchAll;
        }
        return null;
    }

    /** "/a/b" -> [a, b]; "/a/" -> [a, ""]; "/" -> [""]. */
    static String[] segments(String path) {
        String p = path.startsWith("/") ? path.substring(1) : path;
        return p.split("/", -1);
    }

    private static final class Node {
        final Map<String, Node> children = new HashMap<>();
        Node param;
        String paramName;
        Route catchAll;
        String catchAllName;
        Route route;
    }

    /** {@code *gin.RouterGroup}: a path prefix and the middleware every route under it gets first. */
    public static final class Group {
        private final Router router;
        private final String prefix;
        private final List<Handler> middleware;

        Group(Router router, String prefix, List<Handler> middleware) {
            this.router = router;
            this.prefix = prefix;
            this.middleware = middleware;
        }

        public Group group(String path, Handler... more) {
            List<Handler> chain = new ArrayList<>(middleware);
            chain.addAll(List.of(more));
            return new Group(router, join(prefix, path), chain);
        }

        public String prefix() {
            return prefix;
        }

        public void handle(String method, String path, Handler... handlers) {
            List<Handler> chain = new ArrayList<>(middleware);
            chain.addAll(List.of(handlers));
            router.add(method, join(prefix, path), chain);
        }

        public void get(String path, Handler... handlers) {
            handle("GET", path, handlers);
        }

        public void post(String path, Handler... handlers) {
            handle("POST", path, handlers);
        }

        public void put(String path, Handler... handlers) {
            handle("PUT", path, handlers);
        }

        public void delete(String path, Handler... handlers) {
            handle("DELETE", path, handlers);
        }

        public void patch(String path, Handler... handlers) {
            handle("PATCH", path, handlers);
        }

        public void head(String path, Handler... handlers) {
            handle("HEAD", path, handlers);
        }

        public void options(String path, Handler... handlers) {
            handle("OPTIONS", path, handlers);
        }

        /** {@code router.Match(methods, path, handlers...)}. */
        public void match(List<String> methods, String path, Handler... handlers) {
            for (String m : methods) {
                handle(m, path, handlers);
            }
        }

        private static String join(String a, String b) {
            if (b.isEmpty()) {
                return a;
            }
            String joined = (a.endsWith("/") ? a.substring(0, a.length() - 1) : a) + (b.startsWith("/") ? b : "/" + b);
            return joined;
        }
    }
}
