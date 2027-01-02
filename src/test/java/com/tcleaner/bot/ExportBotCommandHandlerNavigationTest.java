package com.tcleaner.bot;

import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.meta.TelegramUrl;

import java.net.InetSocketAddress;
import java.net.Socket;

import static org.assertj.core.api.Assertions.assertThat;

class ExportBotCommandHandlerNavigationTest extends ExportJobProducerRedisFixture {
    @Test
    void incomingMessagesRetireOnlyThePreviousPanelWhenNeeded() throws Exception {
        try (var reserved = new Socket()) {
            reserved.bind(new InetSocketAddress("127.0.0.1", 0));
            var client = new OkHttpTelegramClient("test-token",
                    new TelegramUrl("http", "127.0.0.1", reserved.getLocalPort(), false));
            var messenger = new BotMessenger(client, "test-token");
            var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
            var sessions = new BotSessionRegistry();
            var commands = new ExportBotCommandHandler(producer, messenger, i18n, new BotKeyboards(i18n),
                    sessions, database.users, new QueueDisplayBuilder(i18n));
            var session = sessions.get(userId);
            session.setChatId("example_channel");
            session.setChatDisplay("@example_channel");

            session.setState(UserSession.State.AWAITING_FROM_DATE);
            session.rememberPanel(7);
            commands.handleMessageText(userId, userId, "not a date", null, 7);
            assertThat(session.panelId()).isEqualTo(7);
            assertThat(session.getState()).isEqualTo(UserSession.State.AWAITING_FROM_DATE);

            commands.handleMessageText(userId, userId, "31.02.2026", null, 8);
            assertThat(session.panelId()).isZero();
            assertThat(session.getState()).isEqualTo(UserSession.State.AWAITING_FROM_DATE);

            session.setState(UserSession.State.AWAITING_TO_DATE);
            session.rememberPanel(9);
            commands.handleMessageText(userId, userId, "not a date", null, 10);
            assertThat(session.panelId()).isZero();
            assertThat(session.getState()).isEqualTo(UserSession.State.AWAITING_TO_DATE);

            session.setState(UserSession.State.AWAITING_DATE_CHOICE);
            session.rememberPanel(11);
            assertThat(commands.promptSupport(userId, userId, 11, BotKeyboards.SETTINGS_BACK)).isZero();
            assertThat(session.getState()).isEqualTo(UserSession.State.AWAITING_DATE_CHOICE);
            assertThat(session.panelId()).isEqualTo(11);
            assertThat(session.awaitingFeedback()).isFalse();

            commands.handleMessageText(userId, userId, "invalid target", null, 12);
            assertThat(session.panelId()).isZero();
            assertThat(session.getState()).isEqualTo(UserSession.State.AWAITING_TARGET);
        }
    }
}
