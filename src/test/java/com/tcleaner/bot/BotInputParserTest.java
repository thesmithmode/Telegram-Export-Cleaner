package com.tcleaner.bot;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BotInputParserTest {

    @Test
    void missingTelegramFieldsDoNotFabricateADateOrTopic() {
        assertThat(BotInputParser.extractUsername(null)).isNull();
        assertThat(BotInputParser.extractTopicId(null)).isNull();
        assertThat(BotInputParser.parseDate(null)).isNull();
    }

    @Test
    void missingBotLanguageUsesEnglishForMessages() {
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        assertThat(i18n.msg((com.tcleaner.core.BotLanguage) null, "bot.ai.send")).isEqualTo("📨 Send for analysis");
        assertThat(i18n.msg((java.util.Locale) null, "bot.ai.send")).isEqualTo("📨 Send for analysis");
    }
}
