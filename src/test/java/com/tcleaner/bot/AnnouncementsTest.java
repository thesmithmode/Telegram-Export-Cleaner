package com.tcleaner.bot;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.DashboardRole;
import com.tcleaner.dashboard.web.AnnouncementController;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.server.ResponseStatusException;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.objects.ResponseParameters;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

class AnnouncementsTest {
    private final SingleConnectionDataSource source = new SingleConnectionDataSource("jdbc:sqlite::memory:",true);
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final ObjectProvider<BotMessenger> bots = mock(ObjectProvider.class);
    private final TelegramClient telegram = mock(TelegramClient.class);
    private final DashboardUserDetails owner = mock(DashboardUserDetails.class);
    private final Announcements announcements = new Announcements(db,bots,99);
    private final AnnouncementController api = new AnnouncementController(announcements);

    @BeforeEach void setup() {
        db.execute("PRAGMA foreign_keys=ON");
        db.execute("CREATE TABLE bot_users(bot_user_id INTEGER PRIMARY KEY)");
        db.execute("INSERT INTO bot_users VALUES(1),(2),(3),(99),(-5)");
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/announcements.sql")).execute(source);
        when(bots.getIfAvailable()).thenReturn(new BotMessenger(telegram,"synthetic"));
        when(owner.getDashboardRole()).thenReturn(DashboardRole.ADMIN);
    }

    @AfterEach void close() { source.destroy(); }

    @Test void validationAndAccess() {
        assertThatThrownBy(() -> api.history(null)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> api.start(mock(DashboardUserDetails.class),UUID.randomUUID()))
                .isInstanceOf(AccessDeniedException.class);
        for (String text : new String[]{null," ","x".repeat(4097),"sk-"+"ab".repeat(23)})
            assertThatThrownBy(() -> announcements.preview(text)).isInstanceOf(IllegalArgumentException.class);
        var id = UUID.fromString(announcements.preview("demo").id());
        db.update("UPDATE announcements SET created=unixepoch()-601");
        assertThatThrownBy(() -> api.start(owner,id)).isInstanceOf(ResponseStatusException.class);
        announcements.purge();
        assertThat(db.queryForObject("SELECT count(*) FROM announcement_targets",Integer.class)).isZero();
        when(bots.getIfAvailable()).thenReturn(null);
        assertThatThrownBy(() -> api.start(owner,id)).isInstanceOf(ResponseStatusException.class);
        announcements.dispatch();
        verifyNoInteractions(telegram);
    }

    @Test void frozenAudienceNoReplayAndRestart() throws Exception {
        var preview = api.preview(owner,new AnnouncementController.Draft("plain <text>"));
        assertThat(preview.total()).isEqualTo(3);
        db.update("INSERT INTO bot_users VALUES(4)");
        announcements.dispatch();
        verifyNoInteractions(telegram);
        UUID id = UUID.fromString(preview.id());
        api.start(owner,id);
        assertThatThrownBy(() -> api.start(owner,id)).isInstanceOf(ResponseStatusException.class);
        var rejection = mock(TelegramApiRequestException.class);
        when(rejection.getErrorCode()).thenReturn(403);
        when(telegram.execute(any(SendMessage.class))).thenReturn(new Message())
                .thenThrow(new TelegramApiException("timeout")).thenThrow(rejection);
        for (int i=0;i<5;i++) {
            var restarted = new Announcements(db,bots,99);
            restarted.initializeDispatchState();
            restarted.dispatch();
        }
        var result = api.history(owner).getFirst();
        assertThat(result.sent()).isEqualTo(1);
        assertThat(result.unknown()).isEqualTo(1);
        assertThat(result.rejected()).isEqualTo(1);
        assertThat(result.queued()).isZero();
        var calls = org.mockito.ArgumentCaptor.forClass(SendMessage.class);
        verify(telegram,times(3)).execute(calls.capture());
        assertThat(calls.getAllValues()).extracting(SendMessage::getChatId).containsExactly("1","2","3");
        assertThat(calls.getValue().getText()).isEqualTo(preview.text());
    }

    @Test void rateLimitPausesQueueAndCancellationStopsRemainingSends() throws Exception {
        var id = UUID.fromString(announcements.preview("notice").id());
        api.start(owner,id);
        var other = UUID.fromString(announcements.preview("another").id());
        assertThatThrownBy(() -> api.start(owner,other)).isInstanceOf(ResponseStatusException.class);
        var limited = mock(TelegramApiRequestException.class);
        when(limited.getErrorCode()).thenReturn(429);
        var params = mock(ResponseParameters.class);
        when(params.getRetryAfter()).thenReturn(35);
        when(limited.getParameters()).thenReturn(params,null,params);
        when(telegram.execute(any(SendMessage.class))).thenThrow(limited);
        for (int i=0;i<3;i++) {
            db.update("UPDATE announcements SET pause_until=0");
            announcements.dispatch();
            announcements.dispatch();
            assertThat(api.history(owner).getFirst().pauseUntil()).isPositive();
        }
        api.cancel(owner,id);
        db.update("UPDATE announcements SET pause_until=0");
        announcements.dispatch();
        assertThat(api.history(owner).getFirst().cancelled()).isTrue();
        assertThat(api.history(owner).getFirst().queued()).isEqualTo(2);
        verify(telegram,times(3)).execute(any(SendMessage.class));
        api.start(owner,other);
    }

    @Test void nullResponseAndUncertainWriteAreNotRetried() throws Exception {
        var id = UUID.fromString(announcements.preview("notice").id());
        announcements.start(id);
        db.update("UPDATE announcement_targets SET status='UNKNOWN' WHERE owner=1");
        announcements.dispatch();
        assertThat(api.history(owner).getFirst().unknown()).isEqualTo(2);
        verify(telegram).execute(any(SendMessage.class));
    }

    @Test void idleDispatchesDoNotQuerySqlite() {
        var idleDb = mock(JdbcTemplate.class);
        var idle = new Announcements(idleDb, bots, 99);
        idle.dispatch();
        idle.dispatch();
        idle.dispatch();
        verifyNoInteractions(idleDb);
    }

    @Test void startupReconcilesPersistedAnnouncementBeforeDispatch() throws Exception {
        var id = UUID.fromString(announcements.preview("restart").id());
        announcements.start(id);
        var restarted = new Announcements(db, bots, 99);
        restarted.initializeDispatchState();
        restarted.dispatch();
        verify(telegram).execute(any(SendMessage.class));
    }
}
