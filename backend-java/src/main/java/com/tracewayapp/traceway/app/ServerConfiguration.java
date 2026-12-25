package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.AsyncInserts;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.web.ClientIp;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.RollbackOn;

/** The settings, the databases and the file store, which everything else is built on. */
@Configuration(proxyBeanMethods = false)
@EnableTransactionManagement(proxyTargetClass = true, rollbackOn = RollbackOn.ALL_EXCEPTIONS)
class ServerConfiguration {
    @Bean
    Config config(ServerOptions options) {
        return options.config();
    }

    @Bean
    Db db(Config config, AsyncInserts asyncInserts) throws Exception {
        return Db.open(config, asyncInserts);
    }

    /** The main database, for the repositories of users, projects and settings. */
    @Bean
    @Primary
    JdbcClient jdbcClient(Db db) {
        return db.main().jdbc();
    }

    /** The embedded telemetry store. */
    @Bean("telemetry")
    @EmbeddedStorage
    JdbcClient telemetryJdbcClient(Db db) {
        return db.telemetry().jdbc();
    }

    @Bean
    PlatformTransactionManager transactionManager(Db db) {
        return db.main().transactionManager();
    }

    @Bean
    ObjectStore objectStore(Config config) {
        return ObjectStore.open(config.files());
    }

    @Bean
    ClientIp clientIp(ServerOptions options) {
        return new ClientIp(options.trustedProxies(), options.config().server().trustedProxyHeader());
    }
}
