package com.tcleaner.bot;

import com.tcleaner.ai.AiVault;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ScheduledRecapControllerTest {
    ScheduledResultStore store = mock(ScheduledResultStore.class);
    ScheduledRecaps schedules = mock(ScheduledRecaps.class);
    AiVault vault = mock(AiVault.class);
    RecapQuota quota = mock(RecapQuota.class);
    @SuppressWarnings("unchecked") ObjectProvider<ScheduledRecapGenerator> generators = mock(ObjectProvider.class);
    ScheduledRecapService service = mock(ScheduledRecapService.class);
    BotI18n i18n = mock(BotI18n.class);
    BotUserUpserter users = mock(BotUserUpserter.class);
    OwnerAlerts alerts = mock(OwnerAlerts.class);
    ScheduledRecapController controller;
    @BeforeEach void setUp() { controller = new ScheduledRecapController(store, schedules, vault, quota, generators, service, i18n, users,
            new SqliteTransactionRetry(mock(org.springframework.transaction.PlatformTransactionManager.class),
                        mock(org.springframework.jdbc.core.JdbcTemplate.class),
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()), alerts); when(store.offered(anyLong(), anyString(), anyString())).thenReturn(true); }
    ScheduledResultStore.Result row(String status, String delivery, String error, String retry) {
        return new ScheduledResultStore.Result(1, "task", 2, "rev", 3, "export", status, delivery, error, retry);
    }
    @Test void warnsOnlyOnEscalatedConflictAndAcceptsOldClients() throws Exception {
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        var url = "/api/internal/scheduled-recaps/task/ack";
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(url)
                .contentType("application/json").content("""
                        {"owner":1,"deliveryId":"d"}
                        """)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
        verifyNoInteractions(alerts);
        var request = new ScheduledRecapController.Ack(1, "d", true);
        assertThat(controller.ack("task", request).getStatusCode().value()).isEqualTo(404);
        when(store.find(1, "task")).thenReturn(Optional.of(row("ready", "d", null, null)));
        assertThat(controller.ack("task", request).getStatusCode().value()).isEqualTo(409);
        when(store.find(1, "task")).thenReturn(Optional.of(row("delivered", "d", null, null)));
        assertThat(controller.ack("task", request).getStatusCode().value()).isEqualTo(200);
        verify(alerts, times(2)).failed(1, OwnerAlerts.Fault.DELIVERY_ACK);
    }

    @Test void otherDatabaseFailuresAreNeverRetried() {
        var unavailable = new org.springframework.dao.DataAccessResourceFailureException("offline");
        var constraint = new org.springframework.dao.DataIntegrityViolationException("invalid",
                new org.sqlite.SQLiteException("constraint", org.sqlite.SQLiteErrorCode.SQLITE_CONSTRAINT));
        when(store.find(1, "task")).thenThrow(unavailable, constraint);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.get("task", 1)).isSameAs(unavailable);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.get("task", 1)).isSameAs(constraint);
        verify(store, times(2)).find(1, "task");
    }

    @Test void retirementOnlyReturnsApprovedTasks() {
        var item = new ScheduledRecapController.Completed(1, "task", 2, 123);
        var keep = new ScheduledRecapController.Completed(1, "keep", 2, 123);
        when(store.retire(1, "task", 2, 123)).thenReturn(true);
        assertThat(controller.retire(java.util.Collections.nCopies(101, item)).getStatusCode().value()).isEqualTo(400);
        verifyNoInteractions(store);
        assertThat(controller.retire(java.util.List.of(item, keep)).getBody()).containsExactly("task");
    }

    @Test void prepareReplayDoesNotStartAgain() {
        when(service.prepare(1, 2, "task", "text", false)).thenReturn(new ScheduledRecapService.Prepared("pending", null, 0, null));
        assertThat(controller.prepare(new ScheduledRecapController.Prepare(1, 2, "task", "text", false)).getBody()).containsEntry("status", "pending");
        verifyNoInteractions(generators);
    }
    @Test void scheduleProbeChecksTheExactRun() {
        when(schedules.validTask(1, 2, "task")).thenReturn(true);
        assertThat(controller.current("task", 1, 2)).containsEntry("current", true);
        assertThat(controller.current("old", 1, 2)).containsEntry("current", false);
    }
    @Test void pendingCheckpointIsRecoveredAtTimeout() {
        when(store.find(1, "task")).thenReturn(Optional.of(row("preparing", null, null, null)),
                Optional.of(row("preparing", null, null, null)), Optional.of(row("ready", "delivery", null, null)));
        when(schedules.current(eq(1L), any())).thenReturn(true);
        when(vault.pendingDelivery(1, "export")).thenReturn(Optional.of("delivery"));
        when(store.ready(1, "task", "delivery")).thenReturn(true);
        when(vault.unsentAnswer(1, "delivery")).thenReturn(Optional.of("answer"));
        when(users.getLanguage(1)).thenReturn(Optional.empty());
        when(i18n.msg(BotLanguage.EN, "bot.ai.another_question")).thenReturn("Ask another");
        assertThat(controller.timeout("task", 1).getBody()).containsEntry("status", "ready").containsEntry("text", "answer").containsEntry("deliveryId", "delivery");
        verify(quota, never()).releaseUnsent(anyLong(), anyString());
    }
    @Test void cancelledScheduleCannotDeliver() {
        when(store.find(1, "task")).thenReturn(Optional.of(row("ready", "delivery", null, null)));
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "cancelled");
        verify(vault, never()).unsentAnswer(anyLong(), anyString());
    }
    @Test void failureUsesLocalizedMessage() {
        when(store.find(1, "task")).thenReturn(Optional.of(row("failed", null, "too_large", null)));
        when(schedules.current(eq(1L), any())).thenReturn(true);
        when(users.getLanguage(1)).thenReturn(Optional.empty());
        when(i18n.msg(BotLanguage.EN, "bot.ai.scheduled_error_context")).thenReturn("too large");
        assertThat(controller.get("task", 1).getBody()).containsEntry("text", "too large");
    }
    @Test void acknowledgementRequiresMatchingDeliveryAndQuota() {
        when(store.find(1, "task")).thenReturn(Optional.of(row("ready", "delivery", null, null)));
        assertThat(controller.ack("task", new ScheduledRecapController.Ack(1, "wrong")).getStatusCode().value()).isEqualTo(404);
        assertThat(controller.ack("task", new ScheduledRecapController.Ack(1, "delivery")).getStatusCode().value()).isEqualTo(409);
        verify(store, never()).delivered(anyLong(), anyString(), anyString());
        when(quota.delivered(1, "export", "delivery")).thenReturn(true);
        when(store.delivered(1, "task", "delivery")).thenReturn(true);
        assertThat(controller.ack("task", new ScheduledRecapController.Ack(1, "delivery")).getStatusCode().value()).isEqualTo(200);
    }
    @Test void internalEndpointRequiresApiKey() throws Exception {
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new com.tcleaner.api.ApiKeyFilter("secret")).build();
        when(store.find(1, "task")).thenReturn(Optional.empty());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/internal/scheduled-recaps/task").param("owner", "1"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/internal/scheduled-recaps/task").param("owner", "1").header("X-API-Key", "secret"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
    }

    @Test void validatesPrepareAndStartsOnlyNewWork() {
        assertThat(controller.prepare(new ScheduledRecapController.Prepare(0, 2, "task", "text", false)).getStatusCode().value()).isEqualTo(400);
        assertThat(controller.prepare(new ScheduledRecapController.Prepare(1, 0, "task", "text", false)).getStatusCode().value()).isEqualTo(400);
        assertThat(controller.prepare(new ScheduledRecapController.Prepare(1, 2, null, "text", false)).getStatusCode().value()).isEqualTo(400);
        assertThat(controller.prepare(new ScheduledRecapController.Prepare(1, 2, " ", "text", false)).getStatusCode().value()).isEqualTo(400);
        assertThat(controller.prepare(new ScheduledRecapController.Prepare(1, 2, "task", null, false)).getStatusCode().value()).isEqualTo(400);
        var settings = new ScheduledRecaps.Settings("rev", null, false, java.time.Instant.ofEpochSecond(3));
        when(service.prepare(1, 2, "task", "text", false)).thenReturn(new ScheduledRecapService.Prepared("pending", "export", 4, settings));
        var generator = mock(ScheduledRecapGenerator.class);
        when(generators.getIfAvailable()).thenReturn(generator);
        assertThat(controller.prepare(new ScheduledRecapController.Prepare(1, 2, "task", "text", false)).getBody()).containsEntry("status", "pending");
        verify(generator).start(1, 2, "task", "export", 4, settings);
        doThrow(new IllegalStateException()).when(generator).start(1, 2, "task", "export", 4, settings);
        assertThat(controller.prepare(new ScheduledRecapController.Prepare(1, 2, "task", "text", false)).getBody()).containsEntry("status", "failed");
        verify(store).failed(1, "task", "unavailable");
        when(generators.getIfAvailable()).thenReturn(null);
        assertThat(controller.prepare(new ScheduledRecapController.Prepare(1, 2, "task", "text", false)).getBody()).containsEntry("status", "failed");
    }

    @Test void terminalAndDeliveryStatuses() {
        when(store.find(1, "task")).thenReturn(Optional.empty());
        when(store.terminal(1, "task")).thenReturn(Optional.of(new ScheduledResultStore.Terminal(2, "file_only")));
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "cancelled");
        when(schedules.validTask(1, 2, "task")).thenReturn(true);
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "file_only");
        when(store.terminal(1, "task")).thenReturn(Optional.of(new ScheduledResultStore.Terminal(2, "cancelled")));
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "cancelled");
        when(store.find(1, "task")).thenReturn(Optional.of(row("delivered", "d", null, null)));
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "delivered");
        assertThat(controller.ack("task", new ScheduledRecapController.Ack(1, "d")).getStatusCode().value()).isEqualTo(200);
        when(store.find(1, "task")).thenReturn(Optional.of(row("preparing", null, null, null)));
        assertThat(controller.ack("task", new ScheduledRecapController.Ack(1, null)).getStatusCode().value()).isEqualTo(409);
        when(store.find(1, "task")).thenReturn(Optional.of(row("ready", "d", null, null)));
        when(schedules.current(eq(1L), any())).thenReturn(true);
        assertThat(controller.get("task", 1).getStatusCode().value()).isEqualTo(503);
    }

    @Test void recoversOrphanOnlyWhenInactive() {
        when(store.find(1, "task")).thenReturn(Optional.of(row("preparing", null, null, null)), Optional.of(row("failed", null, "orphan", null)));
        when(schedules.current(eq(1L), any())).thenReturn(true);
        var generator = mock(ScheduledRecapGenerator.class);
        when(generators.getIfAvailable()).thenReturn(generator);
        when(store.expireOrphan(1, "task")).thenReturn(true);
        when(users.getLanguage(1)).thenReturn(Optional.empty());
        when(i18n.msg(BotLanguage.EN, "bot.ai.scheduled_error_unknown")).thenReturn("failed");
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "failed");
        verify(store).expireOrphan(1, "task");
    }

    @Test void errorKindsHaveCorrectTextAndRetry() {
        when(schedules.current(eq(1L), any())).thenReturn(true);
        when(users.getLanguage(1)).thenReturn(Optional.empty());
        when(i18n.msg(eq(BotLanguage.EN), anyString())).thenAnswer(invocation -> invocation.getArgument(1));
        for (String code : new String[]{"analysis_timeout", "error_timeout", "error_network", "error_overload"}) {
            when(store.find(1, "task")).thenReturn(Optional.of(row("failed", null, code, "retry")));
            when(vault.recovery(1, "retry")).thenReturn(Optional.of(mock(AiVault.Recovery.class)));
            String reason = switch (code) { case "analysis_timeout", "error_timeout" -> "timeout"; case "error_overload" -> "overload"; default -> "unknown"; };
            assertThat(controller.get("task", 1).getBody()).containsEntry("retryData", "ai:retry:retry")
                    .containsEntry("retryLabel", "bot.ai.retry")
                    .containsEntry("text", "bot.ai.scheduled_error_" + reason);
        }
        for (String code : new String[]{"too_large", "unexpected", "tokens_exhausted"}) {
            when(store.find(1, "task")).thenReturn(Optional.of(row("failed", null, code, "retry")));
            assertThat(controller.get("task", 1).getBody()).doesNotContainKeys("retryData", "retryLabel")
                    .containsEntry("text", "bot.ai.scheduled_error_" + switch (code) {
                        case "too_large" -> "context";
                        case "tokens_exhausted" -> "tokens";
                        default -> "unknown";
                    });
        }
        when(store.find(1, "task")).thenReturn(Optional.of(row("failed", null, "error_timeout", "retry")));
        when(vault.recovery(1, "retry")).thenReturn(Optional.empty());
        assertThat(controller.get("task", 1).getBody()).doesNotContainKey("retryData");
    }

    @Test void pendingWorkIsNotExpiredWhileActiveOrBeforeTimeout() {
        when(store.find(1, "task")).thenReturn(Optional.of(row("preparing", null, null, null)));
        when(schedules.current(eq(1L), any())).thenReturn(true);
        when(vault.pendingDelivery(1, "export")).thenReturn(Optional.of("delivery"));
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "pending");
        when(vault.pendingDelivery(1, "export")).thenReturn(Optional.empty());
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "pending");
        var generator = mock(ScheduledRecapGenerator.class);
        when(generators.getIfAvailable()).thenReturn(generator);
        when(generator.active(1, "export")).thenReturn(true, false);
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "pending");
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "pending");
        verify(store, times(1)).expireOrphan(1, "task");
    }

    @Test void acceptsMissingTextForOversizedExportAndRejectsUnknownAck() {
        when(service.prepare(1, 2, "task", null, true)).thenReturn(new ScheduledRecapService.Prepared("failed", null, 0, null));
        assertThat(controller.prepare(new ScheduledRecapController.Prepare(1, 2, "task", null, true)).getBody()).containsEntry("status", "failed");
        assertThat(controller.ack("missing", new ScheduledRecapController.Ack(1, "delivery")).getStatusCode().value()).isEqualTo(404);
    }

    @Test void cancelledPreparationOnlyReleasesExistingPendingDelivery() {
        when(store.find(1, "task")).thenReturn(Optional.of(row("preparing", null, null, null)));
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "cancelled");
        verifyNoInteractions(quota);
        when(vault.pendingDelivery(1, "export")).thenReturn(Optional.of("pending"));
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "cancelled");
        verify(quota).discardScheduledDelivery(1, "export", "pending");
        when(store.find(1, "task")).thenReturn(Optional.of(row("failed", null, "error_timeout", null)));
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "cancelled");
        verifyNoMoreInteractions(quota);
    }

    @Test void lostOfferRaceDoesNotExposeAnswerOrAllowRetryWithoutRecovery() {
        when(schedules.current(eq(1L), any())).thenReturn(true);
        when(store.find(1, "task")).thenReturn(Optional.of(row("ready", "d", null, null)));
        when(vault.unsentAnswer(1, "d")).thenReturn(Optional.of("answer"));
        when(store.offered(1, "task", "d")).thenReturn(false);
        var response = controller.get("task", 1);
        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody()).isNull();
        when(store.find(1, "task")).thenReturn(Optional.of(row("failed", null, "error_timeout", null)));
        when(i18n.msg(BotLanguage.EN, "bot.ai.scheduled_error_timeout")).thenReturn("timeout");
        assertThat(controller.get("task", 1).getBody()).doesNotContainKey("retryData");
        assertThat(ScheduledRecapErrors.retryable(null)).isFalse();
    }

    @Test void interruptedBackoffStopsImmediately() {
        var busy = new org.springframework.dao.DataAccessResourceFailureException("busy",
                new org.sqlite.SQLiteException("locked", org.sqlite.SQLiteErrorCode.SQLITE_BUSY));
        when(store.find(1, "task")).thenThrow(busy);
        Thread.currentThread().interrupt();
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.get("task", 1))
                    .isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        verify(store).find(1, "task");
    }

    @Test void beginBusyCanRetryButUncertainCommitCannot() {
        var manager = mock(org.springframework.transaction.PlatformTransactionManager.class);
        var status = mock(org.springframework.transaction.TransactionStatus.class);
        var busy = new org.sqlite.SQLiteException("locked", org.sqlite.SQLiteErrorCode.SQLITE_BUSY);
        var begin = new org.springframework.transaction.CannotCreateTransactionException("busy", busy);
        var commit = new org.springframework.transaction.TransactionSystemException("unknown", busy);
        when(manager.getTransaction(any())).thenThrow(begin).thenReturn(status);
        doThrow(commit).when(manager).commit(status);
        var retry = new SqliteTransactionRetry(manager, mock(org.springframework.jdbc.core.JdbcTemplate.class),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> retry.run("get", this, () -> store.find(1, "task")))
                .isSameAs(commit);
        verify(manager, times(2)).getTransaction(any());
        verify(store).find(1, "task");
    }
}
