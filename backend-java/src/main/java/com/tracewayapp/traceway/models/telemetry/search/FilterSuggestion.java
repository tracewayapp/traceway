package com.tracewayapp.traceway.models.telemetry.search;

/**
 * What a filter editor offers while its user types. It comes with the filters of a list and is answered from all the rows
 * they match, not only from the page on show.
 *
 * @param key    an attribute whose values are wanted; empty for the attribute keys there are
 * @param field  a built-in field whose values are wanted instead
 * @param search a part of the text of what is offered, in any case
 */
public record FilterSuggestion(String key, String field, String search) {}
