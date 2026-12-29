package com.tracewayapp.traceway.web.server;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdCompressCtx;
import com.tracewayapp.traceway.util.WholeGzip;
import java.nio.ByteBuffer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.eclipse.jetty.compression.EncoderConfig;
import org.eclipse.jetty.compression.EncoderSink;
import org.eclipse.jetty.compression.gzip.GzipCompression;
import org.eclipse.jetty.compression.gzip.GzipEncoderConfig;
import org.eclipse.jetty.compression.zstandard.ZstandardCompression;
import org.eclipse.jetty.compression.zstandard.ZstandardEncoderConfig;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;

/**
 * Compresses an answer that is written at once, as those of the API are, in one go and sends it in one piece with its length.
 * Jetty's own sinks take over for an answer in several parts.
 */
final class WholeAnswerSink extends EncoderSink {
    /** The fastest of both formats: a CPU is worth more than the last tenth of an answer. */
    private static final int LEVEL = 1;
    private static final int PART_BYTES = 8 << 10;

    private final Content.Sink sink;
    private final UnaryOperator<ByteBuffer> compressor;
    private final Supplier<EncoderSink> forParts;
    private EncoderSink parts;

    private WholeAnswerSink(Content.Sink sink, UnaryOperator<ByteBuffer> compressor, Supplier<EncoderSink> forParts) {
        super(sink);
        this.sink = sink;
        this.compressor = compressor;
        this.forParts = forParts;
    }

    static final class Gzip extends GzipCompression {
        Gzip() {
            GzipEncoderConfig parts = new GzipEncoderConfig();
            parts.setCompressionLevel(LEVEL);
            parts.setBufferSize(PART_BYTES);
            setDefaultEncoderConfig(parts);
        }

        @Override
        public EncoderSink newEncoderSink(Content.Sink sink, EncoderConfig config) {
            return new WholeAnswerSink(sink, WholeGzip::compress, () -> super.newEncoderSink(sink, config));
        }
    }

    static final class Zstandard extends ZstandardCompression {
        Zstandard() {
            ZstandardEncoderConfig parts = new ZstandardEncoderConfig();
            parts.setCompressionLevel(LEVEL);
            setDefaultEncoderConfig(parts);
        }

        @Override
        public EncoderSink newEncoderSink(Content.Sink sink, EncoderConfig config) {
            return new WholeAnswerSink(sink, Zstandard::compress, () -> super.newEncoderSink(sink, config));
        }

        private static ByteBuffer compress(ByteBuffer content) {
            byte[] input = new byte[content.remaining()];
            content.get(input);
            byte[] output = new byte[(int) Zstd.compressBound(input.length)];
            try (ZstdCompressCtx context = new ZstdCompressCtx().setLevel(LEVEL)) {
                return ByteBuffer.wrap(output, 0, context.compressByteArray(output, 0, output.length, input, 0, input.length));
            }
        }
    }

    @Override
    public void write(boolean last, ByteBuffer content, Callback callback) {
        if (parts == null && last && content != null && sink instanceof Response response) {
            ByteBuffer compressed = compressor.apply(content);
            response.getHeaders().put(HttpHeader.CONTENT_LENGTH, compressed.remaining());
            sink.write(true, compressed, callback);
            return;
        }
        if (parts == null) {
            parts = forParts.get();
        }
        parts.write(last, content, callback);
    }

    @Override
    protected WriteRecord encode(boolean last, ByteBuffer content) {
        throw new IllegalStateException("the parts have a sink of their own");
    }
}
