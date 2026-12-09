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
import static org.mockito.Mockito.doThrow;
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

    @Test
    void rejectsMissingOversizedInvalidAndExpiredInitData() {
        assertThatThrownBy(() -> auth.exchange(null)).isInstanceOf(MiniAppSettingsAuth.Unauthorized.class);
        assertThatThrownBy(() -> auth.exchange("x".repeat(4097)))
                .isInstanceOf(MiniAppSettingsAuth.Unauthorized.class);
        verify(verifier, never()).verify(org.mockito.ArgumentMatchers.any(TelegramMiniAppLoginData.class));
        assertThatThrownBy(() -> auth.exchange("not-init-data"))
                .isInstanceOf(MiniAppSettingsAuth.Unauthorized.class);
        verify(verifier).verify(org.mockito.ArgumentMatchers.any(TelegramMiniAppLoginData.class));

        doThrow(new IllegalArgumentException("invalid signature"))
                .when(verifier).verify(org.mockito.ArgumentMatchers.any(TelegramMiniAppLoginData.class));
        assertThatThrownBy(() -> auth.exchange(INIT_DATA))
                .isInstanceOf(MiniAppSettingsAuth.Unauthorized.class);
        verify(values, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void rejectsNonpositiveTelegramUserAndBlankHashAfterVerification() {
        String noUser = "auth_date=1700000000&user=%7B%22id%22%3A0%7D&hash=testhash";
        assertThatThrownBy(() -> auth.exchange(noUser)).isInstanceOf(MiniAppSettingsAuth.Unauthorized.class);
        String blankHash = "auth_date=1700000000&user=%7B%22id%22%3A123%7D&hash=";
        assertThatThrownBy(() -> auth.exchange(blankHash)).isInstanceOf(MiniAppSettingsAuth.Unauthorized.class);
        verify(verifier, org.mockito.Mockito.times(2))
                .verify(org.mockito.ArgumentMatchers.any(TelegramMiniAppLoginData.class));
        verify(values, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void mapsRedisFailuresAndTokenCollisionExhaustionToUnavailable() {
        when(values.setIfAbsent(anyString(), eq("1"), any(Duration.class))).thenReturn(true);
        when(values.setIfAbsent(org.mockito.ArgumentMatchers.startsWith("tg:miniapp:ai:session:"),
                eq("123"), any(Duration.class))).thenThrow(new IllegalStateException("redis down"));
        assertThatThrownBy(() -> auth.exchange(INIT_DATA)).isInstanceOf(MiniAppSettingsAuth.Unavailable.class);

        org.mockito.Mockito.clearInvocations(values);
        when(values.setIfAbsent(org.mockito.ArgumentMatchers.startsWith("tg:miniapp:ai:session:"),
                eq("123"), any(Duration.class))).thenReturn(false);
        assertThatThrownBy(() -> auth.exchange(INIT_DATA)).isInstanceOf(MiniAppSettingsAuth.Unavailable.class);
        verify(values, org.mockito.Mockito.times(3)).setIfAbsent(
                org.mockito.ArgumentMatchers.startsWith("tg:miniapp:ai:session:"), eq("123"), any(Duration.class));
    }

    @Test
    void rejectsNonpositiveOwnerAndMalformedSessionAndMapsRedisReadFailure() {
        when(values.get(anyString())).thenReturn("0", "not-a-number");
        assertThatThrownBy(() -> auth.owner("A".repeat(43))).isInstanceOf(MiniAppSettingsAuth.Unauthorized.class);
        assertThatThrownBy(() -> auth.owner("A".repeat(43))).isInstanceOf(MiniAppSettingsAuth.Unauthorized.class);
        when(values.get(anyString())).thenThrow(new IllegalStateException("redis down"));
        assertThatThrownBy(() -> auth.owner("A".repeat(43))).isInstanceOf(MiniAppSettingsAuth.Unavailable.class);
    }
}
