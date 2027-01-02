package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BotQueueProgressTest {
    private final BotI18n i18n = new BotI18n(new BotI18nConfig().botMessageSource());

    @Test
    void usesOwnersLanguageForPositionAndButton() {
        var message = BotQueueProgress.render(i18n, BotLanguage.DE, "fixture", 2, 4, "old label from worker", null);
        assertThat(message.text()).isEqualTo("🕐 Du bist in der Warteschlange: Platz 2/4. Bitte warten…");
        assertThat(message.keyboard().getKeyboard().getFirst().getFirst().getText())
                .isEqualTo(i18n.msg(BotLanguage.DE, "bot.button.cancel_export"));
    }

    @Test
    void bucketDoesNotPresentSampledRankAsExact() {
        var message = BotQueueProgress.render(i18n, BotLanguage.EN, "fixture", 6, 100, "Cancel", "6-10");
        assertThat(message.text()).isEqualTo("🕐 You are around positions 6-10 in the queue. Please wait…");
        assertThat(message.keyboard()).isNotNull();
    }

    @Test
    void addsCancellationButtonOnlyForNonblankLabel() {
        var waiting = BotQueueProgress.render(i18n, BotLanguage.EN, "fixture", 3, 10, "Cancel", null);
        assertThat(waiting.text()).contains("3/10");
        var button = waiting.keyboard().getKeyboard().getFirst().getFirst();
        assertThat(button.getCallbackData()).isEqualTo("cancel_export:fixture");
        assertThat(button.getText()).isEqualTo("❌ Cancel export");
        var started = BotQueueProgress.render(i18n, BotLanguage.EN, "fixture", 0, 10, "", null);
        assertThat(started.text()).isEqualTo("⏳ Your export has started…");
        assertThat(started.keyboard()).isNull();
        var another = BotQueueProgress.render(i18n, BotLanguage.EN, "fixture", 1, 10, null, null);
        assertThat(another.text()).contains("1/10");
        assertThat(another.keyboard()).isNull();
    }
}
