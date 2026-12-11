package com.tcleaner.ai;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercises the admission Lua scripts against the job-scoped real Redis used by CI. */
class AiValidationAdmissionRedisIntegrationTest {
    private static final String USER_KEY_PREFIX = "ai:validation:user:";

    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private AiValidationAdmission admission;
    private final AtomicLong accountSequence = new AtomicLong(
            UUID.randomUUID().getLeastSignificantBits() & Long.MAX_VALUE);
    private final List<Long> testAccounts = new ArrayList<>();
    private final ConcurrentLinkedQueue<AiValidationAdmission.Lease> activeLeases = new ConcurrentLinkedQueue<>();

    @BeforeEach
    void setUp() {
        String redisHost = System.getenv("TEC_TEST_REDIS_HOST");
        String redisPort = System.getenv("TEC_TEST_REDIS_PORT");
        Assumptions.assumeTrue(redisHost != null && !redisHost.isBlank()
                        && redisPort != null && !redisPort.isBlank(),
                "Set TEC_TEST_REDIS_HOST and TEC_TEST_REDIS_PORT to opt in to a dedicated test Redis");

        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(redisHost,
                Integer.parseInt(redisPort)));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        admission = new AiValidationAdmission(redis);
    }

    @AfterEach
    void tearDown() {
        releaseAllLeases();
        if (redis != null && !testAccounts.isEmpty()) {
            redis.delete(testAccounts.stream().map(accountId -> USER_KEY_PREFIX + accountId).toList());
        }
        if (factory != null) {
            factory.destroy();
        }
    }

    @Test
    void concurrentDistinctUsersRespectProviderLimitAndReleaseCapacity() throws Exception {
        int userCount = 16;
        List<Long> accounts = new ArrayList<>();
        for (int i = 0; i < userCount; i++) {
            accounts.add(newAccount());
        }

        ExecutorService workers = Executors.newFixedThreadPool(userCount);
        CountDownLatch ready = new CountDownLatch(userCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<AiValidationAdmission.Decision>> results = new ArrayList<>();
        try {
            for (long accountId : accounts) {
                results.add(workers.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Concurrent admission start was not released");
                    }
                    return acquire(accountId, "openai");
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<AiValidationAdmission.Decision> decisions = new ArrayList<>();
            for (Future<AiValidationAdmission.Decision> result : results) {
                decisions.add(result.get(10, TimeUnit.SECONDS));
            }
            assertThat(decisions).extracting(AiValidationAdmission.Decision::status)
                    .containsOnly(AiValidationAdmission.Status.ADMITTED, AiValidationAdmission.Status.SATURATED);
            assertThat(decisions).filteredOn(AiValidationAdmission.Decision::admitted).hasSize(4);
            assertThat(decisions).filteredOn(decision -> decision.status() == AiValidationAdmission.Status.SATURATED)
                    .hasSize(userCount - 4);
        } finally {
            start.countDown();
            workers.shutdownNow();
        }

        releaseAllLeases();
        assertThat(acquire(newAccount(), "openai").status()).isEqualTo(AiValidationAdmission.Status.ADMITTED);
    }

    @Test
    void accountDuplicatesStayDistinctFromSeparateUsersAndCapacityRecovers() {
        long firstAccount = newAccount();
        AiValidationAdmission.Decision first = acquire(firstAccount, "openai");
        assertThat(first.status()).isEqualTo(AiValidationAdmission.Status.ADMITTED);
        assertThat(admission.acquire(firstAccount, "openai").status())
                .isEqualTo(AiValidationAdmission.Status.ALREADY_RUNNING);
        assertThat(acquire(newAccount(), "openai").status()).isEqualTo(AiValidationAdmission.Status.ADMITTED);
        releaseAllLeases();

        List<AiValidationAdmission.Decision> providerLeases = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            providerLeases.add(acquire(newAccount(), "openai"));
        }
        assertThat(providerLeases).allMatch(AiValidationAdmission.Decision::admitted);
        assertThat(admission.acquire(newAccount(), "openai").status())
                .isEqualTo(AiValidationAdmission.Status.SATURATED);

        List<AiValidationAdmission.Decision> otherProviderLeases = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            otherProviderLeases.add(acquire(newAccount(), "anthropic"));
        }
        assertThat(otherProviderLeases).allMatch(AiValidationAdmission.Decision::admitted);
        assertThat(admission.acquire(newAccount(), "google").status())
                .isEqualTo(AiValidationAdmission.Status.SATURATED);

        releaseAllLeases();
        assertThat(acquire(newAccount(), "google").status()).isEqualTo(AiValidationAdmission.Status.ADMITTED);
    }

    @Test
    void openRouterLeaseCoversKeyAndAllCatalogPagesWithoutExtendingProbeOrOtherProviders() {
        long account = newAccount();
        var catalog = acquire(account, "openrouter");
        assertThat(catalog.admitted()).isTrue();
        // Both timestamps come from the same Redis TIME call. No wall-clock sleeps.
        assertThat(leaseDuration(account, "last_start")).isGreaterThan(12_000L + 120_000L);
        assertThat(admission.acquire(account, "openrouter").status())
                .isEqualTo(AiValidationAdmission.Status.ALREADY_RUNNING);
        catalog.lease().close();

        var probe = admission.acquireProbe(account, "openrouter");
        assertThat(probe.admitted()).isTrue();
        activeLeases.add(probe.lease());
        assertThat(leaseDuration(account, "last_probe_start")).isEqualTo(120_000L);

        long other = newAccount();
        assertThat(acquire(other, "openai").admitted()).isTrue();
        assertThat(leaseDuration(other, "last_start")).isEqualTo(120_000L);
    }

    private long leaseDuration(long account, String startField) {
        var state = redis.opsForHash().entries(USER_KEY_PREFIX + account);
        return Long.parseLong((String) state.get("lease_until")) - Long.parseLong((String) state.get(startField));
    }

    @Test
    void firstInteractiveProbeFollowsCatalogImmediatelyButASecondProbeIsRateLimited() {
        long accountId = newAccount();
        var catalog = acquire(accountId, "openrouter");
        assertThat(catalog.status()).isEqualTo(AiValidationAdmission.Status.ADMITTED);
        assertThat(admission.acquireProbe(accountId, "openrouter").status())
                .isEqualTo(AiValidationAdmission.Status.ALREADY_RUNNING);
        catalog.lease().close();

        var probe = admission.acquireProbe(accountId, "openrouter");
        assertThat(probe.status()).isEqualTo(AiValidationAdmission.Status.ADMITTED);
        activeLeases.add(probe.lease());
        probe.lease().close();
        assertThat(admission.acquireProbe(accountId, "openrouter").status())
                .isEqualTo(AiValidationAdmission.Status.WAIT);
        assertThat(admission.acquire(accountId, "openrouter").status())
                .isEqualTo(AiValidationAdmission.Status.WAIT);
    }

    private long newAccount() {
        long accountId = accountSequence.incrementAndGet();
        testAccounts.add(accountId);
        return accountId;
    }

    private AiValidationAdmission.Decision acquire(long accountId, String providerId) {
        AiValidationAdmission.Decision decision = admission.acquire(accountId, providerId);
        if (decision.admitted()) {
            activeLeases.add(decision.lease());
        }
        return decision;
    }

    private void releaseAllLeases() {
        activeLeases.forEach(AiValidationAdmission.Lease::close);
        activeLeases.clear();
    }
}
