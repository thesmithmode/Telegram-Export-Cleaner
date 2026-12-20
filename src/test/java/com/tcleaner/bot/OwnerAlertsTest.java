package com.tcleaner.bot;

import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class OwnerAlertsTest {
    private final TelegramClient client = mock(TelegramClient.class);
    private JdbcTemplate db;
    private OwnerAlerts alerts;

    @BeforeEach
    void init(@TempDir Path temp) {
        db = RecapPassesTest.database(temp);
        db.execute("CREATE TABLE bot_users(bot_user_id INTEGER PRIMARY KEY,username TEXT)");
        db.update("INSERT INTO bot_users VALUES(7,'buyer')");
        alerts = new OwnerAlerts(client, db, 42, "https://panel.example/dashboard/mini-app");
    }

    @Test
    void individualReceiptsUseActualCreditedQuota() throws Exception {
        for (String id : new String[]{"p1","p2","p3"}) {
            db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,
                    expires,plan_id,contract_charge,admin_ref)
                VALUES(?,7,99,320,500,1,18,?,1800000000,'pro',?,?)
                """, id,id,id.equals("p2")?"p1":id,id);
            alerts.paid(7,id);
            alerts.paid(7,id);
        }
        alerts.paid(8,"p1");
        alerts.flush();
        var messages = ArgumentCaptor.forClass(SendMessage.class);
        verify(client,times(3)).execute(messages.capture());
        var sent = messages.getAllValues();
        assertThat(sent.getFirst().getText()).contains("@buyer","320 токенов","99 Stars","Первая покупка");
        assertThat(sent.getFirst().getReplyMarkup().toString()).contains("https://panel.example/dashboard/user/7");
        assertThat(sent.get(1).getText()).contains("Автопродление");
        assertThat(sent.getLast().getText()).contains("Повторная покупка");
    }

    @Test
    void groupsByCauseCountsUsersAndNeverForwardsRawErrors() throws Exception {
        alerts.failed(7,OwnerAlerts.Fault.TIMEOUT);
        alerts.failed(7,OwnerAlerts.Fault.TIMEOUT);
        alerts.failed(8,OwnerAlerts.Fault.TIMEOUT);
        alerts.failed(7,OwnerAlerts.Fault.OVERLOAD);
        for (var error : new String[]{"private_chat_forbidden","CHANNEL_PRIVATE","PRIVATE_CHAT_FORBIDDEN",
                "PRIVATE CHAT SECRET","PUBLIC_CHAT_REQUIRED"}) alerts.exportFailed(7L,error);
        alerts.flush();
        alerts.flush();
        var messages = ArgumentCaptor.forClass(SendMessage.class);
        verify(client,times(2)).execute(messages.capture());
        assertThat(messages.getAllValues()).allSatisfy(m -> {
            assertThat(m.getChatId()).isEqualTo("42");
            assertThat(m.getText()).doesNotContain("SECRET").contains("Токены не списаны");
        });
        assertThat(messages.getAllValues()).anySatisfy(m -> assertThat(m.getText()).contains("пользователей — 2"));
    }

    @Test
    void disabledAndFailingTransportDoNotRedirectOrRecurse() throws Exception {
        var disabled = new OwnerAlerts(client,db,0,"");
        disabled.failed(7,OwnerAlerts.Fault.PAYMENT);
        disabled.paid(7,"unknown");
        disabled.flush();
        verifyNoInteractions(client);
        when(client.execute(any(SendMessage.class))).thenThrow(new IllegalStateException());
        alerts.exportFailed(7L,"Failed to deliver export");
        alerts.flush();
        alerts.flush();
        verify(client).execute(any(SendMessage.class));
    }
}
