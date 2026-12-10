package com.tcleaner.api;

import com.tcleaner.bot.BotExportStatusNotifier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkerBotControllerTest {

    @Test
    void forwardsQueueUpdateToSerializedBotNotifier() {
        BotExportStatusNotifier notifier = mock(BotExportStatusNotifier.class);
        ObjectProvider<BotExportStatusNotifier> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(notifier);
        WorkerBotController controller = new WorkerBotController(provider);

        controller.updateQueuePosition("export_1", 42L, 123L, 77, 6, 100, "Cancel export", "6-10");

        verify(notifier).updateQueuePosition("export_1", 42L, 123L, 77,
                6, 100, "Cancel export", "6-10");
    }

    @Test
    void reportsUnavailableWhenBotNotifierIsDisabled() {
        ObjectProvider<BotExportStatusNotifier> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        WorkerBotController controller = new WorkerBotController(provider);

        assertThrows(ResponseStatusException.class,
                () -> controller.updateQueuePosition("export_1", 42L, 123L, 77, 3, 10, null, null));
    }
}
