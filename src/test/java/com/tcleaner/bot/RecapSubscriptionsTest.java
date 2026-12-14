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
                new ClassPathResource("db/changelog/recap-recurring.sql")).execute(source);
        return new JdbcTemplate(source);
    }
    @Test void catalogCheckoutRecurringReceiptsAreIdempotentAndRefundRevokesPeriod(@TempDir Path temp) {
        JdbcTemplate db=database(temp);
        var service=new RecapSubscriptions(db);
        var plan=service.plan("plus");
        assertThat(plan).isNotNull().extracting(RecapSubscriptions.Plan::price).isEqualTo(300);
        String payload=service.checkout(42,plan);
        var providers=mock(AiProviders.class);
        var vault=new AiVault(db,Base64.getEncoder().encodeToString(new byte[32]),"");
        var passes=new RecapPasses(db,vault,providers,new ObjectMapper(),"","synthetic-test-key",
                "https://example.test/terms","@support_test");
        assertThat(passes.recurringEnabled()).isTrue();
        assertThat(passes.enabled()).isTrue();
        assertThat(passes.salesOpen()).isFalse(); // Recurring mode never opens legacy one-off checkout.
        assertThat(passes.invoiceOrder(42)).isEmpty();
        assertThat(passes.approveSubscription(42,payload,"precheck","XTR",300)).isTrue();
        int expires=(int)(System.currentTimeMillis()/1000+2592000);
        assertThat(passes.recordSubscription(42,payload,"XTR",300,"charge-a",expires,true,true)).isTrue();
        assertThat(passes.recordSubscription(42,payload,"XTR",300,"charge-a",expires,true,false)).isFalse();
        assertThat(passes.active(42)).isPresent().get().extracting(RecapPasses.Pass::remaining).isEqualTo(320);
        assertThat(service.state(42)).isNotNull().extracting(RecapSubscriptions.State::charge).isEqualTo("charge-a");
        assertThat(passes.refundSubscription(42,payload,"XTR",300,"charge-a")).isTrue();
        assertThat(passes.active(42)).isEmpty();
    }

    @Test void proratedUpgradeUsesCurrentPeriodSnapshotAndZeroCreditFloor(@TempDir Path temp) {
        JdbcTemplate db=database(temp);
        var clock = java.time.Clock.fixed(java.time.Instant.now(), java.time.ZoneOffset.UTC);
        var service = new RecapSubscriptions(db, clock);
        var passes=new RecapPasses(db,new AiVault(db,Base64.getEncoder().encodeToString(new byte[32]),""),
                mock(AiProviders.class),new ObjectMapper(),"","synthetic-test-key","https://example.test/terms","@support_test");
        var start=service.plan("start");
        String first=service.checkout(42,start);
        assertThat(passes.approveSubscription(42,first,"first-checkout","XTR",start.price())).isTrue();
        int expires=(int)(clock.instant().getEpochSecond()+1296000);
        assertThat(passes.recordSubscription(42,first,"XTR",start.price(),"initial-charge",expires,true,true)).isTrue();
        db.update("UPDATE recap_orders SET expires=? WHERE owner=42",expires);
        var plus=service.plan("plus");
        String upgrade=service.upgrade(42,plus);
        var estimate=service.estimate(42,upgrade);
        assertThat(estimate.amount()).isEqualTo(100);
        assertThat(estimate.points()).isEqualTo(110);
        assertThat(passes.approveSubscription(42,upgrade,"upgrade-checkout","XTR",estimate.amount())).isTrue();
        assertThat(passes.recordUpgrade(42,upgrade,"XTR",estimate.amount(),"upgrade-charge")).isTrue();
        assertThat(passes.recordUpgrade(42,upgrade,"XTR",estimate.amount(),"upgrade-charge")).isFalse();
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(210);
        assertThat(service.state(42).plan()).isEqualTo("plus");
        assertThat(service.state(42).pending()).isEqualTo("plus");
        assertThat(passes.refundSubscription(42,upgrade,"XTR",estimate.amount(),"upgrade-charge")).isTrue();
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(100);
        assertThat(service.state(42).plan()).isEqualTo("start");
        assertThat(passes.refundSubscription(42,upgrade,"XTR",estimate.amount(),"upgrade-charge")).isFalse();

        assertThat(RecapSubscriptions.quote(200,220,1296000)).isEqualTo(new RecapSubscriptions.Estimate(100,110));
        assertThat(RecapSubscriptions.quote(200,220,1)).isEqualTo(new RecapSubscriptions.Estimate(1,0));
        db.update("UPDATE recap_orders SET expires=unixepoch()+1 WHERE owner=42");
        int checkouts=db.queryForObject("SELECT count(*) FROM recap_checkouts",Integer.class);
        assertThatThrownBy(()->service.upgrade(42,plus)).isInstanceOf(com.tcleaner.ai.AiVault.Unavailable.class);
        assertThat(db.queryForObject("SELECT count(*) FROM recap_checkouts",Integer.class)).isEqualTo(checkouts);
    }

    @Test void botMenuUsesPlanIdsAndCreatesRecurringStarsInvoiceLink(@TempDir Path temp) throws Exception {
        JdbcTemplate db=database(temp);
        var vault=new AiVault(db,Base64.getEncoder().encodeToString(new byte[32]),"");
        var passes=new RecapPasses(db,vault,mock(AiProviders.class),new ObjectMapper(),"","synthetic-test-key",
                "https://example.test/terms","@support_test");
        TelegramClient client=mock(TelegramClient.class);
        doReturn("https://t.me/$test_invoice").when(client).execute(any(CreateInvoiceLink.class));
        var users=mock(BotUserUpserter.class); when(users.resolveLanguage(anyLong())).thenReturn(BotLanguage.EN);
        var messenger=mock(BotMessenger.class);
        var stars=new BotStars(client,passes,new BotI18n(new BotI18nConfig().botMessageSource()),users,messenger,
                mock(BotSecurityGate.class),new RecapSubscriptions(db));
        assertThat(stars.subscription(42,"ai:plans")).isTrue();
        var menus=ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).trySendWithKeyboardOutcome(eq(42L),anyString(),menus.capture());
        assertThat(menus.getValue().getKeyboard().stream().flatMap(java.util.Collection::stream)
                .map(b->b.getCallbackData())).contains("ai:plan:start","ai:plan:plus","ai:plan:pro","ai:plan:max")
                .doesNotContain("ai:plan:startstart");
        assertThat(stars.subscription(42,"ai:plan:start")).isTrue();
        verify(client).execute(any(CreateInvoiceLink.class));
        var links=ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger,times(2)).trySendWithKeyboardOutcome(eq(42L),anyString(),links.capture());
        assertThat(links.getValue().getKeyboard().getFirst().getFirst().getUrl()).isEqualTo("https://t.me/$test_invoice");
    }

    @Test void scheduledDowngradeDoesNotReplaceCurrentPlan(@TempDir Path temp) {
        JdbcTemplate db=database(temp);
        var service=new RecapSubscriptions(db);
        db.update("INSERT INTO recap_recurring(owner,plan_id,charge,expires) VALUES(42,'pro','charge',unixepoch()+1000)");
        assertThat(service.scheduleDowngrade(42,"plus")).isTrue();
        assertThat(service.state(42).plan()).isEqualTo("pro");
        assertThat(service.state(42).pending()).isEqualTo("plus");
        assertThat(service.scheduleDowngrade(42,"max")).isFalse();
    }
}
