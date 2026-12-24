package com.tracewayapp.traceway.symbolication;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.symbolication.service.UploadedSymbols;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/** Source maps and symbol files. It has no routes of its own: ingest and the uploads call what it installs. */
@Singleton
public final class SymbolicationModule implements Module {
    private final UploadedSymbols uploadedSymbols;

    @Inject
    SymbolicationModule(UploadedSymbols uploadedSymbols) {
        this.uploadedSymbols = uploadedSymbols;
    }

    @Override
    public String name() {
        return "symbolication";
    }

    @Override
    public void stop(App app) {
        uploadedSymbols.stop();
    }
}
