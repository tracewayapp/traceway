package example;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.AsyncInserts;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.PostgresMigrations;
import com.tracewayapp.traceway.ext.Traceway;
import com.tracewayapp.traceway.lifecycle.StartupTask;
import com.tracewayapp.traceway.web.limits.IngestSlots;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * An application that sells plans: it starts the server with components that use everything it can be extended with.
 * {@code backend-rust/tests/extensions.py} runs it.
 */
@Configuration(proxyBeanMethods = false)
@Import({Billing.class, ExampleController.class})
public class ExampleApplication {
    public static void main(String[] args) {
        Traceway.standalone(ExampleApplication.class);
    }

    @Bean
    PostgresMigrations notes() {
        return PostgresMigrations.of("schema_migrations_example", new TreeMap<>(Map.of("000001_create_example_ext",
                "CREATE TABLE IF NOT EXISTS example_ext_notes (id BIGSERIAL PRIMARY KEY, note TEXT NOT NULL)")), false);
    }

    @Bean
    StartupTask notesOnSqlite(Db db, JdbcClient jdbc) {
        return () -> {
            if (db.storage() != Storage.PGCH) {
                jdbc.sql("CREATE TABLE IF NOT EXISTS example_ext_notes (id INTEGER PRIMARY KEY, note TEXT NOT NULL)").update();
            }
        };
    }

    @Bean
    IngestSlots ingestSlots() {
        return new IngestSlots(12);
    }

    @Bean
    AsyncInserts asyncInserts() {
        return new AsyncInserts(true, 256);
    }
}
