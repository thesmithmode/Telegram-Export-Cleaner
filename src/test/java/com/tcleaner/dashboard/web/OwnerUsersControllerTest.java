package com.tcleaner.dashboard.web;

import org.junit.jupiter.api.extension.RegisterExtension;
import com.tcleaner.dashboard.DashboardHttp;
import com.tcleaner.dashboard.DashboardHttpTest;
import com.tcleaner.dashboard.DashboardDatabase;
import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.service.stats.PeriodResolver;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@DashboardHttpTest
class OwnerUsersControllerTest {
    @RegisterExtension final DashboardHttp http = new DashboardHttp();
    @RegisterExtension final DashboardDatabase database = new DashboardDatabase();
    @Autowired JdbcTemplate db;

    @Test
    void bindsBothLimitedPeriodBoundsAndNoPeriodBoundsForAll() {
        var capturedSql = new AtomicReference<String>();
        var capturedArgs = new AtomicReference<Object[]>();
        JdbcTemplate capturingDb = new JdbcTemplate(db.getDataSource()) {
            @Override
            public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> mapper, Object... args) {
                if (sql.contains("last_seen_utc FROM summary")) {
                    capturedSql.set(sql);
                    capturedArgs.set(args.clone());
                }
                return super.query(sql, mapper, args);
            }
        };
        var controller = new OwnerUsersController(capturingDb, new PeriodResolver());
        var admin = DashboardTestUsers.admin();
        controller.users(admin, 0, 50, "status", "asc", "custom", "",
                LocalDate.parse("2026-04-14"), LocalDate.parse("2026-04-15"));
        assertThat(capturedSql.get()).contains("started_at >= ? AND started_at <= ?");
        assertThat(capturedSql.get()).doesNotContain("started_at >= '2026-04-14'");
        assertThat(capturedArgs.get()).containsExactly("2026-04-14", "2026-04-15T23:59:59Z", "", "", 50, 0L);

        controller.users(admin, 0, 50, "status", "asc", "all", "", null, null);
        assertThat(capturedSql.get()).doesNotContain("started_at >= ?").doesNotContain("started_at <= ?");
        assertThat(capturedArgs.get()).containsExactly("", "", 50, 0L);
    }

    @Test
    void showsConcurrentRightsAndSortsByFirstActiveExpiryBeforePaging() throws Exception {
        db.update("""
                INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen)
                VALUES(9911,'TestUser9912','2025-01-01','2025-01-01'),(9912,'TestTwo','2025-01-01','2025-01-01')
                """);
        db.update("INSERT INTO export_premium(owner,actor,god_mode,history_access) VALUES(9911,'admin',0,1)");
        long now = java.time.Instant.now().getEpochSecond();
        db.update("""
                INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id,revoked,full_history)
                VALUES('first',9911,?,2,2,'plus',0,0),('second',9911,?,2,0,'plus',0,1),
                      ('ended',9912,1,2,0,'start',0,1),('cancelled',9912,?,2,2,'start',1,1),
                      ('comp',9911,?,2,1,'compensation',0,0)
                """, now+800,now+1600,now+90,now+400);
        db.update("""
                INSERT INTO recap_orders(id,admin_ref,owner,price,quota,max_bytes,created,remaining,charge,expires)
                VALUES('p1','p1',9911,10,10,100,1,1,'p1',?),('future','future',9912,10,10,100,1,1,'future',?)
                """,now+1000,now+3000000);
        var owner = DashboardTestUsers.admin();
        for (String direction : new String[]{"asc","desc"}) {
            http.as(owner).get()
                    .uri("/dashboard/api/stars/users?sort={p0}&direction={p1}&q={p2}&size={p3}", "expiry", direction, "@TEST", "1")
                    .exchange().expectStatus().isOk()
                    .expectBody().jsonPath("$.totalElements").isEqualTo(2).jsonPath("$.content[0].owner").isEqualTo(9911)
                    .jsonPath("$.content[0].lifetimeHistory").isEqualTo(true)
                    .jsonPath("$.content[0].nextExpiry").isEqualTo(now+400)
                    .jsonPath("$.content[0].paidUntil").isEqualTo(now+1000)
                    .jsonPath("$.content[0].giftUntil").isEqualTo(now+800)
                    .jsonPath("$.content[0].historyUntil").isEqualTo(now+1600);
        }
        http.as(owner).get().uri("/dashboard/api/stars/users?q={p0}", "9912").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.totalElements").isEqualTo(1)
                .jsonPath("$.content[0].owner").isEqualTo(9912)
                .jsonPath("$.content[0].nextExpiry").doesNotExist();
        http.as(owner).get().uri("/dashboard/api/stars/users?q={p0}", "@9912").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.totalElements").isEqualTo(1)
                .jsonPath("$.content[0].owner").isEqualTo(9911);
    }

    @Test
    void unknownLegacyExpiryDoesNotBreakTheUserCardOrGrantAccess() throws Exception {
        db.update("""
                INSERT INTO recap_orders(id,admin_ref,owner,price,quota,max_bytes,created,remaining,charge,expires)
                VALUES ('no-end','no-end',9913,10,10,100,1,1,'no-end',NULL)
                """);
        http.as(DashboardTestUsers.admin()).get().uri("/dashboard/api/stars/users/9913").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.user.status").isEqualTo("free")
                .jsonPath("$.purchases[0].id").isEqualTo("no-end")
                .jsonPath("$.purchases[0].expires").doesNotExist();
    }

    @Test
    void separatesContractsAndGiftsAndProtectsFinancialData() throws Exception {
        db.update("""
                INSERT INTO recap_orders(id,admin_ref,owner,price,quota,max_bytes,created,remaining,charge,contract_charge,expires)
                VALUES ('x1','u1',8881,10,100,10,1,80,'c1','c1',unixepoch()+100),
                       ('x2','u2',8881,10,100,10,2,80,'c2','c1',unixepoch()+100),
                       ('x3','u3',8881,10,100,10,3,80,'c3','c1',unixepoch()+100),
                       ('x4','u4',8881,10,100,10,4,80,'c4','c4',unixepoch()+100)
                """);
        db.update("INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id) VALUES('g1',8881,unixepoch()+100,10,9,'start')");
        http.as(DashboardTestUsers.admin()).get().uri("/dashboard/api/stars/users/8881").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.counts.firstPurchases").isEqualTo(1)
                .jsonPath("$.counts.repeatPurchases").isEqualTo(1)
                .jsonPath("$.counts.renewals").isEqualTo(2).jsonPath("$.counts.gifts").isEqualTo(1);
        http.as(DashboardTestUsers.user("other", 8882)).get().uri("/dashboard/api/stars/users/8881")
                .exchange()
                .expectStatus().isForbidden();
    }
    @Test
    void sortsBeforePaginationAcrossAllUsers() throws Exception {
        db.update("""
                WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<205)
                INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen)
                SELECT 10000+i, printf('user%03d',206-i), '2020-01-01', '2020-01-01' FROM n
                """);
        http.as(DashboardTestUsers.admin()).get()
                .uri("/dashboard/api/stars/users?sort={p0}&size={p1}", "name", "1").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.content[0].owner").isEqualTo(10205);
    }

    @Test
    void sortsUsernameIndependentlyOfDisplayNameBeforePaging() throws Exception {
        db.update("""
                INSERT INTO bot_users(bot_user_id,username,display_name,first_seen,last_seen)
                VALUES (9110,'Zulu','Alice','2020-01-01','2020-01-01'),
                       (9111,'alpha','Bob','2020-01-01','2020-01-01')
                """);
        for (String direction : new String[]{"asc", "desc"}) {
            http.as(DashboardTestUsers.admin()).get()
                    .uri("/dashboard/api/stars/users?sort={p0}&direction={p1}&size={p2}", "username", direction, "1")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody().jsonPath("$.content[0].owner").isEqualTo(direction.equals("asc") ? 9111 : 9110);
        }
    }

    @Test
    void legacyInvoiceTimestampIsNotPresentedAsPurchaseDate() throws Exception {
        db.update("""
                INSERT INTO recap_orders(id,admin_ref,owner,price,quota,max_bytes,created,remaining,charge,expires)
                VALUES ('legacy-date','legacy-date',8883,10,100,10,1,80,'legacy-charge',unixepoch()+100)
                """);
        http.as(DashboardTestUsers.admin()).get().uri("/dashboard/api/stars/users/8883").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.user.firstPurchase").doesNotExist()
                .jsonPath("$.counts.firstPurchases").isEqualTo(0)
                .jsonPath("$.counts.repeatPurchases").isEqualTo(0)
                .jsonPath("$.counts.unknownPayments").isEqualTo(1);
    }

    @Test
    void knownPurchaseAfterLegacyPaymentIsRepeat() throws Exception {
        db.update("""
                INSERT INTO recap_orders(id,admin_ref,owner,price,quota,max_bytes,created,remaining,charge,contract_charge,expires)
                VALUES ('old','old',8885,10,100,10,1,80,'old-charge',NULL,100),
                       ('new','new',8885,10,100,10,2,80,'new-charge','new-charge',100)
                """);
        http.as(DashboardTestUsers.admin()).get().uri("/dashboard/api/stars/users/8885").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.counts.firstPurchases").isEqualTo(0)
                .jsonPath("$.counts.repeatPurchases").isEqualTo(1)
                .jsonPath("$.counts.unknownPayments").isEqualTo(1);
    }

    @Test
    void compensationIsNotGiftOrGiftStatus() throws Exception {
        db.update("INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id) "
                + "VALUES('comp-test',8884,unixepoch()+100,10,9,'compensation')");
        http.as(DashboardTestUsers.admin()).get().uri("/dashboard/api/stars/users/8884").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.user.status").isEqualTo("free")
                .jsonPath("$.counts.gifts").isEqualTo(0)
                .jsonPath("$.gifts.length()").isEqualTo(0)
                .jsonPath("$.compensations[0].remaining").isEqualTo(9);
    }

    @Test
    void statusUsesActiveRightsAndPaidPrecedesGift() throws Exception {
        db.update("""
                INSERT INTO recap_orders(id,admin_ref,owner,price,quota,max_bytes,created,remaining,charge,contract_charge,expires)
                VALUES ('active','active',8890,10,100,10,1,80,'active','active',unixepoch()+1000),
                       ('expired','expired',8891,10,100,10,1,80,'expired','expired',1)
                """);
        db.update("""
                INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id,revoked,full_history)
                VALUES ('overlap',8890,unixepoch()+1000,10,9,'start',0,1),
                       ('gift',8891,unixepoch()+1000,10,9,'start',0,1),
                       ('revoked',8892,unixepoch()+1000,10,9,'start',1,1)
                """);
        for (long id : new long[]{8890,8891,8892}) {
            String expected = id == 8890 ? "paid" : id == 8891 ? "gift" : "free";
            http.as(DashboardTestUsers.admin()).get().uri("/dashboard/api/stars/users/" + id).exchange()
                    .expectStatus().isOk().expectBody().jsonPath("$.user.status").isEqualTo(expected)
                    .jsonPath("$.modernRights").isEqualTo(true).jsonPath("$.historyAccess").isEqualTo(false);
        }
    }

    @Test
    void readsGodModeFromViewWhenAvailable() throws Exception {
        db.update("INSERT INTO export_premium(owner,actor,god_mode,history_access) VALUES(99999,'test',1,0)");
        http.as(DashboardTestUsers.admin()).get().uri("/dashboard/api/stars/users/99999").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.user.status").isEqualTo("god");
    }

    @Test
    void validatesOwnerAndPageBeforeReadingFinancialData() {
        var controller = new OwnerUsersController(db, null);
        var admin = DashboardTestUsers.admin();
        for (var principal : new com.tcleaner.dashboard.auth.DashboardUserDetails[]{
                null, DashboardTestUsers.user("other", 9120)}) {
            org.junit.jupiter.api.Assertions.assertThrows(org.springframework.security.access.AccessDeniedException.class,
                    () -> controller.detail(principal, 9120));
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> controller.detail(admin, 0));
        for (int[] values : new int[][]{{-1, 20}, {0, 0}, {0, 101}}) {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> controller.users(admin, values[0], values[1], "status", "asc", "all", "", null, null));
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> controller.users(admin, 0, 1, "name", "unknown", "all", "", null, null));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> controller.users(admin, 0, 1, "unlisted", "asc", "all", "", null, null));
        var empty = controller.detail(admin, 9120);
        org.junit.jupiter.api.Assertions.assertEquals(9120, empty.user().owner());
        org.junit.jupiter.api.Assertions.assertTrue(empty.purchases().isEmpty());
    }

    @Test
    void ownerReportUsesUnambiguousInstantsForLifetimeAndFilteredActivity() throws Exception {
        db.update("""
                INSERT INTO bot_users(bot_user_id, first_seen, last_seen)
                VALUES (9112, '2026-04-14', '2026-04-14 23:45:01.123')
                """);
        db.update("INSERT INTO chats(id,canonical_chat_id,chat_id_raw,first_seen,last_seen)"
                + " VALUES(9112,'sample','sample','2026-04-14','2026-04-14')");
        db.update("INSERT INTO export_events(task_id,bot_user_id,chat_ref_id,started_at,status)"
                + " VALUES('example-event',9112,9112,'2026-04-14 19:30:05.001','COMPLETED')");
        var owner = DashboardTestUsers.admin();
        http.as(owner).get().uri("/dashboard/api/stars/users/9112").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.user.lastSeen").isEqualTo("2026-04-14T23:45:01.123Z");
        http.as(owner).get()
                .uri("/dashboard/api/stars/users?period={p0}&from={p1}&to={p2}", "custom", "2026-04-14", "2026-04-14")
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.content[0].lastSeen").isEqualTo("2026-04-14T19:30:05.001Z");
        http.as(owner).get()
                .uri("/dashboard/api/stars/users?period={p0}&from={p1}&to={p2}", "custom", "2026-04-13", "2026-04-13")
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.content[0].lastSeen").isEmpty();
    }

    @Test
    void allSortOptionsUseFilteredExportStatsWithoutLosingSubscriptionStatus() throws Exception {
        db.update("""
                INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen,total_exports)
                VALUES (9110,'aaa','2020-01-01','2020-01-01',99),(9111,'bbb','2020-01-01','2020-01-02',1)
                """);
        db.update("INSERT INTO export_premium(owner,actor,god_mode,history_access) VALUES(9111,'test',0,1)");
        for (String sort : new String[]{"status","name","owner","start","renewals","exports","messages","bytes","lastSeen"}) {
            boolean historyFirst = java.util.Set.of("status", "name", "owner").contains(sort);
            http.as(DashboardTestUsers.admin()).get()
                    .uri("/dashboard/api/stars/users?sort={p0}&period={p1}&direction={p2}&size={p3}", sort, "day", "desc", "1")
                    .exchange()
                    .expectStatus().isOk().expectBody().jsonPath("$.content[0].owner").isEqualTo(historyFirst ? 9111 : 9110)
                    .jsonPath("$.content[0].status").isEqualTo(historyFirst ? "history" : "free")
                    .jsonPath("$.content[0].totalExports").isEqualTo(0);
        }
        http.as(DashboardTestUsers.admin()).get()
                .uri("/dashboard/api/stars/users?sort={p0}&direction={p1}", "exports", "desc")
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.content[0].totalExports").isEqualTo(99);
    }
}
