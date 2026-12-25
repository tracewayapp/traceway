package com.tracewayapp.traceway.symbolicator;

/**
 * A source position a symbol file maps an address or a generated position to.
 *
 * @param function the enclosing function, or ""
 * @param line counted from one, as is {@code column}; both unsigned
 */
public record Frame(String function, String file, int line, int column) {}
