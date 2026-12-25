package com.tracewayapp.traceway.web;

import com.tracewayapp.traceway.util.UrlText;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.eclipse.jetty.ee11.servlet.ServletContextRequest;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.PreEncodedHttpField;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** Answers that send a browser elsewhere, with a link for whoever does not follow the header. */
public final class Redirects {
    private static final String HTML = "text/html; charset=utf-8";

    private Redirects() {}

    public static ResponseEntity<byte[]> to(HttpServletRequest request, HttpStatus status, String location) {
        // Set past Spring, because Jetty would replace the odd bytes of an address that an operator configured.
        ServletContextRequest.getServletContextRequest(request).getServletContextResponse().getHeaders()
                .put(new PreEncodedHttpField(HttpHeader.LOCATION, encoded(location)));
        String page = "<a href=\"" + UrlText.htmlEscape(location) + "\">" + status.getReasonPhrase() + "</a>.\n\n";
        return ResponseEntity.status(status).header(HttpHeaders.CONTENT_TYPE, HTML).body(page.getBytes(StandardCharsets.UTF_8));
    }

    /** Escapes what is not ASCII and spaces. A line break, which would end the header, becomes a space. */
    static String encoded(String location) {
        StringBuilder out = new StringBuilder(location.length());
        for (byte b : location.getBytes(StandardCharsets.UTF_8)) {
            if (b == ' ' || b < 0) {
                out.append('%').append(HexFormat.of().toHexDigits(b));
            } else {
                out.append(b == '\r' || b == '\n' ? ' ' : (char) b);
            }
        }
        return out.toString();
    }
}
