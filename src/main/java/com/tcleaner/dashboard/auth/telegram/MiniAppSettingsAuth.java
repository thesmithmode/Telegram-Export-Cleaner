package com.tcleaner.dashboard.auth.telegram;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;

/** One-time Telegram initData exchange for the personal AI settings Mini App. */
@Service
public class MiniAppSettingsAuth {
    private static final Duration SESSION_TTL = Duration.ofMinutes(5);
    private static final Duration REPLAY_TTL = TelegramMiniAppAuthVerifier.MAX_AGE.multipliedBy(2).plusSeconds(1);
    private static final String SESSION_PREFIX = "tg:miniapp:ai:session:";
    private static final String REPLAY_PREFIX = "tg:miniapp:ai:nonce:";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final TelegramMiniAppAuthVerifier verifier;
    private final StringRedisTemplate redis;

    public MiniAppSettingsAuth(TelegramMiniAppAuthVerifier verifier, StringRedisTemplate redis) {
        this.verifier = verifier;
        this.redis = redis;
    }

    public String exchange(String initData) {
        if (initData == null || initData.length() > 4096) {
            throw new Unauthorized();
        }
        TelegramMiniAppLoginData data;
        try {
            data = TelegramMiniAppLoginData.parse(initData);
            verifier.verify(data);
        } catch (RuntimeException ex) {
            throw new Unauthorized();
        }
        if (data.id() <= 0 || data.hash() == null || data.hash().isBlank()) {
            throw new Unauthorized();
        }
        try {
            Boolean claimed = redis.opsForValue().setIfAbsent(
                    REPLAY_PREFIX + data.hash().toLowerCase(Locale.ROOT), "1", REPLAY_TTL);
            if (!Boolean.TRUE.equals(claimed)) {
                throw new Unauthorized();
            }
            for (int attempt = 0; attempt < 3; attempt++) {
                byte[] bytes = new byte[32];
                RANDOM.nextBytes(bytes);
                String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
                Boolean stored = redis.opsForValue().setIfAbsent(SESSION_PREFIX + token,
                        Long.toString(data.id()), SESSION_TTL);
                if (Boolean.TRUE.equals(stored)) {
                    return token;
                }
            }
        } catch (Unauthorized ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new Unavailable();
        }
        throw new Unavailable();
    }

    public long owner(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{40,64}")) {
            throw new Unauthorized();
        }
        String owner;
        try {
            owner = redis.opsForValue().get(SESSION_PREFIX + token);
        } catch (RuntimeException ex) {
            throw new Unavailable();
        }
        try {
            long id = Long.parseLong(owner == null ? "" : owner);
            if (id > 0) {
                return id;
            }
        } catch (NumberFormatException ignored) {
            // Treat missing and malformed Redis entries as unauthenticated.
        }
        throw new Unauthorized();
    }

    public static final class Unauthorized extends RuntimeException { }
    public static final class Unavailable extends RuntimeException { }
}
