package com.tracewayapp.traceway.symbolication.service;

import com.tracewayapp.traceway.symbolication.dart.DartSymbols;
import com.tracewayapp.traceway.symbolication.ios.IosSymbols;
import com.tracewayapp.traceway.symbolication.upload.SymbolFileReader;

import java.io.IOException;
import java.util.List;

public final class SymbolFileIdentity implements SymbolFileReader {
    @Override
    public String dartBuildId(byte[] elf) throws IOException {
        return DartSymbols.buildId(elf);
    }

    @Override
    public List<String> machOUuids(byte[] machO) throws IOException {
        return IosSymbols.uuids(machO);
    }
}
