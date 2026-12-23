package com.tcleaner.api;

import com.tcleaner.bot.ExportJobProducer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Защита от дублирующихся мутирующих запросов (двойной клик, сетевой retry).
 * Клиент присылает {@code Idempotency-Key}; повторный запрос с тем же ключом и URI → 409 Conflict.
 * Опционально: если заголовка нет — фильтр пропускает запрос без изменений (backward-compatible).
 * In-flight lock в Redis (SET NX EX 24h), без кэширования body ответа.
 * Фильтр выполняется только для /api/** и /dashboard/api/** после Spring Security
 * и ApiKeyFilter, чтобы не создавать Redis-состояние для публичных или
 * неавторизованных запросов.
 * Redis недоступен → fail-open (пропускаем, логируем), чтобы не падал sunny-path.
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 10)
public class IdempotencyKeyFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyKeyFilter.class);

    static final String HEADER = "Idempotency-Key";
    static final String KEY_PREFIX = "idempotency:";
    static final Duration TTL = Duration.ofHours(24);
    private static final org.springframework.data.redis.core.script.DefaultRedisScript<Long> RELEASE =
            new org.springframework.data.redis.core.script.DefaultRedisScript<>(
                    "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) else return 0 end",
                    Long.class);
    private static final Set<Integer> DEFINITIVE_REJECTIONS = Set.of(400, 413, 422);
    private static final Pattern VALID_KEY = Pattern.compile("^[A-Za-z0-9_-]{16,128}$");
    private static final Set<String> MUTATING = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final String API_PREFIX = "/api/";
    private static final String API_HEALTH = "/api/health";
    private static final String DASHBOARD_API_PREFIX = "/dashboard/api/";

    private final StringRedisTemplate redis;
    private final boolean failOpen;

    public IdempotencyKeyFilter(StringRedisTemplate redis,
                                @Value("${api.idempotency.fail-open:true}") boolean failOpen) {
        this.redis = redis;
        this.failOpen = failOpen;
    }

    private boolean isActiveDelivery(HttpServletRequest request) {
        String task = request.getHeader("X-Export-Task");
        return task != null && task.matches("[A-Za-z0-9_-]{1,128}")
                && Boolean.TRUE.equals(redis.hasKey("job:processing:" + task));
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        boolean apiPath = path.startsWith(API_PREFIX) && !API_HEALTH.equals(path);
        boolean dashboardApiPath = path.startsWith(DASHBOARD_API_PREFIX);
        return !apiPath && !dashboardApiPath;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {

        if (!MUTATING.contains(request.getMethod())) {
            chain.doFilter(request, response);
            return;
        }

        if ("/api/convert".equals(request.getRequestURI())) {
            try {
                long seconds = ExportJobProducer.maintenanceSeconds(redis);
                if (seconds > 0 && !isActiveDelivery(request)) {
                    response.setHeader("Retry-After", Long.toString(seconds));
                    ApiErrorWriter.writeJson(response, 503, "maintenance", "Service temporarily unavailable");
                    return;
                }
            } catch (DataAccessException unavailable) {
                log.warn("Cannot check maintenance status");
            }
        }

        String key = request.getHeader(HEADER);
        if (key == null || key.isBlank()) {
            chain.doFilter(request, response);
            return;
        }

        if (!VALID_KEY.matcher(key).matches()) {
            log.warn("Отклонён Idempotency-Key: невалидный формат, path={}", request.getRequestURI());
            ApiErrorWriter.writeJson(
                response,
                HttpServletResponse.SC_BAD_REQUEST,
                "invalid_idempotency_key",
                "Invalid Idempotency-Key format"
            );
            return;
        }

        String redisKey = KEY_PREFIX + request.getRequestURI() + ":" + key;
        String owner = java.util.UUID.randomUUID().toString();
        Boolean acquired;
        try {
            acquired = redis.opsForValue().setIfAbsent(redisKey, owner, TTL);
        } catch (DataAccessException ex) {
            if (failOpen) {
                log.warn("Redis недоступен для Idempotency-Key check, fail-open: {}", ex.getMessage());
                chain.doFilter(request, response);
                return;
            }
            log.warn("Redis недоступен для Idempotency-Key check, fail-closed: {}", ex.getMessage());
            response.setHeader("Retry-After", "5");
            ApiErrorWriter.writeJson(
                response,
                HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                "idempotency_backend_unavailable",
                "Idempotency check backend is unavailable"
            );
            return;
        }

        if (Boolean.FALSE.equals(acquired)) {
            log.info("Дублирующийся запрос отклонён по Idempotency-Key, path={}", request.getRequestURI());
            ApiErrorWriter.writeJson(
                response,
                HttpServletResponse.SC_CONFLICT,
                "duplicate_request",
                "Duplicate request"
            );
            return;
        }

        chain.doFilter(request, response);
        // Keep the reservation on a crash or 5xx: the operation might have
        // committed. A definitive validation rejection can safely be retried.
        if (Boolean.TRUE.equals(acquired) && DEFINITIVE_REJECTIONS.contains(response.getStatus())) {
            try {
                redis.execute(RELEASE, java.util.List.of(redisKey), owner);
            } catch (DataAccessException unavailable) {
                log.warn("Redis unavailable while releasing rejected idempotency request");
            }
        }
    }
}
