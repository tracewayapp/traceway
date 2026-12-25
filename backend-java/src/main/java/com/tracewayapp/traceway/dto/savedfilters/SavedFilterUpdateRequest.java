package com.tracewayapp.traceway.dto.savedfilters;

import com.tracewayapp.traceway.json.KeepNull;

/** What changes about a saved filter. A field left out stays as it is. */
public record SavedFilterUpdateRequest(@KeepNull String name, @KeepNull String query) {}
