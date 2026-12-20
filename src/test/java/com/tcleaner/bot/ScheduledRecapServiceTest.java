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
}
