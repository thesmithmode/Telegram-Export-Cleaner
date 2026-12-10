package com.tcleaner.api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class IdempotencyKeyFilterIntegrationTest {

    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private IdempotencyKeyFilter filter;
    private String namespace;
    private final Set<String> ownedKeys = new LinkedHashSet<>();

    @BeforeEach
    void setUp() {
        String redisHost = System.getenv("TEC_TEST_REDIS_HOST");
        String redisPort = System.getenv("TEC_TEST_REDIS_PORT");
        Assumptions.assumeTrue(redisHost != null && !redisHost.isBlank()
                        && redisPort != null && !redisPort.isBlank(),
                "Set TEC_TEST_REDIS_HOST and TEC_TEST_REDIS_PORT to opt in to a dedicated test Redis");

        namespace = UUID.randomUUID().toString().replace("-", "");
        RedisStandaloneConfiguration redisConfiguration = new RedisStandaloneConfiguration(
                redisHost, Integer.parseInt(redisPort));
        factory = new LettuceConnectionFactory(redisConfiguration);
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        filter = new IdempotencyKeyFilter(redis, true);
    }

    @AfterEach
    void tearDown() {
        if (redis != null && !ownedKeys.isEmpty()) {
            redis.delete(ownedKeys);
        }
        if (factory != null) {
            factory.destroy();
        }
    }

    @Test
    void firstRequestPasses() throws Exception {
        MockHttpServletRequest req = post("/api/convert", key("/api/convert", "first"));
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilterInternal(req, res, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(res.getStatus()).isEqualTo(200);
    }

    @Test
    void definitiveBadRequestReleasesTheReservationForACorrectedRequest() throws Exception {
        String key = key("/api/convert", "validation_error");
        var rejected = new MockHttpServletResponse();
        filter.doFilterInternal(post("/api/convert", key), rejected,
                (request, response) -> ((jakarta.servlet.http.HttpServletResponse) response).setStatus(400));
        assertThat(rejected.getStatus()).isEqualTo(400);

        var retry = new MockHttpServletResponse();
        filter.doFilterInternal(post("/api/convert", key), retry, new MockFilterChain());
        assertThat(retry.getStatus()).isEqualTo(200);
    }

    @Test
    void duplicateRequestReturns409() throws Exception {
        String key = key("/api/convert", "duplicate");
        MockFilterChain chain1 = new MockFilterChain();
        filter.doFilterInternal(post("/api/convert", key), new MockHttpServletResponse(), chain1);
        assertThat(chain1.getRequest()).isNotNull();

        MockHttpServletResponse res2 = new MockHttpServletResponse();
        filter.doFilterInternal(post("/api/convert", key), res2, new MockFilterChain());

        assertThat(res2.getStatus()).isEqualTo(409);
        assertThat(res2.getContentAsString()).contains("duplicate_request");
    }

    @Test
    void sameKeyDifferentUrisAreIndependent() throws Exception {
        String key = key("/api/convert", "different_uris");
        String dashboardKey = key("/dashboard/api/me", "different_uris");

        MockFilterChain chain1 = new MockFilterChain();
        filter.doFilterInternal(post("/api/convert", key), new MockHttpServletResponse(), chain1);
        assertThat(chain1.getRequest()).isNotNull();

        MockHttpServletResponse res2 = new MockHttpServletResponse();
        MockFilterChain chain2 = new MockFilterChain();
        filter.doFilterInternal(post("/dashboard/api/me", dashboardKey), res2, chain2);

        assertThat(chain2.getRequest()).isNotNull();
        assertThat(res2.getStatus()).isEqualTo(200);
    }

    @Test
    void setIfAbsentIsAtomic() throws Exception {
        String key = key("/api/convert", "atomic");
        MockFilterChain chain1 = new MockFilterChain();
        MockFilterChain chain2 = new MockFilterChain();

        filter.doFilterInternal(post("/api/convert", key), new MockHttpServletResponse(), chain1);
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        filter.doFilterInternal(post("/api/convert", key), res2, chain2);

        assertThat(chain1.getRequest()).isNotNull();
        assertThat(chain2.getRequest()).isNull();
        assertThat(res2.getStatus()).isEqualTo(409);
    }

    @Test
    void failClosedReturns503WhenRedisDown() throws Exception {
        LettuceConnectionFactory brokenFactory =
                new LettuceConnectionFactory("localhost", 19999);
        brokenFactory.afterPropertiesSet();
        StringRedisTemplate brokenRedis = new StringRedisTemplate(brokenFactory);
        IdempotencyKeyFilter failClosed = new IdempotencyKeyFilter(brokenRedis, false);

        MockHttpServletResponse res = new MockHttpServletResponse();
        failClosed.doFilterInternal(post("/api/convert", "fail_closed_" + UUID.randomUUID().toString().replace("-", "")),
                res, new MockFilterChain());

        assertThat(res.getStatus()).isEqualTo(503);
        assertThat(res.getHeader("Retry-After")).isEqualTo("5");
        assertThat(res.getContentAsString()).contains("idempotency_backend_unavailable");

        brokenFactory.destroy();
    }

    private static MockHttpServletRequest post(String uri, String idempotencyKey) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
        req.addHeader("Idempotency-Key", idempotencyKey);
        return req;
    }

    private String key(String uri, String label) {
        String key = "integ_" + namespace + "_" + label;
        ownedKeys.add(IdempotencyKeyFilter.KEY_PREFIX + uri + ":" + key);
        return key;
    }
}
