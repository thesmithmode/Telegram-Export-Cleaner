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
    ScheduledRecapController controller;
    @BeforeEach void setUp() { controller = new ScheduledRecapController(store, schedules, vault, quota, generators, service, i18n, users); }
    ScheduledResultStore.Result row(String status, String delivery, String error, String retry) {
        return new ScheduledResultStore.Result(1, "task", 2, "rev", 3, "export", status, delivery, error, retry);
    }
    @Test void prepareReplayDoesNotStartAgain() {
        when(service.prepare(1, 2, "task", "text", false)).thenReturn(new ScheduledRecapService.Prepared("pending", null, 0, null));
        assertThat(controller.prepare(new ScheduledRecapController.Prepare(1, 2, "task", "text", false)).getBody()).containsEntry("status", "pending");
        verifyNoInteractions(generators);
    }
    @Test void pendingCheckpointIsRecovered() {
        when(store.find(1, "task")).thenReturn(Optional.of(row("preparing", null, null, null)), Optional.of(row("ready", "delivery", null, null)));
        when(schedules.current(eq(1L), any())).thenReturn(true);
        when(vault.pendingDelivery(1, "export")).thenReturn(Optional.of("delivery"));
        when(store.ready(1, "task", "delivery")).thenReturn(true);
        when(vault.unsentAnswer(1, "delivery")).thenReturn(Optional.of("answer"));
        when(users.getLanguage(1)).thenReturn(Optional.empty());
        when(i18n.msg(BotLanguage.EN, "bot.ai.another_question")).thenReturn("Ask another");
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "ready").containsEntry("text", "answer").containsEntry("deliveryId", "delivery");
    }
    @Test void cancelledScheduleCannotDeliver() {
        when(store.find(1, "task")).thenReturn(Optional.of(row("ready", "delivery", null, null)));
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "cancelled");
        verifyNoInteractions(vault);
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

}
