package com.tcleaner.bot;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.meta.generics.TelegramClient;
import org.telegram.telegrambots.longpolling.TelegramBotsLongPollingApplication;
import org.telegram.telegrambots.longpolling.starter.TelegramBotInitializer;
import org.telegram.telegrambots.meta.TelegramUrl;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;

import java.util.List;

@Configuration
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
public class BotConfig {


    @Bean
    public TelegramClient telegramClient(@Value("${telegram.bot.token}") String botToken) {
        return new OkHttpTelegramClient(botToken);
    }
    @Bean
    @ConditionalOnProperty(prefix = "telegrambots", name = "enabled", havingValue = "true", matchIfMissing = true)
    TelegramBotInitializer telegramBotInitializer(TelegramBotsLongPollingApplication application, ExportBot bot,
                                                   ObjectProvider<TelegramUrl> telegramUrl) {
        return new TelegramBotInitializer(application, List.of(bot)) {
            @Override
            public void afterPropertiesSet() {
                try {
                    var session = application.registerBot(bot.getBotToken(),
                            () -> telegramUrl.getIfAvailable(() -> TelegramUrl.DEFAULT_URL),
                            bot::nextUpdatesRequest, bot.getUpdatesConsumer());
                    bot.bindPollingCursor(session.getLastReceivedUpdate());
                } catch (TelegramApiException failure) {
                    throw new IllegalStateException("Could not register Telegram long polling", failure);
                }
            }
        };
    }
}
