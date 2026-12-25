package com.tracewayapp.traceway.services.clientmetrics;

import java.util.function.UnaryOperator;

/**
 * Who sent an upload.
 *
 * @param headers looks up a header of the request, "" for one it does not have
 */
public record Sender(String address, UnaryOperator<String> headers) {}
