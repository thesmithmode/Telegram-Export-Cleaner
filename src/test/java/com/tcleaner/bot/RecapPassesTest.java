package com.tcleaner.bot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiVault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RecapPassesTest {
    static final String CONFIG = """
            {"price":25,"quota":1,"kb":1,"support":"@test_support","terms":"https://example.test/terms",
             "routes":[{"provider":"openai","model":"gpt-6-luna","key":"sk-proj-synthetic_fixture_123456"}]}
            """;
    private JdbcTemplate db;
    private AiVault vault;
    private AiProviders providers;
    private AiProviders.Adapter adapter;
    private RecapPasses passes;

    static JdbcTemplate database(Path folder) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + folder.resolve("orders.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/recap-passes.sql"),
                new ClassPathResource("db/changelog/recap-admin.sql"),
                new ClassPathResource("db/changelog/recap-quota.sql"),
                new ClassPathResource("db/changelog/recap-recurring.sql"),
                new ClassPathResource("db/changelog/export-premium.sql"),
                new ClassPathResource("db/changelog/god-mode.sql"),
                new ClassPathResource("db/changelog/schedule-limits.sql")).execute(source);
        return new JdbcTemplate(source);
    }

    static AiVault vault(JdbcTemplate db) {
        return new AiVault(db, Base64.getEncoder().encodeToString(new byte[32]), "");
    }

    @BeforeEach
    void init(@TempDir Path folder) {
        db = database(folder);
        vault = vault(db);
        providers = mock(AiProviders.class);
        adapter = mock(AiProviders.Adapter.class);
        when(providers.get("openai")).thenReturn(adapter);
        when(adapter.id()).thenReturn("openai");
        when(adapter.models()).thenReturn(List.of());
        passes = configure(CONFIG);
    }

    private RecapPasses configure(String config) {
        return new RecapPasses(db, vault, providers, new ObjectMapper(), config, "", true, 999L);
    }

    private String settled() {
        String id = passes.order(42);
        assertThat(passes.approve(42, id, "checkout", "XTR", 25)).isTrue();
        assertThat(passes.record(42, id, "XTR", 25, "charge", false)).isTrue();
        return id;
    }

    @Test
    void recurringAccessDoesNotDependOnLegacyBillingFlag() {
        var configured = new RecapPasses(db, vault, providers, new ObjectMapper(), "", "synthetic-openai-key", false, 999L);
        assertThat(configured.recurringEnabled()).isTrue();
        db.update("UPDATE recap_sales SET paused=1");
        assertThat(configured.recurringEnabled()).isTrue();
        assertThat(configured.recurringSalesOpen()).isFalse();
        assertThat(new RecapPasses(db, vault, providers, new ObjectMapper(), "", "synthetic-openai-key", true, 0L)
                .recurringEnabled()).isFalse();
    }

    @Test
    void draftCleanupPreservesCheckoutAndTodaysAllowanceWhileSalesCanPause() {
        assertThat(passes.salesOpen()).isTrue();
        String id = passes.invoiceOrder(42).orElseThrow();
        assertThat(configure(CONFIG).invoiceOrder(42)).isEmpty();
        assertThat(passes.approve(42, id, "pay", "XTR", 25)).isTrue();
        passes.invoiceOrder(51).orElseThrow();
        db.update("UPDATE recap_orders SET created=created-2000");
        db.update("INSERT INTO recap_free_day VALUES(42, unixepoch()/86400, 3),(51, unixepoch()/86400-2, 1)");
        passes.purgeExpiredDrafts();
        assertThat(db.queryForList("SELECT owner FROM recap_orders", Long.class)).containsExactly(42L);
        assertThat(db.queryForList("SELECT owner FROM recap_free_day", Long.class)).containsExactly(42L);
        db.update("UPDATE recap_sales SET paused=1");
        assertThat(passes.salesOpen()).isFalse();
        assertThat(passes.invoiceOrder(51)).isEmpty();
        assertThat(configure("").salesOpen()).isFalse();
    }

    @Test
    void doNotTruncateDecimalOrWrappedConfigurationValues() {
        for (String invalid : List.of("25.75", "4294967321", "\"25\"", "25,\"price\":26")) {
            assertInvalid(CONFIG.replace("25,", invalid + ","));
        }
        assertInvalid(CONFIG.replace("\"quota\":1", "\"quota\":1.25"));
        assertInvalid(CONFIG.replace("\"kb\":1", "\"kb\":1.25"));
        assertInvalid(CONFIG + "{}");
    }

    @Test
    void publishedPlanAndTrueCostBoundary() {
        String plan = CONFIG.replace("\"quota\":1", "\"quota\":100").replace("\"kb\":1", "\"kb\":128")
                .replace("25,", "399,");
        assertThat(configure(plan).enabled()).isTrue();
        assertInvalid(plan.replace("399,", "362,"));
        assertThat(configure(plan.replace("399,", "363,")).enabled()).isTrue();
    }

    @Test
    void salesCannotExceedSixtyPercentOfStarsRewardEvenOnEveryFallbackPlusFiveCredits() {
        String plan = CONFIG.replace("\"quota\":1", "\"quota\":75").replace("\"kb\":1", "\"kb\":128")
                .replace("25,", "299,");
        assertThat(configure(plan).enabled()).isTrue();
        assertInvalid(plan.replace("299,", "100,"));
        assertInvalid(plan.replace(":75,", ":100,"));
        assertInvalid(plan.replace("gpt-6-luna", "other-model"));
        assertInvalid(plan.replace(":128,", ":129,"));
    }

    @Test
    void pausedSalesBlockOpenInvoicesButHonorEarlierApprovedPaymentsAndByteLimits() {
        String approved = passes.order(42);
        String unapproved = passes.order(43);
        assertThat(passes.approve(42, approved, "order", "XTR", 25)).isTrue();
        db.update("UPDATE recap_sales SET paused=1");
        assertThat(passes.approve(43, unapproved, "later", "XTR", 25)).isFalse();
        assertThatThrownBy(() -> passes.order(44)).isInstanceOf(AiVault.Unavailable.class);
        assertThat(passes.record(42, approved, "XTR", 25, "charge", false)).isTrue();
        assertThatThrownBy(() -> passes.generate(42, approved, "Q", "\u0001".repeat(30000), () -> {}))
                .isInstanceOf(AiProviders.Failure.class);
        assertThat(passes.active(42).orElseThrow().remaining()).isOne();
    }

    @Test
    void unavailableConfigurationCannotSellOrSpend() {
        var disabled = configure(" ");
        assertThat(disabled.enabled()).isFalse();
        assertThat(disabled.active(42)).isEmpty();
        assertThatThrownBy(() -> disabled.order(42)).isInstanceOf(AiVault.Unavailable.class);
        assertThat(disabled.approve(42, "order", "checkout", "XTR", 25)).isFalse();
        assertThatThrownBy(() -> disabled.generate(42, "order", "Q", "T", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        vault = new AiVault(db, "", "");
        assertThat(configure(CONFIG).enabled()).isFalse();
    }

    @Test
    void malformedPricesQuotasAndSecretsFailWithoutEchoingConfiguration() {
        for (String invalid : List.of(CONFIG.replace("25,", "10001,"), CONFIG.substring(0, CONFIG.length() - 3),
                CONFIG.replace("25,", "0,"), CONFIG.replace("\"quota\":1", "\"quota\":0"),
                CONFIG.replace("\"quota\":1", "\"quota\":10001"), CONFIG.replace("\"kb\":1", "\"kb\":0"),
                CONFIG.replace("\"kb\":1", "\"kb\":2049"), CONFIG.replace("https:", "http:"),
                CONFIG.replace("@test_support", "@x"), CONFIG.replace("sk-proj-", "bad-"))) {
            assertInvalid(invalid);
        }
        assertThat(passes.providerNames()).isEqualTo("openai");
        assertThat(passes.routes()).contains("openai/gpt-6-luna").doesNotContain("sk-proj-");
    }

    private void assertInvalid(String config) {
        assertThatThrownBy(() -> configure(config)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid RECAP_STARS_CONFIG").hasNoCause();
    }

    @Test
    void checkoutRequiresTheSameTermsSupportAndRouteEvenIfThePriceDidNotChange() {
        String id = passes.order(42);
        assertThat(configure(CONFIG.replace("/terms", "/changed")).approve(42, id, "q", "XTR", 25)).isFalse();
        assertThat(configure(CONFIG.replace("@test_support", "@other_support"))
                .approve(42, id, "q", "XTR", 25)).isFalse();
        when(providers.get("openrouter")).thenReturn(adapter);
        String mixed = CONFIG.replace("[{", """
                [{"provider":"openrouter","model":"openrouter/free","key":"sk-or-v1-fixture_1234567890123456789"},{""");
        assertThat(configure(mixed).approve(42, id, "q", "XTR", 25)).isFalse();
        assertThat(configure(CONFIG.replace("synthetic_fixture", "rotated_fixture"))
                .approve(42, id, "q", "XTR", 25)).isTrue();
    }

    @Test
    void checkoutReservesOnlyTheQuotedOwnerAmountAndQuota() {
        String first = passes.order(42);
        String other = passes.order(42);
        assertThat(passes.record(42, first, "XTR", 25, "before", false)).isFalse();
        assertThat(passes.approve(43, first, "wrong", "XTR", 25)).isFalse();
        assertThat(passes.approve(42, first, "wrong", "EUR", 25)).isFalse();
        assertThat(passes.approve(42, first, "wrong", "XTR", 24)).isFalse();
        assertThat(configure(CONFIG.replace("\"quota\":1", "\"quota\":2"))
                .approve(42, first, "wrong", "XTR", 25)).isFalse();
        assertThat(passes.approve(42, first, "first", "XTR", 25)).isTrue();
        assertThat(passes.approve(42, first, "first", "XTR", 25)).isTrue();
        assertThat(passes.approve(42, first, "changed", "XTR", 25)).isFalse();
        assertThat(passes.approve(42, other, "second", "XTR", 25)).isFalse();
        assertThat(passes.active(42)).isEmpty();
        db.update("UPDATE recap_orders SET reserved_until=0 WHERE id=?", first);
        assertThat(passes.approve(42, other, "second", "XTR", 25)).isTrue();
    }

    @Test
    void unapprovedExpiredOrdersArePurgedWithoutLosingDelayedReceipts() {
        String old = passes.order(42);
        String approved = passes.order(42);
        assertThat(passes.approve(42, approved, "first", "XTR", 25)).isTrue();
        db.update("UPDATE recap_orders SET created=unixepoch()-1900, reserved_until=0");
        assertThat(passes.approve(42, old, "second", "XTR", 25)).isFalse();
        passes.order(42);
        assertThat(db.queryForObject("SELECT count(*) FROM recap_orders WHERE id=?", Integer.class, old)).isZero();
        var restarted = configure(CONFIG.replace("25,", "50,"));
        assertThat(restarted.record(42, approved, "XTR", 25, "charge", false)).isTrue();
        var pass = restarted.active(42).orElseThrow();
        assertThat(pass.id()).isEqualTo(approved);
        assertThat(pass.maxBytes()).isEqualTo(1024);
        assertThat(pass.remaining()).isOne();
        assertThat(pass.expires()).isBetween(Instant.now().getEpochSecond() + 2591900,
                Instant.now().getEpochSecond() + 2592001);
        assertThatThrownBy(() -> restarted.order(42)).isInstanceOf(AiVault.Unavailable.class);
        db.update("UPDATE recap_orders SET expires=unixepoch()-1");
        assertThat(restarted.active(42)).isEmpty();
        assertThatThrownBy(() -> restarted.generate(42, approved, "Q", "T", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
    }

    @Test
    void replayAndForeignReceiptsCannotGrantAccessOrRefundSomeoneElse() {
        String first = settled();
        String other = passes.order(43);
        assertThat(passes.approve(43, other, "checkout", "XTR", 25)).isFalse();
        assertThat(passes.approve(43, other, "checkout2", "XTR", 25)).isTrue();
        assertThat(passes.record(43, other, "XTR", 25, "charge", false)).isFalse();
        assertThat(passes.record(43, first, "XTR", 25, "charge", true)).isFalse();
        assertThat(passes.record(42, first, "XTR", 25, "charge", false)).isFalse();
        assertThat(passes.record(42, first, "XTR", 25, "unrelated", true)).isFalse();
        assertThat(passes.record(42, first, "USD", 25, "charge", true)).isFalse();
        assertThat(passes.record(42, first, "XTR", 26, "charge", true)).isFalse();
        assertThat(passes.record(42, first, "XTR", 25, null, true)).isFalse();
        assertThat(passes.record(42, first, "XTR", 25, " ", true)).isFalse();
        assertThat(passes.active(43)).isEmpty();
        assertThat(passes.active(42)).isPresent();
        assertThat(passes.record(42, first, "XTR", 25, "charge", true)).isTrue();
        assertThat(passes.record(42, first, "XTR", 25, "charge", true)).isFalse();
        assertThat(passes.active(42)).isEmpty();
        assertThatThrownBy(() -> passes.generate(42, first, "Q", "T", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
    }

    @Test
    void refundBeforePaymentSurvivesRestartAndDisabledSales() {
        String id = passes.order(42);
        assertThat(passes.approve(42, id, "checkout", "XTR", 25)).isTrue();
        assertThat(configure("").record(42, id, "XTR", 25, "receipt", true)).isTrue();
        assertThat(configure(CONFIG).record(42, id, "XTR", 25, "receipt", false)).isFalse();
        assertThat(passes.active(42)).isEmpty();
    }

    @Test
    void concurrentCheckoutsAndLastCreditHaveOneWinner() throws Exception {
        String a = passes.order(42);
        String b = passes.order(42);
        assertThat(race(() -> passes.approve(42, a, "a", "XTR", 25),
                () -> passes.approve(42, b, "b", "XTR", 25))).containsExactlyInAnyOrder(true, false);
        String id = db.queryForObject("SELECT id FROM recap_orders WHERE checkout IS NOT NULL", String.class);
        assertThat(passes.record(42, id, "XTR", 25, "charge", false)).isTrue();
        when(adapter.generateRecap(any(), any(), anyString(), anyString())).thenReturn("Answer");
        Callable<Boolean> spend = () -> {
            try {
                return passes.generate(42, id, "Q", "T", () -> {}).equals("Answer");
            } catch (RecapPasses.Exhausted expected) {
                return false;
            }
        };
        assertThat(race(spend, spend)).containsExactlyInAnyOrder(true, false);
        verify(adapter).generateRecap(any(), any(), anyString(), anyString());
        assertThat(passes.active(42).orElseThrow().remaining()).isZero();
    }

    private List<Boolean> race(Callable<Boolean> first, Callable<Boolean> second) throws Exception {
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return first.call(); });
            var b = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return second.call(); });
            return List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void rejectedRequestsDoNotSpendButAProviderTimeoutCountsAsAnAttempt() {
        String id = settled();
        assertThatThrownBy(() -> passes.generate(43, id, "Q", "T", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        assertThatThrownBy(() -> passes.generate(42, id, "Q", "я".repeat(513), () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        assertThatThrownBy(() -> passes.generate(42, id, "Q", "T", () -> {
            throw new CancellationException();
        })).isInstanceOf(CancellationException.class);
        assertThat(passes.active(42).orElseThrow().remaining()).isOne();
        when(adapter.generateRecap(any(), any(), anyString(), anyString()))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.TIMEOUT));
        assertThatThrownBy(() -> passes.generate(42, id, "Q", "я".repeat(512), () -> {}))
                .isInstanceOf(AiProviders.Failure.class);
        assertThat(passes.active(42).orElseThrow().remaining()).isZero();
        assertThatThrownBy(() -> passes.generate(42, id, "Q", "T", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        verify(adapter).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void freeDailyQuotaIsOwnerScopedAndNeverCallsPaidAdapter() {
        var freeModel = mock(AiProviders.Adapter.class);
        when(freeModel.id()).thenReturn("openrouter");
        when(providers.get("openrouter")).thenReturn(freeModel);
        when(freeModel.generateRecap(any(), any(), anyString(), anyString())).thenReturn("Free");
        String config = CONFIG.replace("[{", """
                [{"provider":"openrouter","model":"openrouter/free","key":"sk-or-v1-synthetic_value_12345"},
                {
                """);
        var disabled = configure("");
        assertThat(disabled.access(42)).isEmpty();
        assertThatThrownBy(() -> disabled.generateFree(42, "Q", "T", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        assertThat(passes.access(42)).isEmpty();
        assertThatThrownBy(() -> passes.generateFree(42, "Q", "T", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        var mixed = configure(config);
        var large = configure(config.replace("\"kb\":1", "\"kb\":64"));
        assertThatThrownBy(() -> large.generateFree(42, "Q", "\001".repeat(30_000), () -> {}))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.CONTEXT));
        var daily = mixed.access(42).orElseThrow();
        assertThat(daily.id()).isEqualTo(RecapPasses.FREE);
        assertThat(daily.remaining()).isEqualTo(3);
        assertThat(daily.maxBytes()).isEqualTo(1024);
        assertThat(mixed.disclosure(daily.id())).isEqualTo("openrouter");
        assertThatThrownBy(() -> mixed.generateFree(42, "Q", "я".repeat(513), () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        for (int i = 0; i < 3; i++) {
            assertThat(mixed.generateFree(42, "Q", "я".repeat(512), () -> {})).isEqualTo("Free");
        }
        assertThatThrownBy(() -> mixed.generateFree(42, "Q", "T", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        assertThat(configure(config).access(42).orElseThrow().remaining()).isZero();
        assertThat(mixed.access(43).orElseThrow().remaining()).isEqualTo(3);
        db.update("UPDATE recap_free_day SET day=day-1");
        assertThat(mixed.generateFree(42, "Q", "T", () -> {})).isEqualTo("Free");
        assertThat(mixed.access(42).orElseThrow().remaining()).isEqualTo(2);
        String paid = settled();
        assertThat(mixed.access(42).orElseThrow().id()).isEqualTo(paid);
        assertThat(mixed.disclosure(paid)).isEqualTo("openrouter → openai");
        assertThatThrownBy(() -> mixed.generateFree(42, "Q", "T", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        verify(adapter, org.mockito.Mockito.never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void recurringBalanceCannotBeSpentThroughLegacyRouter() {
        String id = settled();
        db.update("UPDATE recap_orders SET plan_id='start' WHERE id=?", id);
        assertThat(passes.access(42)).isEmpty();
        assertThatThrownBy(() -> passes.generate(42, id, "Question", "Export", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        assertThat(db.queryForObject("SELECT remaining FROM recap_orders WHERE id=?", Integer.class, id))
                .isOne();
        verify(adapter, org.mockito.Mockito.never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void managedOnlySetupHasNoLegacyAccess() {
        var recurring = new RecapPasses(db, vault, providers, new ObjectMapper(), "",
                "fixture", true, 999L);
        assertThat(recurring.access(42)).isEmpty();
        assertThatThrownBy(() -> recurring.generateFree(42, "Question", "Export", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
    }

    @Test
    void recurringSetupSeparatesLegacyContactsAndBlocksOlderInvoices() {
        String draft = passes.order(42);
        var recurring = new RecapPasses(db,vault,providers,new ObjectMapper(),CONFIG,
                "fixture",true, 999L);
        assertThat(recurring.terms).isEqualTo("https://example.test/terms");
        assertThat(recurring.support).isEqualTo("@test_support");
        assertThat(recurring.salesOpen()).isFalse();
        assertThat(recurring.invoiceOrder(42)).isEmpty();
        assertThat(recurring.approve(42,draft,"legacy","XTR",25)).isFalse();
        assertThat(recurring.approveSubscription(42,draft,null,"XTR",25)).isFalse();
    }

    @Test
    void missingContactsOrDisabledVaultCannotAcceptPayments() {
        var pending = new RecapPasses(db, vault, providers, new ObjectMapper(), CONFIG);
        assertThat(pending.salesOpen()).isFalse();
        assertThat(pending.invoiceOrder(42)).isEmpty();
        assertThat(pending.approve(42, passes.order(42), "pending", "XTR", 25)).isFalse();
        for (var incomplete : List.of(
                new RecapPasses(db,vault,providers,new ObjectMapper(),"","fixture",true, 0),
                new RecapPasses(db,null,providers,new ObjectMapper(),"","fixture",true, 999L),
                new RecapPasses(db,new AiVault(db,"",""),providers,new ObjectMapper(),"",
                        "fixture",true, 999L))) {
            assertThat(incomplete.recurringEnabled()).isFalse();
            assertThat(incomplete.routes()).isEmpty();
            assertThat(incomplete.active(42)).isEmpty();
            assertThat(incomplete.approve(42,"draft","query","XTR",25)).isFalse();
            assertThat(incomplete.approveSubscription(42,"rs.draft","query","XTR",100)).isFalse();
        }
        var disabled = new RecapPasses(db,new AiVault(db,"",""),providers,new ObjectMapper(),CONFIG);
        assertThat(disabled.salesOpen()).isFalse();
        assertThat(disabled.approve(42,"draft","query","XTR",25)).isFalse();
        assertThatThrownBy(() -> disabled.order(42)).isInstanceOf(AiVault.Unavailable.class);
    }

    @Test
    void unlimitedAccessRechecksGrantWithoutChargingLegacyOrFree() {
        db.update("INSERT INTO export_premium(owner,actor,god_mode) VALUES(42,'admin',1)");
        when(adapter.generateRecap(any(), any(), anyString(), anyString())).thenReturn("Answer");
        assertThat(passes.active(42).orElseThrow().id()).isEqualTo(RecapPasses.GOD);
        assertThat(passes.access(42).orElseThrow().id()).isEqualTo(RecapPasses.GOD);
        assertThat(passes.generateGod(42, "Q", "T", () -> {})).isEqualTo("Answer");
        assertThat(db.queryForObject("SELECT count(*) FROM recap_free_day", Integer.class)).isZero();
        assertThatThrownBy(() -> configure("").generateGod(42, "Q", "T", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        db.update("UPDATE export_premium SET god_mode=0");
        assertThatThrownBy(() -> passes.generateGod(42, "Q", "T", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        assertThat(passes.active(42)).isEmpty();
    }

    @Test
    void serviceOnlyDoesNotExposeLegacyBillingOrUseTheLegacyProvider() {
        var service = new RecapPasses(db, vault, providers, new ObjectMapper(), "", "fixture", true, 999L);
        assertThat(service.providerNames()).isEmpty();
        assertThatThrownBy(() -> service.generate(42, "old", "Q", "T", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        assertThatThrownBy(() -> service.generateGod(42, "Q", "T", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        assertThat(passes.recurringSalesOpen()).isFalse();
        String id = passes.order(42);
        var off = configure("");
        assertThat(off.salesOpen()).isFalse();
        assertThat(off.approve(42, id, "claim", "XTR", 25)).isFalse();
        var locked = new RecapPasses(db, new AiVault(db, "", ""), providers, new ObjectMapper(),
                CONFIG, "", true, 999L);
        assertThat(locked.approve(42, id, "claim", "XTR", 25)).isFalse();
        assertThat(locked.salesOpen()).isFalse();
        assertThat(passes.approve(42, id, "approved", "XTR", 25)).isTrue();
    }

    @Test
    void legacyAndRecurringOrdersKeepSeparateBalancesDuringTransition() {
        String legacy = settled();
        db.update("UPDATE recap_orders SET expires=unixepoch()+5000 WHERE id=?", legacy);
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('new',42,100,100,1048575,unixepoch(),9,'receipt',unixepoch()+1000,'start')
                """);
        var service = new RecapPasses(db, vault, providers, new ObjectMapper(), CONFIG, "fixture", true, 999L);
        assertThat(service.active(42).orElseThrow().remaining()).isEqualTo(9);
        assertThat(service.activeLegacy(42).orElseThrow().remaining()).isOne();
        assertThat(service.activeLegacy(42).orElseThrow().id()).isEqualTo(legacy);
    }
}
