package com.tracewayapp.traceway.dto.symbols;

/** What the form of a symbol upload says about its files besides their contents, "" where it says nothing. */
public record SymbolDetails(String proguardUuid, String arch, String debugId) {}
