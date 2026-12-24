package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;

final class TestDatabases {
    private TestDatabases() {}

    static Database sqlite() {
        return Connections.openSqliteMain(config(":memory:"));
    }

    static Config config(String path) {
        return new Config(Storage.SQLITE, name -> name.equals("SQLITE_PATH") ? path : "");
    }
}
