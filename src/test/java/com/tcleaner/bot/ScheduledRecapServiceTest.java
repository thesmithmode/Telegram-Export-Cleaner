package com.tcleaner.bot;

import com.tcleaner.ai.AiVault;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ScheduledRecapServiceTest {
    ScheduledResultStore store = mock(ScheduledResultStore.class);
    ScheduledRecaps schedules = mock(ScheduledRecaps.class);
    AiVault vault = mock(AiVault.class);
    ScheduledRecapService service = new ScheduledRecapService(store, schedules, vault);

    @Test void noRecapIsFileOnlyAndInvalidTaskIsCancelled() {
        when(schedules.validTask(1, 2, "valid")).thenReturn(true);
        assertThat(service.prepare(1, 2, "valid", "text", false).status()).isEqualTo("file_only");
        verify(store).terminal(1, 2, "valid", "file_only");
        assertThat(service.prepare(1, 2, "old", "text", false).status()).isEqualTo("cancelled");
        verify(store).terminal(1, 2, "old", "cancelled");
        verifyNoInteractions(vault);
    }

    @Test void largeRecapFailsWithoutStoringTheText() {
        var settings = new ScheduledRecaps.Settings("rev", null, false, Instant.ofEpochSecond(3));
        when(schedules.validTask(1, 2, "task")).thenReturn(true);
        when(schedules.settings(1, 2)).thenReturn(Optional.of(settings));
        when(schedules.claim(1, 2, "task")).thenReturn(Optional.of(settings));
        assertThat(service.prepare(1, 2, "task", "", true).status()).isEqualTo("failed");
        verify(store).failed(1, "task", "too_large");
        verifyNoInteractions(vault);
    }
    private ScheduledRecaps.Settings configured() {
        var settings = new ScheduledRecaps.Settings("rev", null, false, Instant.ofEpochSecond(3));
        when(schedules.validTask(1, 2, "task")).thenReturn(true);
        when(schedules.settings(1, 2)).thenReturn(Optional.of(settings));
        when(schedules.claim(1, 2, "task")).thenReturn(Optional.of(settings));
        return settings;
    }

    @Test void vaultUnavailableIsRecordedAsFailure() {
        configured();
        when(vault.register(eq(1L), any())).thenThrow(new AiVault.Unavailable());
        var prepared = service.prepare(1, 2, "task", "text", false);
        assertThat(prepared.status()).isEqualTo("failed");
        assertThat(prepared.exportId()).isNull();
        verify(store).create(eq(1L), eq("task"), eq(2L), eq("rev"), eq(3L), anyString());
        verify(store).failed(1, "task", "unavailable");
    }

    @Test void preparesSnapshotAndDoesNotRepeatAnExistingTask() {
        var settings = configured();
        when(vault.register(eq(1L), any())).thenReturn("snapshot");
        var result = service.prepare(1, 2, "task", "text", false);
        assertThat(result.exportId()).isEqualTo("snapshot");
        assertThat(result.size()).isEqualTo(4);
        assertThat(result.settings()).isEqualTo(settings);
        var existing = new ScheduledResultStore.Result(1, "task", 2, "rev", 3, "snapshot", "preparing", null, null, null);
        when(store.find(1, "task")).thenReturn(Optional.of(existing));
        assertThat(service.prepare(1, 2, "task", "text", false).status()).isEqualTo("pending");
        when(store.find(1, "task")).thenReturn(Optional.of(new ScheduledResultStore.Result(1, "task", 2, "rev", 3, "snapshot", "failed", null, "unavailable", null)));
        assertThat(service.prepare(1, 2, "task", "text", false).status()).isEqualTo("failed");
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> service.prepare(1, 3, "task", "text", false))).isInstanceOf(IllegalArgumentException.class);
        verify(vault, times(1)).register(eq(1L), any());
    }

    @Test void terminalReplayAndClaimRejection() {
        when(store.terminal(1, "task")).thenReturn(Optional.of(new ScheduledResultStore.Terminal(2, "file_only")));
        when(schedules.validTask(1, 2, "task")).thenReturn(true, false);
        assertThat(service.prepare(1, 2, "task", "", false).status()).isEqualTo("file_only");
        assertThat(service.prepare(1, 2, "task", "", false).status()).isEqualTo("cancelled");
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> service.prepare(1, 3, "task", "", false))).isInstanceOf(IllegalArgumentException.class);
        when(store.terminal(1, "task")).thenReturn(Optional.of(new ScheduledResultStore.Terminal(2, "cancelled")));
        assertThat(service.prepare(1, 2, "task", "", false).status()).isEqualTo("cancelled");
        when(store.terminal(1, "task")).thenReturn(Optional.empty());
        when(schedules.validTask(1, 2, "task")).thenReturn(true);
        when(schedules.settings(1, 2)).thenReturn(Optional.of(new ScheduledRecaps.Settings("rev", null, false)));
        when(schedules.claim(1, 2, "task")).thenReturn(Optional.empty());
        assertThat(service.prepare(1, 2, "task", "", false).status()).isEqualTo("cancelled");
    }

}
