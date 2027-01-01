package com.tcleaner.dashboard.auth.telegram;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

@TestConfiguration
public class MiniAppLoginConfig {
    private static final String LOGIN_KEY = UUID.randomUUID().toString();

    @Bean
    @Primary
    TelegramMiniAppAuthVerifier loginVerifier() {
        return new TelegramMiniAppAuthVerifier(LOGIN_KEY, Clock.systemUTC());
    }

    public static String ownerInitData() throws Exception {
        return TelegramAuthTestUtils.buildMiniAppInitData(
                LOGIN_KEY, 999L, "Owner", null, Instant.now().getEpochSecond());
    }
}
