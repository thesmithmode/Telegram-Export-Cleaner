package com.tcleaner.dashboard.web;

import com.tcleaner.dashboard.DashboardTestUsers;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;


import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StarsAdminControllerTest extends StarsAdminFixture {
    @Test
    void rejectsInvalidGiftIdentifiersAndMissingPlanWithoutChangingRights() throws Exception {
        for (String grant : new String[]{"null", "\" \"", "\"" + "g".repeat(101) + "\""}) {
            postJson(API + "/gift/revoke", "{\"owner\":42,\"grantId\":" + grant + ",\"reason\":\"correction\"}")
                    .expectStatus().isBadRequest();
        }
        for (String plan : new String[]{"null", "\" \""}) {
            postJson(API + "/override", "{\"owner\":42,\"planId\":" + plan
                    + ",\"quota\":1,\"reset\":false,\"reason\":\"correction\"}").expectStatus().isBadRequest();
        }
        postJson(API + "/balance", "{\"owner\":42,\"source\":\"paid\",\"planId\":null,\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":1,\"reason\":\"correction\"}")
                .expectStatus().isBadRequest();
        postJson(API + "/override", "{\"owner\":42,\"planId\":\"plus\",\"quota\":null,\"reset\":false,\"reason\":\"correction\"}")
                .expectStatus().isBadRequest();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_usage WHERE reason='correction'", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT remaining FROM recap_orders WHERE admin_ref=?", Integer.class, ACTIVE)).isEqualTo(1);
    }

    @Test
    void godModeRejectsInvalidAndRepeatedChangesWithoutDuplicateAudit() throws Exception {
        postJson(API + "/god-mode", "{\"owner\":4503599627370496,\"enabled\":true}").expectStatus().isBadRequest();
        postJson(API + "/god-mode", "{\"owner\":42,\"enabled\":null}").expectStatus().isBadRequest();
        postJson(API + "/god-mode", "{\"owner\":42,\"enabled\":true}").expectStatus().isNoContent();
        postJson(API + "/god-mode", "{\"owner\":42,\"enabled\":true}").expectStatus().isEqualTo(409);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_usage WHERE owner=42 AND kind='god_grant'", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT god_mode FROM export_premium WHERE owner=42", Integer.class)).isOne();
    }

    @Test
    void cannotResumeSalesWithoutAnEnabledPaidPlan() throws Exception {
        db.update("UPDATE recap_plans SET enabled=0 WHERE price>0");
        db.update("UPDATE recap_sales SET paused=1");
        postJson(API + "/sales", "{\"paused\":false}").expectStatus().isEqualTo(409);
        assertThat(db.queryForObject("SELECT paused FROM recap_sales", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_usage WHERE kind='sales_resumed'", Integer.class)).isZero();
    }

    @Test
    void rejectsInvalidRefundRequestsWithoutQueuingPayment() throws Exception {
        for (String body : new String[]{
                "{\"owner\":42,\"charge\":\"charge-alpha\",\"price\":0}",
                "{\"owner\":42,\"charge\":null,\"price\":50}",
                "{\"owner\":42,\"charge\":\" \",\"price\":50}"}) {
            postJson(API + "/refund", body).expectStatus().isBadRequest();
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_refund_approvals WHERE charge='charge-alpha'", Integer.class)).isZero();
    }

    @Test
    void rejectsOutOfRangeScheduleLimitsAndEnablingRetiredPlan() throws Exception {
        for (String id : new String[]{"plus", "pro"}) {
            int revision = db.queryForObject("SELECT revision FROM recap_plans WHERE id=?", Integer.class, id);
            int[] limits = id.equals("plus") ? new int[]{0, 101} : new int[]{1};
            for (int limit : limits) {
                postJson(API + "/plans/" + id, "{\"price\":10000,\"quota\":1,\"enabled\":true,\"revision\":"
                        + revision + ",\"scheduleLimit\":" + limit + ",\"reason\":\"invalid limit\"}")
                        .expectStatus().isBadRequest();
            }
            assertThat(db.queryForObject("SELECT revision FROM recap_plans WHERE id=?", Integer.class, id)).isEqualTo(revision);
        }
    }

    @Test
    void filterPurchasesBeforePagingWithoutChangingTotalsOrRevealingCharges() throws Exception {
        db.update("INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen) VALUES(51,'a_bob','2020','2020')");
        db.update("UPDATE recap_orders SET created=70,plan_id='plus',contract_charge='original' WHERE owner=51");
        http.as(DashboardTestUsers.admin()).get().uri(API + "?size={p0}", "1").exchange()
                .expectBody().jsonPath("$.orders.content[0].owner").isEqualTo(51);
        http.as(DashboardTestUsers.admin()).get()
                .uri(API + "?username={p0}&status={p1}&from={p2}&until={p3}&plan={p4}", "@_BO", "EXPIRED", "70", "71", "plus")
                .exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.orders.totalElements").isEqualTo(1)
                .jsonPath("$.summary.subscriptions").isEqualTo(3)
                .jsonPath("$.orders.content[0].price").isEqualTo(30)
                .jsonPath("$.orders.content[0].created").isEqualTo(70)
                .jsonPath("$.orders.content[0].renewal").isEqualTo(true)
                .jsonPath("$.orders.content[0].charge").doesNotExist();
        http.as(DashboardTestUsers.admin()).get().uri(API + "?owner={p0}&until={p1}", "51", "70").exchange()
                .expectBody().jsonPath("$.orders.totalElements").isEqualTo(0);
        http.as(DashboardTestUsers.admin()).get().uri(API + "?status={p0}&owner={p1}", "REFUNDED", "61")
                .exchange()
                .expectBody().jsonPath("$.orders.content[0].owner").isEqualTo(61);
    }

    @Test
    void filterUsageAcrossPagesWithLiteralUsernameAndExclusiveEnd() throws Exception {
        db.update("INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen) VALUES(51,'a_bob','2020','2020'),(61,'axbOB','2020','2020')");
        db.update("UPDATE recap_usage SET created=80 WHERE owner=51");
        http.as(DashboardTestUsers.admin()).get()
                .uri(API+"/usage?username={p0}&kind={p1}&from={p2}&until={p3}&size={p4}&page={p5}", "A_b", "summary", "80", "81", "1", "1")
                .exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.totalElements").isEqualTo(2)
                .jsonPath("$.totalPages").isEqualTo(2).jsonPath("$.content[0].owner").isEqualTo(51);
        http.as(DashboardTestUsers.admin()).get().uri(API+"/usage?kind={p0}&plan={p1}", "question", "plus")
                .exchange()
                .expectBody().jsonPath("$.totalElements").isEqualTo(1).jsonPath("$.content[0].owner").isEqualTo(42);
        http.as(DashboardTestUsers.admin()).get().uri(API+"/usage?until={p0}", "80").exchange()
                .expectBody().jsonPath("$.totalElements").isEqualTo(0);
    }

    @Test
    void emptyFiltersPreserveTotalsAndNeverExpandTheReviewQueue() throws Exception {
        http.as(DashboardTestUsers.admin()).get()
                .uri(API + "?username={p0}&status={p1}&plan={p2}", " ", " ", " ").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.orders.totalElements").isEqualTo(3);
        http.as(DashboardTestUsers.admin()).get()
                .uri(API+"/payment-review?username={p0}&kind={p1}", " ", " ").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.totalElements").isEqualTo(0);
        http.as(DashboardTestUsers.admin()).get().uri(API+"/payment-review?plan={p0}", "plus").exchange()
                .expectStatus().isBadRequest();
    }

    @Test
    void paymentQueueStaysScopedUnlessAnOwnerIsSearched() throws Exception {
        db.update("INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen) VALUES(42,'alice','2020','2020')");
        http.as(DashboardTestUsers.admin()).get().uri(API+"/payment-review?kind={p0}", "legacy").exchange()
                .expectBody().jsonPath("$.totalElements").isEqualTo(0);
        http.as(DashboardTestUsers.admin()).get()
                .uri(API+"/payment-review?username={p0}&kind={p1}&from={p2}&until={p3}", "@ALI", "legacy", "1", "2")
                .exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.totalElements").isEqualTo(1)
                .jsonPath("$.content[0].charge").isEqualTo("charge-alpha");
        http.as(DashboardTestUsers.admin()).get().uri(API+"/payment-review?username={p0}", "@").exchange()
                .expectStatus().isBadRequest();
        http.as(DashboardTestUsers.admin()).get().uri(API + "?owner={p0}", "0").exchange()
                .expectStatus().isBadRequest();
    }

    @Test
    void starRowsExposeUsernameAndKeepOwnerId() throws Exception {
        db.update("INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen) VALUES(42,'alice','2020','2020')");
        db.update("INSERT INTO recap_payment_review(charge,owner,payload,price,created) VALUES('review-user',42,'p',1,3)");
        http.as(DashboardTestUsers.admin()).get().uri(API).exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.orders.content[?(@.owner == 42)].username").isEqualTo("alice");
        http.as(DashboardTestUsers.admin()).get().uri(API + "/usage?owner={p0}", "42").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.content[0].owner").isEqualTo(42)
                .jsonPath("$.content[0].username").isEqualTo("alice");
        http.as(DashboardTestUsers.admin()).get().uri(API + "/payment-review?owner={p0}", "42").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.content[0].owner").isEqualTo("42")
                .jsonPath("$.content[0].username").isEqualTo("alice");
    }

    @Test
    void historyOnlyGiftExpiresAfterExactNumberOfDays() throws Exception {
        var access = new com.tcleaner.bot.ExportAccess(db);
        long before = db.queryForObject("SELECT unixepoch()", Long.class);
        postJson(API + "/gift", """
                {"owner":884,"planId":"plus","quota":0,"days":9,"reason":"test","fullHistory":true}
                """).expectStatus().isNoContent();
        assertThat(access.historyLocked(884)).isFalse();
        assertThat(db.queryForObject("SELECT expires FROM recap_grants WHERE owner=884 AND remaining=0", Long.class))
                .isBetween(before + 9 * 86400, db.queryForObject("SELECT unixepoch()", Long.class) + 9 * 86400);
        db.update("UPDATE recap_grants SET expires=unixepoch() WHERE owner=884");
        assertThat(access.historyLocked(884)).isTrue();
        postJson(API + "/gift", """
                {"owner":884,"planId":"plus","quota":0,"days":9,"reason":"test","fullHistory":false}
                """).expectStatus().isBadRequest();
    }

    @Test
    void giftCanExcludeHistoryWhileOldRequestsKeepIt() throws Exception {
        postJson(API + "/gift", "{\"owner\":88,\"planId\":\"plus\",\"quota\":5,\"days\":7,\"reason\":\"gift\",\"fullHistory\":false}")
                .expectStatus().isNoContent();
        assertThat(new com.tcleaner.bot.ExportAccess(db).historyLocked(88)).isTrue();
        postJson(API + "/gift", "{\"owner\":89,\"planId\":\"plus\",\"quota\":5,\"days\":7,\"reason\":\"gift\"}")
                .expectStatus().isNoContent();
        assertThat(new com.tcleaner.bot.ExportAccess(db).historyLocked(89)).isFalse();
    }

    @Test
    void retryAfterAnUnknownGiftResponseCannotGrantTheSameIntentTwice() throws Exception {
        var request = new StarsAdminController.Gift(88, "plus", 5, 7, "gift", false);
        String key = "sample-gift-intent";
        // The durable guarantee cannot depend on the filter's 24h Redis reservation.
        assertThat(controller.gift(DashboardTestUsers.admin(), request, key).getStatusCode().value()).isEqualTo(204);
        String payload = "{\"owner\":88,\"planId\":\"plus\",\"quota\":5,\"days\":7,\"reason\":\"gift\"}";
        http.withCsrf(DashboardTestUsers.admin()).post().uri(API + "/gift").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).body(payload).exchange()
                .expectStatus().isEqualTo(409);
        assertThat(controller.gift(DashboardTestUsers.admin(), request, key + "-new").getStatusCode().value()).isEqualTo(204);
        assertThat(db.queryForObject("SELECT SUM(remaining) FROM recap_grants WHERE owner=88", Integer.class))
                .isEqualTo(10);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_usage WHERE owner=88 AND kind='gift'", Integer.class))
                .isEqualTo(2);
    }

    @Test
    void revocationImmediatelyPausesExcessSchedulesWithoutChangingThePaidOrder() throws Exception {
        db.update("INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen) VALUES(42,'alice','2020','2020')");
        db.update("""
                INSERT INTO chats(canonical_chat_id,chat_id_raw,chat_title,first_seen,last_seen,title_seen_at)
                VALUES('42','42','Current','2026-01-01','2026-01-03','2026-01-03')
                """);
        long chat = db.queryForObject("SELECT id FROM chats WHERE canonical_chat_id='42'", Long.class);
        db.update("UPDATE recap_orders SET schedule_limit=3 WHERE id='invoice-alpha'");
        for (int i = 0; i < 3; i++) subscriptions.create(42, chat, 24, "09:00", null);
        db.update("UPDATE recap_orders SET schedule_limit=2 WHERE id='invoice-alpha'");
        String query = "SELECT * FROM recap_orders WHERE id='invoice-alpha'";
        var order = db.queryForMap(query);
        String grant = "{\"owner\":42,\"enabled\":true}";
        postJson(API + "/god-mode", grant).expectStatus().isNoContent();
        assertThat(subscriptions.activeCount(42)).isEqualTo(3);
        postJson(API + "/god-mode", "{\"owner\":42,\"enabled\":false}").expectStatus().isNoContent();
        assertThat(subscriptions.activeCount(42)).isEqualTo(2);
        postJson(API + "/god-mode", grant).expectStatus().isNoContent();
        assertThat(subscriptions.activeCount(42)).isEqualTo(2);
        assertThat(db.queryForMap(query)).isEqualTo(order);
    }

    @Test
    void godModeIsOwnerControlledAndIndependentOfHistoryGrant() throws Exception {
        String grant = "{\"owner\":88,\"enabled\":true}";
        String revoke = "{\"owner\":88,\"enabled\":false}";
        http.withCsrf(DashboardTestUsers.admin()).post().uri(API + "/god-mode")
                .contentType(MediaType.APPLICATION_JSON).body(grant).exchange().expectStatus().isNoContent();
        assertThat(db.queryForObject("SELECT count(*) FROM god_mode WHERE owner=88", Integer.class)).isOne();
        http.withCsrf(DashboardTestUsers.admin()).post().uri(API + "/god-mode")
                .contentType(MediaType.APPLICATION_JSON).body(revoke).exchange().expectStatus().isNoContent();
        assertThat(db.queryForObject("SELECT count(*) FROM god_mode WHERE owner=88", Integer.class)).isZero();
        assertThat(new com.tcleaner.bot.ExportAccess(db).historyLocked(88)).isTrue();
    }

    @Test
    void compensationIsDistinctFromGiftAndCannotBeAdjustedAsGift() throws Exception {
        db.update("INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen) VALUES(90001,'alice','2020','2020')");
        db.update("INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id,revoked,full_history) VALUES('comp.test',90001,unixepoch()+500,5,5,'compensation',0,0)");
        db.update("INSERT INTO recap_compensation_incidents(id,starts,ends,actor) VALUES('outage',1,2,'admin')");
        db.update("INSERT INTO recap_compensation_awards(incident_id,owner,grant_id,amount,created) VALUES('outage',90001,'comp.test',5,1)");
        http.as(DashboardTestUsers.admin()).get().uri(API + "/rights?owner={p0}", "90001").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.content[0].source").isEqualTo("compensation")
                .jsonPath("$.content[0].username").isEqualTo("alice");
        postJson(API + "/balance", "{\"owner\":90001,\"source\":\"gift\",\"planId\":\"compensation\",\"expires\":0,\"grantId\":\"comp.test\",\"operation\":\"subtract\",\"amount\":1,\"expectedRemaining\":5,\"reason\":\"test\"}")
                .expectStatus().isEqualTo(409);
        assertThat(db.queryForObject("SELECT remaining FROM recap_grants WHERE id='comp.test'", Integer.class)).isEqualTo(5);
        postJson(API + "/gift/revoke", "{\"owner\":90001,\"grantId\":\"comp.test\",\"reason\":\"test\"}")
                .expectStatus().isEqualTo(409);
    }

    @Test
    void revokesOnlyTheRequestedGift() throws Exception {
        db.update("INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id) "
                + "VALUES('gift.revoke',42,unixepoch()+500,5,5,'plus')");
        postJson(API + "/gift/revoke", "{\"owner\":42,\"grantId\":\"gift.revoke\",\"reason\":\"test\"}")
                .expectStatus().isNoContent();
        assertThat(db.queryForObject("SELECT revoked FROM recap_grants WHERE id='gift.revoke'", Integer.class)).isEqualTo(1);
        postJson(API + "/gift/revoke", "{\"owner\":42,\"grantId\":\"gift.revoke\",\"reason\":\"test\"}")
                .expectStatus().isEqualTo(409);
    }

    @Test
    void lifetimePremiumIsAuditedAndIndependentOfPaymentsAndPoints() throws Exception {
        var access = new com.tcleaner.bot.ExportAccess(db);
        db.update("UPDATE recap_orders SET remaining=0 WHERE owner=42");
        assertThat(access.historyLocked(42)).isFalse();
        for (long id : new long[]{51, 61, 71, 88}) assertThat(access.historyLocked(id)).isTrue();
        for (long id : new long[]{42, 88}) {
            String grant = "{\"owner\":" + id + ",\"enabled\":true}";
            http.withCsrf(DashboardTestUsers.admin()).post().uri(API + "/premium")
                    .contentType(MediaType.APPLICATION_JSON).body(grant).exchange().expectStatus().isNoContent();
            assertThat(access.historyLocked(id)).isFalse();
            http.as(DashboardTestUsers.admin()).get()
                    .uri(API + "/rights?owner={p0}&size={p1}", Long.toString(id), "1").exchange()
                    .expectStatus().isOk()
                    .expectBody().jsonPath("$.content[0].source").isEqualTo(id == 42 ? "paid" : "premium")
                    .jsonPath("$.content[0].lifetimePremium").isEqualTo(true);
            http.withCsrf(DashboardTestUsers.admin()).post().uri(API + "/premium")
                    .contentType(MediaType.APPLICATION_JSON).body(grant).exchange().expectStatus().isEqualTo(409);
            http.as(DashboardTestUsers.admin()).get().uri(API + "/rights?owner={p0}", Long.toString(id))
                    .exchange()
                    .expectStatus().isOk().expectBody().jsonPath("$.content[*].source").value(items -> assertThat((java.util.List<?>) items).anyMatch("premium"::equals));
            http.withCsrf(DashboardTestUsers.admin()).post().uri(API + "/premium")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"owner\":" + id + ",\"enabled\":false}").exchange()
                    .expectStatus().isNoContent();
            assertThat(access.historyLocked(id)).isEqualTo(id != 42);
            assertThat(db.queryForList("SELECT kind FROM recap_usage WHERE owner=? AND plan_id='premium' AND delta=0 ORDER BY id",
                    String.class, id)).containsExactly("premium_grant", "premium_revoke");
        }
        assertThat(db.queryForObject("SELECT remaining FROM recap_orders WHERE owner=42", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM recap_orders WHERE owner=88", Integer.class)).isZero();
        db.update("UPDATE recap_orders SET expires=unixepoch()+2700000 WHERE owner=42");
        assertThat(access.historyLocked(42)).isTrue();
        for (String invalid : new String[]{"{\"owner\":0,\"enabled\":true}", "{\"owner\":42}",
                "{\"owner\":4503599627370496,\"enabled\":true}"}) {
            http.withCsrf(DashboardTestUsers.admin()).post().uri(API + "/premium")
                    .contentType(MediaType.APPLICATION_JSON).body(invalid).exchange().expectStatus().isBadRequest();
        }
    }

    @Test
    void rejectsInvalidOwnerFiltersAndPageBounds() throws Exception {
        for (String endpoint : new String[]{API, API + "/rights", API + "/usage"}) {
            for (String[] invalid : new String[][]{{"page", "-1"}, {"size", "0"}, {"size", "101"}}) {
                http.as(DashboardTestUsers.admin()).get().uri(endpoint + "?{key0}={p0}", invalid[0], invalid[1])
                        .exchange()
                        .expectStatus().isBadRequest();
            }
        }
        for (String request : new String[]{API + "/rights?owner=0", API + "/rights?owner=-1",
                API + "/usage?owner=0", API + "/overrides?owner=-1"}) {
            http.as(DashboardTestUsers.admin()).get().uri(request).exchange().expectStatus().isBadRequest();
        }
    }

    @Test
    void rejectsInvalidBalanceOperationsAndAmounts() throws Exception {
        String[] invalid = {
                "{\"owner\":0,\"source\":\"free\",\"planId\":\"free\",\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":0,\"reason\":\"x\"}",
                "{\"owner\":42,\"source\":\"free\",\"planId\":\"free\",\"operation\":\"add\",\"amount\":-1,\"expectedRemaining\":0,\"reason\":\"x\"}",
                "{\"owner\":42,\"source\":\"free\",\"planId\":\"free\",\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":-1,\"reason\":\"x\"}",
                "{\"owner\":42,\"source\":\"free\",\"planId\":\"free\",\"operation\":\"multiply\",\"amount\":1,\"expectedRemaining\":0,\"reason\":\"x\"}",
                "{\"owner\":42,\"source\":\"other\",\"planId\":\"free\",\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":0,\"reason\":\"x\"}",
                "{\"owner\":42,\"source\":\"free\",\"planId\":\"free\",\"operation\":\"set\",\"amount\":10001,\"expectedRemaining\":0,\"reason\":\"x\"}",
                "{\"owner\":42,\"source\":\"free\",\"planId\":\"free\",\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":10000,\"reason\":\"x\"}",
                "{\"owner\":42,\"source\":\"free\",\"planId\":\"free\",\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":0,\"reason\":\"  \"}",
                "{\"owner\":42,\"source\":\"free\",\"planId\":\"free\",\"operation\":null,\"amount\":1,\"expectedRemaining\":0,\"reason\":\"x\"}",
                "{\"owner\":42,\"source\":null,\"planId\":\"free\",\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":0,\"reason\":\"x\"}",
                "{\"owner\":42,\"source\":\"paid\",\"planId\":\"free\",\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":0,\"reason\":null}"
        };
        for (String body : invalid) postJson(API + "/balance", body).expectStatus().isBadRequest();
    }

    @Test
    void rejectsStaleExpiredAndRevokedGiftBalances() throws Exception {
        db.update("""
                INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id,revoked) VALUES
                ('expired-gift',42,unixepoch()-1,10,5,'plus',0),
                ('revoked-gift',42,unixepoch()+3600,10,5,'plus',1)
                """);
        for (String id : new String[]{"expired-gift", "revoked-gift", "missing-gift"}) {
            postJson(API + "/balance", "{\"owner\":42,\"source\":\"gift\",\"planId\":\"plus\",\"grantId\":\""
                    + id + "\",\"operation\":\"subtract\",\"amount\":1,\"expectedRemaining\":5,\"reason\":\"stale grant\"}")
                    .expectStatus().isEqualTo(409);
        }
    }

    @Test
    void rejectsInvalidOverridesGiftsAndTariffs() throws Exception {
        for (String body : new String[]{
                "{\"owner\":0,\"planId\":\"plus\",\"quota\":10,\"reset\":false,\"reason\":\"x\"}",
                "{\"owner\":42,\"planId\":\"unknown\",\"quota\":10,\"reset\":false,\"reason\":\"x\"}",
                "{\"owner\":42,\"planId\":\"plus\",\"quota\":-1,\"reset\":false,\"reason\":\"x\"}",
                "{\"owner\":42,\"planId\":\"plus\",\"quota\":10001,\"reset\":false,\"reason\":\"x\"}",
                "{\"owner\":42,\"planId\":\"plus\",\"quota\":10,\"reset\":false,\"reason\":\" \"}"}) {
            postJson(API + "/override", body).expectStatus().isBadRequest();
        }
        for (String body : new String[]{
                "{\"owner\":0,\"planId\":\"plus\",\"quota\":10,\"days\":7,\"reason\":\"x\"}",
                "{\"owner\":42,\"planId\":\"unknown\",\"quota\":10,\"days\":7,\"reason\":\"x\"}",
                "{\"owner\":42,\"planId\":\"plus\",\"quota\":0,\"days\":7,\"reason\":\"x\"}",
                "{\"owner\":42,\"planId\":\"plus\",\"quota\":10,\"days\":3651,\"reason\":\"x\"}",
                "{\"owner\":42,\"planId\":\"plus\",\"quota\":10,\"days\":7,\"reason\":\" \"}"}) {
            postJson(API + "/gift", body).expectStatus().isBadRequest();
        }
        for (String[] invalid : new String[][]{
                {"plus", "0", "320", "1"}, {"plus", "-1", "320", "1"},
                {"plus", "1", "320", "1"}, {"plus", "300", "0", "1"},
                {"free", "1", "10", "1"}, {"unknown", "100", "100", "1"}}) {
            String id = invalid[0];
            postJson(API + "/plans/" + id, "{\"price\":" + invalid[1] + ",\"quota\":" + invalid[2]
                    + ",\"enabled\":true,\"revision\":" + invalid[3] + ",\"reason\":\"invalid plan\"}")
                    .expectStatus().isBadRequest();
        }
    }

    @Test
    void clampsPrepaidReserveAndReturnsFilteredUsageAndPlans() throws Exception {
        db.update("UPDATE recap_orders SET remaining=-3 WHERE admin_ref=?", ACTIVE);
        db.update("UPDATE recap_jobs SET cost=-7 WHERE owner=42");
        http.as(DashboardTestUsers.admin()).get().uri(API).exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.summary.prepaidCredits").isEqualTo(0)
                .jsonPath("$.summary.prepaidReserveUsd").isEqualTo("0.00");
        http.as(DashboardTestUsers.admin()).get().uri(API + "/usage?owner={p0}", "42").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.totalElements").isEqualTo(2)
                .jsonPath("$.content[0].owner").isEqualTo(42)
                .jsonPath("$.content[0].kind").isNotEmpty();
        http.as(DashboardTestUsers.admin()).get().uri(API + "/plans").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$[?(@.id == 'free')].price").isEqualTo(0)
                .jsonPath("$[?(@.id == 'free')].reserveUsd").isEqualTo("1.15")
                .jsonPath("$[?(@.id == 'plus')].quota").isEqualTo(280);
    }

    @Test
    void validatesLongReasonsPlanIdsAndTariffBoundaries() throws Exception {
        String longReason = "r".repeat(501);
        postJson(API + "/balance", "{\"owner\":42,\"source\":\"free\",\"planId\":\"free\",\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":0,\"reason\":\""
                + longReason + "\"}").expectStatus().isBadRequest();
        postJson(API + "/balance", "{\"owner\":42,\"source\":\"paid\",\"planId\":\"\",\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":0,\"reason\":\"x\"}")
                .expectStatus().isBadRequest();
        postJson(API + "/balance", "{\"owner\":42,\"source\":\"paid\",\"planId\":\"" + "p".repeat(41)
                + "\",\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":0,\"reason\":\"x\"}")
                .expectStatus().isBadRequest();

        for (String body : new String[]{
                "{\"price\":0,\"quota\":320,\"enabled\":true,\"revision\":1,\"reason\":\"x\"}",
                "{\"price\":10001,\"quota\":320,\"enabled\":true,\"revision\":1,\"reason\":\"x\"}",
                "{\"price\":300,\"quota\":10001,\"enabled\":true,\"revision\":1,\"reason\":\"x\"}",
                "{\"price\":300,\"quota\":320,\"enabled\":true,\"revision\":0,\"reason\":\"x\"}",
                "{\"price\":80,\"quota\":100,\"enabled\":true,\"revision\":1,\"reason\":\"x\"}"}) {
            postJson(API + "/plans/plus", body).expectStatus().isBadRequest();
        }
        postJson(API + "/plans/free", "{\"price\":0,\"quota\":10,\"enabled\":true,\"revision\":1,\"reason\":\"valid free update\"}")
                .expectStatus().isNoContent();
        postJson(API + "/plans/" + "x".repeat(41), "{\"price\":1,\"quota\":1,\"enabled\":true,\"revision\":1,\"reason\":\"unknown\"}")
                .expectStatus().isBadRequest();
    }

    @Test
    void listsUnresolvedPaymentsWithNextRefundAttempt() throws Exception {
        db.update("""
                INSERT INTO recap_payment_review(charge,owner,payload,price,created,retry_after,attempts) VALUES
                ('late-upgrade',42,'late',100,3,2000000000,8),
                ('manual-review',51,'manual',300,2,NULL,0),
                ('refund-checkout',42,'resolved',5,1,NULL,0)
                """);
        http.as(DashboardTestUsers.admin()).get().uri(API).exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.summary.paymentsToReview").isEqualTo(2)
                .jsonPath("$.summary.grossStars").isEqualTo(530)
                .jsonPath("$.summary.netStars").isEqualTo(495);
        http.as(DashboardTestUsers.admin()).get().uri(API + "/payment-review?size={p0}", "1").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.totalPages").isEqualTo(2)
                .jsonPath("$.content[0].charge").isEqualTo("late-upgrade")
                .jsonPath("$.content[0].owner").isEqualTo("42")
                .jsonPath("$.content[0].price").isEqualTo(100)
                .jsonPath("$.content[0].retryAfter").doesNotExist();
        http.as(DashboardTestUsers.admin()).get().uri(API + "/payment-review?page={p0}&size={p1}", "1", "1")
                .exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.content[0].charge").isEqualTo("manual-review")
                .jsonPath("$.content[0].retryAfter").doesNotExist();
    }

    @Test
    void refundApprovalMatchesExactlyOneUnrefundedReceipt() throws Exception {
        http.as(DashboardTestUsers.admin()).get().uri(API + "/payment-review?owner={p0}", "42").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.totalElements").isEqualTo(2);
        String body = """
                {"owner":42,"charge":"charge-alpha","price":50}
                """;
        postJson(API + "/refund", body.replace("42","43")).expectStatus().isEqualTo(409);
        postJson(API + "/refund", body.replace("50","51")).expectStatus().isEqualTo(409);
        postJson(API + "/refund", """
                {"owner":61,"charge":"charge-gamma","price":20}
                """).expectStatus().isEqualTo(409);
        postJson(API + "/refund", body).expectStatus().isNoContent();
        postJson(API + "/refund", body).expectStatus().isEqualTo(409);
        http.as(DashboardTestUsers.admin()).get().uri(API + "/payment-review?owner={p0}", "42").exchange()
                .expectBody().jsonPath("$.content[0].retryAfter").isEqualTo(0);
    }

    @Test
    void userCardLinksToTheMatchingAccessFilter() throws Exception {
        http.as(DashboardTestUsers.admin()).get().uri("/dashboard/user/42").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).value(html -> assertThat(html).contains("stars-confirmation.js"))
                .value(html -> assertThat(html).contains("id=\"stars-confirm\""))
                .value(html -> assertThat(html).contains("#owner-detail"));
        http.as(DashboardTestUsers.admin()).get().uri("/dashboard/stars?owner={p0}", "42").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).value(html -> assertThat(html).contains("stars-confirmation.js"))
                .value(html -> assertThat(html).contains("id=\"stars-confirm\""))
                .value(html -> assertThat(html).matches(
                        "(?s).*<input[^>]*id=\"stars-payment-owner\"[^>]*value=\"42\"[^>]*>.*"));
    }

    @Test
    void onlyVerifiedOwnerMayReadOrMutateAndPostsNeedCsrf() throws Exception {
        for (String endpoint : new String[]{"/dashboard/stars", API, API + "/rights", API + "/usage",
                API + "/plans", API + "/payment-review", API + "/overrides?owner=42"}) {
            http.anonymous().get().uri(endpoint).exchange().expectStatus().is3xxRedirection();
            http.as(DashboardTestUsers.user("reader", 42)).get().uri(endpoint).exchange()
                    .expectStatus().isForbidden();
            http.as(DashboardTestUsers.admin(1001L)).get().uri(endpoint).exchange()
                    .expectStatus().isForbidden();
        }
        http.as(DashboardTestUsers.admin()).get().uri("/dashboard/stars").exchange()
                .expectStatus().isOk().expectBody(String.class).value(html -> assertThat(html).contains("id=\"stars\""));
        for (String endpoint : new String[]{API + "/refund", API + "/sales", API + "/premium", API + "/" + ACTIVE + "/compensate"}) {
            http.as(DashboardTestUsers.admin()).post().uri(endpoint).contentType(MediaType.APPLICATION_JSON)
                    .body("{}").exchange().expectStatus().isForbidden();
            http.withCsrf(DashboardTestUsers.admin(1001L)).post().uri(endpoint)
                    .contentType(MediaType.APPLICATION_JSON).body("{}").exchange().expectStatus().isForbidden();
        }
        for (String endpoint : new String[]{API + "/refund", API + "/balance", API + "/premium", API + "/override", API + "/gift", API + "/plans/plus"}) {
            http.withCsrf(DashboardTestUsers.user("reader", 42)).post().uri(endpoint)
                    .contentType(MediaType.APPLICATION_JSON).body("{}").exchange().expectStatus().isForbidden();
            http.withCsrf(DashboardTestUsers.admin(1001L)).post().uri(endpoint)
                    .contentType(MediaType.APPLICATION_JSON).body("{}").exchange().expectStatus().isForbidden();
        }
        assertThatThrownBy(() -> controller.page(null)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.page(DashboardTestUsers.user("reader", 42)))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void overviewAndUsageHistoryWorkWhenThereAreNoPaymentsOrUsageRows() throws Exception {
        db.update("DELETE FROM recap_orders");
        db.update("DELETE FROM recap_adjustments");
        db.update("DELETE FROM recap_refunds");
        db.update("DELETE FROM recap_jobs");
        db.update("DELETE FROM recap_usage");
        http.as(DashboardTestUsers.admin()).get().uri(API).exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.summary.grossStars").isEqualTo(0)
                .jsonPath("$.summary.netStars").isEqualTo(0)
                .jsonPath("$.summary.prepaidCredits").isEqualTo(0)
                .jsonPath("$.orders.totalElements").isEqualTo(0);
        http.as(DashboardTestUsers.admin()).get().uri(API + "/usage").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.totalElements").isEqualTo(0)
                .jsonPath("$.content.length()").isEqualTo(0);
    }

    @Test
    void paidBalanceTargetsOneOrderEvenWhenPeriodsCoincide() throws Exception {
        long expiry = db.queryForObject("SELECT expires FROM recap_orders WHERE admin_ref=?", Long.class, ACTIVE);
        db.update("UPDATE recap_orders SET owner=42,expires=?,remaining=1 WHERE admin_ref=?", expiry, EXPIRED);
        String change = """
                {"owner":42,"source":"paid","planId":"legacy","expires":%d,"operation":"add",
                 "amount":3,"expectedRemaining":1,"reason":"correction","orderRef":%s}
                """;
        postJson(API + "/balance", change.formatted(expiry, "null")).expectStatus().isEqualTo(409);
        assertThat(db.queryForList("SELECT remaining FROM recap_orders WHERE owner=42", Integer.class))
                .containsExactly(1, 1);
        for (int page = 0; page < 2; page++) {
            http.as(DashboardTestUsers.admin()).get()
                    .uri(API + "/rights?owner={p0}&size={p1}&page={p2}", "42", "1", Integer.toString(page))
                    .exchange()
                    .expectBody().jsonPath("$.content[0].orderRef").isEqualTo(page == 0 ? ACTIVE : EXPIRED);
        }
        String targeted = change.formatted(expiry, "\"" + EXPIRED + "\"");
        postJson(API + "/balance", targeted).expectStatus().isNoContent();
        postJson(API + "/balance", targeted).expectStatus().isEqualTo(409);
        assertThat(db.queryForList("SELECT remaining FROM recap_orders WHERE owner=42 ORDER BY admin_ref", Integer.class))
                .containsExactly(1, 4);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_usage WHERE reason='correction'", Integer.class)).isOne();
    }
}
