package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.util.UrlText;

/** Names in a query string. */
final class QueryNames {
    private QueryNames() {}

    /** The endpoint, task or trace name a list is about. The dashboard escapes it twice, since it can hold slashes. */
    static String required(String parameter, String value) {
        if (value.isEmpty()) {
            throw ApiException.badRequest(parameter + " is required");
        }
        try {
            return UrlText.pathUnescape(value);
        } catch (UrlText.EscapeException e) {
            return value;
        }
    }
}
