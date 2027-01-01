package com.tcleaner.bot;

import com.tcleaner.core.TelegramExporter;
import com.tcleaner.dashboard.events.StatsEventPayload;
import com.tcleaner.dashboard.events.StatsEventType;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.service.ingestion.ChatUpserter;
import com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@DirtiesContext
@SpringBootTest(properties = {"spring.datasource.hikari.maximum-pool-size=3", "ai.analysis-enabled=true",
        "ai.master-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="})
class ScheduledRecapWalTest {
    @TempDir static Path temp;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + temp.resolve("wal.db")
                + "?date_class=text&journal_mode=WAL&foreign_keys=on&synchronous=FULL&busy_timeout=5000");
    }

    // Background cleanup and cron jobs must not take connections reserved for the competing transactions.
    @MockitoBean TaskScheduler scheduler;
    @MockitoBean TelegramExporter exporter;
    @MockitoBean ScheduledRecapGenerator generator;
    @Autowired SubscriptionService subscriptions;
    @Autowired ScheduledRecaps schedules;
    @Autowired ChatUpserter chats;
    @Autowired BotUserUpserter users;
    @Autowired ExportJobProducer producer;
    @Autowired ExportEventIngestionService stats;
    @Autowired ScheduledRecapController controller;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate db;
    @Autowired SqliteTransactionRetry retry;
    @Autowired EntityManager em;

    private ScheduledRecapController.Prepare dispatch(long owner) {
        users.setLanguage(owner, "ru");
        var chat = chats.upsert("channel" + owner, "@channel" + owner, null, null, Instant.now());
        var sub = subscriptions.create(owner, chat.getId(), 24, "10:00", null, true);
        Instant end = Instant.parse("2026-03-01T04:30:00Z");
        assertThat(subscriptions.claimRun(sub.getId(), sub.getVersion(), end, end.minusSeconds(86400))).isTrue();
        db.update("INSERT INTO ai_schedules(id,owner,revision,enabled_at) VALUES (?,?,'initial',?)",
                sub.getId(), owner, end.getEpochSecond() - 1);
        String task = producer.subscriptionTaskId(owner, sub.getId(), "2026-03-01T04:30:00");
        return new ScheduledRecapController.Prepare(owner, sub.getId(), task, "text", false);
    }

    @Test void concurrentMeasurementAndDuplicatePrepareGenerateOnce() throws Exception {
        var request = dispatch(42);
        stats.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_STARTED).taskId(request.taskId())
                .botUserId(42L).chatIdRaw("@channel42").source("bot").status("queued").ts(Instant.now()).build());
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var measurement = executor.submit(() -> tx.executeWithoutResult(status -> {
                stats.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_BYTES_MEASURED)
                        .taskId(request.taskId()).bytesCount(33780L).ts(Instant.now()).build());
                em.flush();
                locked.countDown();
                await(release);
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            var first = executor.submit(() -> controller.prepare(request));
            var second = executor.submit(() -> controller.prepare(request));
            try {
                assertThatThrownBy(() -> first.get(400, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
            } finally {
                release.countDown();
            }
            measurement.get();
            assertThat(first.get().getBody()).containsEntry("status", "pending");
            assertThat(second.get().getBody()).containsEntry("status", "pending");
        }
        var fallback = new ScheduledRecapController.FileOnly(42, request.subscriptionId(), request.taskId());
        assertThat(controller.fileOnly(fallback).getBody()).containsEntry("status", "pending");
        verify(generator).start(eq(42L), eq(request.subscriptionId()), eq(request.taskId()), anyString(), eq(4), any());
        assertThat(db.queryForObject("SELECT count(*) FROM ai_exports WHERE owner=42", Integer.class)).isOne();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test void fileOnlyIsTerminalAndRevocationStillWins() {
        var request = dispatch(43);
        var fallback = new ScheduledRecapController.FileOnly(43, request.subscriptionId(), request.taskId());
        var first = controller.fileOnly(fallback).getBody();
        assertThat(first).containsEntry("status", "file_only").containsKey("text");
        assertThat(schedules.claim(43, request.subscriptionId(), request.taskId())).isEmpty();
        db.update("DELETE FROM ai_schedules WHERE owner=43");
        assertThat(controller.prepare(request).getBody()).isEqualTo(first);
        assertThat(controller.fileOnly(fallback).getBody()).isEqualTo(first);
        assertThat(controller.get(request.taskId(), 43).getBody()).isEqualTo(first);
        subscriptions.pause(request.subscriptionId());
        assertThat(controller.fileOnly(fallback).getBody()).containsEntry("status", "cancelled");
        verifyNoInteractions(generator);
    }

    @Test void earlierLegacyClaimPreventsFileOnlyRecovery() {
        var request = dispatch(50);
        assertThat(schedules.claim(50, request.subscriptionId(), request.taskId())).isPresent();
        var fallback = new ScheduledRecapController.FileOnly(50, request.subscriptionId(), request.taskId());
        assertThat(controller.fileOnly(fallback).getBody()).containsOnly(entry("status", "cancelled"));
        assertThat(db.queryForObject("SELECT count(*) FROM scheduled_terminal WHERE owner=50", Integer.class)).isZero();
        verifyNoInteractions(generator);
    }

    @Test void normalFileOnlyStaysSilentAcrossRecovery() {
        var request = dispatch(48);
        db.update("DELETE FROM ai_schedules WHERE owner=48");
        var fallback = new ScheduledRecapController.FileOnly(48, request.subscriptionId(), request.taskId());
        assertThat(controller.fileOnly(fallback).getBody()).containsOnly(entry("status", "file_only"));
        assertThat(controller.prepare(request).getBody()).containsOnly(entry("status", "file_only"));
        verifyNoInteractions(generator);
    }

    @Test void registrationDoesNotWaitForManualMaterialization(@Autowired com.tcleaner.ai.AiVault vault) throws Exception {
        var request = dispatch(49);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            // Synchronized methods lock the service instance, not Spring's transaction proxy.
            synchronized (org.springframework.test.util.AopTestUtils.getUltimateTargetObject(vault)) {
                var result = executor.submit(() -> controller.prepare(request));
                assertThat(result.get(4, TimeUnit.SECONDS).getBody()).containsEntry("status", "pending");
            }
        }
    }

    @Test void writerIsHeldBeforeReadsAndConnectionSettingsAreRestored() throws Exception {
        // Use a disposable contender so a zero timeout cannot leak into the application pool.
        try (var other = java.sql.DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("wal.db") + "?busy_timeout=0");
             var statement = other.createStatement()) {
            retry.prepare("prepare", this, () -> {
                assertThat(db.queryForObject("PRAGMA busy_timeout", Integer.class)).isEqualTo(5000);
                em.unwrap(org.hibernate.Session.class).doWork(connection -> {
                    var bound = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(db.getDataSource());
                    assertThat(connection.unwrap(org.sqlite.SQLiteConnection.class))
                            .isSameAs(bound.unwrap(org.sqlite.SQLiteConnection.class));
                    org.springframework.jdbc.datasource.DataSourceUtils.releaseConnection(bound, db.getDataSource());
                });
                assertThatThrownBy(() -> statement.execute("BEGIN IMMEDIATE")).hasMessageContaining("SQLITE_BUSY");
                return true;
            }, value -> value);
            statement.execute("BEGIN IMMEDIATE");
            statement.execute("ROLLBACK");
        }
    }

    @Test void preparationsUnderConcurrentStatisticsWrites() throws Exception {
        var initial = dispatch(44);
        long id = initial.subscriptionId();
        int runs = Integer.getInteger("recap.stress.runs", 10);
        stats.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_STARTED).taskId(initial.taskId())
                .botUserId(44L).chatIdRaw("@channel44").source("bot").status("queued").ts(Instant.now()).build());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var writer = executor.submit(() -> {
                for (int i = 0; i < runs; i++) {
                    stats.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_BYTES_MEASURED)
                            .taskId(initial.taskId()).bytesCount(33780L + i).ts(Instant.now()).build());
                }
            });
            for (int i = 0; i < runs; i++) {
                var end = java.time.LocalDateTime.of(2026, 3, 1, 4, 30).plusHours(i);
                String stamp = java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(end);
                db.update("UPDATE chat_subscriptions SET last_run_at=? WHERE id=?", stamp.replace('T', ' '), id);
                String task = producer.subscriptionTaskId(44, id, stamp);
                var request = new ScheduledRecapController.Prepare(44, id, task, "text", false);
                assertThat(controller.prepare(request).getBody()).containsEntry("status", "pending");
            }
            writer.get();
        }
        verify(generator, times(runs)).start(eq(44L), eq(id), anyString(), anyString(), eq(4), any());
        assertThat(db.queryForObject("SELECT count(*) FROM ai_exports WHERE owner=44", Integer.class)).isEqualTo(runs);
    }

    @Test void languageChangeWaitsForConcurrentWriter() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var other = db.getDataSource().getConnection(); var statement = other.createStatement()) {
            var started = new CountDownLatch(1);
            statement.execute("BEGIN IMMEDIATE");
            java.util.concurrent.Future<?> change;
            try {
                change = executor.submit(() -> {
                    started.countDown();
                    users.setLanguage(51, "ru");
                });
                await(started);
                assertThatThrownBy(() -> change.get(400, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
            } finally {
                statement.execute("ROLLBACK");
            }
            change.get(5, TimeUnit.SECONDS);
        }
        assertThat(users.getLanguage(51)).contains("ru");
    }

    @Test void rollbackBeforeRetryAndNoReplayAfterCommit() {
        var request = dispatch(45);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var busy = new org.springframework.dao.DataAccessResourceFailureException("busy",
                new org.sqlite.SQLiteException("snapshot", org.sqlite.SQLiteErrorCode.SQLITE_BUSY_SNAPSHOT));
        assertThatThrownBy(() -> retry.prepare("prepare", this, () -> {
            assertThat(db.queryForObject("SELECT last_task FROM ai_schedules WHERE owner=45", String.class)).isNull();
            db.update("UPDATE ai_schedules SET last_task=? WHERE owner=45", request.taskId());
            if (attempts.incrementAndGet() == 1) throw busy;
            return true;
        }, value -> { throw busy; })).isSameAs(busy);
        assertThat(attempts.get()).isEqualTo(2);
        assertThat(db.queryForObject("SELECT last_task FROM ai_schedules WHERE owner=45", String.class))
                .isEqualTo(request.taskId());
    }

    @Test void sustainedWriterReturnsExplicit503() throws Exception {
        var request = dispatch(46);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        try (var other = db.getDataSource().getConnection(); var statement = other.createStatement()) {
            statement.execute("BEGIN IMMEDIATE");
            try {
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/internal/scheduled-recaps/prepare").contentType("application/json")
                        .content("""
                                {"owner":46,"subscriptionId":%d,"taskId":"%s","text":"text","tooLarge":false}
                                """.formatted(request.subscriptionId(), request.taskId())))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isServiceUnavailable())
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("SQLITE_BUSY"))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.retryable").value(true));
            } finally {
                statement.execute("ROLLBACK");
            }
        }
        verifyNoInteractions(generator);
        assertThat(controller.prepare(request).getBody()).containsEntry("status", "pending");
    }

    @Test void staleWalSnapshotRestartsAllReads() throws Exception {
        dispatch(47);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        try (var other = db.getDataSource().getConnection(); var statement = other.createStatement()) {
            retry.run("get", this, () -> {
                String previous = db.queryForObject("SELECT revision FROM ai_schedules WHERE owner=47", String.class);
                if (attempts.incrementAndGet() == 1) {
                    try {
                        statement.executeUpdate("UPDATE ai_schedules SET revision='changed' WHERE owner=47");
                    } catch (java.sql.SQLException failure) {
                        throw new AssertionError(failure);
                    }
                } else {
                    assertThat(previous).isEqualTo("changed");
                }
                return db.update("UPDATE ai_schedules SET last_task='done' WHERE owner=47");
            });
        }
        assertThat(attempts.get()).isEqualTo(2);
    }
}
