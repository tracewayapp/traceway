package com.tracewayapp.traceway.web.json;

import com.tracewayapp.traceway.json.Json;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.springframework.core.ResolvableType;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpOutputMessage;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.http.server.ServletServerHttpResponse;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JavaType;

/**
 * Reads a body as JSON whatever type it claims to be of, since {@code curl -d} claims a form, and answers in JSON whatever
 * the client would accept.
 */
public class ApiJsonConverter extends JacksonJsonHttpMessageConverter {
    private static final String CONTENT_TYPE = "application/json; charset=utf-8";

    public ApiJsonConverter() {
        super(Json.MAPPER);
        setSupportedMediaTypes(List.of(MediaType.APPLICATION_JSON, MediaType.ALL));
    }

    /** The body is read whole, because {@link com.tracewayapp.traceway.json.RawJson} keeps pieces of its text. */
    @Override
    public Object read(ResolvableType type, HttpInputMessage message, Map<String, Object> hints) throws IOException {
        byte[] body = message.getBody().readAllBytes();
        try {
            return parse(body, type.getType());
        } catch (JacksonException e) {
            throw new HttpMessageNotReadableException(e.getOriginalMessage(), e, message);
        }
    }

    /** An object of the type. A body of {@code null} is one without fields, unlike no body at all. */
    public static Object parse(byte[] body, Type type) {
        JavaType wanted = Json.MAPPER.constructType(type);
        // Decoding replaces what is not UTF-8, which the parser would refuse.
        byte[] text = new String(body, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8);
        Object value = Json.MAPPER.readValue(text, wanted);
        return value == null && wanted.isRecordType() ? Json.MAPPER.readValue("{}", wanted) : value;
    }

    @Override
    protected void writeInternal(Object value, ResolvableType type, HttpOutputMessage message, Map<String, Object> hints)
            throws IOException {
        byte[] body;
        try {
            body = Json.encode(value);
        } catch (IllegalArgumentException e) {
            throw new HttpMessageNotWritableException(e.getMessage(), e);
        }
        message.getHeaders().set(HttpHeaders.CONTENT_TYPE, CONTENT_TYPE);
        message.getHeaders().setContentLength(body.length);
        if (message instanceof ServletServerHttpResponse answer && body.length > answer.getServletResponse().getBufferSize()) {
            // Jetty cuts an array larger than this into pieces, which are then compressed and sent one by one.
            answer.getServletResponse().setBufferSize(body.length);
        }
        message.getBody().write(body);
    }
}
