package com.tcleaner.dashboard.service;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.sqlite.SQLiteConnection;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Short-term recovery points, independent of host archives and their rotation. */
@Component
@ConditionalOnProperty(name = "dashboard.snapshots.enabled", havingValue = "true")
public class DashboardSnapshots {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(DashboardSnapshots.class);
    private final DataSource source;
    private final Path directory;
    private final AtomicBoolean busy = new AtomicBoolean();

    public DashboardSnapshots(DataSource source, @Value("${DASHBOARD_DB_PATH}") String database) {
        this.source = source;
        directory = Path.of(database).toAbsolutePath().resolveSibling("checkpoints");
    }

    @Scheduled(initialDelay = 5, fixedDelay = 60, timeUnit = TimeUnit.MINUTES)
    void schedule() {
        if (!busy.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                snapshot();
                LOG.info("Dashboard checkpoint verified");
            } catch (Exception ex) {
                LOG.error("Dashboard checkpoint failed", ex);
            } finally {
                busy.set(false);
            }
        });
    }

    public void snapshot() throws SQLException, IOException {
        Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")));
        var tmp = Files.createTempFile(directory, ".snapshot-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            try (var connection = source.getConnection(); var statement = connection.createStatement()) {
                try (var size = statement.executeQuery("""
                        SELECT page_count * page_size FROM pragma_page_count, pragma_page_size
                        """)) {
                    if (!size.next() || Files.getFileStore(directory).getUsableSpace() < 2 * size.getLong(1) + 268435456L) {
                        throw new IOException("Insufficient space for dashboard checkpoint");
                    }
                }
                var db = connection.unwrap(SQLiteConnection.class).getDatabase();
                if (db.backup("main", tmp.toString(), null) != 0) throw new SQLException("SQLite backup failed");
            }
            try (var check = DriverManager.getConnection("jdbc:sqlite:" + tmp.toUri() + "?mode=ro&immutable=1");
                 var statement = check.createStatement()) {
                try (var result = statement.executeQuery("PRAGMA integrity_check")) {
                    if (!result.next() || !"ok".equals(result.getString(1))) throw new SQLException("Invalid snapshot");
                }
                statement.executeQuery("SELECT charge FROM recap_orders LIMIT 1").close();
                statement.executeQuery("SELECT charge FROM recap_recurring LIMIT 1").close();
            }
            var target = directory.resolve("dashboard-" + System.currentTimeMillis() + ".db");
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
            try (var files = Files.list(directory)) {
                var old = files.filter(p -> p.getFileName().toString().matches("dashboard-[0-9]{13}[.]db"))
                        .filter(p -> !p.equals(target)).sorted(Comparator.reverseOrder()).skip(5).toList();
                for (var file : old) Files.delete(file);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
