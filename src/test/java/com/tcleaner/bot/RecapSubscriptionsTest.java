package com.tcleaner.bot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiVault;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.telegram.telegrambots.meta.api.methods.invoices.CreateInvoiceLink;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.generics.TelegramClient;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

class RecapSubscriptionsTest {
    private JdbcTemplate database(Path folder) {
        var source=new DriverManagerDataSource("jdbc:sqlite:"+folder.resolve("subscriptions.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/recap-passes.sql"),
                new ClassPathResource("db/changelog/recap-admin.sql"),
                new ClassPathResource("db/changelog/recap-quota.sql"),
                new ClassPathResource("db/changelog/recap-recurring.sql"),
                new ClassPathResource("db/changelog/export-premium.sql"),
                new ClassPathResource("db/changelog/god-mode.sql"),
                new ClassPathResource("db/changelog/schedule-limits.sql")).execute(source);
        return new JdbcTemplate(source);
    }
    @Test void catalogAndAcceptedScheduleLimitsAreFrozen(@TempDir Path temp) {
        var db = database(temp);
        var service = new RecapSubscriptions(db);
        assertThat(service.plans()).extracting(RecapSubscriptions.Plan::id)
                .containsExactly("start", "plus", "max");
        assertThat(service.plans()).extracting(RecapSubscriptions.Plan::price)
                .containsExactly(100, 250, 750);
        assertThat(service.plans()).extracting(RecapSubscriptions.Plan::quota)
                .containsExactly(100, 280, 875);
        assertThat(service.plans()).extracting(RecapSubscriptions.Plan::scheduleLimit)
                .containsExactly(5, 20, 100);
        assertThat(service.plan("pro")).isNull();
        var plus = service.plan("plus");
        String payload = service.checkout(42, plus);
        var passes = new RecapPasses(db, RecapPassesTest.vault(db), mock(AiProviders.class),
                new ObjectMapper(), "", "synthetic-test-key", true, 999L);
        assertThat(passes.approveSubscription(42, payload, "approved", "XTR", 250)).isTrue();
        // A later catalog change must not alter the accepted contract.
        db.update("UPDATE recap_plans SET schedule_limit=21 WHERE id='plus'");
        int expires = (int) java.time.Instant.now().getEpochSecond() + 2592000;
        assertThat(passes.recordSubscription(42, payload, "XTR", 250, "first", expires, true, true)).isTrue();
        assertThat(passes.recordSubscription(42, payload, "XTR", 250, "renew", expires + 2592000, true, false)).isTrue();
        assertThat(db.queryForList("SELECT schedule_limit FROM recap_orders WHERE owner=42 ORDER BY expires", Integer.class))
                .containsExactly(20, 20);
    }

    @Test void oldMaxCanScheduleTheCheaperCurrentMax(@TempDir Path temp) {
        var db = database(temp);
        var service = new RecapSubscriptions(db);
        db.update("INSERT INTO recap_recurring(owner,plan_id,charge,expires) VALUES(42,'max','old',unixepoch()+5000)");
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,
                    plan_id,plan_price,plan_quota,contract_charge,schedule_limit)
                SELECT 'old-order',42,5000,5500,1000,unixepoch(),5500,'old',expires,
                    'max',5000,5500,'old',100 FROM recap_recurring WHERE owner=42
                """);
        assertThat(service.state(42).paidPrice()).isEqualTo(5000);
        assertThat(service.scheduleDowngrade(42, service.state(42), "max")).isTrue();
        assertThat(service.state(42).pending()).isEqualTo("max");
        assertThat(service.state(42).paidPrice()).isEqualTo(5000);
    }

    @Test void settlementCannotLoseItsSnapshotToACompetingWriter(@TempDir Path temp) {
        var source = database(temp).getDataSource();
        var other = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:sqlite:" + temp.resolve("subscriptions.db") + "?busy_timeout=0"));
        other.execute("PRAGMA journal_mode=WAL");
        var db = new JdbcTemplate(source) {
            boolean attempted;
            @Override
            public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> mapper, Object... args) {
                var rows = super.query(sql, mapper, args);
                if (!attempted && sql.contains("FROM recap_checkouts") && sql.contains("first_charge")) {
                    attempted = true;
                    // Insert another commit between reading the contract and applying the charge.
                    try {
                        other.update("UPDATE recap_sales SET paused=1");
                    } catch (org.springframework.dao.DataAccessException busy) {
                        assertThat(busy.getMostSpecificCause()).hasMessageContaining("SQLITE_BUSY");
                    }
                }
                return rows;
            }
        };
        var service = new RecapSubscriptions(db);
        var passes = new RecapPasses(db, RecapPassesTest.vault(db), mock(AiProviders.class),
                new ObjectMapper(), "", "synthetic-test-key", true, 999L);
        String payload = service.checkout(42, service.plan("plus"));
        assertThat(passes.approveSubscription(42, payload, "query", "XTR", 250)).isTrue();
        int expires = (int) (java.time.Instant.now().getEpochSecond() + 2592000);
        assertThat(passes.settle(42, payload, "XTR", 250, "receipt", expires, true, true))
                .isEqualTo(RecapPasses.Settlement.APPLIED);
        assertThat(db.attempted).isTrue();
        assertThat(other.queryForObject("SELECT count(*) FROM recap_orders WHERE charge='receipt'", Integer.class)).isOne();
    }

    @Test void directSubscriptionRecordReservesWriterBeforeReadingItsContract(@TempDir Path temp) {
        var source = database(temp).getDataSource();
        var other = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:sqlite:" + temp.resolve("subscriptions.db") + "?busy_timeout=0"));
        other.execute("PRAGMA journal_mode=WAL");
        var db = new JdbcTemplate(source) {
            boolean competed;
            @Override
            public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> mapper, Object... args) {
                var rows = super.query(sql, mapper, args);
                if (!competed && sql.contains("FROM recap_checkouts") && sql.contains("first_charge")) {
                    competed = true;
                    try {
                        other.update("UPDATE recap_sales SET paused=1");
                    } catch (org.springframework.dao.DataAccessException busy) {
                        assertThat(busy.getMostSpecificCause()).hasMessageContaining("SQLITE_BUSY");
                    }
                }
                return rows;
            }
        };
        var service = new RecapSubscriptions(db);
        var passes = new RecapPasses(db, RecapPassesTest.vault(db), mock(AiProviders.class),
                new ObjectMapper(), "", "synthetic-test-key", true, 999L);
        String payload = service.checkout(42, service.plan("plus"));
        assertThat(passes.approveSubscription(42, payload, "query", "XTR", 250)).isTrue();
        int expires = (int) (java.time.Instant.now().getEpochSecond() + 2592000);
        assertThat(passes.recordSubscription(42, payload, "XTR", 250, "direct-receipt", expires, true, true)).isTrue();
        assertThat(db.competed).isTrue();
        assertThat(other.queryForObject("SELECT count(*) FROM recap_orders WHERE charge='direct-receipt'", Integer.class)).isOne();
    }

    @Test void catalogCheckoutRecurringReceiptsAreIdempotentAndRefundRevokesPeriod(@TempDir Path temp) {
        JdbcTemplate db=database(temp);
        var service=new RecapSubscriptions(db);
        var plan=service.plan("plus");
        assertThat(plan).isNotNull().extracting(RecapSubscriptions.Plan::price).isEqualTo(250);
        String payload=service.checkout(42,plan);
        var providers=mock(AiProviders.class);
        var vault=new AiVault(db,Base64.getEncoder().encodeToString(new byte[32]),"");
        var passes=new RecapPasses(db,vault,providers,new ObjectMapper(),"","synthetic-test-key",
                true, 999L);
        assertThat(passes.recurringEnabled()).isTrue();
        assertThat(passes.enabled()).isTrue();
        assertThat(passes.salesOpen()).isFalse(); // Recurring mode never opens legacy one-off checkout.
        assertThat(passes.invoiceOrder(42)).isEmpty();
        assertThat(passes.approveSubscription(42,payload,"precheck","XTR",250)).isTrue();
        int expires=(int)(System.currentTimeMillis()/1000+2592000);
        assertThat(passes.recordSubscription(42,payload,"XTR",250,"charge-a",expires,true,true)).isTrue();
        assertThat(passes.recordSubscription(42,payload,"XTR",250,"charge-a",expires,true,false)).isFalse();
        assertThat(passes.active(42)).isPresent().get().extracting(RecapPasses.Pass::remaining).isEqualTo(280);
        assertThat(service.state(42)).isNotNull().extracting(RecapSubscriptions.State::charge).isEqualTo("charge-a");
        assertThat(passes.refundSubscription(42,payload,"XTR",250,"charge-a")).isTrue();
        assertThat(passes.active(42)).isEmpty();
    }

    @Test void fullUpgradePreservesOriginalBalanceAndExpiry(@TempDir Path temp) {
        JdbcTemplate db=database(temp);
        var clock = java.time.Clock.fixed(java.time.Instant.now(), java.time.ZoneOffset.UTC);
        var service = new RecapSubscriptions(db);
        var passes=new RecapPasses(db,new AiVault(db,Base64.getEncoder().encodeToString(new byte[32]),""),
                mock(AiProviders.class),new ObjectMapper(),"","synthetic-test-key",true, 999L);
        var start=service.plan("start");
        String first=service.checkout(42,start);
        assertThat(passes.approveSubscription(42,first,"first-checkout","XTR",start.price())).isTrue();
        int expires=(int)(clock.instant().getEpochSecond()+1296000);
        assertThat(passes.recordSubscription(42,first,"XTR",start.price(),"initial-charge",expires,true,true)).isTrue();
        db.update("UPDATE recap_orders SET expires=? WHERE owner=42",expires);
        db.update("UPDATE recap_plans SET price=400,enabled=0 WHERE id='start'");
        assertThat(service.state(42).paidPrice()).isEqualTo(100);
        assertThat(service.scheduleDowngrade(42, service.state(42), "plus")).isFalse();
        var plus=service.plan("plus");
        String upgrade=service.upgrade(42,plus);
        var estimate=service.previewUpgrade(42,plus);
        assertThat(estimate.amount()).isEqualTo(250);
        assertThat(estimate.points()).isEqualTo(280);
        db.update("UPDATE recap_orders SET remaining=40");
        assertThat(passes.approveSubscription(42,upgrade,"upgrade-checkout","XTR",250)).isTrue();
        int end=expires+1296000;
        assertThat(passes.recordSubscription(42,upgrade,"XTR",250,"new",end,true,true)).isTrue();
        assertThat(passes.recordSubscription(42,upgrade,"XTR",250,"new",end,true,true)).isFalse();
        var balance=passes.active(42).orElseThrow();
        assertThat(balance.remaining()).isEqualTo(320);
        assertThat(balance.buckets()).containsExactly(new RecapPasses.Bucket(expires,40),new RecapPasses.Bucket(end,280));
        assertThat(service.state(42).plan()).isEqualTo("plus");
        assertThat(service.state(42).pending()).isNull();
        assertThat(passes.refundSubscription(42,upgrade,"XTR",250,"new")).isTrue();
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(40);
        assertThat(service.state(42)).isNull();
        assertThat(passes.refundSubscription(42,upgrade,"XTR",250,"new")).isFalse();
    }

    @Test void botMenuUsesPlanIdsAndCreatesRecurringStarsInvoiceLink(@TempDir Path temp) throws Exception {
        JdbcTemplate db=database(temp);
        var vault=new AiVault(db,Base64.getEncoder().encodeToString(new byte[32]),"");
        var passes=new RecapPasses(db,vault,mock(AiProviders.class),new ObjectMapper(),"","synthetic-test-key",
                true, 999L);
        TelegramClient client=mock(TelegramClient.class);
        doReturn("https://t.me/$test_invoice").when(client).execute(any(CreateInvoiceLink.class));
        var users=mock(BotUserUpserter.class); when(users.resolveLanguage(anyLong())).thenReturn(BotLanguage.EN);
        var messenger=BotStarsTest.messengerWithInteractiveApi(client);
        var stars=new BotStars(client,passes,new BotI18n(new BotI18nConfig().botMessageSource()),users,messenger,
                mock(BotSecurityGate.class),new RecapSubscriptions(db));
        db.update("INSERT INTO recap_overrides VALUES(42,'start',137)");
        assertThat(stars.subscription(42,"ai:plans")).isTrue();
        var menus=ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        var catalogText = ArgumentCaptor.forClass(String.class);
        verify(messenger).trySendWithKeyboardOutcome(eq(42L),catalogText.capture(),menus.capture());
        assertThat(catalogText.getValue()).contains("Active schedules · 5", "Active schedules · 20",
                "Active schedules · 100", "Recommended", "Best value");
        assertThat(menus.getValue().getKeyboard().stream().flatMap(java.util.Collection::stream)
                .map(b->b.getCallbackData())).contains("ai:plan:start","ai:plan:plus","ai:plan:max")
                .doesNotContain("ai:plan:pro","ai:plan:startstart");
        assertThat(stars.subscription(42,"ai:plan:start")).isTrue();
        var invoice = ArgumentCaptor.forClass(CreateInvoiceLink.class);
        verify(client).execute(invoice.capture());
        assertThat(invoice.getValue().getDescription()).contains("137");
        assertThat(menus.getValue().getKeyboard().stream().flatMap(java.util.Collection::stream)
                .filter(b -> "ai:plan:start".equals(b.getCallbackData())).findFirst().orElseThrow().getText())
                .contains("137");
        db.update("UPDATE recap_overrides SET quota=0");
        String payload = invoice.getValue().getPayload();
        assertThat(passes.approveSubscription(42,payload,"expired","XTR",100)).isFalse();
        db.update("UPDATE recap_overrides SET quota=137");
        assertThat(passes.approveSubscription(42,payload,"accepted","XTR",100)).isTrue();
        db.update("DELETE FROM recap_overrides");
        int expires = (int) java.time.Instant.now().getEpochSecond() + 2592000;
        assertThat(passes.recordSubscription(42,payload,"XTR",100,"initial",expires,true,true)).isTrue();
        assertThat(passes.recordSubscription(42,payload,"XTR",100,"renew",expires+2592000,true,false)).isTrue();
        assertThat(db.queryForList("SELECT quota FROM recap_orders ORDER BY expires", Integer.class))
                .containsExactly(137,100);
        var links=ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger,times(2)).trySendWithKeyboardOutcome(eq(42L),anyString(),links.capture());
        assertThat(links.getValue().getKeyboard().getFirst().getFirst().getUrl()).isEqualTo("https://t.me/$test_invoice");
    }

    @Test void scheduledDowngradeDoesNotReplaceCurrentPlan(@TempDir Path temp) {
        JdbcTemplate db=database(temp);
        var service=new RecapSubscriptions(db);
        db.update("INSERT INTO recap_recurring(owner,plan_id,charge,expires) VALUES(42,'max','charge',unixepoch()+1000)");
        assertThat(service.scheduleDowngrade(42, service.state(42), "plus")).isTrue();
        assertThat(service.state(42).plan()).isEqualTo("max");
        assertThat(service.state(42).pending()).isEqualTo("plus");
        assertThat(service.scheduleDowngrade(42, service.state(42), "max")).isFalse();
    }

    @Test
    void incompleteOrForeignReceiptsNeverGrantAccess(@TempDir Path temp) {
        var db = database(temp);
        var service = new RecapSubscriptions(db);
        var vault = RecapPassesTest.vault(db);
        var providers = mock(AiProviders.class);
        var passes = new RecapPasses(db,vault,providers,new ObjectMapper(),"","synthetic-test-key",
                true, 999L);
        String payload = service.checkout(42,service.plan("start"));
        int end = db.queryForObject("SELECT unixepoch()+1000",Integer.class);
        assertThat(passes.approveSubscription(42,payload,null,"XTR",100)).isFalse();
        assertThat(passes.approveSubscription(42,payload,"ok","XTR",100)).isTrue();
        for (String id : new String[]{null," "}) {
            assertThat(passes.recordSubscription(42,payload,"XTR",100,id,end,true,true)).isFalse();
            assertThat(passes.recordUpgrade(42,payload,"XTR",100,id)).isFalse();
            assertThat(passes.refundSubscription(42,payload,"XTR",100,id)).isFalse();
        }
        assertThat(passes.recordSubscription(42,payload,"USD",100,"id",end,true,true)).isFalse();
        assertThat(passes.recordSubscription(42,payload,"XTR",100,"id",end,false,true)).isFalse();
        assertThat(passes.recordSubscription(42,payload,"XTR",100,"id",null,true,true)).isFalse();
        assertThat(passes.recordSubscription(42,payload,"XTR",100,"id",end,true,false)).isFalse();
        assertThat(passes.recordUpgrade(42,payload,"USD",100,"id")).isFalse();
        assertThat(passes.refundSubscription(42,payload,"USD",100,"id")).isFalse();
        assertThat(passes.refundSubscription(41,payload,"XTR",100,"id")).isFalse();
        assertThat(passes.record(42,payload,"XTR",100,"id",false)).isFalse();
        assertThat(passes.active(42)).isEmpty();
        assertThat(passes.recordSubscription(42,payload,"XTR",100,"id",end,true,true)).isTrue();
        assertThat(passes.refundSubscription(42,payload,"XTR",100,"id")).isTrue();
        assertThat(passes.refundSubscription(42,payload,"XTR",100,"id")).isFalse();
        assertThat(service.state(42)).isNull();
    }

    @Test
    void invalidPeriodsAndUnsafePlanDeltasCannotBecomeInvoices(@TempDir Path temp) {
        var db=database(temp);
        var service=new RecapSubscriptions(db);
        db.update("INSERT INTO recap_recurring(owner,plan_id,charge,expires) VALUES (42,'start','id',unixepoch()+5000)");
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id,plan_price,plan_quota)
                VALUES ('x',42,100,100,1000,unixepoch(),100,'id',unixepoch()+5000,'start',100,100)
                """);
        assertThatThrownBy(() -> service.upgrade(42,null)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> service.upgrade(42,service.plan("start"))).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> service.upgrade(42,new RecapSubscriptions.Plan("plus",101,280,1)))
                .isInstanceOf(AiVault.Unavailable.class);
        assertThat(service.scheduleDowngrade(42, service.state(42), "missing")).isFalse();
        db.update("UPDATE recap_sales SET paused=1");
        assertThatThrownBy(() -> service.upgrade(42,service.plan("max"))).isInstanceOf(AiVault.Unavailable.class);
    }

    @Test void invalidReceiptsLeaveApprovedSubscriptionAvailableForOnePayment(@TempDir Path temp) {
        var db = database(temp);
        db.execute("PRAGMA journal_mode=WAL");
        var service = new RecapSubscriptions(db);
        var passes = new RecapPasses(db, RecapPassesTest.vault(db), mock(AiProviders.class),
                new ObjectMapper(), "", "synthetic-test-key", true, 999L);
        String payload = service.checkout(42, service.plan("start"));
        assertThat(passes.approveSubscription(42, payload, "approved", "XTR", 100)).isTrue();
        int end = db.queryForObject("SELECT unixepoch()+2592000", Integer.class);
        var checkout = db.queryForMap("SELECT * FROM recap_checkouts WHERE payload=?", payload);

        for (String charge : new String[]{null, " "}) {
            assertThat(passes.settle(42, payload, "XTR", 100, charge, end, true, true))
                    .isEqualTo(RecapPasses.Settlement.IGNORED);
        }
        assertThat(passes.settle(42, payload, "USD", 100, "wrong-currency", end, true, true))
                .isEqualTo(RecapPasses.Settlement.IGNORED);
        assertThat(passes.recordSubscription(43, payload, "XTR", 100, "foreign", end, true, true)).isFalse();
        assertThat(passes.recordSubscription(42, payload, "XTR", 99, "underpaid", end, true, true)).isFalse();
        assertThat(db.queryForList("SELECT charge FROM recap_payment_review")).isEmpty();
        assertThat(passes.settle(42, payload, "XTR", 100, "no-period", null, true, true))
                .isEqualTo(RecapPasses.Settlement.REVIEW);
        assertThat(db.queryForList("SELECT charge FROM recap_payment_review", String.class)).containsExactly("no-period");
        assertThat(db.queryForMap("SELECT * FROM recap_checkouts WHERE payload=?", payload)).isEqualTo(checkout);
        assertThat(db.queryForList("SELECT charge FROM recap_orders")).isEmpty();
        assertThat(service.state(42)).isNull();

        assertThat(passes.recordSubscription(42, payload, "XTR", 100, "paid", end, true, true)).isTrue();
        assertThat(passes.recordSubscription(42, payload, "XTR", 100, "paid", end + 2592000, true, false)).isFalse();
        assertThat(passes.settle(42, payload, "XTR", 100, "paid", end, true, true))
                .isEqualTo(RecapPasses.Settlement.IGNORED);
        assertThat(db.queryForList("SELECT charge FROM recap_orders", String.class)).containsExactly("paid");
        assertThat(service.state(42).expires()).isEqualTo(end);
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(100);
        assertThat(db.queryForList("SELECT charge FROM recap_payment_review", String.class)).containsExactly("no-period");
    }

    @Test void legacyUpgradeCreditsOnlyOneProratedDeltaAcrossConcurrentReceipts(@TempDir Path temp) throws Exception {
        var db = database(temp);
        db.execute("PRAGMA journal_mode=WAL");
        var service = new RecapSubscriptions(db);
        var passes = new RecapPasses(db, RecapPassesTest.vault(db), mock(AiProviders.class),
                new ObjectMapper(), "", "synthetic-test-key", true, 999L);
        String payload = service.checkout(42, service.plan("start"));
        assertThat(passes.approveSubscription(42, payload, "approved", "XTR", 100)).isTrue();
        int end = db.queryForObject("SELECT unixepoch()+2592000", Integer.class);
        assertThat(passes.recordSubscription(42, payload, "XTR", 100, "base", end, true, true)).isTrue();
        db.update("UPDATE recap_orders SET remaining=17 WHERE charge='base'");

        // Previously approved one-off invoice for half a billing period.
        String upgrade = service.upgrade(42, service.plan("plus"));
        db.update("""
                UPDATE recap_checkouts SET purpose='upgrade', price=100, pre_checkout='legacy',
                    quota_delta=quota-100, period_seconds=1296000 WHERE payload=?
                """, upgrade);
        var before = service.state(42);
        for (String charge : new String[]{null, " ", "base"}) {
            assertThat(passes.settle(42, upgrade, "XTR", 100, charge, null, false, false))
                    .isEqualTo(RecapPasses.Settlement.IGNORED);
        }
        assertThat(passes.settle(42, upgrade, "USD", 100, "wrong-currency", null, false, false))
                .isEqualTo(RecapPasses.Settlement.IGNORED);
        assertThat(passes.recordUpgrade(42, upgrade, "XTR", 100, "base")).isFalse();
        assertThat(passes.recordUpgrade(43, upgrade, "XTR", 100, "foreign")).isFalse();
        assertThat(passes.recordUpgrade(42, upgrade, "XTR", 99, "underpaid")).isFalse();
        assertThat(service.state(42)).isEqualTo(before);
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(17);
        assertThat(db.queryForList("SELECT charge FROM recap_adjustments")).isEmpty();

        // Each transaction gets its own SQLite connection from DriverManagerDataSource.
        var start = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.Callable<Boolean> receipt = () -> {
            start.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return passes.recordUpgrade(42, upgrade, "XTR", 100, "paid-upgrade");
        };
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = pool.submit(receipt);
            var replay = pool.submit(receipt);
            assertThat(List.of(first.get(), replay.get())).containsExactlyInAnyOrder(true, false);
        }
        assertThat(passes.recordUpgrade(42, upgrade, "XTR", 100, "different-charge")).isFalse();
        assertThat(passes.settle(42, upgrade, "XTR", 100, "paid-upgrade", null, false, false))
                .isEqualTo(RecapPasses.Settlement.IGNORED);
        assertThat(db.queryForList("SELECT charge FROM recap_payment_review")).isEmpty();
        assertThat(db.queryForList("SELECT charge FROM recap_adjustments", String.class)).containsExactly("paid-upgrade");
        assertThat(db.queryForList("SELECT delta FROM recap_usage WHERE kind='upgrade'", Integer.class)).containsExactly(90);
        assertThat(db.queryForList("SELECT remaining FROM recap_orders", Integer.class)).containsExactly(107);
        assertThat(service.state(42).plan()).isEqualTo("plus");
        assertThat(service.state(42).expires()).isEqualTo(end);
    }
}
