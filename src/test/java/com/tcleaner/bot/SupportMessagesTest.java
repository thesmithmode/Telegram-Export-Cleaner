package com.tcleaner.bot;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.DashboardRole;
import com.tcleaner.dashboard.service.FeedbackService;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.web.SupportController;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.server.ResponseStatusException;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;

class SupportMessagesTest {
    private final SingleConnectionDataSource source = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
    private final BotI18n i18n = mock(BotI18n.class);
    private final BotMessenger bot = mock(BotMessenger.class);
    private final FeedbackService feedback = mock(FeedbackService.class);
    private final ObjectProvider<BotMessenger> provider = mock(ObjectProvider.class);
    private final DashboardUserDetails principal = mock(DashboardUserDetails.class);
    private SupportMessages service;
    private SupportDialog dialog;
    private SupportController api;

    @BeforeEach void setup() {
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/support-messages.sql")).execute(source);
        var db = new JdbcTemplate(source);
        db.execute("CREATE TABLE bot_users(bot_user_id INTEGER PRIMARY KEY,username TEXT,language TEXT)");
        db.execute("INSERT INTO bot_users VALUES(1,'alice','ru'),(2,null,null),(3,' ','en')");
        when(provider.getIfAvailable()).thenReturn(bot);
        when(bot.trySendWithKeyboardOutcome(anyLong(), anyString(), any())).thenReturn(BotMessenger.SendOutcome.DELIVERED);
        when(i18n.msg(any(BotLanguage.class), anyString())).thenReturn("Reply");
        var users = mock(BotUserUpserter.class);
        when(users.resolveLanguage(anyLong())).thenReturn(BotLanguage.EN);
        service = new SupportMessages(db, provider, i18n, 99);
        dialog = new SupportDialog(service, bot, feedback, users, i18n, 99);
        api = new SupportController(service);
    }

    @AfterEach void close() { source.destroy(); }

    private SupportDialog restart() {
        var fresh = new SupportMessages(new JdbcTemplate(source), provider, i18n, 99);
        return new SupportDialog(fresh, bot, feedback, mock(BotUserUpserter.class), i18n, 99);
    }

    @Test void promptsAndDraftsSurviveRestartAndCanOnlyBeUsedOnce() {
        when(bot.askSensitiveReply(eq(99L),anyString())).thenReturn(16);
        when(bot.sendSensitive(anyLong(),anyString(),any())).thenReturn(true);
        dialog.action(99,31,"contact:write:1");
        dialog = restart();
        String action = preview(16,"after restart");
        restart().action(99,41,action);
        restart().action(99,41,action);
        verify(bot).trySendWithKeyboardOutcome(eq(1L),eq("after restart"),any());
        assertThat(service.history(1,99).getFirst().report()).isEqualTo(31);
    }

    @Test void expiredDraftCannotBeTakenEvenBeforeCleanup() {
        service.remember(99,"draft:test",1,null,"temporary");
        var db = new JdbcTemplate(source);
        db.update("UPDATE support_prompts SET expires=unixepoch()");
        assertThat(service.take(99,"draft:test")).isNull();
        service.purgeExpired();
        assertThat(db.queryForObject("SELECT count(*) FROM support_prompts",Integer.class)).isZero();
    }

    @Test void retryAfterAmbiguousArchiveCommitDoesNotDuplicateText() {
        var flaky = new JdbcTemplate(source) {
            boolean first = true;
            @Override public int update(String sql, Object... args) {
                int result = super.update(sql,args);
                if (first) {
                    first = false;
                    throw new org.springframework.dao.CannotAcquireLockException("busy");
                }
                return result;
            }
        };
        new SupportMessages(flaky,provider,mock(BotI18n.class),99).incoming(1,"only once");
        assertThat(service.history(1,99)).extracting(SupportMessages.Entry::text).containsExactly("only once");
    }

    @Test void dashboardRequiresAdminAndOnlySendsOnce() {
        var draft = new SupportController.Draft(UUID.randomUUID(), "<b>test</b>");
        assertThatThrownBy(() -> api.history(null,1,5)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> api.send(principal,1,draft)).isInstanceOf(AccessDeniedException.class);
        when(principal.getDashboardRole()).thenReturn(DashboardRole.ADMIN);
        assertThatThrownBy(() -> api.send(principal,1,new SupportController.Draft(null,"a")))
                .isInstanceOf(IllegalArgumentException.class);
        for (int i=0;i<2;i++) assertThat(api.send(principal,1,draft).status()).isEqualTo("SENT");
        assertThatThrownBy(() -> api.send(principal,2,draft)).isInstanceOf(ResponseStatusException.class);
        verify(bot).trySendWithKeyboardOutcome(eq(1L),eq(draft.text()),argThat(k -> k.toString().contains("contact:reply")));
        service.incoming(1,"reply");
        var response = api.history(principal,1,Long.MAX_VALUE);
        assertThat(response.getHeaders().getCacheControl()).contains("no-store");
        assertThat(response.getBody()).extracting(SupportMessages.Entry::source).containsExactly("user","dashboard");
        assertThat(service.history(1,response.getBody().getFirst().id())).extracting(SupportMessages.Entry::text)
                .containsExactly(draft.text());
        assertThat(service.history(2,99)).isEmpty();
    }

    @Test void validatesRecipientsAndBody() {
        assertThat(service.recipient(3)).isEqualTo("ID 3");
        for (long id : new long[]{-1,99,4}) assertThatThrownBy(() -> service.recipient(id))
                .isInstanceOf(ResponseStatusException.class);
        for (String text : new String[]{null," ","x".repeat(4097),"sk-" + "a1".repeat(40)})
            assertThatThrownBy(() -> service.send(1,UUID.randomUUID(),text,"dashboard",null))
                    .isInstanceOf(ResponseStatusException.class);
        when(provider.getIfAvailable()).thenReturn(null);
        assertThatThrownBy(() -> service.send(1,UUID.randomUUID(),"hello","dashboard",null))
                .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(bot);
    }

    private Message reply(int id, String text) {
        Message m = mock(Message.class), parent = mock(Message.class);
        when(m.hasText()).thenReturn(true);
        when(m.getText()).thenReturn(text);
        when(m.getReplyToMessage()).thenReturn(parent);
        when(parent.getMessageId()).thenReturn(id);
        return m;
    }

    @Test void supportFromUserIsBoundToPromptAndActor() {
        assertThat(dialog.action(1,1,null)).isFalse();
        assertThat(dialog.action(1,1,"other")).isFalse();
        assertThat(dialog.action(1,1,"contact:write:2")).isTrue();
        verifyNoInteractions(bot);
        when(bot.askSensitiveReply(eq(1L),anyString())).thenReturn(8,9,0);
        when(feedback.submit(1,"ok")).thenReturn(FeedbackService.Result.SENT);
        dialog.action(1,1,"contact:reply");
        assertThat(dialog.reply(2,reply(8,"ok"))).isFalse();
        assertThat(dialog.reply(1,mock(Message.class))).isFalse();
        Message plain = mock(Message.class);
        when(plain.hasText()).thenReturn(true);
        assertThat(dialog.reply(1,plain)).isFalse();
        assertThat(dialog.reply(1,reply(8,"x".repeat(2001)))).isTrue();
        assertThat(dialog.reply(1,reply(9,"ok"))).isTrue();
        assertThat(dialog.reply(1,reply(9,"ok"))).isFalse();
        verify(feedback).submit(1,"ok");
        dialog.action(1,1,"contact:reply");
    }

    private String preview(int id, String body) {
        clearInvocations(bot);
        assertThat(dialog.reply(99,reply(id,body))).isTrue();
        var buttons = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(bot).sendSensitive(eq(99L),anyString(),buttons.capture());
        return buttons.getValue().getKeyboard().getFirst().getFirst().getCallbackData();
    }

    @Test void independentPromptsAndSingleUsePreviews() {
        when(bot.askSensitiveReply(eq(99L),anyString())).thenReturn(10,11,12);
        when(bot.sendSensitive(anyLong(),anyString(),any())).thenReturn(true);
        dialog.action(99,31,"contact:write:1");
        dialog.action(99,32,"billing:reply:2");
        verify(bot).askSensitiveReply(eq(99L),contains("@alice · ID 1"));
        String second = preview(11,"two");
        String first = preview(10,"one");
        dialog.action(2,41,first);
        verify(bot,never()).trySendWithKeyboardOutcome(anyLong(),any(),any());
        dialog.action(99,41,first);
        dialog.action(99,41,first);
        verify(bot).trySendWithKeyboardOutcome(eq(1L),eq("one"),any());
        assertThat(service.history(1,99).getFirst().report()).isEqualTo(31);
        dialog.action(99,42,second.replace(":send:",":edit:"));
        String changed = preview(12,"changed");
        dialog.action(99,43,changed.replace(":send:",":cancel:"));
        dialog.action(99,43,changed);
        assertThat(service.history(2,99)).isEmpty();
        dialog.action(99,43,"contact:reply");
        dialog.action(99,43,"contact:write:bad");
        verify(bot).sendSensitive(eq(99L),contains("Не удалось"),isNull());
    }

    @Test void failuresAreRecordedAndNeverRetried() {
        when(bot.askSensitiveReply(eq(99L),anyString())).thenReturn(11,12,13,14,15,16);
        when(bot.sendSensitive(anyLong(),anyString(),any())).thenReturn(true);
        when(bot.tryEditSensitiveText(anyLong(),anyInt(),anyString(),any())).thenReturn(true);
        when(bot.trySendWithKeyboardOutcome(anyLong(),anyString(),any())).thenReturn(
                BotMessenger.SendOutcome.RECIPIENT_UNREACHABLE, BotMessenger.SendOutcome.PERMANENT_FAILURE,
                BotMessenger.SendOutcome.RETRYABLE_FAILURE);
        dialog.action(99,1,"billing:reply:2");
        dialog.reply(99,reply(11," "));
        for (int i=12;i<=14;i++) {
            if (i>12) dialog.action(99,1,"billing:reply:2");
            dialog.action(99,i,preview(i,"test"));
        }
        assertThat(service.history(2,99)).extracting(SupportMessages.Entry::status)
                .containsExactly("UNKNOWN","REJECTED","UNREACHABLE");
        when(bot.sendSensitive(anyLong(),anyString(),any())).thenReturn(false);
        dialog.action(99,1,"billing:reply:2");
        assertThat(dialog.reply(99,reply(15,"a".repeat(4096)))).isTrue();
        dialog.action(99,1,"billing:reply:2");
        assertThat(dialog.reply(99,reply(16,"test"))).isTrue();
    }
}
