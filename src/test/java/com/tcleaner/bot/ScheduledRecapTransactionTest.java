package com.tcleaner.bot;

import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiVault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ScheduledRecapTransactionTest {
    @TempDir Path temp;

    @Test void ackRollsBackQuotaAndAnswerWhenResultUpdateFails() {
        var db = RecapPassesTest.database(temp);
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql"),
                new ClassPathResource("db/changelog/scheduled-result.sql"),
                new ClassPathResource("db/changelog/scheduled-result-retry.sql")).execute(db.getDataSource());
        var vault = RecapPassesTest.vault(db);
        var store = spy(new ScheduledResultStore(db));
        var quota = new RecapQuota(db, vault);
        String export = vault.register(1, "text".getBytes());
        String delivery = vault.rememberRecap(1, export, new AiVault.Credential("managed", "free", true),
                "instruction", false, new AiProviders.Model("managed", 1024, null, null), "answer");
        store.create(1, "task", 2, "rev", 3, export);
        store.ready(1, "task", delivery);
        db.update("INSERT INTO recap_free(owner,quota,remaining) VALUES(1,10,9)");
        db.update("""
                INSERT INTO recap_jobs(owner,order_id,cost,id,export_id,stage,question,bonus,ceiling,plan_id,bytes,period,screen,tokens,cached,output)
                VALUES(1,'free',1,'job',?,'delivery',0,0,1,'free',4,0,0,10,0,5)
                """, export);
        var controller = new ScheduledRecapController(store, mock(ScheduledRecaps.class), vault, quota,
                mock(org.springframework.beans.factory.ObjectProvider.class), mock(ScheduledRecapService.class),
                mock(BotI18n.class), mock(com.tcleaner.dashboard.service.ingestion.BotUserUpserter.class));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        doReturn(false).when(store).delivered(1, "task", delivery);
        assertThatThrownBy(() -> tx.execute(status -> controller.ack("task", new ScheduledRecapController.Ack(1, delivery))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(vault.unsentAnswer(1, delivery)).contains("answer");
        assertThat(db.queryForObject("SELECT count(*) FROM recap_jobs", Integer.class)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isZero();
        assertThat(store.find(1, "task").orElseThrow().status()).isEqualTo("ready");
        doCallRealMethod().when(store).delivered(1, "task", delivery);
        assertThat(tx.execute(status -> controller.ack("task", new ScheduledRecapController.Ack(1, delivery))).getStatusCode().value()).isEqualTo(200);
        assertThat(vault.unsentAnswer(1, delivery)).isEmpty();
        assertThat(db.queryForObject("SELECT count(*) FROM recap_jobs", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isEqualTo(1);
        assertThat(store.find(1, "task").orElseThrow().status()).isEqualTo("delivered");
    }
    @Test void restartRecoversPersistedCheckpoint() {
        var db = RecapPassesTest.database(temp);
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql"),
                new ClassPathResource("db/changelog/scheduled-result.sql"),
                new ClassPathResource("db/changelog/scheduled-result-retry.sql")).execute(db.getDataSource());
        var firstVault = RecapPassesTest.vault(db);
        String export = firstVault.register(1, "text".getBytes());
        var firstStore = new ScheduledResultStore(db);
        firstStore.create(1, "task", 2, "rev", 3, export);
        String delivery = firstVault.rememberRecap(1, export, new AiVault.Credential("managed", "free", true),
                "instruction", false, new AiProviders.Model("managed", 1024, null, null), "answer");
        var restartedVault = RecapPassesTest.vault(db);
        var restartedStore = new ScheduledResultStore(db);
        var schedules = mock(ScheduledRecaps.class);
        when(schedules.current(eq(1L), any())).thenReturn(true);
        var users = mock(com.tcleaner.dashboard.service.ingestion.BotUserUpserter.class);
        when(users.getLanguage(1)).thenReturn(java.util.Optional.empty());
        var i18n = mock(BotI18n.class);
        when(i18n.msg(com.tcleaner.core.BotLanguage.EN, "bot.ai.another_question")).thenReturn("Ask");
        var controller = new ScheduledRecapController(restartedStore, schedules, restartedVault, new RecapQuota(db, restartedVault),
                mock(org.springframework.beans.factory.ObjectProvider.class), mock(ScheduledRecapService.class), i18n, users);
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "ready").containsEntry("deliveryId", delivery).containsEntry("text", "answer");
        assertThat(restartedStore.find(1, "task").orElseThrow().status()).isEqualTo("ready");
    }

}
