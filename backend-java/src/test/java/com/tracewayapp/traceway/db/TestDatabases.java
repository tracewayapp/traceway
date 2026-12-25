package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.DatabaseSettings;
import com.tracewayapp.traceway.config.Storage;

public final class TestDatabases {
    private TestDatabases() {}

    public static Database sqlite() {
        return Connections.openSqliteMain(settings(":memory:").sqlite());
    }

    static DatabaseSettings settings(String path) {
        return new Config(Storage.SQLITE, name -> name.equals("SQLITE_PATH") ? path : "").database();
    }
}
