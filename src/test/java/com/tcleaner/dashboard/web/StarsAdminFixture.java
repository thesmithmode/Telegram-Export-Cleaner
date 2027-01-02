package com.tcleaner.dashboard.web;

import org.junit.jupiter.api.extension.RegisterExtension;
import com.tcleaner.dashboard.DashboardHttp;
import com.tcleaner.dashboard.DashboardHttpTest;
import com.tcleaner.dashboard.DashboardDatabase;
import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;


import static org.assertj.core.api.Assertions.assertThat;

@DashboardHttpTest
@org.springframework.test.context.TestPropertySource(properties = {"ai.analysis-enabled=true", "ai.master-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "RECAP_OPENAI_API_KEY=synthetic"})
abstract class StarsAdminFixture {
    static final String API = "/dashboard/api/stars";
    static final String ACTIVE = "a".repeat(32);
    static final String EXPIRED = "b".repeat(32);
    static final String REFUND = "c".repeat(32);
    @RegisterExtension final DashboardHttp http = new DashboardHttp();
    @RegisterExtension final DashboardDatabase database = new DashboardDatabase();
    @Autowired JdbcTemplate db;
    @Autowired StarsAdminController controller;
    @Autowired SubscriptionService subscriptions;

    static final StarsAdminController.LedgerFilter ALL =
            new StarsAdminController.LedgerFilter(null, null, null, null, null, null, null);

    @BeforeEach
    void seed() {
        assertThat(db.queryForList("""
                SELECT name FROM sqlite_temp_master WHERE type='trigger'
                AND name IN ('skip_plan','skip_free','skip_gift')
                """, String.class)).isEmpty();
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

    final org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec postJson(String endpoint, String body) throws Exception {
        return http.withCsrf(DashboardTestUsers.admin()).post().uri(endpoint)
                .contentType(MediaType.APPLICATION_JSON).body(body).exchange();
    }
}
