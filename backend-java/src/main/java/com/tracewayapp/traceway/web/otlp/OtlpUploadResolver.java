package com.tracewayapp.traceway.web.otlp;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.security.Caller;
import com.tracewayapp.traceway.services.clientmetrics.ClientMetricsPipeline;
import com.tracewayapp.traceway.services.ingest.ClientSide;
import com.tracewayapp.traceway.util.GzipReader;
import com.tracewayapp.traceway.util.WholeGzip;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.BodyErrors;
import com.tracewayapp.traceway.web.RequestBody;
import com.tracewayapp.traceway.web.limits.UploadBody;
import com.tracewayapp.traceway.web.limits.UploadRefusals;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.lang.reflect.ParameterizedType;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/** Reads the {@link OtlpUpload} of a request: protobuf or JSON, plain or gzipped. */
@Component
class OtlpUploadResolver implements HandlerMethodArgumentResolver {
    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.getParameterType() == OtlpUpload.class;
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container, NativeWebRequest webRequest,
            WebDataBinderFactory binders) {
        ApiRequest request = ApiRequest.of(webRequest.getNativeRequest(HttpServletRequest.class));
        OtlpSignal signal = OtlpSignal.of(batchType(parameter));
        OtlpFormat format = OtlpFormat.of(request.header(HttpHeaders.CONTENT_TYPE));
        try {
            return new OtlpUpload<>(request, signal, format, read(request, maxBytes(request, signal)));
        } catch (BodyErrors.MaxBytesException e) {
            throw new ApiException(413, "request body exceeds the size limit");
        } catch (IOException e) {
            throw UploadRefusals.of(request, e, e.getMessage());
        }
    }

    private static Class<?> batchType(MethodParameter parameter) {
        return (Class<?>) ((ParameterizedType) parameter.getGenericParameterType()).getActualTypeArguments()[0];
    }

    /** The metrics of a browser or an app are aggregated in memory, so there may be many of them at once and each is small. */
    private static long maxBytes(ApiRequest request, OtlpSignal signal) {
        return signal == OtlpSignal.METRICS && ClientSide.is(Caller.project(request))
                ? ClientMetricsPipeline.MAX_BODY_BYTES : UploadBody.MAX_OTLP_BYTES;
    }

    /** The limit holds for the compressed and for the decompressed body, so gzip cannot raise it. */
    private static byte[] read(ApiRequest request, long maxBytes) throws IOException {
        RequestBody body = request.body();
        body.guard(UploadBody.OTLP_IDLE, UploadBody.OTLP_TOTAL);
        body.limit(maxBytes);
        boolean readAhead = body.buffered();
        try {
            return request.header(HttpHeaders.CONTENT_ENCODING).equalsIgnoreCase("gzip")
                    ? decompress(body, maxBytes) : body.buffer();
        } finally {
            if (!readAhead && !body.empty()) {
                UploadBody.recordWire(body);
            }
        }
    }

    private static byte[] decompress(RequestBody body, long maxBytes) throws IOException {
        byte[] readAhead = body.readAhead();
        byte[] content = readAhead == null ? null : WholeGzip.decompress(readAhead, maxBytes);
        return content == null ? readDecompressed(body, maxBytes) : content;
    }

    private static byte[] readDecompressed(RequestBody body, long maxBytes) throws IOException {
        try (GzipReader content = open(body)) {
            return UploadBody.readUpTo(content, maxBytes);
        }
    }

    private static GzipReader open(RequestBody body) throws IOException {
        try {
            return new GzipReader(body.stream());
        } catch (GzipReader.GzipException | BodyErrors.BodyCutOffException e) {
            throw new UnreadableExportException("failed to create gzip reader: " + e.getMessage(), e);
        }
    }
}
