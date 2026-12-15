package com.tcleaner.bot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.ai.AiProviders;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.web.StarsAdminController;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.meta.TelegramUrl;
import org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery;
import org.telegram.telegrambots.meta.api.methods.updates.GetUpdates;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Manual, test-network-only runner. Never packaged in the application. */
class StarsSandbox {
    static OkHttpClient.Builder transport(String token) {
        if (!token.matches("[0-9]+:[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("Неверный формат токена тестового бота");
        }
        return new OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .addInterceptor(chain -> {
                    var url = chain.request().url();
                    if (!url.isHttps() || !url.host().equals("api.telegram.org") || url.port() != 443
                            || !url.encodedPath().startsWith("/bot" + token + "/test/")) {
                        throw new IOException("Only Telegram test API is permitted");
                    }
                    return chain.proceed(chain.request());
                });
    }

    static TelegramClient testClient(String token, OkHttpClient.Builder http) {
        return new OkHttpTelegramClient(http.build(), token, new TelegramUrl("https", "api.telegram.org", 443, true));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TEC_STARS_SANDBOX", matches = "1")
    void listen(@TempDir Path temp) {
        String token = System.getenv("TEC_STARS_SANDBOX_TOKEN");
        long owner = Long.parseLong(System.getenv("TEC_STARS_SANDBOX_OWNER"));
        var client = testClient(token, transport(token));
        var session = new Session(owner, RecapPassesTest.database(temp), client, new BotMessenger(client, token));
        int offset = 0;
        System.out.println(owner == 0 ? "Только проверка ID. Отправьте /id" : "Тестовая сеть. Отправьте /start");
        try {
            while (true) {
                for (var update : client.execute(GetUpdates.builder().offset(offset).timeout(5).limit(20).build())) {
                    session.handle(update);
                    offset = update.getUpdateId() + 1;
                }
                session.stars.refundApprovedPayments();
            }
        } catch (TelegramApiException e) {
            // SDK exceptions can contain the bot URL.
            throw new IllegalStateException("Проверьте сеть и токен от тестового @BotFather");
        }
    }

    static final class Session {
        private final long owner;
        private final JdbcTemplate db;
        private final TelegramClient client;
        private final BotMessenger messenger;
        private final RecapPasses passes;
        private final BotStars stars;
        private final StarsAdminController admin;

        Session(long owner, JdbcTemplate db, TelegramClient client, BotMessenger messenger) {
            if (owner < 0) {
                throw new IllegalArgumentException("Некорректный ID");
            }
            this.owner = owner;
            this.db = db;
            this.client = client;
            this.messenger = messenger;
            var vault = RecapPassesTest.vault(db);
            passes = new RecapPasses(db, vault, mock(AiProviders.class), new ObjectMapper(), "", "fixture", true, owner);
            var users = mock(BotUserUpserter.class);
            when(users.resolveLanguage(owner)).thenReturn(BotLanguage.RU);
            stars = new BotStars(client, passes, new BotI18n(new BotI18nConfig().botMessageSource()), users,
                    messenger, mock(BotSecurityGate.class), new RecapSubscriptions(db));
            admin = new StarsAdminController(db, vault, "fixture", true, owner);
        }

        void handle(Update update) throws TelegramApiException {
            var checkout = update.getPreCheckoutQuery();
            if (checkout != null) {
                if (owner > 0 && checkout.getFrom().getId() == owner) {
                    stars.handle(update);
                } else {
                    client.execute(AnswerPreCheckoutQuery.builder().preCheckoutQueryId(checkout.getId())
                            .ok(false).errorMessage("Закрытый тест").build());
                }
                return;
            }
            var query = update.getCallbackQuery();
            if (query != null) {
                if (owner > 0 && query.getFrom().getId() == owner && query.getMessage() instanceof Message card
                        && privateChat(card) && card.getChatId() == owner && query.getData() != null) {
                    messenger.answerCallback(query.getId());
                    action(query.getData(), card.getMessageId());
                }
                return;
            }
            var message = update.getMessage();
            if (!privateChat(message)) {
                return;
            }
            if (owner == 0 && "/id".equals(message.getText())) {
                messenger.sendSensitive(message.getChatId(), "Тестовый ID " + message.getChatId(), null);
            } else if (owner > 0 && message.getChatId() == owner) {
                if (stars.handle(update)) {
                    stars.cancelUpgradedRenewals();
                    status();
                } else if (message.getFrom() != null && message.getFrom().getId() == owner && message.hasText()) {
                    switch (message.getText()) {
                        case "/terms", "/paysupport" -> stars.support(owner, message.getText());
                        case "/refund" -> action("billing:refund", 0);
                        default -> status();
                    }
                }
            }
        }

        private boolean privateChat(Message message) {
            return message != null && message.getChat() != null && "private".equals(message.getChat().getType());
        }

        private void action(String data, int screen) {
            if (data.equals("billing:terms") || data.equals("billing:support")) {
                stars.support(owner, data.equals("billing:terms") ? "/terms" : "/paysupport", screen);
            } else if (data.equals("billing:refund") || data.startsWith("test:refund:")) {
                refund(data);
            } else if (!stars.subscription(owner, data, screen)) {
                status();
            }
        }

        private void status() {
            int points = passes.active(owner).map(RecapPasses.Pass::remaining).orElse(0);
            String history = new ExportAccess(db).historyLocked(owner) ? "30 дней" : "вся история";
            messenger.sendSensitive(owner, "🧪 Тестовые Stars · Баллы " + points + " · Экспорт " + history,
                    InlineKeyboardMarkup.builder().keyboardRow(row("Тарифы", "ai:plans"))
                            .keyboardRow(row("Автопродление", "ai:sub:manage"))
                            .keyboardRow(row("Тестовый возврат", "billing:refund")).build());
        }

        private InlineKeyboardRow row(String label, String action) {
            return new InlineKeyboardRow(InlineKeyboardButton.builder().text(label).callbackData(action).build());
        }

        private void refund(String data) {
            var payments = db.query("""
                    SELECT charge,price FROM recap_refundable WHERE owner=? ORDER BY created DESC LIMIT 1
                    """, (rs, i) -> new StarsAdminController.RefundRequest(owner, rs.getString(1), rs.getInt(2)), owner);
            if (!payments.isEmpty()) {
                var payment = payments.getFirst();
                String key = "test:refund:" + UUID.nameUUIDFromBytes(payment.charge().getBytes(StandardCharsets.UTF_8));
                if (data.equals("billing:refund")) {
                    messenger.sendSensitive(owner, "Вернуть последний тестовый платёж " + payment.price() + " ⭐?",
                            InlineKeyboardMarkup.builder().keyboardRow(row("Подтвердить возврат", key))
                                    .keyboardRow(row("Назад", "test:status")).build());
                    return;
                }
                if (key.equals(data) && admin.refund(DashboardTestUsers.admin(owner), payment)
                        .getStatusCode().is2xxSuccessful()) {
                    stars.refundApprovedPayments();
                    status();
                    return;
                }
            }
            messenger.sendSensitive(owner, "Нет доступного платежа или подтверждение устарело.", null);
        }
    }
}
