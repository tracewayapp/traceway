package com.tracewayapp.traceway.web.server;

import java.nio.charset.StandardCharsets;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Request.Handler;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.BufferUtil;
import org.eclipse.jetty.util.Callback;

/** Answers a request that Jetty refuses to read with a line of text instead of a page that names the server. */
final class RefusedRequestHandler implements Handler {
    @Override
    public boolean handle(Request request, Response response, Callback callback) {
        // The request line and the headers share one limit.
        int status = response.getStatus() == HttpStatus.URI_TOO_LONG_414 ? HttpStatus.REQUEST_HEADER_FIELDS_TOO_LARGE_431
                : Math.max(response.getStatus(), HttpStatus.BAD_REQUEST_400);
        response.setStatus(status);
        response.getHeaders().put(HttpHeader.CONTENT_TYPE, "text/plain; charset=utf-8");
        response.getHeaders().put(HttpHeader.CONNECTION, "close");
        response.write(true, BufferUtil.toBuffer(status + " " + HttpStatus.getMessage(status), StandardCharsets.UTF_8), callback);
        return true;
    }
}
