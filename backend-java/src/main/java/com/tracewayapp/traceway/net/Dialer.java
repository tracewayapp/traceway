package com.tracewayapp.traceway.net;

import com.tracewayapp.traceway.util.IpAddresses;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/** Go's {@code DialContext}: opens a TCP connection, registered with the context that bounds it. */
@FunctionalInterface
public interface Dialer {
    WireSocket dial(CallContext ctx, HostPort address) throws NetException;

    /** {@code net.Dialer}: resolves the name and races both address families as RFC 8305 asks. */
    Dialer DIRECT = connectingWithin(Duration.ofDays(1));

    /** The same, giving up when there is no connection after {@code limit}, however long the call itself may take. */
    static Dialer connectingWithin(Duration limit) {
        return (ctx, address) -> dialResolved(ctx, address, limit);
    }

    private static WireSocket dialResolved(CallContext ctx, HostPort address, Duration limit) throws NetException {
        List<InetAddress> found;
        if (address.host().isEmpty()) {
            found = List.of(new InetSocketAddress(0).getAddress());
        } else {
            try {
                found = Dns.lookup(ctx, address.host());
            } catch (NetException e) {
                throw new NetException("dial tcp: " + e.getMessage(), e);
            }
        }
        boolean v4First = found.getFirst() instanceof Inet4Address;
        List<InetAddress> primaries = found.stream().filter(a -> a instanceof Inet4Address == v4First).toList();
        List<InetAddress> fallbacks = found.stream().filter(a -> a instanceof Inet4Address != v4First).toList();
        if (fallbacks.isEmpty()) {
            return dialEach(ctx, primaries, address, limit);
        }
        return new Race(ctx, address, limit).run(primaries, fallbacks);
    }

    /** {@code dialSerial}: each address in turn, sharing the time left; the first failure is the one reported. */
    static WireSocket dialEach(CallContext ctx, List<InetAddress> addresses, HostPort address, Duration limit) throws NetException {
        NetException first = null;
        long deadline = System.nanoTime() + limit.toNanos();
        for (int i = 0; i < addresses.size(); i++) {
            Duration left = Duration.ofNanos(Math.min(ctx.remaining().toNanos(), Math.max(0, deadline - System.nanoTime())));
            Duration share = left.dividedBy(addresses.size() - i);
            Duration minimum = Duration.ofSeconds(2);
            if (share.compareTo(minimum) < 0) {
                share = left.compareTo(minimum) < 0 ? left : minimum;
            }
            try {
                return dialAddress(ctx, addresses.get(i), address, share);
            } catch (NetException e) {
                if (first == null) {
                    first = e;
                }
                if (ctx.failure() != null) {
                    break;
                }
            }
        }
        throw first;
    }

    /** Connects to one address, without resolving anything. */
    static WireSocket dialAddress(CallContext ctx, InetAddress ip, HostPort address, Duration timeout) throws NetException {
        String shown = (address.host().isEmpty() ? new HostPort("", address.portNumber())
                : new HostPort(display(ip), address.portNumber())).toString();
        Socket socket = ctx.closeOnEnd(new Socket());
        try {
            socket.connect(new InetSocketAddress(ip, address.portNumber()), (int) Math.max(1, timeout.toMillis()));
            socket.setTcpNoDelay(true);
            return new WireSocket(socket, ctx);
        } catch (IOException e) {
            ctx.release(socket);
            CallContext.closeQuietly(socket);
            String reason = NetException.errno(e);
            if (ctx.failure() != null || reason.equals("i/o timeout") || reason.contains("timed out")) {
                throw new NetException("dial tcp " + shown + ": "
                        + (CallContext.CANCELED.equals(ctx.failure()) ? "operation was canceled" : "i/o timeout"), e);
            }
            throw new NetException("dial tcp " + shown + ": connect: " + reason, e);
        }
    }

    /** {@code net.IPAddr.String()}. */
    static String display(InetAddress ip) {
        String text = IpAddresses.format(ip);
        if (ip instanceof Inet6Address v6 && v6.getScopedInterface() != null) {
            return text + "%" + v6.getScopedInterface().getName();
        }
        return text;
    }

    /** {@code dialParallel}: the other family starts after 300 ms, or as soon as the first one failed. */
    final class Race {
        private record Result(WireSocket socket, NetException failure, boolean primary) {}

        private final CallContext ctx;
        private final HostPort address;
        private final Duration limit;
        private final BlockingQueue<Result> results = new ArrayBlockingQueue<>(2);
        private boolean decided;

        private Race(CallContext ctx, HostPort address, Duration limit) {
            this.ctx = ctx;
            this.address = address;
            this.limit = limit;
        }

        private void start(List<InetAddress> addresses, boolean primary) {
            Thread.startVirtualThread(() -> {
                Result result;
                try {
                    result = new Result(dialEach(ctx, addresses, address, limit), null, primary);
                } catch (NetException e) {
                    result = new Result(null, e, primary);
                }
                synchronized (this) {
                    if (decided && result.socket() != null) {
                        CallContext.closeQuietly(result.socket());
                    } else {
                        results.add(result);
                    }
                }
            });
        }

        private WireSocket run(List<InetAddress> primaries, List<InetAddress> fallbacks) throws NetException {
            start(primaries, true);
            NetException primaryFailure = null;
            boolean fallbackStarted = false;
            boolean fallbackFailed = false;
            try {
                while (true) {
                    Result r = fallbackStarted ? results.take() : results.poll(300, TimeUnit.MILLISECONDS);
                    if (r != null && r.socket() != null) {
                        return r.socket();
                    }
                    if (r != null && r.primary()) {
                        primaryFailure = r.failure();
                    }
                    fallbackFailed |= r != null && !r.primary();
                    if (primaryFailure != null && fallbackFailed) {
                        throw primaryFailure;
                    }
                    if (!fallbackStarted) {
                        fallbackStarted = true;
                        start(fallbacks, false);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new NetException("dial tcp: operation was canceled", e);
            } finally {
                abandonLoser();
            }
        }

        private synchronized void abandonLoser() {
            decided = true;
            for (Result left; (left = results.poll()) != null; ) {
                if (left.socket() != null) {
                    CallContext.closeQuietly(left.socket());
                }
            }
        }
    }
}
