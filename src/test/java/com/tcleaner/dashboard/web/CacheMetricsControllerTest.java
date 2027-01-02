package com.tcleaner.dashboard.web;

import com.tcleaner.dashboard.DashboardDatabase;
import com.tcleaner.dashboard.DashboardHttp;
import com.tcleaner.dashboard.DashboardHttpTest;
import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.service.cache.CacheMetricsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;
import java.util.List;

@DashboardHttpTest
@DisplayName("CacheMetricsController")
class CacheMetricsControllerTest {
    private static final String API = "/dashboard/api/admin/cache-metrics";

    @RegisterExtension final DashboardHttp http = new DashboardHttp();
    @RegisterExtension final DashboardDatabase database = new DashboardDatabase();
    @Autowired private StringRedisTemplate redis;
    @Autowired private ChatRepository chats;

    @AfterEach
    void cleanup() {
        redis.delete(List.of(CacheMetricsService.SNAPSHOT_KEY, "canonical:-1001", "canonical:-1001:type"));
    }

    @Test
    void adminSeesMetrics() {
        var now = Instant.now();
        chats.saveAndFlush(Chat.builder().canonicalChatId("-1001").chatIdRaw("-1001")
                .firstSeen(now).lastSeen(now).chatTitle("Test Chat").build());
        redis.opsForValue().set("canonical:-1001", "testchat");
        redis.opsForValue().set("canonical:-1001:type", "supergroup");
        redis.opsForValue().set(CacheMetricsService.SNAPSHOT_KEY, """
                {"used_bytes":1000000,"limit_bytes":10000000,"pct":10.0,"total_chats":3,
                 "total_messages":250,"generated_at":1700000000,
                 "top_chats":[{"chat_id":-1001,"msg_count":100,"size_bytes":500000,
                               "pct":50.0,"last_accessed":1700000000}],
                 "heatmap":{"hot":{"chat_count":2,"size_bytes":700000},
                            "warm":{"chat_count":1,"size_bytes":300000},
                            "cold":{"chat_count":0,"size_bytes":0}}}
                """);

        http.as(DashboardTestUsers.admin()).get().uri(API).exchange().expectStatus().isOk()
                .expectBody()
                .jsonPath("$.available").isEqualTo(true)
                .jsonPath("$.usedBytes").isEqualTo(1000000)
                .jsonPath("$.limitBytes").isEqualTo(10000000)
                .jsonPath("$.pct").isEqualTo(10.0)
                .jsonPath("$.totalChats").isEqualTo(3)
                .jsonPath("$.topChats[0].title").isEqualTo("Test Chat")
                .jsonPath("$.topChats[0].username").isEqualTo("testchat")
                .jsonPath("$.topChats[0].chatType").isEqualTo("supergroup")
                .jsonPath("$.heatmap[0].bucket").isEqualTo("hot")
                .jsonPath("$.chatTypeSegmentation.supergroup.chatCount").isEqualTo(1);
    }

    @Test
    void userForbidden() {
        http.as(DashboardTestUsers.user("alice", 1L)).get().uri(API).exchange().expectStatus().isForbidden();
    }

    @Test
    void anonymousRedirect() {
        http.anonymous().get().uri(API).exchange().expectStatus().isFound()
                .expectHeader().value("Location", url -> http.assertLocation("/dashboard/login", url));
    }

    @Test
    void adminNoSnapshot() {
        redis.delete(CacheMetricsService.SNAPSHOT_KEY);
        http.as(DashboardTestUsers.admin()).get().uri(API).exchange().expectStatus().isOk()
                .expectBody()
                .jsonPath("$.available").isEqualTo(false)
                .jsonPath("$.usedBytes").isEqualTo(0)
                .jsonPath("$.topChats").isEmpty();
    }
}
