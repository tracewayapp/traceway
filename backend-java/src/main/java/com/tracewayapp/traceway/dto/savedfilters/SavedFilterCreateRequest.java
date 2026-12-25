package com.tracewayapp.traceway.dto.savedfilters;

/** Filters to save: the page they belong to and the query string of its URL. */
public record SavedFilterCreateRequest(String page, String name, String query) {}
