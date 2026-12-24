package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.http.Router;
import dagger.Provides;
import jakarta.inject.Singleton;

/** What every module shares. */
@dagger.Module
abstract class CoreBindings {
    private CoreBindings() {}

    @Provides
    @Singleton
    static Router router() {
        return new Router();
    }
}
