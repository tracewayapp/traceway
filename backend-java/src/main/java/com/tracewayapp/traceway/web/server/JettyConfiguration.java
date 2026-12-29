package com.tracewayapp.traceway.web.server;

import com.tracewayapp.traceway.app.ServerOptions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.jetty.compression.gzip.GzipCompression;
import org.eclipse.jetty.compression.server.CompressionConfig;
import org.eclipse.jetty.compression.server.CompressionHandler;
import org.eclipse.jetty.compression.zstandard.ZstandardCompression;
import org.eclipse.jetty.ee11.servlet.ServletHandler;
import org.eclipse.jetty.http.HttpCompliance;
import org.eclipse.jetty.http.UriCompliance;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.thread.VirtualThreadPool;
import org.springframework.boot.jetty.servlet.JettyServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Jetty with every port of {@code PORTS}, limits on what a client may send, and compressed answers. */
@Configuration(proxyBeanMethods = false)
class JettyConfiguration {
    private static final int MAX_HEADER_BYTES = (1 << 20) + 4096;
    private static final Duration IDLE_TIMEOUT = Duration.ofMinutes(2);
    private static final int MIN_COMPRESSED_BYTES = 1024;
    /** Machines talk to these: their answers are short, or streams that must not wait in a compressor. */
    private static final List<String> UNCOMPRESSED = List.of("/api/report", "/api/otel/*", "/api/profiles/ingest",
            "/api/runners/*", "/mcp", "/mcp/*");

    @Bean
    WebServerFactoryCustomizer<JettyServletWebServerFactory> jetty(ServerOptions options, InProcessHttp inProcess) {
        return factory -> factory.addServerCustomizers(server -> {
            if (server.getThreadPool() instanceof VirtualThreadPool threads) {
                // Jetty would handle 200 requests at a time. As many that wait for a database must not keep out the others.
                threads.setMaxConcurrentTasks(0);
            }
            server.getDescendants(ServletHandler.class).forEach(servlets -> servlets.setDecodeAmbiguousURIs(true));
            HttpConfiguration configuration = configuration();
            List<Connector> connectors = new ArrayList<>(ports(server, configuration, options.config().server().ports()));
            connectors.add(inProcess.connect(server, configuration));
            server.setErrorHandler(new RefusedRequestHandler());
            server.setConnectors(connectors.toArray(Connector[]::new));
            server.setHandler(Carriers.around(new HeaderCountLimit(compressed(server.getHandler()))));
        });
    }

    private static List<PortConnector> ports(Server server, HttpConfiguration configuration, List<String> ports) {
        PortConnector.Ports all = new PortConnector.Ports(String.join(",", ports), ports.size());
        return ports.stream().map(port -> new PortConnector(server, port, configuration, all)).toList();
    }

    private static HttpConfiguration configuration() {
        HttpConfiguration configuration = new HttpConfiguration();
        configuration.setRequestHeaderSize(MAX_HEADER_BYTES);
        // The parser would else hand out "gzip" for "GZip", its spelling of the values it knows.
        configuration.setHeaderCacheCaseSensitive(true);
        // Finding a long header such as a token among those of the last request takes longer than reading it again.
        configuration.setHeaderCacheSize(0);
        configuration.setSendServerVersion(false);
        configuration.setSendXPoweredBy(false);
        // Routes such as /api/endpoints/:endpoint take encoded slashes and other characters a stricter server refuses.
        configuration.setUriCompliance(UriCompliance.UNSAFE);
        configuration.setHttpCompliance(HttpCompliance.RFC7230);
        configuration.setRelativeRedirectAllowed(true);
        configuration.setIdleTimeout(IDLE_TIMEOUT.toMillis());
        return configuration;
    }

    private static Handler compressed(Handler handler) {
        CompressionHandler compression = new CompressionHandler(handler);
        ZstandardCompression zstd = new WholeAnswerSink.Zstandard();
        zstd.setMinCompressSize(MIN_COMPRESSED_BYTES);
        GzipCompression gzip = new WholeAnswerSink.Gzip();
        gzip.setMinCompressSize(MIN_COMPRESSED_BYTES);
        compression.putCompression(zstd);
        compression.putCompression(gzip);
        CompressionConfig.Builder config = CompressionConfig.builder().defaults()
                .compressPreferredEncodings(List.of("zstd", "gzip"))
                .compressIncludeMethod("GET").compressIncludeMethod("POST").compressIncludeMethod("PUT")
                .compressIncludeMethod("DELETE")
                // Compressed uploads are read by the handlers, which limit what they may grow to.
                .decompressExcludePath("/*");
        UNCOMPRESSED.forEach(config::compressExcludePath);
        compression.putConfiguration("/*", config.build());
        return compression;
    }
}
