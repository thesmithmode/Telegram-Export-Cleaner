package com.tcleaner.dashboard.service;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;


import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Comparator;

import java.util.concurrent.atomic.AtomicBoolean;

/** Short-term recovery points, independent of host archives and their rotation. */
@Component
@ConditionalOnProperty(name = "dashboard.snapshots.enabled", havingValue = "true")
public class DashboardSnapshots {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(DashboardSnapshots.class);
    private static final String[] TABLES = {
            "recap_sales", "recap_orders", "recap_free_day", "recap_plans", "recap_free", "recap_overrides",
            "recap_usage", "recap_jobs", "recap_bonus", "recap_recurring", "recap_checkouts", "recap_adjustments",
            "recap_refunds", "recap_grants", "recap_payment_review", "recap_refund_approvals", "recap_job_allocations",
            "export_premium", "recap_compensation_incidents", "recap_compensation_awards"
    };
    private final Path source;
    private final Path directory;
    private final AtomicBoolean busy = new AtomicBoolean();

    public DashboardSnapshots(@Value("${DASHBOARD_DB_PATH}") String database) {
        source = Path.of(database).toAbsolutePath();
        directory = source.resolveSibling("finance");
    }

    @Scheduled(cron = "0 17 */3 * * *", zone = "UTC")
    void schedule() {
        if (!busy.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                if (snapshot()) LOG.info("Financial checkpoint verified");
            } catch (Exception ex) {
                LOG.error("Financial checkpoint failed", ex);
            } finally {
                busy.set(false);
            }
        });
    }

    public boolean snapshot() throws SQLException, IOException {
        var guard = source.resolveSibling(".backup.lock");
        try {
            Files.createFile(guard);
        } catch (java.nio.file.FileAlreadyExistsException exists) {
            // The host backup uses the same inode with an exclusive POSIX lock.
        }
        try (var channel = FileChannel.open(guard, StandardOpenOption.READ);
             var lock = channel.tryLock(0, Long.MAX_VALUE, true)) {
            if (lock == null) {
                LOG.info("Full backup in progress, skipping financial checkpoint");
                return false;
            }
            return writeSnapshot();
        }
    }

    private boolean writeSnapshot() throws SQLException, IOException {
        Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")));
        if (Files.getFileStore(directory).getUsableSpace() < 268435456L) {
            throw new IOException("Insufficient space for financial checkpoint");
        }
        var tmp = directory.resolve(".pending");
        Files.deleteIfExists(tmp);
        Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            // A new SQLite file never contains free pages from the export database.
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + tmp);
                 var attach = db.prepareStatement("ATTACH DATABASE ? AS live");
                 var statement = db.createStatement()) {
                statement.executeQuery("PRAGMA journal_mode=MEMORY").close();
                attach.setString(1, source.toUri() + "?mode=ro");
                attach.execute();
                db.setAutoCommit(false);
                for (String table : TABLES) {
                    statement.execute("CREATE TABLE main." + table + " AS SELECT * FROM live." + table + " ORDER BY rowid");
                }
                db.commit();
            }
            try (var check = DriverManager.getConnection("jdbc:sqlite:" + tmp.toUri() + "?mode=ro&immutable=1");
                 var statement = check.createStatement();
                 var result = statement.executeQuery("PRAGMA integrity_check")) {
                if (!result.next() || !"ok".equals(result.getString(1))) throw new SQLException("Invalid snapshot");
            }
            try (var files = Files.list(directory)) {
                var old = files.filter(p -> p.getFileName().toString().matches("stars-[0-9]{13}[.]db"))
                        .sorted(Comparator.reverseOrder()).toList();
                if (!old.isEmpty() && Files.mismatch(tmp, old.getFirst()) == -1) return false;
                var target = directory.resolve("stars-" + System.currentTimeMillis() + ".db");
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
                for (int i = 3; i < old.size(); i++) Files.delete(old.get(i));
                return true;
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
