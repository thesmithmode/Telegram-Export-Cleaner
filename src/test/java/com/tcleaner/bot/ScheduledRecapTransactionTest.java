package com.tcleaner.bot;

import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiVault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ScheduledRecapTransactionTest {
    @TempDir Path temp;

    @Test void commitsBeforeLettingAnotherRequestReadTheResult() {
        var db = RecapPassesTest.database(temp);
        var manager = new DataSourceTransactionManager(db.getDataSource());
        var store = mock(ScheduledResultStore.class);
        var controller = new ScheduledRecapController(store, mock(ScheduledRecaps.class), mock(AiVault.class),
                mock(RecapQuota.class), mock(org.springframework.beans.factory.ObjectProvider.class),
                mock(ScheduledRecapService.class), mock(BotI18n.class),
                mock(com.tcleaner.dashboard.service.ingestion.BotUserUpserter.class),
                new SqliteTransactionRetry(manager, db, new SimpleMeterRegistry()), null);
        var commits = new java.util.ArrayList<Boolean>();
        when(store.find(1, "task")).thenAnswer(invocation -> {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void beforeCommit(boolean readOnly) {
                            commits.add(Thread.holdsLock(controller));
                        }
                    });
            return java.util.Optional.empty();
        });
        var interceptor = new org.springframework.transaction.interceptor.TransactionInterceptor();
        interceptor.setTransactionManager(manager);
        interceptor.setTransactionAttributeSource(new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource());
        interceptor.afterPropertiesSet();
        var factory = new org.springframework.aop.framework.ProxyFactory(controller);
        factory.addAdvice(interceptor);
        var proxy = (ScheduledRecapController) factory.getProxy();
        proxy.get("task", 1);
        proxy.ack("task", new ScheduledRecapController.Ack(1, "receipt"));
        proxy.timeout("task", 1);
        assertThat(commits).hasSizeGreaterThanOrEqualTo(3).containsOnly(true);
    }

    @Test void timeoutReleasesOnlyUnsentWorkAndRejectsLateCompletion() {
        var db = RecapPassesTest.database(temp);
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql"),
                new ClassPathResource("db/changelog/scheduled-result.sql"),
                new ClassPathResource("db/changelog/scheduled-result-retry.sql"),
                new ClassPathResource("db/changelog/scheduled-result-offered.sql")).execute(db.getDataSource());
        var vault = RecapPassesTest.vault(db);
        var store = new ScheduledResultStore(db);
        var quota = new RecapQuota(db, vault);
        var schedules = mock(ScheduledRecaps.class);
        when(schedules.current(eq(1L), any())).thenReturn(true);
        var messages = mock(BotI18n.class);
        when(messages.msg(any(com.tcleaner.core.BotLanguage.class), anyString())).thenReturn("timeout");
        var controller = new ScheduledRecapController(store, schedules, vault, quota,
                mock(org.springframework.beans.factory.ObjectProvider.class), mock(ScheduledRecapService.class),
                messages, mock(com.tcleaner.dashboard.service.ingestion.BotUserUpserter.class),
                new SqliteTransactionRetry(new DataSourceTransactionManager(db.getDataSource()), db, new SimpleMeterRegistry()), null);
        db.update("INSERT INTO recap_free(owner,quota,remaining) VALUES(1,10,9)");
        for (String stage : java.util.List.of("queued", "running")) {
            String export = vault.register(1, stage.getBytes());
            store.create(1, stage, 2, "rev", 3, export);
            db.update("""
                    INSERT INTO recap_jobs(owner,order_id,cost,id,export_id,stage,question,bonus,ceiling,plan_id,bytes,period,screen)
                    VALUES(1,'daily',1,'job',?,?,0,0,1,'free',4,0,0)
                    """, export, stage);
            assertThat(controller.timeout(stage, 1).getBody()).containsEntry("status", "failed");
            assertThat(controller.timeout(stage, 1).getBody()).containsEntry("status", "failed");
            assertThat(store.ready(1, stage, "late")).isFalse();
            assertThat(db.queryForObject("SELECT count(*) FROM recap_jobs", Integer.class)).isZero();
        }
        assertThat(db.queryForObject("SELECT remaining FROM recap_free", Integer.class)).isEqualTo(10);
    }

    @Test void ackRollsBackQuotaAndAnswerWhenResultUpdateFails() {
        var db = RecapPassesTest.database(temp);
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql"),
                new ClassPathResource("db/changelog/scheduled-result.sql"),
                new ClassPathResource("db/changelog/scheduled-result-retry.sql"), new ClassPathResource("db/changelog/scheduled-result-offered.sql")).execute(db.getDataSource());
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
                VALUES(1,'daily',1,'job',?,'delivery',0,0,1,'free',4,0,0,10,0,5)
                """, export);
        var controller = new ScheduledRecapController(store, mock(ScheduledRecaps.class), vault, quota,
                mock(org.springframework.beans.factory.ObjectProvider.class), mock(ScheduledRecapService.class),
                mock(BotI18n.class), mock(com.tcleaner.dashboard.service.ingestion.BotUserUpserter.class),
                new SqliteTransactionRetry(new DataSourceTransactionManager(db.getDataSource()), db, new SimpleMeterRegistry()), null);
        doReturn(false).when(store).delivered(1, "task", delivery);
        assertThatThrownBy(() -> controller.ack("task", new ScheduledRecapController.Ack(1, delivery)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(vault.unsentAnswer(1, delivery)).contains("answer");
        assertThat(db.queryForObject("SELECT count(*) FROM recap_jobs", Integer.class)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isZero();
        assertThat(store.find(1, "task").orElseThrow().status()).isEqualTo("ready");
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("busy",
                new org.sqlite.SQLiteException("locked", org.sqlite.SQLiteErrorCode.SQLITE_BUSY)))
                .doCallRealMethod().when(store).delivered(1, "task", delivery);
        assertThat(controller.ack("task", new ScheduledRecapController.Ack(1, delivery)).getStatusCode().value()).isEqualTo(200);
        assertThat(controller.ack("task", new ScheduledRecapController.Ack(1, delivery)).getStatusCode().value()).isEqualTo(200);
        assertThat(vault.unsentAnswer(1, delivery)).isEmpty();
        assertThat(db.queryForObject("SELECT count(*) FROM recap_jobs", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isEqualTo(1);
        assertThat(store.find(1, "task").orElseThrow().status()).isEqualTo("delivered");
    }
    @Test void restartRecoversPersistedCheckpoint() {
        var db = RecapPassesTest.database(temp);
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql"),
                new ClassPathResource("db/changelog/scheduled-result.sql"),
                new ClassPathResource("db/changelog/scheduled-result-retry.sql"), new ClassPathResource("db/changelog/scheduled-result-offered.sql")).execute(db.getDataSource());
        var firstVault = RecapPassesTest.vault(db);
        String export = firstVault.register(1, "text".getBytes());
        var firstStore = new ScheduledResultStore(db);
        firstStore.create(1, "task", 2, "rev", 3, export);
        String delivery = firstVault.rememberRecap(1, export, new AiVault.Credential("managed", "free", true),
                "instruction", false, new AiProviders.Model("managed", 1024, null, null), "answer");
        var restartedVault = RecapPassesTest.vault(db);
        var restartedStore = spy(new ScheduledResultStore(db));
        db.execute("PRAGMA journal_mode=WAL");
        var other = new org.springframework.jdbc.core.JdbcTemplate(
                new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("orders.db")));
        doAnswer(invocation -> {
            var result = invocation.callRealMethod();
            other.update("UPDATE scheduled_results SET created_at=created_at-1 WHERE task='task'");
            return result;
        }).doCallRealMethod().when(restartedStore).find(1, "task");
        var schedules = mock(ScheduledRecaps.class);
        when(schedules.current(eq(1L), any())).thenReturn(true);
        var users = mock(com.tcleaner.dashboard.service.ingestion.BotUserUpserter.class);
        when(users.getLanguage(1)).thenReturn(java.util.Optional.empty());
        var i18n = mock(BotI18n.class);
        when(i18n.msg(com.tcleaner.core.BotLanguage.EN, "bot.ai.another_question")).thenReturn("Ask");
        var controller = new ScheduledRecapController(restartedStore, schedules, restartedVault, new RecapQuota(db, restartedVault),
                mock(org.springframework.beans.factory.ObjectProvider.class), mock(ScheduledRecapService.class), i18n, users,
                new SqliteTransactionRetry(new DataSourceTransactionManager(db.getDataSource()), db, new SimpleMeterRegistry()), null);
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "ready").containsEntry("deliveryId", delivery).containsEntry("text", "answer");
        assertThat(restartedStore.find(1, "task").orElseThrow().status()).isEqualTo("ready");
    }

    @Test void cancellationReleasesOnlyAnAnswerNeverOfferedToWorker() {
        var db = RecapPassesTest.database(temp);
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql"),
                new ClassPathResource("db/changelog/scheduled-result.sql"),
                new ClassPathResource("db/changelog/scheduled-result-retry.sql"),
                new ClassPathResource("db/changelog/scheduled-result-offered.sql")).execute(db.getDataSource());
        var vault = RecapPassesTest.vault(db);
        var store = new ScheduledResultStore(db);
        var quota = new RecapQuota(db, vault);
        String export = vault.register(1, "text".getBytes());
        String delivery = vault.rememberRecap(1, export, new AiVault.Credential("managed", "free", true),
                "instruction", false, new AiProviders.Model("managed", 1024, null, null), "answer");
        store.create(1, "task", 2, "rev", 3, export);
        store.ready(1, "task", delivery);
        db.update("INSERT INTO recap_free(owner,quota,remaining) VALUES(1,10,9)");
        db.update("""
                INSERT INTO recap_jobs(owner,order_id,cost,id,export_id,stage,question,bonus,ceiling,plan_id,bytes,period,screen,tokens,cached,output)
                VALUES(1,'daily',1,'job',?,'delivery',0,0,1,'free',4,0,0,10,0,5)
                """, export);
        var schedules = mock(ScheduledRecaps.class);
        var controller = new ScheduledRecapController(store, schedules, vault, quota,
                mock(org.springframework.beans.factory.ObjectProvider.class), mock(ScheduledRecapService.class),
                mock(BotI18n.class), mock(com.tcleaner.dashboard.service.ingestion.BotUserUpserter.class),
                new SqliteTransactionRetry(new DataSourceTransactionManager(db.getDataSource()), db, new SimpleMeterRegistry()), null);
        assertThat(controller.get("task", 1).getBody()).containsEntry("status", "cancelled");
        assertThat(db.queryForObject("SELECT remaining FROM recap_free WHERE owner=1", Integer.class)).isEqualTo(10);
        assertThat(db.queryForObject("SELECT count(*) FROM recap_jobs", Integer.class)).isZero();
        assertThat(RecapPassesTest.vault(db).pendingDelivery(1, export)).isEmpty();

        String export2 = vault.register(2, "text".getBytes());
        String delivery2 = vault.rememberRecap(2, export2, new AiVault.Credential("managed", "free", true),
                "instruction", false, new AiProviders.Model("managed", 1024, null, null), "answer");
        store.create(2, "task2", 2, "rev", 3, export2);
        store.ready(2, "task2", delivery2);
        assertThat(store.offered(2, "task2", delivery2)).isTrue();
        assertThat(controller.get("task2", 2).getBody()).containsEntry("status", "cancelled");
        assertThat(RecapPassesTest.vault(db).pendingDelivery(2, export2)).contains(delivery2);
        assertThat(store.find(2, "task2").orElseThrow().status()).isEqualTo("ready");
        assertThat(store.ownsPendingDelivery(2, export2, delivery2)).isTrue();
        assertThat(store.ownsPendingDelivery(2, export2, "other")).isFalse();
        assertThat(store.delivered(2, "task2", delivery2)).isTrue();
        assertThat(store.ownsPendingDelivery(2, export2, delivery2)).isFalse();

        String export3 = vault.register(3, "text".getBytes());
        String delivery3 = vault.rememberRecap(3, export3, new AiVault.Credential("managed", "daily", true),
                "instruction", false, new AiProviders.Model("managed", 1024, null, null), "answer");
        store.create(3, "task3", 2, "rev", 3, export3);
        assertThat(store.ownsPendingDelivery(3, export3, delivery3)).isTrue();
        assertThat(controller.get("task3", 3).getBody()).containsEntry("status", "cancelled");
        assertThat(vault.pendingDelivery(3, export3)).isEmpty();
        assertThat(store.ownsPendingDelivery(3, export3, delivery3)).isFalse();
    }

}
