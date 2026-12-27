package com.tcleaner.dashboard.web;

import com.tcleaner.ai.AiVault;
import com.tcleaner.core.TelegramExporter;
import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"ai.analysis-enabled=true", "ai.master-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "RECAP_OPENAI_API_KEY=synthetic"})
@AutoConfigureMockMvc
@Transactional
class StarsAdminControllerTest {
    private static final String API = "/dashboard/api/stars";
    private static final String ACTIVE = "a".repeat(32);
    private static final String EXPIRED = "b".repeat(32);
    private static final String REFUND = "c".repeat(32);
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired StarsAdminController controller;
    @Autowired SubscriptionService subscriptions;
    @MockitoBean TelegramExporter exporter;

    private static final StarsAdminController.LedgerFilter ALL =
            new StarsAdminController.LedgerFilter(null, null, null, null, null, null, null);

    @BeforeEach
    void seed() {
        db.update("DELETE FROM recap_orders");
        db.update("DELETE FROM recap_free_day");
        assertThat(db.queryForObject("SELECT paused FROM recap_sales", Integer.class)).isOne();
        db.update("UPDATE recap_sales SET paused=0");
        db.update("""
                INSERT INTO recap_orders(id,admin_ref,owner,price,quota,max_bytes,created,remaining,
                    checkout,charge,refunded,expires,paid_day,paid_today) VALUES
                ('invoice-alpha',?,42,50,6,1024,1,1,'check-alpha','charge-alpha',0,unixepoch()+500,unixepoch()/86400,5),
                ('invoice-beta',?,51,30,4,1024,1,3,'check-beta','charge-beta',0,unixepoch()-1,unixepoch()/86400-1,1),
                ('invoice-gamma',?,61,20,6,1024,1,4,'check-gamma','charge-gamma',1,unixepoch()+200,unixepoch()/86400,2),
                ('invoice-pending',?,71,70,6,1024,1,6,NULL,NULL,0,NULL,0,0)
                """, ACTIVE, EXPIRED, REFUND, "d".repeat(32));
        db.update("INSERT INTO recap_free_day VALUES(42,unixepoch()/86400,2),(51,unixepoch()/86400-1,3)");
        db.update("""
                INSERT INTO recap_usage(owner,kind,plan_id,delta,actor,reason) VALUES
                (42,'summary','start',-1,'bot',''),(42,'question','plus',-1,'bot',''),
                (51,'summary','free',-1,'bot',''),(51,'summary','free',-1,'bot',''),
                (61,'summary','pro',-1,'bot',''),(61,'summary','max',-1,'bot',''),
                (71,'question','start',-1,'bot','')
                """);
        db.update("""
                INSERT INTO recap_adjustments(charge,payload,owner,order_id,price,quota_delta,remaining_delta,
                    old_plan_id,old_plan_price,old_plan_quota,plan_id,expires,refunded)
                VALUES('topup-a','payload-a',42,'invoice-alpha',15,2,2,'start',100,100,'plus',unixepoch()+500,0),
                      ('topup-b','payload-b',42,'invoice-alpha',10,1,1,'start',100,100,'plus',unixepoch()+500,1)
                """);
        db.update("INSERT INTO recap_refunds(charge,owner,payload,price) VALUES('refund-checkout',42,'payload-c',5)");
        db.update("""
                INSERT INTO recap_jobs(owner,order_id,cost,id,export_id,stage,question,bonus,ceiling,plan_id,bytes,period,screen)
                VALUES(42,'invoice-alpha',12,'job-a','export-a','delivery',0,0,10,'plus',100,1,1)
                """);
    }

    @Test
    void filterPurchasesBeforePagingWithoutChangingTotalsOrRevealingCharges() throws Exception {
        db.update("INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen) VALUES(51,'a_bob','2020','2020')");
        db.update("UPDATE recap_orders SET created=70,plan_id='plus',contract_charge='original' WHERE owner=51");
        mvc.perform(get(API).param("size","1").with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.orders.content[0].owner").value(51));
        mvc.perform(get(API).param("username","@_BO").param("status","EXPIRED").param("from","70")
                .param("until","71").param("plan","plus").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.orders.totalElements").value(1))
                .andExpect(jsonPath("$.summary.subscriptions").value(3))
                .andExpect(jsonPath("$.orders.content[0].price").value(30))
                .andExpect(jsonPath("$.orders.content[0].created").value(70))
                .andExpect(jsonPath("$.orders.content[0].renewal").value(true))
                .andExpect(jsonPath("$.orders.content[0].charge").doesNotExist());
        mvc.perform(get(API).param("owner","51").param("until","70").with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.orders.totalElements").value(0));
        mvc.perform(get(API).param("status","REFUNDED").param("owner","61").with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.orders.content[0].owner").value(61));
    }

    @Test
    void filterUsageAcrossPagesWithLiteralUsernameAndExclusiveEnd() throws Exception {
        db.update("INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen) VALUES(51,'a_bob','2020','2020'),(61,'axbOB','2020','2020')");
        db.update("UPDATE recap_usage SET created=80 WHERE owner=51");
        mvc.perform(get(API+"/usage").param("username","A_b").param("kind","summary")
                .param("from","80").param("until","81").param("size","1").param("page","1")
                .with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.totalPages").value(2)).andExpect(jsonPath("$.content[0].owner").value(51));
        mvc.perform(get(API+"/usage").param("kind","question").param("plan","plus").with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.totalElements").value(1)).andExpect(jsonPath("$.content[0].owner").value(42));
        mvc.perform(get(API+"/usage").param("until","80").with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.totalElements").value(0));
    }

    @Test
    void emptyFiltersPreserveTotalsAndNeverExpandTheReviewQueue() throws Exception {
        mvc.perform(get(API).param("username", " ").param("status", " ").param("plan", " ")
                .with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.orders.totalElements").value(3));
        mvc.perform(get(API+"/payment-review").param("username", " ").param("kind", " ")
                .with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get(API+"/payment-review").param("plan", "plus").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isBadRequest());
    }

    @Test
    void paymentQueueStaysScopedUnlessAnOwnerIsSearched() throws Exception {
        db.update("INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen) VALUES(42,'alice','2020','2020')");
        mvc.perform(get(API+"/payment-review").param("kind","legacy").with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get(API+"/payment-review").param("username","@ALI").param("kind","legacy")
                .param("from","1").param("until","2").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].charge").value("charge-alpha"));
        mvc.perform(get(API+"/payment-review").param("username","@").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isBadRequest());
        mvc.perform(get(API).param("owner","0").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isBadRequest());
    }

    @Test
    void starRowsExposeUsernameAndKeepOwnerId() throws Exception {
        db.update("INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen) VALUES(42,'alice','2020','2020')");
        db.update("INSERT INTO recap_payment_review(charge,owner,payload,price,created) VALUES('review-user',42,'p',1,3)");
        mvc.perform(get(API).with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.orders.content[?(@.owner == 42)].username").value("alice"));
        mvc.perform(get(API + "/usage").param("owner", "42").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].owner").value(42))
                .andExpect(jsonPath("$.content[0].username").value("alice"));
        mvc.perform(get(API + "/payment-review").param("owner", "42").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].owner").value("42"))
                .andExpect(jsonPath("$.content[0].username").value("alice"));
    }

    @Test
    void historyOnlyGiftExpiresAfterExactNumberOfDays() throws Exception {
        var access = new com.tcleaner.bot.ExportAccess(db);
        long before = db.queryForObject("SELECT unixepoch()", Long.class);
        postJson(API + "/gift", """
                {"owner":884,"planId":"plus","quota":0,"days":9,"reason":"test","fullHistory":true}
                """).andExpect(status().isNoContent());
        assertThat(access.historyLocked(884)).isFalse();
        assertThat(db.queryForObject("SELECT expires FROM recap_grants WHERE owner=884 AND remaining=0", Long.class))
                .isBetween(before + 9 * 86400, db.queryForObject("SELECT unixepoch()", Long.class) + 9 * 86400);
        db.update("UPDATE recap_grants SET expires=unixepoch() WHERE owner=884");
        assertThat(access.historyLocked(884)).isTrue();
        postJson(API + "/gift", """
                {"owner":884,"planId":"plus","quota":0,"days":9,"reason":"test","fullHistory":false}
                """).andExpect(status().isBadRequest());
    }

    @Test
    void giftCanExcludeHistoryWhileOldRequestsKeepIt() throws Exception {
        postJson(API + "/gift", "{\"owner\":88,\"planId\":\"plus\",\"quota\":5,\"days\":7,\"reason\":\"gift\",\"fullHistory\":false}")
                .andExpect(status().isNoContent());
        assertThat(new com.tcleaner.bot.ExportAccess(db).historyLocked(88)).isTrue();
        postJson(API + "/gift", "{\"owner\":89,\"planId\":\"plus\",\"quota\":5,\"days\":7,\"reason\":\"gift\"}")
                .andExpect(status().isNoContent());
        assertThat(new com.tcleaner.bot.ExportAccess(db).historyLocked(89)).isFalse();
    }

    @Test
    void retryAfterAnUnknownGiftResponseCannotGrantTheSameIntentTwice() throws Exception {
        var request = new StarsAdminController.Gift(88, "plus", 5, 7, "gift", false);
        String key = "sample-gift-intent";
        // The durable guarantee cannot depend on the filter's 24h Redis reservation.
        assertThat(controller.gift(DashboardTestUsers.admin(), request, key).getStatusCode().value()).isEqualTo(204);
        String payload = "{\"owner\":88,\"planId\":\"plus\",\"quota\":5,\"days\":7,\"reason\":\"gift\"}";
        mvc.perform(post(API + "/gift").with(csrf()).with(user(DashboardTestUsers.admin()))
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isConflict());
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
        postJson(API + "/god-mode", grant).andExpect(status().isNoContent());
        assertThat(subscriptions.activeCount(42)).isEqualTo(3);
        postJson(API + "/god-mode", "{\"owner\":42,\"enabled\":false}").andExpect(status().isNoContent());
        assertThat(subscriptions.activeCount(42)).isEqualTo(2);
        postJson(API + "/god-mode", grant).andExpect(status().isNoContent());
        assertThat(subscriptions.activeCount(42)).isEqualTo(2);
        assertThat(db.queryForMap(query)).isEqualTo(order);
    }

    @Test
    void godModeIsOwnerControlledAndIndependentOfHistoryGrant() throws Exception {
        String grant = "{\"owner\":88,\"enabled\":true}";
        String revoke = "{\"owner\":88,\"enabled\":false}";
        mvc.perform(post(API + "/god-mode").with(user(DashboardTestUsers.admin())).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(grant)).andExpect(status().isNoContent());
        assertThat(db.queryForObject("SELECT count(*) FROM god_mode WHERE owner=88", Integer.class)).isOne();
        mvc.perform(post(API + "/god-mode").with(user(DashboardTestUsers.admin())).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(revoke)).andExpect(status().isNoContent());
        assertThat(db.queryForObject("SELECT count(*) FROM god_mode WHERE owner=88", Integer.class)).isZero();
        assertThat(new com.tcleaner.bot.ExportAccess(db).historyLocked(88)).isTrue();
    }

    @Test
    void compensationIsDistinctFromGiftAndCannotBeAdjustedAsGift() throws Exception {
        db.update("INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen) VALUES(90001,'alice','2020','2020')");
        db.update("INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id,revoked,full_history) VALUES('comp.test',90001,unixepoch()+500,5,5,'compensation',0,0)");
        db.update("INSERT INTO recap_compensation_incidents(id,starts,ends,actor) VALUES('outage',1,2,'admin')");
        db.update("INSERT INTO recap_compensation_awards(incident_id,owner,grant_id,amount,created) VALUES('outage',90001,'comp.test',5,1)");
        mvc.perform(get(API + "/rights").param("owner", "90001").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].source").value("compensation"))
                .andExpect(jsonPath("$.content[0].username").value("alice"));
        postJson(API + "/balance", "{\"owner\":90001,\"source\":\"gift\",\"planId\":\"compensation\",\"expires\":0,\"grantId\":\"comp.test\",\"operation\":\"subtract\",\"amount\":1,\"expectedRemaining\":5,\"reason\":\"test\"}")
                .andExpect(status().isConflict());
        assertThat(db.queryForObject("SELECT remaining FROM recap_grants WHERE id='comp.test'", Integer.class)).isEqualTo(5);
        postJson(API + "/gift/revoke", "{\"owner\":90001,\"grantId\":\"comp.test\",\"reason\":\"test\"}")
                .andExpect(status().isConflict());
    }

    @Test
    void revokesOnlyTheRequestedGift() throws Exception {
        db.update("INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id) "
                + "VALUES('gift.revoke',42,unixepoch()+500,5,5,'plus')");
        postJson(API + "/gift/revoke", "{\"owner\":42,\"grantId\":\"gift.revoke\",\"reason\":\"test\"}")
                .andExpect(status().isNoContent());
        assertThat(db.queryForObject("SELECT revoked FROM recap_grants WHERE id='gift.revoke'", Integer.class)).isEqualTo(1);
        postJson(API + "/gift/revoke", "{\"owner\":42,\"grantId\":\"gift.revoke\",\"reason\":\"test\"}")
                .andExpect(status().isConflict());
    }

    @Test
    void lifetimePremiumIsAuditedAndIndependentOfPaymentsAndPoints() throws Exception {
        var access = new com.tcleaner.bot.ExportAccess(db);
        db.update("UPDATE recap_orders SET remaining=0 WHERE owner=42");
        assertThat(access.historyLocked(42)).isFalse();
        for (long id : new long[]{51, 61, 71, 88}) assertThat(access.historyLocked(id)).isTrue();
        for (long id : new long[]{42, 88}) {
            String grant = "{\"owner\":" + id + ",\"enabled\":true}";
            mvc.perform(post(API + "/premium").with(user(DashboardTestUsers.admin())).with(csrf())
                    .contentType(MediaType.APPLICATION_JSON).content(grant)).andExpect(status().isNoContent());
            assertThat(access.historyLocked(id)).isFalse();
            mvc.perform(get(API + "/rights").param("owner", Long.toString(id)).param("size", "1")
                            .with(user(DashboardTestUsers.admin())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.content[0].source").value(id == 42 ? "paid" : "premium"))
                    .andExpect(jsonPath("$.content[0].lifetimePremium").value(true));
            mvc.perform(post(API + "/premium").with(user(DashboardTestUsers.admin())).with(csrf())
                    .contentType(MediaType.APPLICATION_JSON).content(grant)).andExpect(status().isConflict());
            mvc.perform(get(API + "/rights").param("owner", Long.toString(id)).with(user(DashboardTestUsers.admin())))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.content[*].source",
                            org.hamcrest.Matchers.hasItem("premium")));
            mvc.perform(post(API + "/premium").with(user(DashboardTestUsers.admin())).with(csrf())
                    .contentType(MediaType.APPLICATION_JSON).content("{\"owner\":" + id + ",\"enabled\":false}"))
                    .andExpect(status().isNoContent());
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
            mvc.perform(post(API + "/premium").with(user(DashboardTestUsers.admin())).with(csrf())
                    .contentType(MediaType.APPLICATION_JSON).content(invalid)).andExpect(status().isBadRequest());
        }
    }

    @Test
    void rejectsInvalidOwnerFiltersAndPageBounds() throws Exception {
        for (String endpoint : new String[]{API, API + "/rights", API + "/usage"}) {
            for (String[] invalid : new String[][]{{"page", "-1"}, {"size", "0"}, {"size", "101"}}) {
                mvc.perform(get(endpoint).param(invalid[0], invalid[1]).with(user(DashboardTestUsers.admin())))
                        .andExpect(status().isBadRequest());
            }
        }
        for (String request : new String[]{API + "/rights?owner=0", API + "/rights?owner=-1",
                API + "/usage?owner=0", API + "/overrides?owner=-1"}) {
            mvc.perform(get(request).with(user(DashboardTestUsers.admin()))).andExpect(status().isBadRequest());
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
        for (String body : invalid) postJson(API + "/balance", body).andExpect(status().isBadRequest());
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
                    .andExpect(status().isConflict());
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
            postJson(API + "/override", body).andExpect(status().isBadRequest());
        }
        for (String body : new String[]{
                "{\"owner\":0,\"planId\":\"plus\",\"quota\":10,\"days\":7,\"reason\":\"x\"}",
                "{\"owner\":42,\"planId\":\"unknown\",\"quota\":10,\"days\":7,\"reason\":\"x\"}",
                "{\"owner\":42,\"planId\":\"plus\",\"quota\":0,\"days\":7,\"reason\":\"x\"}",
                "{\"owner\":42,\"planId\":\"plus\",\"quota\":10,\"days\":3651,\"reason\":\"x\"}",
                "{\"owner\":42,\"planId\":\"plus\",\"quota\":10,\"days\":7,\"reason\":\" \"}"}) {
            postJson(API + "/gift", body).andExpect(status().isBadRequest());
        }
        for (String[] invalid : new String[][]{
                {"plus", "0", "320", "1"}, {"plus", "-1", "320", "1"},
                {"plus", "1", "320", "1"}, {"plus", "300", "0", "1"},
                {"free", "1", "10", "1"}, {"unknown", "100", "100", "1"}}) {
            String id = invalid[0];
            postJson(API + "/plans/" + id, "{\"price\":" + invalid[1] + ",\"quota\":" + invalid[2]
                    + ",\"enabled\":true,\"revision\":" + invalid[3] + ",\"reason\":\"invalid plan\"}")
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    void clampsPrepaidReserveAndReturnsFilteredUsageAndPlans() throws Exception {
        db.update("UPDATE recap_orders SET remaining=-3 WHERE admin_ref=?", ACTIVE);
        db.update("UPDATE recap_jobs SET cost=-7 WHERE owner=42");
        mvc.perform(get(API).with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.summary.prepaidCredits").value(0))
                .andExpect(jsonPath("$.summary.prepaidReserveUsd").value("0.00"));
        mvc.perform(get(API + "/usage").param("owner", "42").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.content[0].owner").value(42))
                .andExpect(jsonPath("$.content[0].kind").isNotEmpty());
        mvc.perform(get(API + "/plans").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$[?(@.id == 'free')].price").value(0))
                .andExpect(jsonPath("$[?(@.id == 'free')].reserveUsd").value("1.15"))
                .andExpect(jsonPath("$[?(@.id == 'plus')].quota").value(280));
    }

    @Test
    void validatesLongReasonsPlanIdsAndTariffBoundaries() throws Exception {
        String longReason = "r".repeat(501);
        postJson(API + "/balance", "{\"owner\":42,\"source\":\"free\",\"planId\":\"free\",\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":0,\"reason\":\""
                + longReason + "\"}").andExpect(status().isBadRequest());
        postJson(API + "/balance", "{\"owner\":42,\"source\":\"paid\",\"planId\":\"\",\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":0,\"reason\":\"x\"}")
                .andExpect(status().isBadRequest());
        postJson(API + "/balance", "{\"owner\":42,\"source\":\"paid\",\"planId\":\"" + "p".repeat(41)
                + "\",\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":0,\"reason\":\"x\"}")
                .andExpect(status().isBadRequest());

        for (String body : new String[]{
                "{\"price\":0,\"quota\":320,\"enabled\":true,\"revision\":1,\"reason\":\"x\"}",
                "{\"price\":10001,\"quota\":320,\"enabled\":true,\"revision\":1,\"reason\":\"x\"}",
                "{\"price\":300,\"quota\":10001,\"enabled\":true,\"revision\":1,\"reason\":\"x\"}",
                "{\"price\":300,\"quota\":320,\"enabled\":true,\"revision\":0,\"reason\":\"x\"}",
                "{\"price\":80,\"quota\":100,\"enabled\":true,\"revision\":1,\"reason\":\"x\"}"}) {
            postJson(API + "/plans/plus", body).andExpect(status().isBadRequest());
        }
        postJson(API + "/plans/free", "{\"price\":0,\"quota\":10,\"enabled\":true,\"revision\":1,\"reason\":\"valid free update\"}")
                .andExpect(status().isNoContent());
        postJson(API + "/plans/" + "x".repeat(41), "{\"price\":1,\"quota\":1,\"enabled\":true,\"revision\":1,\"reason\":\"unknown\"}")
                .andExpect(status().isBadRequest());
    }

    @Test
    void listsUnresolvedPaymentsWithNextRefundAttempt() throws Exception {
        db.update("""
                INSERT INTO recap_payment_review(charge,owner,payload,price,created,retry_after,attempts) VALUES
                ('late-upgrade',42,'late',100,3,2000000000,8),
                ('manual-review',51,'manual',300,2,NULL,0),
                ('refund-checkout',42,'resolved',5,1,NULL,0)
                """);
        mvc.perform(get(API).with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.summary.paymentsToReview").value(2))
                .andExpect(jsonPath("$.summary.grossStars").value(530))
                .andExpect(jsonPath("$.summary.netStars").value(495));
        mvc.perform(get(API + "/payment-review").param("size", "1").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.content[0].charge").value("late-upgrade"))
                .andExpect(jsonPath("$.content[0].owner").value("42"))
                .andExpect(jsonPath("$.content[0].price").value(100))
                .andExpect(jsonPath("$.content[0].retryAfter").doesNotExist());
        mvc.perform(get(API + "/payment-review").param("page", "1").param("size", "1")
                        .with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].charge").value("manual-review"))
                .andExpect(jsonPath("$.content[0].retryAfter").doesNotExist());
    }

    @Test
    void refundApprovalMatchesExactlyOneUnrefundedReceipt() throws Exception {
        mvc.perform(get(API + "/payment-review").param("owner","42").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2));
        String body = """
                {"owner":42,"charge":"charge-alpha","price":50}
                """;
        postJson(API + "/refund", body.replace("42","43")).andExpect(status().isConflict());
        postJson(API + "/refund", body.replace("50","51")).andExpect(status().isConflict());
        postJson(API + "/refund", """
                {"owner":61,"charge":"charge-gamma","price":20}
                """).andExpect(status().isConflict());
        postJson(API + "/refund", body).andExpect(status().isNoContent());
        postJson(API + "/refund", body).andExpect(status().isConflict());
        mvc.perform(get(API + "/payment-review").param("owner","42").with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.content[0].retryAfter").value(0));
    }

    @Test
    void userCardLinksToTheMatchingAccessFilter() throws Exception {
        mvc.perform(get("/dashboard/user/42").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("stars-confirmation.js")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("id=\"stars-confirm\"")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("#owner-detail")));
        mvc.perform(get("/dashboard/stars").param("owner", "42").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("stars-confirmation.js")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("id=\"stars-confirm\"")))
                .andExpect(content().string(org.hamcrest.Matchers.matchesPattern(
                        "(?s).*<input[^>]*id=\"stars-payment-owner\"[^>]*value=\"42\"[^>]*>.*")));
    }

    @Test
    void onlyVerifiedOwnerMayReadOrMutateAndPostsNeedCsrf() throws Exception {
        for (String endpoint : new String[]{"/dashboard/stars", API, API + "/rights", API + "/usage",
                API + "/plans", API + "/payment-review", API + "/overrides?owner=42"}) {
            mvc.perform(get(endpoint)).andExpect(status().is3xxRedirection());
            mvc.perform(get(endpoint).with(user(DashboardTestUsers.user("reader", 42))))
                    .andExpect(status().isForbidden());
            mvc.perform(get(endpoint).with(user(DashboardTestUsers.admin(1001L))))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(get("/dashboard/stars").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(view().name("dashboard/stars"));
        for (String endpoint : new String[]{API + "/refund", API + "/sales", API + "/premium", API + "/" + ACTIVE + "/compensate"}) {
            mvc.perform(post(endpoint).with(user(DashboardTestUsers.admin()))
                    .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
            mvc.perform(post(endpoint).with(csrf()).with(user(DashboardTestUsers.admin(1001L)))
                    .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        }
        for (String endpoint : new String[]{API + "/refund", API + "/balance", API + "/premium", API + "/override", API + "/gift", API + "/plans/plus"}) {
            mvc.perform(post(endpoint).with(csrf()).with(user(DashboardTestUsers.user("reader", 42)))
                    .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
            mvc.perform(post(endpoint).with(csrf()).with(user(DashboardTestUsers.admin(1001L)))
                    .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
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
        mvc.perform(get(API).with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.summary.grossStars").value(0))
                .andExpect(jsonPath("$.summary.netStars").value(0))
                .andExpect(jsonPath("$.summary.prepaidCredits").value(0))
                .andExpect(jsonPath("$.orders.totalElements").value(0));
        mvc.perform(get(API + "/usage").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0))
                .andExpect(jsonPath("$.content.length()").value(0));
    }

    @Test
    void paidBalanceTargetsOneOrderEvenWhenPeriodsCoincide() throws Exception {
        long expiry = db.queryForObject("SELECT expires FROM recap_orders WHERE admin_ref=?", Long.class, ACTIVE);
        db.update("UPDATE recap_orders SET owner=42,expires=?,remaining=1 WHERE admin_ref=?", expiry, EXPIRED);
        String change = """
                {"owner":42,"source":"paid","planId":"legacy","expires":%d,"operation":"add",
                 "amount":3,"expectedRemaining":1,"reason":"correction","orderRef":%s}
                """;
        postJson(API + "/balance", change.formatted(expiry, "null")).andExpect(status().isConflict());
        assertThat(db.queryForList("SELECT remaining FROM recap_orders WHERE owner=42", Integer.class))
                .containsExactly(1, 1);
        for (int page = 0; page < 2; page++) {
            mvc.perform(get(API + "/rights").param("owner", "42").param("size", "1")
                            .param("page", Integer.toString(page)).with(user(DashboardTestUsers.admin())))
                    .andExpect(jsonPath("$.content[0].orderRef").value(page == 0 ? ACTIVE : EXPIRED));
        }
        String targeted = change.formatted(expiry, "\"" + EXPIRED + "\"");
        postJson(API + "/balance", targeted).andExpect(status().isNoContent());
        postJson(API + "/balance", targeted).andExpect(status().isConflict());
        assertThat(db.queryForList("SELECT remaining FROM recap_orders WHERE owner=42 ORDER BY admin_ref", Integer.class))
                .containsExactly(1, 4);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_usage WHERE reason='correction'", Integer.class)).isOne();
    }

    @Test
    void freePaidAndGiftBalancesAreVersionedAndAudited() throws Exception {
        postJson(API + "/balance", "{\"owner\":42,\"source\":\"free\",\"planId\":\"free\",\"expires\":0,\"operation\":\"add\",\"amount\":4,\"expectedRemaining\":0,\"reason\":\"initial grant\"}")
                .andExpect(status().isNoContent());
        postJson(API + "/balance", "{\"owner\":42,\"source\":\"free\",\"planId\":\"free\",\"expires\":0,\"operation\":\"add\",\"amount\":2,\"expectedRemaining\":4,\"reason\":\"extra allowance\"}")
                .andExpect(status().isNoContent());
        assertThat(db.queryForObject("SELECT remaining FROM recap_free WHERE owner=42", Integer.class)).isEqualTo(6);

        long expiry = db.queryForObject("SELECT expires FROM recap_orders WHERE admin_ref=?", Long.class, ACTIVE);
        postJson(API + "/balance", String.format("{\"owner\":42,\"source\":\"paid\",\"planId\":\"legacy\",\"expires\":%d,\"operation\":\"set\",\"amount\":8,\"expectedRemaining\":1,\"reason\":\"correct paid balance\"}", expiry))
                .andExpect(status().isNoContent());
        assertThat(db.queryForObject("SELECT remaining FROM recap_orders WHERE admin_ref=?", Integer.class, ACTIVE)).isEqualTo(8);

        postJson(API + "/gift", "{\"owner\":42,\"planId\":\"plus\",\"quota\":20,\"days\":7,\"reason\":\"welcome\"}")
                .andExpect(status().isNoContent());
        String grant = db.queryForObject("SELECT id FROM recap_grants WHERE owner=42", String.class);
        mvc.perform(get(API + "/rights").param("owner", "42").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[?(@.source == 'gift')]" ).exists());
        postJson(API + "/balance", String.format("{\"owner\":42,\"source\":\"gift\",\"planId\":\"plus\",\"expires\":0,\"grantId\":\"%s\",\"operation\":\"subtract\",\"amount\":3,\"expectedRemaining\":20,\"reason\":\"gift adjustment\"}", grant))
                .andExpect(status().isNoContent());
        assertThat(db.queryForObject("SELECT remaining FROM recap_grants WHERE id=?", Integer.class, grant)).isEqualTo(17);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_usage WHERE owner=42 AND kind IN ('admin_add','admin_set','admin_subtract','gift') AND actor='admin' AND reason<>''", Integer.class))
                .isEqualTo(5);

        postJson(API + "/balance", String.format("{\"owner\":42,\"source\":\"paid\",\"planId\":\"legacy\",\"expires\":%d,\"operation\":\"add\",\"amount\":1,\"expectedRemaining\":1,\"reason\":\"stale read\"}", expiry))
                .andExpect(status().isConflict());
        postJson(API + "/balance", String.format("{\"owner\":42,\"source\":\"paid\",\"planId\":\"legacy\",\"expires\":%d,\"operation\":\"subtract\",\"amount\":999,\"expectedRemaining\":8,\"reason\":\"invalid balance\"}", expiry))
                .andExpect(status().isBadRequest());
    }

    @Test
    void overridesAreAuditedAndDoNotChangeCurrentPasses() throws Exception {
        postJson(API + "/override", "{\"owner\":42,\"planId\":\"plus\",\"quota\":777,\"reset\":false,\"reason\":\"accommodation\"}")
                .andExpect(status().isNoContent());
        mvc.perform(get(API + "/overrides").param("owner", "42").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].quota").value(777));
        assertThat(db.queryForObject("SELECT remaining FROM recap_orders WHERE admin_ref=?", Integer.class, ACTIVE)).isEqualTo(1);
        postJson(API + "/override", "{\"owner\":42,\"planId\":\"plus\",\"quota\":null,\"reset\":true,\"reason\":\"revert\"}")
                .andExpect(status().isNoContent());
        postJson(API + "/override", "{\"owner\":42,\"planId\":\"plus\",\"quota\":null,\"reset\":true,\"reason\":\"duplicate reset\"}")
                .andExpect(status().isConflict());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_usage WHERE kind IN ('override_set','override_reset') AND actor='admin' AND reason<>''", Integer.class))
                .isEqualTo(2);
    }

    @Test
    void scheduleLimitsAreValidatedAndVersioned() throws Exception {
        db.update("UPDATE recap_plans SET schedule_limit=100 WHERE price>100");
        for (int limit : new int[]{0, 101, 100}) {
            postJson(API + "/plans/start", """
                    {"price":100,"quota":100,"enabled":true,"revision":1,"scheduleLimit":%d,"reason":"limits"}
                    """.formatted(limit)).andExpect(limit == 100 ? status().is2xxSuccessful() : status().isBadRequest());
        }
        assertThat(db.queryForObject("SELECT schedule_limit FROM recap_plans WHERE id='start'", Integer.class)).isEqualTo(100);
    }

    @Test
    void planChangesRequireValidEconomicsAndCurrentRevision() throws Exception {
        postJson(API + "/plans/start", "{\"price\":105,\"quota\":100,\"enabled\":true,\"revision\":1,\"reason\":\"price review\"}")
                .andExpect(status().isNoContent());
        postJson(API + "/plans/start", "{\"price\":106,\"quota\":100,\"enabled\":true,\"revision\":1,\"reason\":\"stale update\"}")
                .andExpect(status().isConflict());
        postJson(API + "/plans/start", "{\"price\":1,\"quota\":100,\"enabled\":true,\"revision\":2,\"reason\":\"bad economics\"}")
                .andExpect(status().isBadRequest());
        postJson(API + "/plans/free", "{\"price\":1,\"quota\":10,\"enabled\":true,\"revision\":1,\"reason\":\"bad free price\"}")
                .andExpect(status().isBadRequest());
        assertThat(db.queryForObject("SELECT price FROM recap_plans WHERE id='start'", Integer.class)).isEqualTo(105);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_usage WHERE kind='plan_update' AND plan_id='start' AND actor='admin' AND reason LIKE '%price review%'", Integer.class))
                .isEqualTo(1);
    }

    private org.springframework.test.web.servlet.ResultActions postJson(String endpoint, String body) throws Exception {
        return mvc.perform(post(endpoint).with(csrf()).with(user(DashboardTestUsers.admin()))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void overlappingPeriodsCountOnceAndHoldsFollowTheirOriginalOrders() throws Exception {
        db.update("UPDATE recap_orders SET owner=42,expires=unixepoch()+600 WHERE id='invoice-beta'");
        db.update("INSERT INTO recap_job_allocations(job_id,order_id,points) VALUES('job-a','invoice-alpha',4),('job-a','invoice-beta',8)");
        mvc.perform(get(API).with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.summary.activeSubscriptions").value(1))
                .andExpect(jsonPath("$.summary.prepaidCredits").value(16));
        db.update("UPDATE recap_job_allocations SET revoked=2 WHERE order_id='invoice-alpha'");
        mvc.perform(get(API).with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.summary.prepaidCredits").value(14));
        db.update("UPDATE recap_orders SET refunded=1 WHERE id='invoice-alpha'");
        mvc.perform(get(API).with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.summary.prepaidCredits").value(11));
    }

    @Test
    void returnsSettledOrdersOnlyWithTodayInUtcAndNoReceiptIdentifiers() throws Exception {
        db.update("INSERT INTO recap_usage(owner,kind,plan_id,delta) VALUES(51,'bonus','free',0),(61,'summary','gift',-1)");
        var result = mvc.perform(get(API).param("size", "2").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.summary.grossStars").value(130))
                .andExpect(jsonPath("$.summary.refundedStars").value(35))
                .andExpect(jsonPath("$.summary.netStars").value(95))
                .andExpect(jsonPath("$.summary.subscriptions").value(3))
                .andExpect(jsonPath("$.summary.activeSubscriptions").value(1))
                .andExpect(jsonPath("$.summary.refunds").value(3))
                .andExpect(jsonPath("$.summary.paidToday").value(5))
                .andExpect(jsonPath("$.summary.freeToday").value(4))
                .andExpect(jsonPath("$.summary.prepaidCredits").value(13))
                .andExpect(jsonPath("$.summary.prepaidReserveUsd").value("0.06"))
                .andExpect(jsonPath("$.orders.totalPages").value(2))
                .andExpect(jsonPath("$.orders.totalElements").value(3))
                .andExpect(jsonPath("$.orders.content.length()").value(2))
                .andExpect(jsonPath("$.orders.content[0].owner").value(42))
                .andExpect(jsonPath("$.orders.content[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.orders.content[0].id").value(ACTIVE))
                .andExpect(jsonPath("$.orders.content[1].status").value("REFUNDED"))
                .andReturn();
        assertThat(result.getResponse().getContentAsString())
                .doesNotContain("invoice", "charge", "check-", "routes", "payload", "RECAP_STARS_CONFIG");
        mvc.perform(get(API).param("page", "1").param("size", "2").with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.orders.content.length()").value(1))
                .andExpect(jsonPath("$.orders.content[0].status").value("EXPIRED"));
        for (String query : new String[]{"?page=-1", "?size=0", "?size=101"}) {
            mvc.perform(get(API + query).with(user(DashboardTestUsers.admin()))).andExpect(status().isBadRequest());
        }
    }

    @Test
    void futurePassAloneDoesNotHideFreeAllowance() throws Exception {
        db.update("UPDATE recap_orders SET owner=99,expires=unixepoch()+2592500 WHERE admin_ref=?", EXPIRED);
        mvc.perform(get(API + "/account?owner=99").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.remainingFree").value(10));
    }

    @Test
    void queuedPassCountsAsPaidButCannotReceiveCreditsBeforeActivation() throws Exception {
        db.update("UPDATE recap_orders SET owner=42,expires=unixepoch()+2592500 WHERE admin_ref=?", EXPIRED);
        mvc.perform(get(API).with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.summary.activeSubscriptions").value(1))
                .andExpect(jsonPath("$.summary.netStars").value(95))
                .andExpect(jsonPath("$.orders.content[0].status").value("QUEUED"))
                .andExpect(jsonPath("$.orders.content[1].status").value("ACTIVE"));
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
        mvc.perform(get(API + "/account?owner=42").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.spentCredits").value(12))
                .andExpect(jsonPath("$.spentFree").value(1)).andExpect(jsonPath("$.remainingCredits").value(1))
                .andExpect(jsonPath("$.remainingFree").value(9));
        mvc.perform(get(API + "/account?owner=99").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.remainingFree").value(10))
                .andExpect(jsonPath("$.spentFree").value(0)).andExpect(jsonPath("$.remainingCredits").value(0));
        mvc.perform(get(API + "/account?owner=0").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isBadRequest());
    }

    @Test
    void accountKeepsFreeAllowanceWithPaidAndGiftAndSeparatesLegacyBuckets() throws Exception {
        db.update("INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id) "
                + "VALUES('gift-account',42,unixepoch()+500,5,4,'plus')");
        db.update("INSERT INTO recap_overrides VALUES(42,'free',15)");
        mvc.perform(get(API + "/account?owner=42").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.remainingFree").value(15))
                .andExpect(jsonPath("$.remainingCredits").value(1))
                .andExpect(jsonPath("$.legacyBlocksOtherCredits").value(true));
        db.update("UPDATE recap_orders SET plan_id='plus' WHERE owner=42");
        mvc.perform(get(API + "/account?owner=42").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.remainingFree").value(15))
                .andExpect(jsonPath("$.remainingCredits").value(5))
                .andExpect(jsonPath("$.legacyBlocksOtherCredits").value(false));
        db.update("INSERT INTO recap_free(owner,quota,remaining,expires) VALUES(42,10,3,unixepoch()+500)");
        mvc.perform(get(API + "/account?owner=42").with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.remainingFree").value(3));
        db.update("UPDATE recap_free SET expires=unixepoch()-1 WHERE owner=42");
        mvc.perform(get(API + "/account?owner=42").with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.remainingFree").value(15));
    }

    @Test
    void changingFreeAccessKeepsSalesAndTheStoredAllowance() throws Exception {
        db.update("INSERT INTO recap_free VALUES(77,unixepoch()+500,10,4)");
        postJson(API + "/plans/free", "{\"price\":0,\"quota\":10,\"enabled\":false,\"revision\":1}")
                .andExpect(status().isNoContent());
        mvc.perform(get(API + "/account?owner=77").with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.remainingFree").value(0));
        assertThat(db.queryForObject("SELECT paused FROM recap_sales", Integer.class)).isZero();
        postJson(API + "/plans/free", "{\"price\":0,\"quota\":10,\"enabled\":true,\"revision\":2}")
                .andExpect(status().isNoContent());
        mvc.perform(get(API + "/account?owner=77").with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.remainingFree").value(4));
        db.update("UPDATE recap_plans SET enabled=0 WHERE price>100");
        postJson(API + "/plans/start", "{\"price\":100,\"quota\":100,\"enabled\":false,\"revision\":1}")
                .andExpect(status().isNoContent());
        assertThat(db.queryForObject("SELECT paused FROM recap_sales", Integer.class)).isOne();
    }

    @Test
    void salesCannotOpenWithoutAnEnabledPaidPlan() throws Exception {
        db.update("UPDATE recap_sales SET paused=1");
        db.update("UPDATE recap_plans SET enabled=0 WHERE price>0");
        postJson(API + "/sales", "{\"paused\":false}").andExpect(status().isConflict());
        mvc.perform(get(API).with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.summary.salesPaused").value(true))
                .andExpect(jsonPath("$.summary.hasPaidPlans").value(false));
    }

    @Test
    void pauseAndResumeOnlyChangeNewSales() throws Exception {
        for (boolean pause : new boolean[]{true, true, false}) {
            mvc.perform(post(API + "/sales").with(csrf()).with(user(DashboardTestUsers.admin()))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"paused\":" + pause + "}"))
                    .andExpect(status().isNoContent());
            mvc.perform(get(API).with(user(DashboardTestUsers.admin())))
                    .andExpect(jsonPath("$.summary.salesPaused").value(pause))
                    .andExpect(jsonPath("$.orders.content[0].remaining").value(1));
        }
        for (String invalid : new String[]{"{", "{}", "{\"paused\":\"true\"}", "{\"paused\":true,\"price\":0}"}) {
            mvc.perform(post(API + "/sales").with(csrf()).with(user(DashboardTestUsers.admin()))
                    .contentType(MediaType.APPLICATION_JSON).content(invalid)).andExpect(status().isBadRequest());
        }
    }

    @Test
    void compensationCannotReplayAfterSpendingAndIsCappedForEachPurchasedTerm() throws Exception {
        for (String id : new String[]{EXPIRED, REFUND, "d".repeat(32), "e".repeat(32)}) {
            compensate(id, id.equals(EXPIRED) ? 3 : id.equals(REFUND) ? 4 : 6, 0, 409);
        }
        for (String invalid : new String[]{"{}", "{\"remaining\":false,\"version\":0}",
                "{\"remaining\":1,\"version\":null}"}) {
            mvc.perform(post(API + "/" + ACTIVE + "/compensate").with(csrf()).with(user(DashboardTestUsers.admin()))
                    .contentType(MediaType.APPLICATION_JSON).content(invalid)).andExpect(status().isBadRequest());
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
        mvc.perform(get(API).with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.orders.content[0].version").value(5))
                .andExpect(jsonPath("$.orders.content[0].compensations").value(5))
                .andExpect(jsonPath("$.summary.paidToday").value(5));
    }

    @Test
    void addingBalanceDoesNotRepricePaidPeriod() {
        long expires = db.queryForObject("SELECT expires FROM recap_orders WHERE admin_ref=?", Long.class, ACTIVE);
        var change = new StarsAdminController.BalanceChange(42, "paid", "legacy", expires, null, ACTIVE, "add", 100, 1, "extra");
        assertThat(controller.balance(DashboardTestUsers.admin(), change).getStatusCode().value()).isEqualTo(204);
        assertThat(db.queryForObject("SELECT quota FROM recap_orders WHERE admin_ref=?", Integer.class, ACTIVE)).isEqualTo(6);
    }

    private void compensate(String id, int remaining, int version, int expected) throws Exception {
        mvc.perform(post(API + "/" + id + "/compensate").with(user(DashboardTestUsers.admin())).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"remaining\":" + remaining + ",\"version\":" + version + "}"))
                .andExpect(status().is(expected));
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
        mvc.perform(get(API+"/rights").param("owner","72").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].remaining").value(15))
                .andExpect(jsonPath("$.content[0].expires").value(0));
        postJson(API+"/balance", """
                {"owner":72,"source":"free","operation":"add","amount":2,"expectedRemaining":15,
                 "expires":0,"reason":"compensation"}
                """).andExpect(status().isNoContent());
        assertThat(db.queryForObject("SELECT remaining FROM recap_free WHERE owner=72 AND expires=0", Integer.class))
                .isEqualTo(17);
    }

    @Test
    void coversUnfilteredRightsUsageAndDisabledVaultConfiguration() throws Exception {
        mvc.perform(get(API + "/rights").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        mvc.perform(get(API + "/usage").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(7));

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
                .andExpect(status().isNoContent());
        postJson(API + "/override", "{\"owner\":42,\"planId\":\"plus\",\"quota\":888,\"reset\":false,\"reason\":\"revised override\"}")
                .andExpect(status().isNoContent());
        assertThat(db.queryForObject("SELECT quota FROM recap_overrides WHERE owner=42 AND plan_id='plus'", Integer.class))
                .isEqualTo(888);
        assertThat(db.queryForObject("SELECT delta FROM recap_usage WHERE kind='override_set' AND reason='revised override'", Integer.class))
                .isEqualTo(111);

        postJson(API + "/plans/start", "{\"price\":100,\"quota\":100,\"enabled\":false,\"revision\":1,\"reason\":\"pause plan\"}")
                .andExpect(status().isNoContent());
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
            postJson(API + "/refund", body).andExpect(status().isBadRequest());
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_refund_approvals", Integer.class)).isZero();
    }

    @Test
    void rejectsBlankOrOversizedPlanIdsAndOutOfRangeEntitlements() throws Exception {
        for (String id : new String[]{"", "x".repeat(41)}) {
            postJson(API + "/balance", """
                    {"owner":42,"source":"paid","planId":"%s","expires":0,"operation":"add",
                     "amount":1,"expectedRemaining":0,"reason":"test"}
                    """.formatted(id)).andExpect(status().isBadRequest());
            postJson(API + "/override", """
                    {"owner":42,"planId":"%s","quota":10,"reset":false,"reason":"test"}
                    """.formatted(id)).andExpect(status().isBadRequest());
        }
        postJson(API + "/override", """
                {"owner":42,"planId":"plus","quota":10001,"reset":false,"reason":"test"}
                """).andExpect(status().isBadRequest());
        for (int[] pair : new int[][]{{0, 7}, {10001, 7}, {10, 0}, {10, 3651}}) {
            postJson(API + "/gift", """
                    {"owner":42,"planId":"plus","quota":%d,"days":%d,"reason":"test"}
                    """.formatted(pair[0], pair[1])).andExpect(status().isBadRequest());
        }
    }

    @Test
    void missingSalesSwitchAndSkippedWritesReportConflict() throws Exception {
        db.update("DELETE FROM recap_sales");
        postJson(API + "/sales", "{\"paused\":true}").andExpect(status().isConflict());

        // Simulate a write that lost the race after the controller read the original row.
        db.execute("CREATE TEMP TRIGGER skip_plan BEFORE UPDATE ON recap_plans BEGIN SELECT RAISE(IGNORE); END");
        db.execute("CREATE TEMP TRIGGER skip_gift BEFORE INSERT ON recap_grants BEGIN SELECT RAISE(IGNORE); END");
        db.execute("CREATE TEMP TRIGGER skip_free BEFORE INSERT ON recap_free BEGIN SELECT RAISE(IGNORE); END");
        postJson(API + "/plans/start", """
                {"price":105,"quota":100,"enabled":true,"revision":1,"reason":"price review"}
                """).andExpect(status().isConflict());
        postJson(API + "/gift", """
                {"owner":42,"planId":"plus","quota":20,"days":7,"reason":"welcome"}
                """).andExpect(status().isConflict());
        postJson(API + "/balance", """
                {"owner":712,"source":"free","operation":"add","amount":2,"expectedRemaining":0,"reason":"support"}
                """).andExpect(status().isConflict());
    }

    @Test
    void canRestoreDisabledPlanAndCreditDepletedFreeBalance() throws Exception {
        db.update("UPDATE recap_plans SET enabled=0 WHERE id='start'");
        postJson(API + "/plans/start", """
                {"price":105,"quota":100,"enabled":true,"revision":1,"reason":"restore"}
                """).andExpect(status().isNoContent());
        db.update("INSERT INTO recap_free(owner,expires,quota,remaining) VALUES(712,0,10,0)");
        postJson(API + "/balance", """
                {"owner":712,"source":"free","operation":"add","amount":2,"expectedRemaining":0,"reason":"support"}
                """).andExpect(status().isNoContent());
        assertThat(db.queryForObject("SELECT remaining FROM recap_free WHERE owner=712", Integer.class)).isEqualTo(2);
    }

    @Test
    void temporaryPremiumCannotBeSubmittedAsAStarPayment() throws Exception {
        postJson(API + "/gift", """
                {"owner":92801,"planId":"plus","quota":320,"days":3,"reason":"gift"}
                """).andExpect(status().isNoContent());
        mvc.perform(get(API + "/rights").param("owner", "92801").with(user(DashboardTestUsers.admin())))
                .andExpect(jsonPath("$.content[0].temporaryPremium").value(true))
                .andExpect(jsonPath("$.content[0].lifetimePremium").value(false));
        String id = db.queryForObject("SELECT id FROM recap_grants WHERE owner=92801 AND full_history=1", String.class);
        postJson(API + "/refund", """
                {"owner":92801,"price":300,"charge":"%s"}
                """.formatted(id)).andExpect(status().isConflict());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_refund_approvals WHERE owner=92801",Integer.class)).isZero();
        postJson(API + "/gift", """
                {"owner":92801,"planId":"free","quota":10,"days":3,"reason":"gift"}
                """).andExpect(status().isBadRequest());
    }

    @Test
    void freeCannotExceedAnyOfferedPaidScheduleAllowance() throws Exception {
        postJson(API + "/plans/free", """
                {"price":0,"quota":10,"enabled":true,"revision":1,"scheduleLimit":10,"reason":"limits"}
                """).andExpect(status().isBadRequest());
        db.update("UPDATE recap_plans SET schedule_limit=4 WHERE id='free'");
        postJson(API + "/plans/start", """
                {"price":100,"quota":100,"enabled":true,"revision":1,"scheduleLimit":3,"reason":"limits"}
                """).andExpect(status().isBadRequest());
    }

    @Test
    void enabledScheduleLimitsFollowEditedPricesInBothDirections() throws Exception {
        for (String change : new String[]{"100,21", "300,5"}) {
            String[] fields = change.split(",");
            postJson(API + "/plans/start", """
                    {"price":%s,"quota":100,"enabled":true,"revision":1,"scheduleLimit":%s}
                    """.formatted(fields[0], fields[1])).andExpect(status().isBadRequest());
        }
        postJson(API + "/plans/start", """
                {"price":300,"quota":100,"enabled":false,"revision":1,"scheduleLimit":5}
                """).andExpect(status().isNoContent());
        postJson(API + "/plans/start", """
                {"price":300,"quota":100,"enabled":true,"revision":2,"scheduleLimit":5}
                """).andExpect(status().isBadRequest());
        postJson(API + "/plans/start", """
                {"price":300,"quota":100,"enabled":true,"revision":2,"scheduleLimit":20}
                """).andExpect(status().isNoContent());
    }
}
