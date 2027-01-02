package com.tcleaner.api;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class IdempotencyKeyFilterTest {
    @TempDir Path directory;
    private IdempotencyHttpHarness server;

    @BeforeEach
    void setUp() throws Exception {
        server = new IdempotencyHttpHarness(directory, true, false, false);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) server.close();
    }

    @Test
    void dashboardLoginTelegramIsNotFiltered() throws Exception {
        server.assertBypassed("POST", "/dashboard/login/telegram");
    }

    @Test
    void apiHealthIsNotFiltered() throws Exception {
        server.assertBypassed("POST", "/api/health");
    }

    @Test
    void protectedApiAndDashboardApiAreFiltered() throws Exception {
        assertThat(server.request("POST", "/api/convert", "short").statusCode()).isEqualTo(400);
        assertThat(server.request("POST", "/dashboard/api/me", "short").statusCode()).isEqualTo(400);
        assertThat(server.calls()).isZero();
    }

    @Test
    void getRequestBypassesFilter() throws Exception {
        server.assertBypassed("GET", "/api/health");
    }

    @Test
    void headRequestBypassesFilter() throws Exception {
        server.assertBypassed("HEAD", "/dashboard/api/me");
    }

    @Test
    void postWithoutIdempotencyKeyPasses() throws Exception {
        assertThat(server.request("POST", "/api/convert", null).statusCode()).isEqualTo(200);
        assertThat(server.calls()).isEqualTo(1);
    }

    @Test
    void postWithBlankIdempotencyKeyPasses() throws Exception {
        assertThat(server.request("POST", "/api/convert", "   ").statusCode()).isEqualTo(200);
        assertThat(server.calls()).isEqualTo(1);
    }

    @Test
    void postWithValidKeyFirstTimePasses() throws Exception {
        String key = server.newKey();
        assertThat(server.request("POST", "/api/convert", key).statusCode()).isEqualTo(200);
        assertThat(server.calls()).isEqualTo(1);
        String redisKey = server.ownedKey("/api/convert", key);
        assertThat(server.redis.opsForValue().get(redisKey)).isNotBlank();
        assertThat(server.redis.getExpire(redisKey, TimeUnit.SECONDS)).isBetween(86390L, 86400L);
    }

    @Test
    void inconclusiveAcquireReplyDoesNotReleaseAnotherRequestsReservation() throws Exception {
        server.close();
        server = new IdempotencyHttpHarness(directory, true, true, false);
        String key = server.newKey();
        String redisKey = server.ownedKey("/api/convert", key);
        server.redis.opsForValue().set(redisKey, "other-owner", Duration.ofMinutes(1));
        assertThat(server.request("POST", "/api/convert?number=-1", key).statusCode()).isEqualTo(422);
        assertThat(server.calls()).isEqualTo(1);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(server.transactionResults.get()).hasSize(2));
        assertThat(server.transactionResults.get().get(1)).isIn(false, null);
        assertThat(server.redis.opsForValue().get(redisKey)).isEqualTo("other-owner");
    }

    @Test
    void rejectedRequestIsStillReturnedWhenReleaseFails() throws Exception {
        server.close();
        server = new IdempotencyHttpHarness(directory, true, false, true);
        Logger logger = (Logger) LoggerFactory.getLogger(IdempotencyKeyFilter.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            String key = server.newKey();
            assertThat(server.request("POST", "/api/convert?number=-1", key).statusCode()).isEqualTo(422);
            assertThat(server.calls()).isEqualTo(1);
            assertThat(server.redis.opsForValue().get(server.ownedKey("/api/convert", key))).isNotBlank();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(appender.list).anyMatch(event -> event.getLevel() == Level.WARN
                            && event.getFormattedMessage().contains("Redis unavailable while releasing")));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void postWithDuplicateKeyReturns409() throws Exception {
        String key = server.newKey();
        assertThat(server.request("POST", "/api/convert", key).statusCode()).isEqualTo(200);
        var duplicate = server.request("POST", "/api/convert", key);
        assertThat(duplicate.statusCode()).isEqualTo(409);
        assertThat(duplicate.headers().firstValue("Content-Type")).contains("application/json;charset=UTF-8");
        assertThat(duplicate.body()).contains("duplicate_request");
        assertThat(server.calls()).isEqualTo(1);
    }

    @Test
    void invalidKeyFormatTooShortReturns400() throws Exception { server.assertInvalid("short"); }

    @Test
    void invalidKeyFormatTooLongReturns400() throws Exception { server.assertInvalid("a".repeat(200)); }

    @Test
    void invalidKeyFormatBadCharsReturns400() throws Exception {
        server.assertInvalid("abc def ghi; drop table; <script>");
    }

    @Test
    void putRequestWithKeyIsChecked() throws Exception { server.assertReserved("PUT", "/dashboard/api/me/settings"); }

    @Test
    void deleteRequestWithKeyIsChecked() throws Exception { server.assertReserved("DELETE", "/dashboard/api/me/resource"); }

    @Test
    void patchRequestWithKeyIsChecked() throws Exception { server.assertReserved("PATCH", "/dashboard/api/me"); }

    @Test
    void redisFailureDoesNotBlockRequest() throws Exception {
        server.close();
        server = new IdempotencyHttpHarness(directory, true, false, false, true);
        assertThat(server.request("POST", "/api/convert", server.newKey()).statusCode()).isEqualTo(200);
        assertThat(server.calls()).isEqualTo(1);
    }

    @Test
    void redisFailureFailClosedReturns503() throws Exception {
        server.close();
        server = new IdempotencyHttpHarness(directory, false, false, false, true);
        var response = server.request("POST", "/api/convert", server.newKey());
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.headers().firstValue("Retry-After")).contains("5");
        assertThat(response.headers().firstValue("Content-Type")).contains("application/json;charset=UTF-8");
        assertThat(response.body()).contains("idempotency_backend_unavailable");
        assertThat(server.calls()).isZero();
    }

    @Test
    void differentUrisWithSameKeyAreIndependent() throws Exception {
        String key = server.newKey();
        assertThat(server.request("POST", "/api/convert", key).statusCode()).isEqualTo(200);
        assertThat(server.request("POST", "/dashboard/api/me", key).statusCode()).isEqualTo(200);
        assertThat(server.redis.hasKey(server.ownedKey("/api/convert", key))).isTrue();
        assertThat(server.redis.hasKey(server.ownedKey("/dashboard/api/me", key))).isTrue();
        assertThat(server.calls()).isEqualTo(2);
    }

    @Test
    void maintenanceRejectsBeforeReservingIdempotencyKey() throws Exception {
        server.maintenance(Duration.ofSeconds(61));
        String key = server.newKey();
        var response = server.request("POST", "/api/convert", key);
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(Integer.parseInt(response.headers().firstValue("Retry-After").orElseThrow())).isBetween(60, 61);
        assertThat(response.body()).contains("maintenance");
        assertThat(server.redis.hasKey(server.ownedKey("/api/convert", key))).isFalse();
        assertThat(server.calls()).isZero();
    }

    @Test
    void maintenanceRejectsMalformedAndStaleTaskReferences() throws Exception {
        server.maintenance(Duration.ofSeconds(5));
        var malformed = server.request("POST", "/api/convert", null, "invalid task");
        var stale = server.request("POST", "/api/convert", null, "expired");
        assertThat(malformed.statusCode()).isEqualTo(503);
        assertThat(stale.statusCode()).isEqualTo(503);
        assertThat(Integer.parseInt(malformed.headers().firstValue("Retry-After").orElseThrow())).isBetween(1, 5);
        assertThat(Integer.parseInt(stale.headers().firstValue("Retry-After").orElseThrow())).isBetween(1, 5);
        assertThat(server.calls()).isZero();

        server.close();
        server = new IdempotencyHttpHarness(directory, true, false, true);
        server.maintenance(Duration.ofSeconds(5));
        // EXISTS is denied for the filter connection, so a malformed task must be rejected without looking it up.
        assertThat(server.request("POST", "/api/convert", null, "invalid task").statusCode()).isEqualTo(503);
        assertThat(server.request("POST", "/api/convert", null, "expired").statusCode()).isEqualTo(200);
        assertThat(server.calls()).isEqualTo(1);
    }

    @Test
    void absentMaintenanceDeadlineAllowsNormalConversion() throws Exception {
        assertThat(server.redis.hasKey("tg:maintenance_until")).isFalse();
        assertThat(server.request("POST", "/api/convert", null).statusCode()).isEqualTo(200);
        assertThat(server.calls()).isEqualTo(1);
    }

    @Test
    void maintenanceAllowsInFlightConversion() throws Exception {
        server.maintenance(Duration.ofSeconds(5));
        String task = "export_" + UUID.randomUUID().toString().replace("-", "");
        server.put("job:processing:" + task, "1", Duration.ofMinutes(1));
        assertThat(server.request("POST", "/api/convert", null, task).statusCode()).isEqualTo(200);
        assertThat(server.calls()).isEqualTo(1);
    }
}

/** Real Tomcat and Redis; the servlet validates input and counts requests reaching it. */
final class IdempotencyHttpHarness implements AutoCloseable {
    private final Tomcat tomcat = new Tomcat();
    private final AtomicInteger calls = new AtomicInteger();
    final AtomicReference<List<Object>> transactionResults = new AtomicReference<>();
    private final List<String> ownedKeys = new ArrayList<>();
    private final LettuceConnectionFactory adminFactory;
    private final LettuceConnectionFactory filterFactory;
    final StringRedisTemplate redis;
    private final StringRedisTemplate filterRedis;
    private final String aclUser;
    private final String maintenanceOwner = UUID.randomUUID().toString();
    private boolean ownsMaintenance;

    IdempotencyHttpHarness(Path directory, boolean failOpen, boolean transaction, boolean denyScripts) throws Exception {
        this(directory, failOpen, transaction, denyScripts, false);
    }

    IdempotencyHttpHarness(Path directory, boolean failOpen, boolean transaction, boolean denyScripts,
                           boolean unavailable) throws Exception {
        String host = requiredEnv("TEC_TEST_REDIS_HOST");
        int port = Integer.parseInt(requiredEnv("TEC_TEST_REDIS_PORT"));
        adminFactory = factory(host, port, null, null);
        redis = template(adminFactory);
        assertThat(redis.hasKey("tg:maintenance_until")).as("test Redis database 12 must not be under maintenance")
                .isFalse();
        if (denyScripts) {
            aclUser = "tec_test_" + UUID.randomUUID().toString().replace("-", "");
            String password = UUID.randomUUID().toString();
            acl("SETUSER", aclUser, "on", ">" + password, "~*", "+@all", "-eval", "-evalsha", "-exists");
            filterFactory = factory(host, port, aclUser, password);
        } else if (unavailable) {
            aclUser = null;
            int unusedPort;
            try (var socket = new java.net.ServerSocket(0)) { unusedPort = socket.getLocalPort(); }
            filterFactory = factory("127.0.0.1", unusedPort, null, null);
        } else {
            aclUser = null;
            filterFactory = adminFactory;
        }
        filterRedis = filterFactory == adminFactory ? redis : template(filterFactory);

        tomcat.setBaseDir(directory.resolve("tomcat-" + UUID.randomUUID()).toString());
        tomcat.setHostname("127.0.0.1");
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        Context context = tomcat.addContext("", directory.toString());
        Tomcat.addServlet(context, "counter", new HttpServlet() {
            @Override
            protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
                calls.incrementAndGet();
                String number = request.getParameter("number");
                if (number != null && Integer.parseInt(number) < 0) {
                    response.sendError(422, "number must be non-negative");
                    return;
                }
                response.setContentType("text/plain");
                response.getWriter().write(Integer.toString(calls.get()));
            }
        });
        context.addServletMappingDecoded("/", "counter");
        if (transaction) {
            Filter beginTransaction = (request, response, chain) -> {
                try {
                    filterRedis.execute(new SessionCallback<Object>() {
                        @Override
                        @SuppressWarnings({"rawtypes", "unchecked"})
                        public Object execute(RedisOperations operations) {
                            operations.multi();
                            try {
                                chain.doFilter(request, response);
                                transactionResults.set(operations.exec());
                                return null;
                            } catch (IOException | ServletException exception) {
                                operations.discard();
                                throw new IllegalStateException(exception);
                            }
                        }
                    });
                } catch (RuntimeException exception) {
                    throw new ServletException(exception);
                }
            };
            addFilter(context, "transaction", beginTransaction);
        }
        addFilter(context, "idempotency", new IdempotencyKeyFilter(filterRedis, failOpen));
        tomcat.start();
    }

    private static void addFilter(Context context, String name, Filter filter) {
        var definition = new FilterDef();
        definition.setFilterName(name);
        definition.setFilter(filter);
        context.addFilterDef(definition);
        var mapping = new FilterMap();
        mapping.setFilterName(name);
        mapping.addURLPattern("/*");
        mapping.setDispatcher(DispatcherType.REQUEST.name());
        context.addFilterMap(mapping);
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " is required");
        return value;
    }

    private static LettuceConnectionFactory factory(String host, int port, String user, String password) {
        var config = new RedisStandaloneConfiguration(host, port);
        config.setDatabase(12);
        if (user != null) {
            config.setUsername(user);
            config.setPassword(password);
        }
        var factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        factory.start();
        return factory;
    }

    private static StringRedisTemplate template(LettuceConnectionFactory factory) {
        var result = new StringRedisTemplate(factory);
        result.afterPropertiesSet();
        return result;
    }

    private void acl(String... arguments) {
        byte[][] bytes = new byte[arguments.length][];
        for (int i = 0; i < arguments.length; i++) bytes[i] = arguments[i].getBytes(StandardCharsets.UTF_8);
        redis.execute((RedisCallback<Object>) connection -> connection.execute("ACL", bytes));
    }

    String newKey() { return "integ_" + UUID.randomUUID().toString().replace("-", ""); }

    String ownedKey(String path, String key) {
        String redisKey = IdempotencyKeyFilter.KEY_PREFIX + path + ":" + key;
        if (!ownedKeys.contains(redisKey)) ownedKeys.add(redisKey);
        return redisKey;
    }

    void put(String key, String value, Duration ttl) {
        assertThat(redis.opsForValue().setIfAbsent(key, value, ttl)).isTrue();
        ownedKeys.add(key);
    }

    void maintenance(Duration ttl) {
        assertThat(redis.opsForValue().setIfAbsent("tg:maintenance_until", maintenanceOwner, ttl)).isTrue();
        ownsMaintenance = true;
    }

    int calls() { return calls.get(); }

    HttpResponse<String> request(String method, String path, String key) throws Exception {
        return request(method, path, key, null);
    }

    HttpResponse<String> request(String method, String path, String key, String task) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                + tomcat.getConnector().getLocalPort() + path)).timeout(Duration.ofSeconds(20))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (key != null) {
            if (key.startsWith("integ_")) ownedKey(path.split("\\?", 2)[0], key);
            builder.header("Idempotency-Key", key);
        }
        if (task != null) builder.header("X-Export-Task", task);
        try (var client = HttpClient.newHttpClient()) {
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    void assertBypassed(String method, String path) throws Exception {
        String key = newKey();
        assertThat(request(method, path, key).statusCode()).isEqualTo(200);
        assertThat(calls()).isEqualTo(1);
        assertThat(redis.hasKey(ownedKey(path, key))).isFalse();
    }

    void assertInvalid(String key) throws Exception {
        var response = request("POST", "/api/convert", key);
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(calls()).isZero();
        assertThat(redis.hasKey(ownedKey("/api/convert", key))).isFalse();
    }

    void assertReserved(String method, String path) throws Exception {
        String key = newKey();
        assertThat(request(method, path, key).statusCode()).isEqualTo(200);
        assertThat(calls()).isEqualTo(1);
        assertThat(redis.hasKey(ownedKey(path, key))).isTrue();
    }

    @Override
    public void close() throws Exception {
        try {
            tomcat.stop();
            tomcat.destroy();
            if (!ownedKeys.isEmpty()) redis.delete(ownedKeys);
            if (ownsMaintenance && maintenanceOwner.equals(redis.opsForValue().get("tg:maintenance_until"))) {
                redis.delete("tg:maintenance_until");
            }
            if (aclUser != null) com.tcleaner.RedisTestAcl.deleteUser(aclUser);
        } finally {
            if (filterFactory != adminFactory) filterFactory.destroy();
            adminFactory.destroy();
        }
    }
}
