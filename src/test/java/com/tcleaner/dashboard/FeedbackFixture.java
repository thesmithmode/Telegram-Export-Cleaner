package com.tcleaner.dashboard;

import com.tcleaner.bot.BotI18n;
import com.tcleaner.bot.BotMessenger;
import com.tcleaner.bot.SupportMessages;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.service.FeedbackService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCache;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.meta.TelegramUrl;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Instant;

import static com.tcleaner.dashboard.config.CacheConfig.FEEDBACK_RATE_LIMIT;

public abstract class FeedbackFixture {
    @TestConfiguration(proxyBeanMethods = false)
    public static class OfflineTelegram {
        @Bean(destroyMethod = "close")
        Socket reservedPort() throws IOException {
            var socket = new Socket();
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            return socket;
        }

        @Bean
        BotMessenger messenger(Socket reservedPort) {
            var url = new TelegramUrl("http", "127.0.0.1", reservedPort.getLocalPort(), false);
            return new BotMessenger(new OkHttpTelegramClient("test-token", url), "test-token");
        }
    }

    @RegisterExtension final DashboardDatabase database = new DashboardDatabase();
    @Autowired protected FeedbackService feedback;
    @Autowired protected SupportMessages history;
    @Autowired protected BotUserRepository users;
    @Autowired protected CacheManager caches;
    @Autowired protected BotI18n i18n;
    @Autowired protected JdbcTemplate db;
    protected CaffeineCache limiter;

    @BeforeEach
    final void seedFeedback() {
        limiter = (CaffeineCache) caches.getCache(FEEDBACK_RATE_LIMIT);
        limiter.clear();
        saveUser(42, "alice", "Alice Doe", "en");
    }

    protected BotUser saveUser(long id, String username, String name, String language) {
        return users.save(BotUser.builder().botUserId(id).username(username).displayName(name)
                .language(language).firstSeen(Instant.now()).lastSeen(Instant.now())
                .totalExports(0).totalMessages(0L).totalBytes(0L).build());
    }
}
