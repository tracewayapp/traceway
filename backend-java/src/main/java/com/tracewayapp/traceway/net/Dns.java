package com.tracewayapp.traceway.net;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.Security;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/** {@code net.DefaultResolver.LookupIPAddr}. */
public final class Dns {
    private Dns() {}

    /**
     * Resolves like Go: a lookup asks the resolver again, and addresses keep the system's order instead of IPv4 first. An address
     * is kept for a second, because the JDK's HTTP client looks its host up for every request, not for every connection. The JVM
     * reads the settings once, on the first lookup, so this runs before anything else in main.
     */
    public static void configure() {
        Security.setProperty("networkaddress.cache.ttl", "1");
        Security.setProperty("networkaddress.cache.negative.ttl", "0");
        System.setProperty("java.net.preferIPv6Addresses", "system");
    }

    /** The addresses of a host name or IP literal; throws with Go's text when there are none. */
    public static List<InetAddress> lookup(CallContext ctx, String host) throws NetException {
        if (host.isEmpty()) {
            throw notFound(host, null);
        }
        CompletableFuture<List<InetAddress>> answer = new CompletableFuture<>();
        Thread.startVirtualThread(() -> {
            try {
                answer.complete(List.of(InetAddress.getAllByName(host)));
            } catch (UnknownHostException | RuntimeException e) {
                answer.completeExceptionally(e);
            }
        });
        AutoCompleter end = new AutoCompleter(answer);
        ctx.closeOnEnd(end);
        try {
            return answer.get();
        } catch (ExecutionException e) {
            if (ctx.failure() != null) {
                throw new NetException("lookup " + host + ": i/o timeout", e.getCause());
            }
            throw notFound(host, e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NetException("lookup " + host + ": operation was canceled", e);
        } finally {
            ctx.release(end);
        }
    }

    private static NetException notFound(String host, Throwable cause) {
        return new NetException("lookup " + host + ": no such host", cause);
    }

    /** Ends the wait for an answer when the context does. */
    private record AutoCompleter(CompletableFuture<?> answer) implements java.io.Closeable {
        @Override
        public void close() {
            answer.completeExceptionally(new UnknownHostException("lookup abandoned"));
        }
    }
}
