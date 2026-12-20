package com.tcleaner.dashboard.web;

import com.tcleaner.core.TelegramExporter;
import com.tcleaner.dashboard.DashboardTestUsers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class OwnerUsersControllerTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @MockitoBean TelegramExporter exporter;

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
        mvc.perform(get("/dashboard/api/stars/users/8881").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.counts.firstPurchases").value(1))
                .andExpect(jsonPath("$.counts.repeatPurchases").value(1))
                .andExpect(jsonPath("$.counts.renewals").value(2)).andExpect(jsonPath("$.counts.gifts").value(1));
        mvc.perform(get("/dashboard/api/stars/users/8881").with(user(DashboardTestUsers.user("other", 8882))))
                .andExpect(status().isForbidden());
    }
    @Test
    void sortsBeforePaginationAcrossAllUsers() throws Exception {
        db.update("""
                WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<205)
                INSERT INTO bot_users(bot_user_id,username,first_seen,last_seen)
                SELECT 10000+i, printf('user%03d',206-i), '2020-01-01', '2020-01-01' FROM n
                """);
        mvc.perform(get("/dashboard/api/stars/users").param("sort", "name").param("size", "1")
                .with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].owner").value(10205));
    }

    @Test
    void legacyInvoiceTimestampIsNotPresentedAsPurchaseDate() throws Exception {
        db.update("""
                INSERT INTO recap_orders(id,admin_ref,owner,price,quota,max_bytes,created,remaining,charge,expires)
                VALUES ('legacy-date','legacy-date',8883,10,100,10,1,80,'legacy-charge',unixepoch()+100)
                """);
        mvc.perform(get("/dashboard/api/stars/users/8883").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user.firstPurchase").doesNotExist());
    }

    @Test
    void compensationIsNotGiftOrGiftStatus() throws Exception {
        db.update("INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id) "
                + "VALUES('comp-test',8884,unixepoch()+100,10,9,'compensation')");
        mvc.perform(get("/dashboard/api/stars/users/8884").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user.status").value("free"))
                .andExpect(jsonPath("$.counts.gifts").value(0))
                .andExpect(jsonPath("$.gifts.length()").value(0))
                .andExpect(jsonPath("$.compensations[0].remaining").value(9));
    }

    @Test
    void readsGodModeFromViewWhenAvailable() throws Exception {
        db.execute("ALTER TABLE export_premium ADD COLUMN history_access INTEGER NOT NULL DEFAULT 1");
        db.execute("CREATE VIEW god_mode AS SELECT 99999 AS owner");
        mvc.perform(get("/dashboard/api/stars/users/99999").with(user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user.status").value("god"));
        db.execute("DROP VIEW god_mode");
    }

}
