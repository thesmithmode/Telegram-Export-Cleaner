package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.events.StatsEventPayload;
import com.tcleaner.dashboard.events.StatsEventType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BotTerminalMessageTest {
    private final BotI18n i18n = new BotI18n(new BotI18nConfig().botMessageSource());

    @Test
    void failedExportOffersASelectionButtonBoundToItsTask() {
        var event = StatsEventPayload.builder().type(StatsEventType.EXPORT_FAILED)
                .taskId("export_one").botUserId(42L).build();
        var message = BotTerminalMessage.render(i18n, BotLanguage.EN, event, false);
        assertThat(message.keyboard().getKeyboard().stream().flatMap(java.util.Collection::stream))
                .anyMatch(button -> "range_again:export_one".equals(button.getCallbackData()));
        assertThat(message.text()).isEqualTo(i18n.msg(BotLanguage.EN, "bot.task.failed", "export_one"));
    }
}
