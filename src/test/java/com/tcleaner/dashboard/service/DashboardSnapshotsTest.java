package com.tcleaner.dashboard.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DashboardSnapshotsTest {
    @Test
    void scheduleIsThreeHoursApartAcrossMidnight() throws Exception {
        var config = DashboardSnapshots.class.getDeclaredMethod("schedule").getAnnotation(Scheduled.class);
        assertThat(config.zone()).isEqualTo("UTC");
        var cron = CronExpression.parse(config.cron());
        var last = LocalDateTime.of(2026, 12, 31, 21, 17);
        for (int i = 0; i < 9; i++) {
            assertThat(cron.next(last)).isEqualTo(last.plusHours(3));
            last = last.plusHours(3);
        }
    }

    @Test
    void overlappingTicksAreSkippedAndFailureDoesNotDisableFutureTicks(@TempDir Path temp) throws Exception {
        var calls = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        class Controlled extends DashboardSnapshots {
            volatile Thread worker;
            Controlled() { super(temp.resolve("dashboard.db").toString()); }
            @Override
            public boolean snapshot() throws SQLException {
                worker = Thread.currentThread();
                int attempt = calls.incrementAndGet();
                if (attempt == 1) {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    throw new SQLException("simulated failure");
                }
                return attempt == 2;
            }
        }
        var task = new Controlled();
        task.schedule();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        task.schedule();
        release.countDown();
        task.worker.join(5000);
        assertThat(calls.get()).isOne();
        for (int i = 2; i <= 3; i++) {
            task.schedule();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (calls.get() < i && System.nanoTime() < until) Thread.sleep(5);
            task.worker.join(5000);
            assertThat(calls.get()).isEqualTo(i);
        }
    }

    @Test
    void partialSchemaCannotReplaceLastGoodFile(@TempDir Path temp) throws Exception {
        var db = temp.resolve("dashboard.db");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE recap_sales(id INTEGER PRIMARY KEY)");
        }
        var directory = Files.createDirectory(temp.resolve("finance"));
        var previous = Files.writeString(directory.resolve("stars-1000000000000.db"), "keep");
        Files.writeString(directory.resolve(".pending"), "interrupted");
        assertThatThrownBy(() -> new DashboardSnapshots(db.toString()).snapshot())
                .isInstanceOf(SQLException.class).hasMessageContaining("recap_orders");
        assertThat(previous).hasContent("keep");
        assertThat(directory.resolve(".pending")).doesNotExist();
    }
}
