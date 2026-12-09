package com.tcleaner.dashboard.auth.telegram;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MiniAppSettingsAuthTest {
    private static final String INIT_DATA = "auth_date=1700000000&user=%7B%22id%22%3A123%7D&hash=testhash";

    private StringRedisTemplate redis;
    private ValueOperations<String, String> values;
    private TelegramMiniAppAuthVerifier verifier;
    private MiniAppSettingsAuth auth;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        values = mock(ValueOperations.class);
        verifier = mock(TelegramMiniAppAuthVerifier.class);
        when(redis.opsForValue()).thenReturn(values);
        auth = new MiniAppSettingsAuth(verifier, redis);
    }

    @Test
    void exchangesFreshSignedInitDataForShortLivedOpaqueOwnerToken() {
        when(values.setIfAbsent(anyString(), eq("1"), any(Duration.class))).thenReturn(true);
        when(values.setIfAbsent(anyString(), eq("123"), any(Duration.class))).thenReturn(true);

        String token = auth.exchange(INIT_DATA);

        assertThat(token).matches("[A-Za-z0-9_-]{40,64}");
        when(values.get("tg:miniapp:ai:session:" + token)).thenReturn("123");
        assertThat(auth.owner(token)).isEqualTo(123);
        verify(verifier).verify(org.mockito.ArgumentMatchers.any(TelegramMiniAppLoginData.class));
    }

    @Test
    void rejectsReplayBeforeIssuingAnotherSession() {
        when(values.setIfAbsent(anyString(), eq("1"), any(Duration.class))).thenReturn(false);

        assertThatThrownBy(() -> auth.exchange(INIT_DATA)).isInstanceOf(MiniAppSettingsAuth.Unauthorized.class);
        verify(values, never()).setIfAbsent(anyString(), eq("123"), any(Duration.class));
    }

    @Test
    void rejectsMissingOrExpiredBearerToken() {
        assertThatThrownBy(() -> auth.owner("short")).isInstanceOf(MiniAppSettingsAuth.Unauthorized.class);
        when(values.get(anyString())).thenReturn(null);
        assertThatThrownBy(() -> auth.owner("A".repeat(43)))
                .isInstanceOf(MiniAppSettingsAuth.Unauthorized.class);
    }
}
