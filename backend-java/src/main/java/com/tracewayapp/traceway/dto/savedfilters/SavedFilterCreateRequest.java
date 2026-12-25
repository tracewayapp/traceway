package com.tracewayapp.traceway.dto.savedfilters;

/**
 * Filters to save: the page they belong to and the query string of its URL.
 *
 * @param visibility {@code personal} or {@code shared}; clients from before personal filters leave it out and mean shared
 */
public record SavedFilterCreateRequest(String visibility, String page, String name, String query) {}
