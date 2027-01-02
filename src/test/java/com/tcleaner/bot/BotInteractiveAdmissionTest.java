package com.tcleaner.bot;

import okhttp3.EventListener;
import okhttp3.OkHttpClient;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.telegram.telegrambots.meta.TelegramUrl;
import org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BotInteractiveAdmissionTest extends ExportJobProducerRedisFixture {
    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 2})
    void checkoutSkipsRedisAndHttpWhenOnlyNetworkMarginRemains(int seconds) throws Exception {
        try (var proxy = new RedisReplyDropProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), UUID.randomUUID().toString(), true)) {
            var proxyFactory = proxyConnectionFactory(proxy);
            var template = new StringRedisTemplate(proxyFactory);
            template.afterPropertiesSet();
            var httpCalls = new AtomicInteger();
            var http = new OkHttpClient.Builder().eventListener(new EventListener() {
                @Override public void callStart(okhttp3.Call call) { httpCalls.incrementAndGet(); }
            }).build();
            try {
                try (var connection = proxyFactory.getConnection()) {
                    assertThat(connection.ping()).isEqualTo("PONG");
                }
                var telegram = new DeadlineTelegramClient(http, "synthetic",
                        new TelegramUrl("http", "127.0.0.1", 1, false));
                var messenger = new BotMessenger(telegram, "synthetic", template);
                var request = AnswerPreCheckoutQuery.builder().preCheckoutQueryId("query").ok(true).build();
                int before = proxy.commands();
                assertThrows(TelegramApiException.class,
                        () -> messenger.executeInteractive(request, Duration.ofSeconds(seconds)));
                assertThat(proxy.commands()).isEqualTo(before);
                assertThat(httpCalls).hasValue(0);
            } finally {
                proxyFactory.destroy();
                http.dispatcher().executorService().shutdown();
                http.connectionPool().evictAll();
            }
        }
    }
}
