package com.tcleaner.dashboard;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.sqlite.SQLiteConnection;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** HTTP handlers commit on a separate thread. Restore the complete in-memory database between tests. */
public final class DashboardDatabase implements BeforeEachCallback, AfterEachCallback {
    private DataSource source;
    private Path snapshot;

    @Override
    public void beforeEach(ExtensionContext context) throws Exception {
        source = SpringExtension.getApplicationContext(context).getBean(DataSource.class);
        try (var connection = source.getConnection()) {
            requireMemoryDatabase(connection);
            var file = Files.createTempFile("dashboard-before-", ".sqlite");
            try {
                assertEquals(0, connection.unwrap(SQLiteConnection.class).getDatabase()
                        .backup("main", file.toString(), null), "SQLite backup");
                snapshot = file;
            } finally {
                if (snapshot == null) Files.deleteIfExists(file);
            }
        }
    }

    private static void requireMemoryDatabase(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT file FROM pragma_database_list WHERE name='main'")) {
            if (!rows.next() || !"".equals(rows.getString(1))) {
                throw new IllegalStateException("Expected the in-memory dashboard test database");
            }
        }
    }

    @Override
    public void afterEach(ExtensionContext context) throws Exception {
        if (snapshot == null) return;
        try (var connection = source.getConnection()) {
            requireMemoryDatabase(connection);
            assertEquals(0, connection.unwrap(SQLiteConnection.class).getDatabase()
                    .restore("main", snapshot.toString(), null), "SQLite restore");
        } finally {
            Files.deleteIfExists(snapshot);
        }
    }
}
