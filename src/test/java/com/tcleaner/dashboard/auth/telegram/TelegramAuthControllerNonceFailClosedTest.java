package com.tcleaner.dashboard.auth.telegram;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.context.SecurityContextRepository;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("TelegramAuthController — fail-closed nonce check")
class TelegramAuthControllerNonceFailClosedTest {

    private static final String TOKEN = "123456:TEST_BOT_TOKEN";
    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.ofEpochSecond(1_000_100L), ZoneOffset.UTC);

    @Test
    @DisplayName("Redis-fail на setIfAbsent → редирект на ?error=infra и логин не выполняется")
    void redisFailureOnNonceCheck_failsClosed_andDoesNotInvokeLogin() throws Exception {
        TelegramMiniAppAuthVerifier verifier = new TelegramMiniAppAuthVerifier(TOKEN, FIXED_CLOCK);
        TelegramLoginService loginService = mock(TelegramLoginService.class);
        SecurityContextRepository contextRepository = mock(SecurityContextRepository.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), eq("1"), any(java.time.Duration.class)))
                .thenThrow(new RedisConnectionFailureException("redis down"));

        TelegramAuthService authService = new TelegramAuthService(verifier, loginService, redis);
        TelegramAuthController controller = new TelegramAuthController(
                authService, contextRepository, 999L);

        String initData = TelegramAuthTestUtils.buildMiniAppInitData(
                TOKEN, 999L, "Admin", "admin", 1_000_000L);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/dashboard/login/telegram");
        request.setRemoteAddr("203.0.113.42");
        MockHttpServletResponse response = new MockHttpServletResponse();

        String view = controller.callback(initData, request, response);

        assertThat(view).isEqualTo("redirect:/dashboard/login?error=infra");
        verify(loginService, never()).loginOrCreate(any(), org.mockito.ArgumentMatchers.anyLong());
        verify(contextRepository, never()).saveContext(any(), any(), any());
    }

    @Test
    @DisplayName("успешный nonce-set → логин продолжается (sanity check baseline)")
    void successfulNonceSet_proceedsWithLogin() throws Exception {
        TelegramMiniAppAuthVerifier verifier = new TelegramMiniAppAuthVerifier(TOKEN, FIXED_CLOCK);
        TelegramLoginService loginService = mock(TelegramLoginService.class);
        SecurityContextRepository contextRepository = mock(SecurityContextRepository.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), eq("1"), any(java.time.Duration.class))).thenReturn(true);
        when(loginService.loginOrCreate(any(), org.mockito.ArgumentMatchers.anyLong()))
                .thenThrow(new RuntimeException("stop here — past nonce check"));

        TelegramAuthService authService = new TelegramAuthService(verifier, loginService, redis);
        TelegramAuthController controller = new TelegramAuthController(
                authService, contextRepository, 999L);

        String initData = TelegramAuthTestUtils.buildMiniAppInitData(
                TOKEN, 999L, "Admin", "admin", 1_000_000L);

        try {
            controller.callback(initData, new MockHttpServletRequest("POST", "/dashboard/login/telegram"),
                    new MockHttpServletResponse());
        } catch (RuntimeException e) {
            assertThat(e).hasMessage("stop here — past nonce check");
        }
        verify(loginService).loginOrCreate(any(), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    @DisplayName("повторный nonce (replay detected) → редирект на ?error=invalid")
    void replayDetected_redirectsInvalid() throws Exception {
        TelegramMiniAppAuthVerifier verifier = new TelegramMiniAppAuthVerifier(TOKEN, FIXED_CLOCK);
        TelegramLoginService loginService = mock(TelegramLoginService.class);
        SecurityContextRepository contextRepository = mock(SecurityContextRepository.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), eq("1"), any(java.time.Duration.class))).thenReturn(false);

        TelegramAuthService authService = new TelegramAuthService(verifier, loginService, redis);
        TelegramAuthController controller = new TelegramAuthController(
                authService, contextRepository, 999L);

        String initData = TelegramAuthTestUtils.buildMiniAppInitData(
                TOKEN, 999L, "Admin", "admin", 1_000_000L);

        String view = controller.callback(initData,
                new MockHttpServletRequest("POST", "/dashboard/login/telegram"),
                new MockHttpServletResponse());

        assertThat(view).isEqualTo("redirect:/dashboard/login?error=invalid");
        verify(loginService, never()).loginOrCreate(any(), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void equivalentSignaturesClaimSameNonceThroughInclusiveFreshnessWindow() throws Exception {
        var verifier = new TelegramMiniAppAuthVerifier(TOKEN, FIXED_CLOCK);
        var login = mock(TelegramLoginService.class);
        var redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        Set<String> stored = new HashSet<>();
        when(ops.setIfAbsent(anyString(), eq("1"), eq(Duration.ofSeconds(601))))
                .thenAnswer(call -> stored.add(call.getArgument(0)));

        var service = new TelegramAuthService(verifier, login, redis);
        String data = TelegramAuthTestUtils.buildMiniAppInitData(
                TOKEN, 999L, "Admin", "admin", FIXED_CLOCK.instant().plusSeconds(300).getEpochSecond());
        String equivalent = data.replaceFirst("hash=[a-f0-9]+",
                "hash=" + TelegramMiniAppLoginData.parse(data).hash().toUpperCase(Locale.ROOT));

        assertThat(service.login(data, "203.0.113.42", 999L).isFailure()).isFalse();
        assertThat(service.login(equivalent, "203.0.113.42", 999L).errorCode()).isEqualTo("invalid");
        assertThat(stored).hasSize(1);
    }
}
