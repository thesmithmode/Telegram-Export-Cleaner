package com.tcleaner.bot;

import com.tcleaner.core.TelegramExporter;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.service.ingestion.ChatUpserter;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest
@Transactional
class BotSubscriptionReviewIntegrationTest {
    private static final long OWNER = 88411L;
    @Autowired private SubscriptionService subscriptions;
    @Autowired private ChatUpserter chats;
    @Autowired private ChatRepository repository;
    @Autowired private BotUserUpserter users;
    @MockitoBean private TelegramExporter exporter;

    private InlineKeyboardMarkup keyboard;
    private String screen;

    @Test
    void scheduledRecapMatchesTheDispatchPersistedByHibernate(
            @Autowired org.springframework.jdbc.core.JdbcTemplate db,
            @Autowired ScheduledRecaps recaps, @Autowired ExportJobProducer producer) {
        users.setLanguage(OWNER, "ru");
        var chat = chats.upsert("recap_channel", "@recap_channel", null, null, Instant.now());
        var sub = subscriptions.create(OWNER, chat.getId(), 24, "10:00", null, true);
        Instant end = Instant.parse("2026-03-01T04:30:00Z");
        assertThat(subscriptions.claimRun(sub.getId(), sub.getVersion(), end, end.minusSeconds(86400))).isTrue();
        db.update("INSERT INTO ai_schedules(id,owner,revision,enabled_at) VALUES (?,?,'initial',?)",
                sub.getId(), OWNER, end.getEpochSecond() - 1);
        String task = producer.subscriptionTaskId(OWNER, sub.getId(), "2026-03-01T04:30:00");
        var claimed = recaps.claim(OWNER, sub.getId(), task).orElseThrow();
        assertThat(recaps.instruction(OWNER, sub.getId(), claimed, "Brief")).isEqualTo("Brief");
        assertThat(recaps.claim(OWNER, sub.getId(), task)).isEmpty();
    }

    @Test
    void aNewPausedSubscriptionCannotBeArchivedByAnEarlierReview() {
        users.setLanguage(OWNER, "ru");
        var messenger = mock(BotMessenger.class);
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var commands = new BotSubscriptionCommands(subscriptions, chats, repository, users,
                new ChatEligibilityService(), messenger, i18n, new BotKeyboards(i18n));
        when(messenger.sendWithKeyboardGetId(eq(OWNER), anyString(), any())).thenAnswer(call -> {
            screen = call.getArgument(1);
            keyboard = call.getArgument(2);
            return 101;
        });
        var message = new Message();
        message.setMessageId(101);
        message.setText("/subscribe @first_channel 24 09:00");
        message.setFrom(User.builder().id(OWNER).firstName("Test").isBot(false).build());
        message.setChat(org.telegram.telegrambots.meta.api.objects.chat.Chat.builder().id(OWNER).type("private").build());
        assertThat(commands.handle(message)).isTrue();
        click(commands, message, "📄 Без ссылок");
        assertThat(screen).doesNotContain("архивирована");

        var otherChat = chats.upsert("other_channel", "@other_channel", null, null, Instant.now());
        var other = subscriptions.create(OWNER, otherChat.getId(), 24, "11:00", null);
        subscriptions.pause(other.getId());
        click(commands, message, "✅ Добавить расписание");

        assertThat(subscriptions.findOwned(OWNER, other.getId()).orElseThrow().getStatus())
                .isEqualTo(SubscriptionStatus.PAUSED);
        assertThat(subscriptions.listForUser(OWNER)).hasSize(1);
    }

    private void click(BotSubscriptionCommands commands, Message message, String label) {
        var callback = new CallbackQuery();
        callback.setId("fixture");
        callback.setFrom(message.getFrom());
        callback.setMessage(message);
        callback.setData(keyboard.getKeyboard().stream().flatMap(row -> row.stream())
                .filter(key -> label.equals(key.getText())).findFirst().orElseThrow().getCallbackData());
        assertThat(commands.handleCallback(callback)).isTrue();
    }
}
