package com.tcleaner.ai;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class AiValidationAdmissionTest {
    private static final String GLOBAL_KEY = "ai:validation:inflight";
    private final String provider = "test_" + UUID.randomUUID().toString().replace("-", "");
    private final List<Long> accounts = new ArrayList<>();
    private final List<AiValidationAdmission.Lease> leases = new ArrayList<>();
    private long nextAccount = (UUID.randomUUID().getLeastSignificantBits() & Long.MAX_VALUE) / 2;
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private AiValidationAdmission admission;

    @BeforeEach
    void setUp() {
        connect();
    }

    private void connect() {
        String host = System.getenv("TEC_TEST_REDIS_HOST");
        assertThat(host).as("dedicated CI Redis host").isNotBlank();
        int port = Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT"));
        var config = new RedisStandaloneConfiguration(host, port);
        config.setDatabase(14);
        factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        admission = new AiValidationAdmission(redis);
    }

    @AfterEach
    void tearDown() {
        if (factory == null) {
            return;
        }
        for (var lease : leases) {
            lease.close();
        }
        for (long account : accounts) {
            String key = "ai:validation:user:" + account;
            Object token = redis.opsForHash().get(key, "lease");
            if (token != null) {
                redis.opsForZSet().remove(GLOBAL_KEY, token);
                redis.opsForZSet().remove("ai:validation:provider:" + provider, token);
            }
            redis.delete(key);
        }
        factory.destroy();
    }

    private long account() {
        long id = ++nextAccount;
        accounts.add(id);
        return id;
    }

    private AiValidationAdmission.Decision acquire(long account) {
        return acquire(account, provider);
    }

    private AiValidationAdmission.Decision acquire(long account, String providerId) {
        var decision = admission.acquire(account, providerId);
        if (decision.admitted()) {
            leases.add(decision.lease());
        }
        return decision;
    }

    @Test
    void duplicateIsDeniedUntilReleaseFreesBothSlots() {
        long first = account();
        var admitted = acquire(first);
        assertThat(admitted.status()).isEqualTo(AiValidationAdmission.Status.ADMITTED);
        assertThat(admitted.admitted()).isTrue();
        assertThat(redis.opsForHash().get("ai:validation:user:" + first, "last_start")).isNotNull();
        assertThat(acquire(first).status()).isEqualTo(AiValidationAdmission.Status.ALREADY_RUNNING);
        admitted.lease().close();
        assertThat(redis.opsForHash().get("ai:validation:user:" + first, "lease")).isNull();
        assertThat(redis.opsForZSet().size(GLOBAL_KEY)).isZero();
        assertThat(redis.opsForZSet().size("ai:validation:provider:" + provider)).isZero();
    }

    @Test
    void repeatedRapidRequestsTriggerCooldown() {
        long first = account();
        String key = "ai:validation:user:" + first;
        var state = redis.<String, String>opsForHash();
        for (int i = 0; i < 3; i++) {
            // Start each attempt with a recent request, independent of time spent between assertions.
            try (var connection = factory.getConnection()) {
                String now = String.valueOf(connection.serverCommands().time());
                state.put(key, "last_start", now);
                if (i > 0) {
                    state.put(key, "last_reject", now);
                }
            }
            var wait = acquire(first);
            assertThat(wait.status()).isEqualTo(AiValidationAdmission.Status.WAIT);
            assertThat(wait.admitted()).isFalse();
            assertThat(wait.lease()).isNull();
        }
        assertThat(acquire(first).status()).isEqualTo(AiValidationAdmission.Status.COOLDOWN);
    }

    @Test
    void saturatedProviderRegainsCapacityOnRelease() {
        for (int i = 0; i < 4; i++) {
            assertThat(acquire(account()).status()).isEqualTo(AiValidationAdmission.Status.ADMITTED);
        }
        var saturated = acquire(account());
        assertThat(saturated.status()).isEqualTo(AiValidationAdmission.Status.SATURATED);
        assertThat(saturated.admitted()).isFalse();
        assertThat(saturated.lease()).isNull();
        leases.get(1).close();
        assertThat(acquire(account()).status()).isEqualTo(AiValidationAdmission.Status.ADMITTED);
    }

    @Test
    void globalCapacityIsSharedAcrossProvidersAndRecoversOnRelease() {
        for (int i = 0; i < 8; i++) {
            assertThat(acquire(account(), provider + i).admitted()).isTrue();
        }
        long waiting = account();
        assertThat(acquire(waiting).status()).isEqualTo(AiValidationAdmission.Status.SATURATED);
        assertThat(redis.hasKey("ai:validation:user:" + waiting)).isFalse();
        leases.getFirst().close();
        assertThat(acquire(waiting).admitted()).isTrue();
    }

    @Test
    void releaseFailureIsContainedAndLeaseRemainsBounded() {
        long id = account();
        var decision = acquire(id);
        assertThat(decision.admitted()).isTrue();
        factory.destroy();
        try {
            assertThatCode(decision.lease()::close).doesNotThrowAnyException();
        } finally {
            connect();
        }
        String key = "ai:validation:user:" + id;
        assertThat(redis.opsForHash().get(key, "lease")).isNotNull();
        assertThat(redis.getExpire(key)).isPositive();
        assertThat(redis.getExpire(GLOBAL_KEY)).isPositive();
        assertThat(redis.getExpire("ai:validation:provider:" + provider)).isPositive();
    }

    @Test
    void missingAndUnknownScriptResultsCannotGrantAdmission() {
        for (Long code : new Long[]{null, -1L, 5L, 99L, 1L << 32, Long.MIN_VALUE}) {
            assertThat(AiValidationAdmission.scriptStatus(code))
                    .as("Redis result %s", code).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        }
    }

    @Test
    void redisFailureFailsClosed() {
        long id = account();
        factory.destroy();
        try {
            assertThat(admission.acquire(id, provider).status()).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        } finally {
            connect();
        }
        assertThat(redis.hasKey("ai:validation:user:" + id)).isFalse();
    }

    @Test
    void invalidInputsCannotReserveCapacity() {
        long id = account();
        assertThat(admission.acquire(0L, provider).status()).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        assertThat(admission.acquire(-1L, provider).status()).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        assertThat(admission.acquire(id, null).status()).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        assertThat(admission.acquire(id, "UpperCase").status()).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        assertThat(admission.acquire(id, "bad:provider").status()).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        assertThat(admission.acquire(id, "provider-that-is-far-too-long-to-be-valid-for-the-admission-key")
                .status()).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        for (long invalid : new long[]{id, 0L, -1L}) {
            assertThat(redis.hasKey("ai:validation:user:" + invalid)).isFalse();
        }
        assertThat(redis.opsForZSet().size(GLOBAL_KEY)).isZero();
    }
}
