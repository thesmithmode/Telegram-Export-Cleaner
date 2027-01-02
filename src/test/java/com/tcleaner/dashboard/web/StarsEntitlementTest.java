package com.tcleaner.dashboard.web;

import com.tcleaner.ai.AiVault;
import com.tcleaner.dashboard.DashboardTestUsers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class StarsEntitlementTest extends StarsAdminFixture {
    @Test
    void freePaidAndGiftBalancesAreVersionedAndAudited() throws Exception {
        postJson(API + "/balance", "{\"owner\":42,\"source\":\"free\",\"planId\":\"free\",\"expires\":0,\"operation\":\"add\",\"amount\":4,\"expectedRemaining\":0,\"reason\":\"initial grant\"}")
                .expectStatus().isNoContent();
        postJson(API + "/balance", "{\"owner\":42,\"source\":\"free\",\"planId\":\"free\",\"expires\":0,\"operation\":\"add\",\"amount\":2,\"expectedRemaining\":4,\"reason\":\"extra allowance\"}")
                .expectStatus().isNoContent();
        assertThat(db.queryForObject("SELECT remaining FROM recap_free WHERE owner=42", Integer.class)).isEqualTo(6);

        long expiry = db.queryForObject("SELECT expires FROM recap_orders WHERE admin_ref=?", Long.class, ACTIVE);
        postJson(API + "/balance", String.format("{\"owner\":42,\"source\":\"paid\",\"planId\":\"legacy\",\"expires\":%d,\"operation\":\"set\",\"amount\":8,\"expectedRemaining\":1,\"reason\":\"correct paid balance\"}", expiry))
                .expectStatus().isNoContent();
        assertThat(db.queryForObject("SELECT remaining FROM recap_orders WHERE admin_ref=?", Integer.class, ACTIVE)).isEqualTo(8);

        postJson(API + "/gift", "{\"owner\":42,\"planId\":\"plus\",\"quota\":20,\"days\":7,\"reason\":\"welcome\"}")
                .expectStatus().isNoContent();
        String grant = db.queryForObject("SELECT id FROM recap_grants WHERE owner=42", String.class);
        http.as(DashboardTestUsers.admin()).get().uri(API + "/rights?owner={p0}", "42").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.content[?(@.source == 'gift')]" ).exists();
        postJson(API + "/balance", String.format("{\"owner\":42,\"source\":\"gift\",\"planId\":\"plus\",\"expires\":0,\"grantId\":\"%s\",\"operation\":\"subtract\",\"amount\":3,\"expectedRemaining\":20,\"reason\":\"gift adjustment\"}", grant))
                .expectStatus().isNoContent();
        assertThat(db.queryForObject("SELECT remaining FROM recap_grants WHERE id=?", Integer.class, grant)).isEqualTo(17);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_usage WHERE owner=42 AND kind IN ('admin_add','admin_set','admin_subtract','gift') AND actor='admin' AND reason<>''", Integer.class))
                .isEqualTo(5);

        postJson(API + "/balance", String.format("{\"owner\":42,\"source\":\"paid\",\"planId\":\"legacy\",\"expires\":%d,\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":1,\"reason\":\"stale read\"}", expiry))
                .expectStatus().isEqualTo(409);
        postJson(API + "/balance", String.format("{\"owner\":42,\"source\":\"paid\",\"planId\":\"legacy\",\"expires\":%d,\"operation\":\"subtract\",\"amount\":999,\"expectedRemaining\":8,\"reason\":\"invalid balance\"}", expiry))
                .expectStatus().isBadRequest();
    }

    @Test
    void overridesAreAuditedAndDoNotChangeCurrentPasses() throws Exception {
        postJson(API + "/override", "{\"owner\":42,\"planId\":\"plus\",\"quota\":777,\"reset\":false,\"reason\":\"accommodation\"}")
                .expectStatus().isNoContent();
        http.as(DashboardTestUsers.admin()).get().uri(API + "/overrides?owner={p0}", "42").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$[0].quota").isEqualTo(777);
        assertThat(db.queryForObject("SELECT remaining FROM recap_orders WHERE admin_ref=?", Integer.class, ACTIVE)).isEqualTo(1);
        postJson(API + "/override", "{\"owner\":42,\"planId\":\"plus\",\"quota\":null,\"reset\":true,\"reason\":\"revert\"}")
                .expectStatus().isNoContent();
        postJson(API + "/override", "{\"owner\":42,\"planId\":\"plus\",\"quota\":null,\"reset\":true,\"reason\":\"duplicate reset\"}")
                .expectStatus().isEqualTo(409);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_usage WHERE kind IN ('override_set','override_reset') AND actor='admin' AND reason<>''", Integer.class))
                .isEqualTo(2);
    }

    @Test
    void scheduleLimitsAreValidatedAndVersioned() throws Exception {
        db.update("UPDATE recap_plans SET schedule_limit=100 WHERE price>100");
        for (int limit : new int[]{0, 101, 100}) {
            postJson(API + "/plans/start", """
                    {"price":100,"quota":100,"enabled":true,"revision":1,"scheduleLimit":%d,"reason":"limits"}
                    """.formatted(limit)).expectStatus().value(code -> assertThat(code).isEqualTo(limit == 100 ? 204 : 400));
        }
        assertThat(db.queryForObject("SELECT schedule_limit FROM recap_plans WHERE id='start'", Integer.class)).isEqualTo(100);
    }

    @Test
    void planChangesRequireValidEconomicsAndCurrentRevision() throws Exception {
        postJson(API + "/plans/start", "{\"price\":105,\"quota\":100,\"enabled\":true,\"revision\":1,\"reason\":\"price review\"}")
                .expectStatus().isNoContent();
        postJson(API + "/plans/start", "{\"price\":106,\"quota\":100,\"enabled\":true,\"revision\":1,\"reason\":\"stale update\"}")
                .expectStatus().isEqualTo(409);
        postJson(API + "/plans/start", "{\"price\":1,\"quota\":100,\"enabled\":true,\"revision\":2,\"reason\":\"bad economics\"}")
                .expectStatus().isBadRequest();
        postJson(API + "/plans/free", "{\"price\":1,\"quota\":10,\"enabled\":true,\"revision\":1,\"reason\":\"bad free price\"}")
                .expectStatus().isBadRequest();
        assertThat(db.queryForObject("SELECT price FROM recap_plans WHERE id='start'", Integer.class)).isEqualTo(105);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_usage WHERE kind='plan_update' AND plan_id='start' AND actor='admin' AND reason LIKE '%price review%'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void overlappingPeriodsCountOnceAndHoldsFollowTheirOriginalOrders() throws Exception {
        db.update("UPDATE recap_orders SET owner=42,expires=unixepoch()+600 WHERE id='invoice-beta'");
        db.update("INSERT INTO recap_job_allocations(job_id,order_id,points) VALUES('job-a','invoice-alpha',4),('job-a','invoice-beta',8)");
        http.as(DashboardTestUsers.admin()).get().uri(API).exchange()
                .expectBody().jsonPath("$.summary.activeSubscriptions").isEqualTo(1)
                .jsonPath("$.summary.prepaidCredits").isEqualTo(16);
        db.update("UPDATE recap_job_allocations SET revoked=2 WHERE order_id='invoice-alpha'");
        http.as(DashboardTestUsers.admin()).get().uri(API).exchange()
                .expectBody().jsonPath("$.summary.prepaidCredits").isEqualTo(14);
        db.update("UPDATE recap_orders SET refunded=1 WHERE id='invoice-alpha'");
        http.as(DashboardTestUsers.admin()).get().uri(API).exchange()
                .expectBody().jsonPath("$.summary.prepaidCredits").isEqualTo(11);
    }

    @Test
    void returnsSettledOrdersOnlyWithTodayInUtcAndNoReceiptIdentifiers() throws Exception {
        db.update("INSERT INTO recap_usage(owner,kind,plan_id,delta) VALUES(51,'bonus','free',0),(61,'summary','gift',-1)");
        var result = http.as(DashboardTestUsers.admin()).get().uri(API + "?size={p0}", "2").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.summary.grossStars").isEqualTo(130)
                .jsonPath("$.summary.refundedStars").isEqualTo(35)
                .jsonPath("$.summary.netStars").isEqualTo(95)
                .jsonPath("$.summary.subscriptions").isEqualTo(3)
                .jsonPath("$.summary.activeSubscriptions").isEqualTo(1)
                .jsonPath("$.summary.refunds").isEqualTo(3)
                .jsonPath("$.summary.paidToday").isEqualTo(5)
                .jsonPath("$.summary.freeToday").isEqualTo(4)
                .jsonPath("$.summary.prepaidCredits").isEqualTo(13)
                .jsonPath("$.summary.prepaidReserveUsd").isEqualTo("0.06")
                .jsonPath("$.orders.totalPages").isEqualTo(2)
                .jsonPath("$.orders.totalElements").isEqualTo(3)
                .jsonPath("$.orders.content.length()").isEqualTo(2)
                .jsonPath("$.orders.content[0].owner").isEqualTo(42)
                .jsonPath("$.orders.content[0].status").isEqualTo("ACTIVE")
                .jsonPath("$.orders.content[0].id").isEqualTo(ACTIVE)
                .jsonPath("$.orders.content[1].status").isEqualTo("REFUNDED")
                .returnResult();
        assertThat(new String(result.getResponseBody(), java.nio.charset.StandardCharsets.UTF_8))
                .doesNotContain("invoice", "charge", "check-", "routes", "payload", "RECAP_STARS_CONFIG");
        http.as(DashboardTestUsers.admin()).get().uri(API + "?page={p0}&size={p1}", "1", "2").exchange()
                .expectBody().jsonPath("$.orders.content.length()").isEqualTo(1)
                .jsonPath("$.orders.content[0].status").isEqualTo("EXPIRED");
        for (String query : new String[]{"?page=-1", "?size=0", "?size=101"}) {
            http.as(DashboardTestUsers.admin()).get().uri(API + query).exchange().expectStatus().isBadRequest();
        }
    }

    @Test
    void futurePassAloneDoesNotHideFreeAllowance() throws Exception {
        db.update("UPDATE recap_orders SET owner=99,expires=unixepoch()+2592500 WHERE admin_ref=?", EXPIRED);
        http.as(DashboardTestUsers.admin()).get().uri(API + "/account?owner=99").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.remainingFree").isEqualTo(10);
    }

    @Test
    void queuedPassCountsAsPaidButCannotReceiveCreditsBeforeActivation() throws Exception {
        db.update("UPDATE recap_orders SET owner=42,expires=unixepoch()+2592500 WHERE admin_ref=?", EXPIRED);
        http.as(DashboardTestUsers.admin()).get().uri(API).exchange()
                .expectBody().jsonPath("$.summary.activeSubscriptions").isEqualTo(1)
                .jsonPath("$.summary.netStars").isEqualTo(95)
                .jsonPath("$.orders.content[0].status").isEqualTo("QUEUED")
                .jsonPath("$.orders.content[1].status").isEqualTo("ACTIVE");
        compensate(EXPIRED, 3, 0, 409);
    }

    @Test
    void accountSeparatesUsageFromManualDebitsAndLimitsToOneUser() throws Exception {
        db.update("""
                INSERT INTO recap_usage(owner,kind,plan_id,delta) VALUES
                (42,'admin_subtract','plus',-8),(42,'summary','free',-1),(42,'bonus','free',0),
                (42,'question','gift',-4),(42,'summary','pro',-6)
                """);
        db.update("INSERT INTO recap_free(owner,quota,remaining,expires) VALUES (42,10,9,unixepoch()+500)");
        http.as(DashboardTestUsers.admin()).get().uri(API + "/account?owner=42").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.spentCredits").isEqualTo(12)
                .jsonPath("$.spentFree").isEqualTo(1).jsonPath("$.remainingCredits").isEqualTo(1)
                .jsonPath("$.remainingFree").isEqualTo(9);
        http.as(DashboardTestUsers.admin()).get().uri(API + "/account?owner=99").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.remainingFree").isEqualTo(10)
                .jsonPath("$.spentFree").isEqualTo(0).jsonPath("$.remainingCredits").isEqualTo(0);
        http.as(DashboardTestUsers.admin()).get().uri(API + "/account?owner=0").exchange()
                .expectStatus().isBadRequest();
    }

    @Test
    void accountKeepsFreeAllowanceWithPaidAndGiftAndSeparatesLegacyBuckets() throws Exception {
        db.update("INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id) "
                + "VALUES('gift-account',42,unixepoch()+500,5,4,'plus')");
        db.update("INSERT INTO recap_overrides VALUES(42,'free',15)");
        http.as(DashboardTestUsers.admin()).get().uri(API + "/account?owner=42").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.remainingFree").isEqualTo(15)
                .jsonPath("$.remainingCredits").isEqualTo(1)
                .jsonPath("$.legacyBlocksOtherCredits").isEqualTo(true);
        db.update("UPDATE recap_orders SET plan_id='plus' WHERE owner=42");
        http.as(DashboardTestUsers.admin()).get().uri(API + "/account?owner=42").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.remainingFree").isEqualTo(15)
                .jsonPath("$.remainingCredits").isEqualTo(5)
                .jsonPath("$.legacyBlocksOtherCredits").isEqualTo(false);
        db.update("INSERT INTO recap_free(owner,quota,remaining,expires) VALUES(42,10,3,unixepoch()+500)");
        http.as(DashboardTestUsers.admin()).get().uri(API + "/account?owner=42").exchange()
                .expectBody().jsonPath("$.remainingFree").isEqualTo(3);
        db.update("UPDATE recap_free SET expires=unixepoch()-1 WHERE owner=42");
        http.as(DashboardTestUsers.admin()).get().uri(API + "/account?owner=42").exchange()
                .expectBody().jsonPath("$.remainingFree").isEqualTo(15);
    }

    @Test
    void changingFreeAccessKeepsSalesAndTheStoredAllowance() throws Exception {
        db.update("INSERT INTO recap_free VALUES(77,unixepoch()+500,10,4)");
        postJson(API + "/plans/free", "{\"price\":0,\"quota\":10,\"enabled\":false,\"revision\":1}")
                .expectStatus().isNoContent();
        http.as(DashboardTestUsers.admin()).get().uri(API + "/account?owner=77").exchange()
                .expectBody().jsonPath("$.remainingFree").isEqualTo(0);
        assertThat(db.queryForObject("SELECT paused FROM recap_sales", Integer.class)).isZero();
        postJson(API + "/plans/free", "{\"price\":0,\"quota\":10,\"enabled\":true,\"revision\":2}")
                .expectStatus().isNoContent();
        http.as(DashboardTestUsers.admin()).get().uri(API + "/account?owner=77").exchange()
                .expectBody().jsonPath("$.remainingFree").isEqualTo(4);
        db.update("UPDATE recap_plans SET enabled=0 WHERE price>100");
        postJson(API + "/plans/start", "{\"price\":100,\"quota\":100,\"enabled\":false,\"revision\":1}")
                .expectStatus().isNoContent();
        assertThat(db.queryForObject("SELECT paused FROM recap_sales", Integer.class)).isOne();
    }

    @Test
    void salesCannotOpenWithoutAnEnabledPaidPlan() throws Exception {
        db.update("UPDATE recap_sales SET paused=1");
        db.update("UPDATE recap_plans SET enabled=0 WHERE price>0");
        postJson(API + "/sales", "{\"paused\":false}").expectStatus().isEqualTo(409);
        http.as(DashboardTestUsers.admin()).get().uri(API).exchange()
                .expectBody().jsonPath("$.summary.salesPaused").isEqualTo(true)
                .jsonPath("$.summary.hasPaidPlans").isEqualTo(false);
    }

    @Test
    void pauseAndResumeOnlyChangeNewSales() throws Exception {
        for (boolean pause : new boolean[]{true, true, false}) {
            http.withCsrf(DashboardTestUsers.admin()).post().uri(API + "/sales")
                    .contentType(MediaType.APPLICATION_JSON).body("{\"paused\":" + pause + "}")
                    .exchange()
                    .expectStatus().isNoContent();
            http.as(DashboardTestUsers.admin()).get().uri(API).exchange()
                    .expectBody().jsonPath("$.summary.salesPaused").isEqualTo(pause)
                    .jsonPath("$.orders.content[0].remaining").isEqualTo(1);
        }
        for (String invalid : new String[]{"{", "{}", "{\"paused\":\"true\"}", "{\"paused\":true,\"price\":0}"}) {
            http.withCsrf(DashboardTestUsers.admin()).post().uri(API + "/sales")
                    .contentType(MediaType.APPLICATION_JSON).body(invalid).exchange().expectStatus().isBadRequest();
        }
    }

    @Test
    void compensationCannotReplayAfterSpendingAndIsCappedForEachPurchasedTerm() throws Exception {
        for (String id : new String[]{EXPIRED, REFUND, "d".repeat(32), "e".repeat(32)}) {
            compensate(id, id.equals(EXPIRED) ? 3 : id.equals(REFUND) ? 4 : 6, 0, 409);
        }
        for (String invalid : new String[]{"{}", "{\"remaining\":false,\"version\":0}",
                "{\"remaining\":1,\"version\":null}"}) {
            http.withCsrf(DashboardTestUsers.admin()).post().uri(API + "/" + ACTIVE + "/compensate")
                    .contentType(MediaType.APPLICATION_JSON).body(invalid).exchange().expectStatus().isBadRequest();
        }
        compensate("invoice-alpha", 1, 0, 400);
        compensate(ACTIVE, -1, 0, 400);
        compensate(ACTIVE, 1, -1, 400);
        compensate(ACTIVE, 2, 0, 409);
        compensate(ACTIVE, 1, 0, 409);
        db.update("INSERT INTO recap_job_allocations(job_id,order_id,points) VALUES('job-a','invoice-alpha',5)");
        compensate(ACTIVE, 1, 0, 409);
        db.update("UPDATE recap_job_allocations SET revoked=1 WHERE job_id='job-a'");
        db.update("UPDATE recap_orders SET remaining=quota WHERE admin_ref=?", ACTIVE);
        compensate(ACTIVE, 6, 0, 409);
        db.update("UPDATE recap_orders SET remaining=1 WHERE admin_ref=?", ACTIVE);
        for (int version = 0; version < 5; version++) {
            compensate(ACTIVE, 1, version, 204);
            compensate(ACTIVE, 1, version, 409);
            assertThat(db.queryForObject("SELECT remaining FROM recap_orders WHERE admin_ref=?", Integer.class, ACTIVE))
                    .isEqualTo(2);
            db.update("UPDATE recap_orders SET remaining=remaining-1 WHERE admin_ref=?", ACTIVE);
            compensate(ACTIVE, 1, version, 409);
        }
        compensate(ACTIVE, 1, 5, 409);
        http.as(DashboardTestUsers.admin()).get().uri(API).exchange()
                .expectBody().jsonPath("$.orders.content[0].version").isEqualTo(5)
                .jsonPath("$.orders.content[0].compensations").isEqualTo(5)
                .jsonPath("$.summary.paidToday").isEqualTo(5);
    }

    @Test
    void addingBalanceDoesNotRepricePaidPeriod() {
        long expires = db.queryForObject("SELECT expires FROM recap_orders WHERE admin_ref=?", Long.class, ACTIVE);
        var change = new StarsAdminController.BalanceChange(42, "paid", "legacy", expires, null, ACTIVE, "add", 100, 1, "extra");
        assertThat(controller.balance(DashboardTestUsers.admin(), change).getStatusCode().value()).isEqualTo(204);
        assertThat(db.queryForObject("SELECT quota FROM recap_orders WHERE admin_ref=?", Integer.class, ACTIVE)).isEqualTo(6);
    }

    private void compensate(String id, int remaining, int version, int expected) throws Exception {
        http.withCsrf(DashboardTestUsers.admin()).post().uri(API + "/" + id + "/compensate")
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"remaining\":" + remaining + ",\"version\":" + version + "}").exchange()
                .expectStatus().isEqualTo(expected);
    }

    @Test
    void overrideReservesWriterBeforeReadingPlan(@TempDir Path temp) {
        String url = "jdbc:sqlite:" + temp.resolve("override.db") + "?busy_timeout=0";
        var source = new DriverManagerDataSource(url);
        var other = new JdbcTemplate(new DriverManagerDataSource(url));
        other.execute("PRAGMA journal_mode=WAL");
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/recap-quota.sql")).execute(source);
        var local = new JdbcTemplate(source) {
            @Override
            public <T> T queryForObject(String sql, Class<T> type, Object... args) {
                T value = super.queryForObject(sql, type, args);
                try {
                    other.update("UPDATE recap_plans SET quota=42 WHERE id='free'");
                } catch (org.springframework.dao.DataAccessException busy) {
                    assertThat(busy.getMostSpecificCause()).hasMessageContaining("SQLITE_BUSY");
                }
                return value;
            }
        };
        var vault = new AiVault(local, Base64.getEncoder().encodeToString(new byte[32]), "");
        var admin = new StarsAdminController(local, vault, subscriptions, "configured", 999L);
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(source));
        var request = new StarsAdminController.OverrideChange(42, "free", 20, false, "test");
        tx.executeWithoutResult(status -> assertThat(admin.override(DashboardTestUsers.admin(), request)
                .getStatusCode().value()).isEqualTo(204));
        assertThat(other.queryForObject("SELECT quota FROM recap_plans WHERE id='free'", Integer.class)).isEqualTo(10);
        assertThat(other.queryForObject("SELECT quota FROM recap_overrides WHERE owner=42", Integer.class)).isEqualTo(20);
    }

    @Test
    void upgradesPriorPurchaseWithoutLosingAccessOrExposingItsPayload(@TempDir Path temp) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("prior.db"));
        var prior = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/recap-passes.sql")).execute(source);
        prior.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires)
                VALUES ('invoice-existing',42,50,5,1024,1,2,'payment',unixepoch()+3600)
                """);
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/recap-admin.sql")).execute(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/recap-quota.sql"),
                new ClassPathResource("db/changelog/recap-recurring.sql"),
                new ClassPathResource("db/changelog/export-premium.sql")).execute(source);
        var vault = new AiVault(prior, Base64.getEncoder().encodeToString(new byte[32]), "");
        var admin = new StarsAdminController(prior, vault, subscriptions, "configured", 999L);
        var page = admin.overview(DashboardTestUsers.admin(), ALL, 0, 20);
        assertThat(page.summary().enabled()).isTrue();
        assertThat(page.summary().salesPaused()).isFalse();
        var entry = page.orders().content().getFirst();
        assertThat(entry.id()).matches("[0-9a-f]{32}");
        assertThat(entry.remaining()).isEqualTo(2);
        assertThat(admin.compensate(DashboardTestUsers.admin(), entry.id(), Map.of("remaining", 2))
                .getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void expiredFreePeriodUsesNextPersonalQuotaWithoutStartingClock() throws Exception {
        db.update("INSERT INTO recap_free VALUES(72,unixepoch()-1,10,1)");
        db.update("INSERT INTO recap_overrides VALUES(72,'free',15)");
        http.as(DashboardTestUsers.admin()).get().uri(API+"/rights?owner={p0}", "72").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.content[0].remaining").isEqualTo(15)
                .jsonPath("$.content[0].expires").isEqualTo(0);
        postJson(API+"/balance", """
                {"owner":72,"source":"free","operation":"add","amount":2,"expectedRemaining":15,
                 "expires":0,"reason":"compensation"}
                """).expectStatus().isNoContent();
        assertThat(db.queryForObject("SELECT remaining FROM recap_free WHERE owner=72 AND expires=0", Integer.class))
                .isEqualTo(17);
    }

    @Test
    void coversUnfilteredRightsUsageAndDisabledVaultConfiguration() throws Exception {
        http.as(DashboardTestUsers.admin()).get().uri(API + "/rights").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.totalElements").isEqualTo(1);
        http.as(DashboardTestUsers.admin()).get().uri(API + "/usage").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.totalElements").isEqualTo(7);

        String key = Base64.getEncoder().encodeToString(new byte[32]);
        AiVault disabledVault = new AiVault(db, "", "");
        var noKey = new StarsAdminController(db, controllerVault(key), subscriptions, "", 999L);
        var configured = new StarsAdminController(db, controllerVault(key), subscriptions, "configured", 999L);
        var noSupport = new StarsAdminController(db, controllerVault(key), subscriptions, "configured", 0);
        var vaultOff = new StarsAdminController(db, disabledVault, subscriptions, "configured", 999L);
        assertThat(noKey.overview(DashboardTestUsers.admin(), ALL, 0, 20).summary().enabled()).isFalse();
        assertThat(configured.overview(DashboardTestUsers.admin(), ALL, 0, 20).summary().enabled()).isTrue();
        assertThat(noSupport.overview(DashboardTestUsers.admin(), ALL, 0, 20).summary().enabled()).isFalse();
        assertThat(vaultOff.overview(DashboardTestUsers.admin(), ALL, 0, 20).summary().enabled()).isFalse();
    }

    private AiVault controllerVault(String key) {
        return new AiVault(db, key, "");
    }

    @Test
    void overrideUpdatesExistingQuotaAndPlanCanBeDisabled() throws Exception {
        postJson(API + "/override", "{\"owner\":42,\"planId\":\"plus\",\"quota\":777,\"reset\":false,\"reason\":\"initial override\"}")
                .expectStatus().isNoContent();
        postJson(API + "/override", "{\"owner\":42,\"planId\":\"plus\",\"quota\":888,\"reset\":false,\"reason\":\"revised override\"}")
                .expectStatus().isNoContent();
        assertThat(db.queryForObject("SELECT quota FROM recap_overrides WHERE owner=42 AND plan_id='plus'", Integer.class))
                .isEqualTo(888);
        assertThat(db.queryForObject("SELECT delta FROM recap_usage WHERE kind='override_set' AND reason='revised override'", Integer.class))
                .isEqualTo(111);

        postJson(API + "/plans/start", "{\"price\":100,\"quota\":100,\"enabled\":false,\"revision\":1,\"reason\":\"pause plan\"}")
                .expectStatus().isNoContent();
        assertThat(db.queryForObject("SELECT enabled FROM recap_plans WHERE id='start'", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT reason FROM recap_usage WHERE kind='plan_update' AND plan_id='start'", String.class))
                .contains("enabled true->false");
    }

    @Test
    void malformedRefundCannotQueueAnApproval() throws Exception {
        for (String body : new String[]{
                "{\"owner\":42,\"charge\":\"charge-x\",\"price\":0}",
                "{\"owner\":42,\"charge\":null,\"price\":1}",
                "{\"owner\":42,\"charge\":\"  \",\"price\":1}"}) {
            postJson(API + "/refund", body).expectStatus().isBadRequest();
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_refund_approvals", Integer.class)).isZero();
    }

    @Test
    void rejectsBlankOrOversizedPlanIdsAndOutOfRangeEntitlements() throws Exception {
        for (String id : new String[]{"", "x".repeat(41)}) {
            postJson(API + "/balance", """
                    {"owner":42,"source":"paid","planId":"%s","expires":0,"operation":"add",
                     "amount":1,"expectedRemaining":0,"reason":"test"}
                    """.formatted(id)).expectStatus().isBadRequest();
            postJson(API + "/override", """
                    {"owner":42,"planId":"%s","quota":10,"reset":false,"reason":"test"}
                    """.formatted(id)).expectStatus().isBadRequest();
        }
        postJson(API + "/override", """
                {"owner":42,"planId":"plus","quota":10001,"reset":false,"reason":"test"}
                """).expectStatus().isBadRequest();
        for (int[] pair : new int[][]{{0, 7}, {10001, 7}, {10, 0}, {10, 3651}}) {
            postJson(API + "/gift", """
                    {"owner":42,"planId":"plus","quota":%d,"days":%d,"reason":"test"}
                    """.formatted(pair[0], pair[1])).expectStatus().isBadRequest();
        }
    }

    @Test
    void missingSalesSwitchAndSkippedWritesReportConflict() throws Exception {
        db.update("DELETE FROM recap_sales");
        postJson(API + "/sales", "{\"paused\":true}").expectStatus().isEqualTo(409);

        // Simulate a write that lost the race after the controller read the original row.
        db.execute("CREATE TEMP TRIGGER skip_plan BEFORE UPDATE ON recap_plans BEGIN SELECT RAISE(IGNORE); END");
        db.execute("CREATE TEMP TRIGGER skip_gift BEFORE INSERT ON recap_grants BEGIN SELECT RAISE(IGNORE); END");
        db.execute("CREATE TEMP TRIGGER skip_free BEFORE INSERT ON recap_free BEGIN SELECT RAISE(IGNORE); END");
        postJson(API + "/plans/start", """
                {"price":105,"quota":100,"enabled":true,"revision":1,"reason":"price review"}
                """).expectStatus().isEqualTo(409);
        postJson(API + "/gift", """
                {"owner":42,"planId":"plus","quota":20,"days":7,"reason":"welcome"}
                """).expectStatus().isEqualTo(409);
        postJson(API + "/balance", """
                {"owner":712,"source":"free","operation":"add","amount":2,"expectedRemaining":0,"reason":"support"}
                """).expectStatus().isEqualTo(409);
    }

    @Test
    void canRestoreDisabledPlanAndCreditDepletedFreeBalance() throws Exception {
        db.update("UPDATE recap_plans SET enabled=0 WHERE id='start'");
        postJson(API + "/plans/start", """
                {"price":105,"quota":100,"enabled":true,"revision":1,"reason":"restore"}
                """).expectStatus().isNoContent();
        db.update("INSERT INTO recap_free(owner,expires,quota,remaining) VALUES(712,0,10,0)");
        postJson(API + "/balance", """
                {"owner":712,"source":"free","operation":"add","amount":2,"expectedRemaining":0,"reason":"support"}
                """).expectStatus().isNoContent();
        assertThat(db.queryForObject("SELECT remaining FROM recap_free WHERE owner=712", Integer.class)).isEqualTo(2);
    }

    @Test
    void temporaryPremiumCannotBeSubmittedAsAStarPayment() throws Exception {
        postJson(API + "/gift", """
                {"owner":92801,"planId":"plus","quota":320,"days":3,"reason":"gift"}
                """).expectStatus().isNoContent();
        http.as(DashboardTestUsers.admin()).get().uri(API + "/rights?owner={p0}", "92801").exchange()
                .expectBody().jsonPath("$.content[0].temporaryPremium").isEqualTo(true)
                .jsonPath("$.content[0].lifetimePremium").isEqualTo(false);
        String id = db.queryForObject("SELECT id FROM recap_grants WHERE owner=92801 AND full_history=1", String.class);
        postJson(API + "/refund", """
                {"owner":92801,"price":300,"charge":"%s"}
                """.formatted(id)).expectStatus().isEqualTo(409);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_refund_approvals WHERE owner=92801",Integer.class)).isZero();
        postJson(API + "/gift", """
                {"owner":92801,"planId":"free","quota":10,"days":3,"reason":"gift"}
                """).expectStatus().isBadRequest();
    }

    @Test
    void freeCannotExceedAnyOfferedPaidScheduleAllowance() throws Exception {
        postJson(API + "/plans/free", """
                {"price":0,"quota":10,"enabled":true,"revision":1,"scheduleLimit":10,"reason":"limits"}
                """).expectStatus().isBadRequest();
        db.update("UPDATE recap_plans SET schedule_limit=4 WHERE id='free'");
        postJson(API + "/plans/start", """
                {"price":100,"quota":100,"enabled":true,"revision":1,"scheduleLimit":3,"reason":"limits"}
                """).expectStatus().isBadRequest();
    }

    @Test
    void enabledScheduleLimitsFollowEditedPricesInBothDirections() throws Exception {
        for (String change : new String[]{"100,21", "300,5"}) {
            String[] fields = change.split(",");
            postJson(API + "/plans/start", """
                    {"price":%s,"quota":100,"enabled":true,"revision":1,"scheduleLimit":%s}
                    """.formatted(fields[0], fields[1])).expectStatus().isBadRequest();
        }
        postJson(API + "/plans/start", """
                {"price":300,"quota":100,"enabled":false,"revision":1,"scheduleLimit":5}
                """).expectStatus().isNoContent();
        postJson(API + "/plans/start", """
                {"price":300,"quota":100,"enabled":true,"revision":2,"scheduleLimit":5}
                """).expectStatus().isBadRequest();
        postJson(API + "/plans/start", """
                {"price":300,"quota":100,"enabled":true,"revision":2,"scheduleLimit":20}
                """).expectStatus().isNoContent();
    }
}
