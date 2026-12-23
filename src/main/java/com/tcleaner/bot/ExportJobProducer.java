package com.tcleaner.bot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.dashboard.domain.ExportSource;
import com.tcleaner.dashboard.events.StatsEventPayload;
import com.tcleaner.dashboard.events.StatsEventType;
import com.tcleaner.dashboard.events.StatsStreamPublisher;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.core.BotLanguage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import java.util.Collections;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;

@Service
public class ExportJobProducer {

    private static final Logger log = LoggerFactory.getLogger(ExportJobProducer.class);

    private final StringRedisTemplate redis;
    public static final String MAINTENANCE_KEY = "tg:maintenance_until";

    public long maintenanceSeconds() {
        return maintenanceSeconds(redis);
    }

    public static long maintenanceSeconds(StringRedisTemplate redis) {
        Long millis = redis.getExpire(MAINTENANCE_KEY, TimeUnit.MILLISECONDS);
        return millis == null || millis <= 0 ? 0 : Math.max(1, (millis + 999) / 1000);
    }

    private final ObjectMapper objectMapper;
    private final String queueName;
    private final BotUserUpserter users;
    private final ExportAccess access;
    private final ObjectProvider<StatsStreamPublisher> statsPublisherProvider;
    @Value("${dashboard.stats.stream.key:stats:events}")
    private String statsStreamKey = "stats:events";
    @Value("${dashboard.stats.stream.maxlen:100000}")
    private long statsStreamMaxLen = 100_000L;

    public ExportJobProducer(
            StringRedisTemplate redis,
            ObjectMapper objectMapper,
            @Value("${telegram.queue.name}") String queueName,
            ObjectProvider<StatsStreamPublisher> statsPublisherProvider,
            BotUserUpserter users, ExportAccess access
    ) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.queueName = queueName;
        this.users = users;
        this.access = access;
        this.statsPublisherProvider = statsPublisherProvider;
    }

    boolean historyLocked(long owner) {
        return access.historyLocked(owner);
    }

    boolean requiresPremium(long owner, String fromDate) {
        return access.requiresPremium(owner, fromDate);
    }

    public String enqueue(long userId, long userChatId, long chatId) {
        return enqueue(userId, userChatId, (Object) chatId, null, null, null, null, null);
    }

    public String enqueue(long userId, long userChatId, long chatId, String fromDate, String toDate) {
        return enqueue(userId, userChatId, (Object) chatId, null, fromDate, toDate, null, null);
    }

    public String enqueue(long userId, long userChatId, String chatIdentifier) {
        return enqueue(userId, userChatId, (Object) chatIdentifier, null, null, null, null, null);
    }

    public String enqueue(long userId, long userChatId, String chatIdentifier,
                          String fromDate, String toDate) {
        return enqueue(userId, userChatId, (Object) chatIdentifier, null, fromDate, toDate, null, null);
    }

    public String enqueue(long userId, long userChatId, String chatIdentifier,
                          Integer topicId, String fromDate, String toDate) {
        return enqueue(userId, userChatId, chatIdentifier, topicId, fromDate, toDate, null);
    }

    public String enqueue(long userId, long userChatId, String chatIdentifier,
                          Integer topicId, String fromDate, String toDate, String cancelButtonText) {
        return enqueue(userId, userChatId, (Object) chatIdentifier, topicId, fromDate, toDate,
                null, null, cancelButtonText);
    }

    private static final String ENQUEUE_HEADROOM = """
                    local function has_memory_headroom(payload_bytes)
                        local info = redis.call('INFO', 'memory')
                        local used = tonumber(string.match(info, 'used_memory:(%d+)'))
                        local maximum = tonumber(string.match(info, 'maxmemory:(%d+)'))
                        if not maximum or not used then return false end
                        if maximum == 0 then return true end
                        -- Keep at least 16 MiB, or 20% of maxmemory, for active
                        -- jobs to persist cancellation/completion state and events.
                        local reserve = math.max(16777216, math.floor(maximum * 0.20))
                        return used + (payload_bytes * 2) + 4096 + reserve < maximum
                    end
                    """;
    private static final DefaultRedisScript<Long> ENQUEUE_INTERACTIVE = new DefaultRedisScript<>(
            ENQUEUE_HEADROOM + """
                    if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
                    if redis.call('EXISTS', KEYS[8], KEYS[9]) > 0 then return -4 end
                    local size = redis.call('LLEN', KEYS[5]) + redis.call('LLEN', KEYS[6])
                    if size >= tonumber(ARGV[5]) then return -1 end
                    if not has_memory_headroom(string.len(ARGV[2])) then return -3 end

                    local function failed(result)
                        return type(result) == 'table' and result.err
                    end
                    if failed(redis.pcall('SET', KEYS[1], ARGV[1], 'EX', ARGV[3])) then
                        return -2
                    end
                    if failed(redis.pcall('SET', KEYS[2], ARGV[2], 'EX', ARGV[3]))
                        or failed(redis.pcall('SET', KEYS[3], KEYS[7], 'EX', ARGV[3]))
                        or failed(redis.pcall('SET', KEYS[4], 'pending', 'EX', ARGV[4]))
                        or failed(redis.pcall('RPUSH', KEYS[7], ARGV[2])) then
                        redis.call('DEL', KEYS[1], KEYS[2], KEYS[3], KEYS[4])
                        return -2
                    end
                    return 1
                    """,
            Long.class);
    // A worker can return an undelivered job to the queue at any time. Count both lists atomically.
    private static final DefaultRedisScript<Long> SUBSCRIPTION_BACKLOG = new DefaultRedisScript<>(
            "return redis.call('LLEN', KEYS[1]) + redis.call('LLEN', KEYS[2])", Long.class);
    private static final DefaultRedisScript<Long> ENQUEUE_SUBSCRIPTION = new DefaultRedisScript<>(
            ENQUEUE_HEADROOM + """
                    -- Keep this receipt beyond the scheduler's seven-day retry horizon.
                    -- The worker can remove job_json immediately after consumption.
                    if redis.call('GET', KEYS[4]) == '1' then return 2 end
                    if redis.call('EXISTS', KEYS[5]) == 1 then return -4 end
                    local queue_type = redis.call('TYPE', KEYS[3])
                    if type(queue_type) == 'table' then queue_type = queue_type.ok end
                    if queue_type ~= 'none' and queue_type ~= 'list' then
                        return redis.error_reply('WRONGTYPE subscription queue ' .. KEYS[3])
                    end
                    if redis.call('LLEN', KEYS[3]) + redis.call('LLEN', KEYS[6]) >= 100 then return -5 end
                    for i = 1, 2 do
                        local value_type = redis.call('TYPE', KEYS[i])
                        if type(value_type) == 'table' then value_type = value_type.ok end
                        if value_type ~= 'none' and value_type ~= 'string' then
                            return redis.error_reply('WRONGTYPE subscription metadata ' .. KEYS[i])
                        end
                    end
                    if not has_memory_headroom(string.len(ARGV[1])) then return -1 end
                    local ttl = tonumber(ARGV[2])
                    local payload = redis.pcall('SET', KEYS[1], ARGV[1], 'EX', ttl)
                    if type(payload) == 'table' and payload.err then
                        return redis.error_reply('Could not store subscription payload')
                    end
                    local queue_meta = redis.pcall('SET', KEYS[2], KEYS[3], 'EX', ttl)
                    if type(queue_meta) == 'table' and queue_meta.err then
                        redis.call('DEL', KEYS[1])
                        return redis.error_reply('Could not store subscription queue metadata')
                    end
                    local receipt = redis.pcall('SET', KEYS[4], '1', 'EX', 14 * 86400)
                    if type(receipt) == 'table' and receipt.err then
                        redis.call('DEL', KEYS[1], KEYS[2])
                        return redis.error_reply('Could not store subscription receipt')
                    end
                    local pushed = redis.pcall('RPUSH', KEYS[3], ARGV[1])
                    if type(pushed) == 'table' and pushed.err then
                        redis.call('DEL', KEYS[1], KEYS[2], KEYS[4])
                        return redis.error_reply('Could not append subscription job')
                    end
                    return 1
                    """,
            Long.class);
    private static final DefaultRedisScript<Long> RELEASE_IF_CURRENT = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) else return 0 end",
            Long.class);
    private static final DefaultRedisScript<Long> CANCEL_IF_CURRENT = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end "
                    + "if redis.call('EXISTS', KEYS[3]) == 1 or redis.call('EXISTS', KEYS[4]) == 1 "
                    + "or redis.call('EXISTS', KEYS[6]) == 1 then "
                    + "redis.call('DEL', KEYS[1]) return 0 end "
                    + "if redis.call('EXISTS', KEYS[5], KEYS[7], KEYS[8]) > 0 then return 2 end "
                    + "redis.call('SET', KEYS[2], '1') "
                    + "redis.call('DEL', KEYS[1]) return 1",
            Long.class);
    private static final DefaultRedisScript<Long> COMPLETE_QUEUED_CANCEL = new DefaultRedisScript<>(
            """
                    local function kind(key)
                        local t = redis.call('TYPE', key)
                        if type(t) == 'table' then return t.ok else return t end
                    end
                    local expected = {
                        [KEYS[1]] = 'string', [KEYS[2]] = 'string',
                        [KEYS[3]] = 'string', [KEYS[4]] = 'string',
                        [KEYS[5]] = 'stream', [KEYS[6]] = 'list',
                        [KEYS[7]] = 'list', [KEYS[8]] = 'string',
                        [KEYS[9]] = 'string'
                    }
                    for key, wanted in pairs(expected) do
                        local actual = kind(key)
                        if actual ~= 'none' and actual ~= wanted then return 0 end
                    end
                    if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
                    if redis.call('EXISTS', KEYS[2]) == 1 then
                        if redis.call('EXISTS', KEYS[8]) == 1 then return 2 else return 0 end
                    end
                    if redis.call('EXISTS', KEYS[9]) == 1 then return 0 end

                    local payload = redis.call('GET', KEYS[3])
                    if not payload then return 0 end
                    local target = redis.call('GET', KEYS[4])
                    local queue = nil
                    if target == KEYS[6] or target == KEYS[7] then queue = target end
                    if not queue then
                        if kind(KEYS[6]) == 'list' and redis.call('LPOS', KEYS[6], payload) then queue = KEYS[6] end
                        if not queue and kind(KEYS[7]) == 'list' and redis.call('LPOS', KEYS[7], payload) then queue = KEYS[7] end
                    end
                    if not queue or not redis.call('LPOS', queue, payload) then return 0 end
                    local terminal = redis.pcall('SET', KEYS[2], ARGV[2], 'EX', ARGV[3])
                    if type(terminal) == 'table' and terminal.err then return 0 end
                    local event_id = nil
                    if redis.call('EXISTS', KEYS[8]) == 0 then
                        local event = redis.pcall(
                            'XADD', KEYS[5], 'MAXLEN', '~', ARGV[5], '*', 'payload', ARGV[4])
                        if type(event) == 'table' and event.err then
                            redis.call('DEL', KEYS[2])
                            return 0
                        end
                        event_id = event
                        local marker = redis.pcall('SET', KEYS[8], '1', 'EX', ARGV[3])
                        if type(marker) == 'table' and marker.err then
                            redis.call('XDEL', KEYS[5], event_id)
                            redis.call('DEL', KEYS[2])
                            return 0
                        end
                    end
                    if redis.call('LREM', queue, 1, payload) == 0 then
                        if event_id then
                            redis.call('XDEL', KEYS[5], event_id)
                            redis.call('DEL', KEYS[8])
                        end
                        redis.call('DEL', KEYS[2])
                        return 0
                    end
                    redis.call('DEL', KEYS[1], KEYS[3], KEYS[4])
                    -- Recovery retains metadata until the matching ready job is reclaimed.
                    local metaKey = 'staging:meta:' .. ARGV[1]
                    if kind(metaKey) == 'string' and (kind('staging:jobs') == 'none'
                            or (kind('staging:jobs') == 'set' and redis.call('SISMEMBER', 'staging:jobs', ARGV[1]) == 0)) then
                        local ok, meta = pcall(cjson.decode, redis.call('GET', metaKey))
                        if ok and type(meta) == 'table' and meta.payload == payload then
                            redis.call('DEL', metaKey, 'staging:recovery-attempts:' .. ARGV[1])
                        end
                    end
                    return 1
                    """,
            Long.class);
    // A single Redis snapshot avoids counting a job twice when it moves to processing.
    static final long EXPRESS_POSITION = -1L;
    private static final DefaultRedisScript<Long> USER_QUEUE_POSITION = new DefaultRedisScript<>(
            """
            local payload = redis.call('GET', KEYS[1])
            if not payload then return 0 end
            if redis.call('GET', KEYS[2]) == KEYS[4] then return -1 end
            local ahead = redis.call('LPOS', KEYS[3], payload)
            if not ahead then return 0 end
            return ahead + 1 + redis.call('LLEN', KEYS[4]) + redis.call('EXISTS', KEYS[5])
            """, Long.class);
    private static final DefaultRedisScript<Long> STORE_QUEUE_MSG_IF_CURRENT = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end "
                    + "redis.call('SET', KEYS[2], ARGV[2], 'EX', ARGV[3]) "
                    + "redis.call('SET', KEYS[3], 'stored', 'EX', ARGV[4]) return 1",
            Long.class);
    private static final DefaultRedisScript<Long> STORE_QUEUE_MSG = new DefaultRedisScript<>(
            // A retry after a lost reply must not replace a newer Telegram card.
            "redis.call('SET', KEYS[1], ARGV[1], 'NX', 'EX', ARGV[2]); "
                    + "redis.call('SET', KEYS[2], 'stored', 'EX', ARGV[3]); "
                    + "if redis.call('GET', KEYS[1]) == ARGV[1] then return 1 end return 0",
            Long.class);
    private static final DefaultRedisScript<Long> REPLACE_REJECTED_QUEUE_MSG = new DefaultRedisScript<>(
            "local current=redis.call('GET',KEYS[1]); "
                    + "if current==ARGV[1] then return 1 end; "
                    + "if current~=ARGV[4] then return 0 end; "
                    + "redis.call('SET',KEYS[1],ARGV[1],'EX',ARGV[2]); "
                    + "redis.call('SET',KEYS[2],'stored','EX',ARGV[3]); return 1", Long.class);
    private static final DefaultRedisScript<Long> FINALIZE_QUEUE_MSG_REF = new DefaultRedisScript<>(
            "if redis.call('EXISTS', KEYS[1]) == 1 then "
                    + "redis.call('SET', KEYS[2], 'stored', 'EX', ARGV[2]); return 1 end "
                    + "local state = redis.call('GET', KEYS[2]); "
                    + "if state == 'stored' or state == 'missing_final' then return 1 end "
                    + "if state == 'pending' and ARGV[1] ~= 'true' then return 0 end "
                    + "redis.call('SET', KEYS[2], 'missing_final', 'EX', ARGV[2]); return 1",
            Long.class);

    private boolean releaseIfCurrent(long userId, String taskId) {
        return Long.valueOf(1L).equals(redis.execute(RELEASE_IF_CURRENT,
                Collections.singletonList(ACTIVE_EXPORT_PREFIX + userId), taskId));
    }

    private static final String ACTIVE_EXPORT_PREFIX = "active_export:";
    private static final String CANCEL_EXPORT_PREFIX = "cancel_export:";
    private static final String JOB_JSON_PREFIX = "job_json:";
    private static final String ACTIVE_PROCESSING_JOB_KEY = "active_processing_job";
    private static final String QUEUE_MSG_REF_STATE_PREFIX = "queue_msg_ref_state:";
    private static final long ACTIVE_EXPORT_TTL_MINUTES = 60;
    private static final long QUEUE_MSG_TTL_HOURS = 2;
    private static final long QUEUE_MSG_REF_STATE_TTL_DAYS = 7;
    private static final int TASK_ID_LENGTH = 16;
    private static final String EXPRESS_QUEUE_SUFFIX = "_express";
    private static final String SUBSCRIPTION_QUEUE_SUFFIX = "_subscription";

    private String enqueue(long userId, long userChatId, Object chatId, Integer topicId,
                           String fromDate, String toDate, String keywords, String excludeKeywords) {
        return enqueue(userId, userChatId, chatId, topicId, fromDate, toDate,
                keywords, excludeKeywords, null);
    }

    private String enqueue(long userId, long userChatId, Object chatId, Integer topicId,
                           String fromDate, String toDate, String keywords, String excludeKeywords,
                           String cancelButtonText) {
        return enqueue(userId, userChatId, chatId, topicId, fromDate, toDate,
                keywords, excludeKeywords, cancelButtonText, null);
    }

    String enqueue(long userId, long userChatId, Object chatId, Integer topicId,
                   String fromDate, String toDate, String keywords, String excludeKeywords,
                   String cancelButtonText, String periodPreset) {
        return enqueue(userId, userChatId, chatId, topicId, fromDate, toDate, keywords,
                excludeKeywords, cancelButtonText, periodPreset, null, null, null, null);
    }

    /** Re-enqueue the exact export selection behind an owner-bound AI recap offer. */
    public String enqueueShorter(long owner, long userChatId, com.tcleaner.ai.AiShorterExportService.Metadata metadata) {
        Objects.requireNonNull(metadata, "metadata");
        if (owner <= 0 || metadata.chatId() == null) {
            throw new IllegalArgumentException("Invalid shorter export metadata");
        }
        return enqueue(owner, userChatId, metadata.chatId(), metadata.topicId(), metadata.fromDate(),
                metadata.toDate(), metadata.keywords(), metadata.excludeKeywords(), null,
                metadata.periodPreset(), metadata.recoveryId(), metadata.limit(), metadata.offsetId(),
                metadata.preserveLinks());
    }

    private String enqueue(long userId, long userChatId, Object chatId, Integer topicId,
                           String fromDate, String toDate, String keywords, String excludeKeywords,
                           String cancelButtonText, String periodPreset, String recoveryId,
                           Integer limit, Integer offsetId, Boolean preserveLinks) {
        if (requiresPremium(userId, fromDate)) throw new ExportAccess.PremiumRequired();
        String taskId = "export_" + UUID.randomUUID().toString().replace("-", "").substring(0, TASK_ID_LENGTH);

        ExportJobPayload payload = ExportJobPayload.builder()
                .taskId(taskId)
                .userId(userId)
                .userChatId(userChatId)
                .language(Objects.requireNonNullElse(users.resolveLanguage(userId), BotLanguage.EN).getCode())
                .chatId(chatId)
                .topicId(topicId)
                .periodPreset(periodPreset)
                .fromDate(fromDate)
                .toDate(toDate)
                .keywords(keywords)
                .excludeKeywords(excludeKeywords)
                .cancelButtonText(cancelButtonText)
                .preserveLinks(preserveLinks != null ? preserveLinks
                        : (users.preservesLinks(userId) ? Boolean.TRUE : null))
                .recoveryId(recoveryId)
                .enqueuedAtMs(System.currentTimeMillis())
                .limit(limit == null ? 0 : limit)
                .offsetId(offsetId == null ? 0 : offsetId)
                .build();

        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new RuntimeException("Ошибка сериализации задачи", e);
        }

        String activeKey = ACTIVE_EXPORT_PREFIX + userId;
        String expressQueue = queueName + EXPRESS_QUEUE_SUFFIX;
        boolean cached = isLikelyCached(chatId);
        String targetQueue = cached ? expressQueue : queueName;
        List<String> keys = List.of(activeKey, JOB_JSON_PREFIX + taskId, "job_queue:" + taskId,
                QUEUE_MSG_REF_STATE_PREFIX + taskId, queueName, expressQueue, targetQueue, "worker:session_invalid", MAINTENANCE_KEY);
        Long result;
        try {
            result = redis.execute(ENQUEUE_INTERACTIVE, keys, taskId, json,
                    String.valueOf(TimeUnit.MINUTES.toSeconds(ACTIVE_EXPORT_TTL_MINUTES)),
                    String.valueOf(TimeUnit.DAYS.toSeconds(QUEUE_MSG_REF_STATE_TTL_DAYS)), "1000");
        } catch (RuntimeException error) {
            // A lost response may follow a committed Lua script. Preserve the
            // reservation and verify the stored payload rather than releasing it.
            try {
                if (json.equals(redis.opsForValue().get(JOB_JSON_PREFIX + taskId))) {
                    result = 1L;
                } else {
                    throw error;
                }
            } catch (RuntimeException verifyError) {
                if (verifyError != error) {
                    error.addSuppressed(verifyError);
                }
                throw error;
            }
        }
        if (Long.valueOf(0).equals(result)) {
            throw new IllegalStateException("Экспорт уже активен: " + redis.opsForValue().get(activeKey));
        }
        if (Long.valueOf(-1).equals(result)) {
            throw new java.util.concurrent.RejectedExecutionException("Очередь экспортов заполнена");
        }
        if (Long.valueOf(-3).equals(result)) {
            throw new java.util.concurrent.RejectedExecutionException(
                    "Redis требует резерв памяти для завершения текущих экспортов");
        }
        if (Long.valueOf(-4).equals(result)) {
            throw new WorkerUnavailableException();
        }
        if (!Long.valueOf(1).equals(result)) {
            throw new org.springframework.dao.DataAccessResourceFailureException("Не удалось поставить экспорт в очередь");
        }
        log.info("Задача {} добавлена в очередь {} (chat_id={}, cached={})", taskId, targetQueue, chatId, cached);
        publishExportStarted(taskId, userId, chatId, topicId, fromDate, toDate, keywords, excludeKeywords);
        return taskId;
    }

    static final class WorkerUnavailableException extends RuntimeException {
        WorkerUnavailableException() {
            super("Export worker is unavailable");
        }
    }

    public boolean isLikelyCached(Object chatId) {
        try {
            String input = String.valueOf(chatId);
            // Сначала пробуем через canonical маппинг (username → numeric ID)
            String canonical = redis.opsForValue().get("canonical:" + input);
            if (canonical == null) {
                // Числовой ID — пробуем напрямую
                canonical = input;
            }
            String ranges = redis.opsForValue().get("cache:ranges:" + canonical);
            return ranges != null && !ranges.equals("[]");
        } catch (Exception e) {
            log.debug("Не удалось проверить кэш для {}: {}", chatId, e.getMessage());
            return false;
        }
    }

    public long getSubscriptionQueueLength() {
        String queue = queueName + SUBSCRIPTION_QUEUE_SUFFIX;
        Long size = redis.execute(SUBSCRIPTION_BACKLOG, List.of(queue, queue + "_processing"));
        return size == null ? 0 : size;
    }

    public long getQueueLength() {
        Long main = redis.opsForList().size(queueName);
        Long express = redis.opsForList().size(queueName + EXPRESS_QUEUE_SUFFIX);
        Long subscription = redis.opsForList().size(queueName + SUBSCRIPTION_QUEUE_SUFFIX);
        return (main != null ? main : 0L) + (express != null ? express : 0L) + (subscription != null ? subscription : 0L);
    }

    /**
     * Returns the aggregate interactive backlog, independent of any specific task.
     * Background subscription jobs are deliberately excluded because users cannot
     * see or manage those jobs from their export message.
     */
    public long getUserQueueLength() {
        Long main = redis.opsForList().size(queueName);
        Long express = redis.opsForList().size(queueName + EXPRESS_QUEUE_SUFFIX);
        return (main != null ? main : 0L) + (express != null ? express : 0L);
    }

    public boolean hasActiveProcessingJob() {
        return Boolean.TRUE.equals(redis.hasKey(ACTIVE_PROCESSING_JOB_KEY));
    }

    /** One-based rank, EXPRESS_POSITION for a cache hint, or zero once claimed. */
    long getUserQueuePosition(String taskId) {
        Long rank = redis.execute(USER_QUEUE_POSITION,
                List.of(JOB_JSON_PREFIX + taskId, "job_queue:" + taskId, queueName,
                        queueName + EXPRESS_QUEUE_SUFFIX, ACTIVE_PROCESSING_JOB_KEY));
        return rank == null ? 0 : rank;
    }

    public boolean storeQueueMsgId(String taskId, long userChatId, int msgId) {
        return persistQueueMessage(taskId, STORE_QUEUE_MSG, userChatId + ":" + msgId,
                String.valueOf(TimeUnit.HOURS.toSeconds(QUEUE_MSG_TTL_HOURS)),
                String.valueOf(TimeUnit.DAYS.toSeconds(QUEUE_MSG_REF_STATE_TTL_DAYS)));
    }

    boolean replaceRejectedQueueMessage(String taskId, QueueMessageRef old, int replacement) {
        return persistQueueMessage(taskId, REPLACE_REJECTED_QUEUE_MSG, old.chatId() + ":" + replacement,
                String.valueOf(TimeUnit.HOURS.toSeconds(QUEUE_MSG_TTL_HOURS)),
                String.valueOf(TimeUnit.DAYS.toSeconds(QUEUE_MSG_REF_STATE_TTL_DAYS)), old.chatId() + ":" + old.messageId());
    }

    private boolean persistQueueMessage(String taskId, DefaultRedisScript<Long> script, Object... args) {
        var keys = List.of("queue_msg:" + taskId, QUEUE_MSG_REF_STATE_PREFIX + taskId);
        try {
            Long stored;
            try {
                stored = redis.execute(script, keys, args);
            } catch (org.springframework.dao.DataAccessException firstFailure) {
                stored = redis.execute(script, keys, args);
            }
            return Long.valueOf(1L).equals(stored);
        } catch (Exception ex) {
            log.warn("Не удалось сохранить ссылку на сообщение taskId={}: {}", taskId, ex.getMessage());
            return false;
        }
    }

    public boolean storeQueueMsgIdIfCurrent(long userId, String taskId, long userChatId, int msgId) {
        try {
            Long stored = redis.execute(STORE_QUEUE_MSG_IF_CURRENT,
                    List.of(ACTIVE_EXPORT_PREFIX + userId, "queue_msg:" + taskId,
                            QUEUE_MSG_REF_STATE_PREFIX + taskId),
                    taskId, userChatId + ":" + msgId,
                    String.valueOf(TimeUnit.HOURS.toSeconds(QUEUE_MSG_TTL_HOURS)),
                    String.valueOf(TimeUnit.DAYS.toSeconds(QUEUE_MSG_REF_STATE_TTL_DAYS)));
            return Long.valueOf(1L).equals(stored);
        } catch (Exception ex) {
            log.warn("Не удалось сохранить ссылку на сообщение taskId={}: {}", taskId, ex.getMessage());
            return false;
        }
    }

    /**
     * Records that no future task-message reference is expected. The initial
     * queue-message send can still be in flight when /cancel runs, so callers
     * may leave a pending attempt untouched until that send completes.
     */
    public boolean markQueueMessageRefFinal(String taskId, boolean initialSendFinished) {
        try {
            Long finalized = redis.execute(FINALIZE_QUEUE_MSG_REF,
                    List.of("queue_msg:" + taskId, QUEUE_MSG_REF_STATE_PREFIX + taskId),
                    Boolean.toString(initialSendFinished),
                    String.valueOf(TimeUnit.DAYS.toSeconds(QUEUE_MSG_REF_STATE_TTL_DAYS)));
            return Long.valueOf(1L).equals(finalized);
        } catch (Exception ex) {
            log.warn("Не удалось зафиксировать отсутствие ссылки taskId={}: {}", taskId, ex.getMessage());
            return false;
        }
    }

    /** True when a missing queue message reference cannot appear later. */
    public boolean isQueueMessageRefFinal(String taskId) {
        String state = redis.opsForValue().get(QUEUE_MSG_REF_STATE_PREFIX + taskId);
        // A live export is enqueued with a `pending` state before it becomes
        // visible to the worker. If that state has expired, there can no
        // longer be an in-flight initial send that may publish a late link.
        // Treating absence as final also lets old worker events leave the PEL
        // after Redis expires this marker instead of retrying forever.
        return state == null || "stored".equals(state) || "missing_final".equals(state);
    }

    boolean hasFailureNotice(String taskId, long chatId) {
        return Long.toString(chatId).equals(redis.opsForValue().get("failure_notice:" + taskId));
    }

    boolean isFailureNoticePending(String taskId, long chatId) {
        return Long.toString(chatId).equals(redis.opsForValue().get("failure_notice_pending:" + taskId));
    }

    public QueueMessageRef getQueueMessageRef(String taskId) {
        String raw = redis.opsForValue().get("queue_msg:" + taskId);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            // Backfill the durable tombstone for references created before the
            // state key was introduced. If queue_msg later expires, consumers
            // can distinguish that from an initial send still being in flight.
            redis.opsForValue().set(QUEUE_MSG_REF_STATE_PREFIX + taskId, "stored",
                    QUEUE_MSG_REF_STATE_TTL_DAYS, TimeUnit.DAYS);
        } catch (Exception ex) {
            log.debug("Не удалось обновить состояние queue_msg taskId={}: {}", taskId, ex.getMessage());
        }
        int separator = raw.indexOf(':');
        if (separator <= 0 || separator == raw.length() - 1) {
            log.warn("Некорректная ссылка на сообщение очереди taskId={}", taskId);
            return null;
        }
        try {
            return new QueueMessageRef(
                    Long.parseLong(raw.substring(0, separator)),
                    Integer.parseInt(raw.substring(separator + 1)));
        } catch (NumberFormatException ex) {
            log.warn("Некорректная ссылка на сообщение очереди taskId={}", taskId);
            return null;
        }
    }

    public record QueueMessageRef(long chatId, int messageId) {
    }

    public enum CancelStatus {
        REQUESTED,
        TOO_LATE,
        NOT_ACTIVE
    }

    public record CancelRequestResult(CancelStatus status, boolean removedFromQueue) {
        public boolean accepted() {
            return status == CancelStatus.REQUESTED;
        }
    }

    String currentExportReservation(long userId) {
        return redis.opsForValue().get(ACTIVE_EXPORT_PREFIX + userId);
    }

    public String getActiveExport(long userId) {
        String taskId = currentExportReservation(userId);
        if (taskId == null) {
            return null;
        }

        // Проверяем статус задачи + размеры очередей + наличие payload одним pipeline.
        // jobPayloadExists нужен, чтобы не возвращать taskId при queueSize>0 от ЧУЖИХ задач
        // когда наш payload уже удалён (cancel/rollback) — иначе пользователь ложно видит
        // "экспорт активен" пока active_export не протухнет по TTL.
        @SuppressWarnings("unchecked")
        List<Object> results = redis.executePipelined(new SessionCallback<Object>() {
            @Override
            public Object execute(RedisOperations ops) {
                ops.hasKey("job:processing:" + taskId);
                ops.hasKey("job:completed:" + taskId);
                ops.hasKey("job:failed:" + taskId);
                ops.opsForList().size(queueName);
                ops.opsForList().size(queueName + EXPRESS_QUEUE_SUFFIX);
                ops.hasKey(JOB_JSON_PREFIX + taskId);
                ops.opsForList().size(queueName + "_processing");
                ops.opsForList().size(queueName + EXPRESS_QUEUE_SUFFIX + "_processing");
                ops.hasKey("job:cancelled_event:" + taskId);
                ops.opsForSet().isMember("staging:jobs", taskId);
                return null;
            }
        });
        boolean isProcessing = Boolean.TRUE.equals(results.get(0));
        boolean isCompleted = Boolean.TRUE.equals(results.get(1));
        boolean isFailed = Boolean.TRUE.equals(results.get(2));
        long queueSize = results.get(3) instanceof Number n3 ? n3.longValue() : 0L;
        long expressSize = results.get(4) instanceof Number n4 ? n4.longValue() : 0L;
        boolean jobPayloadExists = Boolean.TRUE.equals(results.get(5));
        long processingQueueSize = results.get(6) instanceof Number n6 ? n6.longValue() : 0L;
        long expressProcessingQueueSize = results.get(7) instanceof Number n7 ? n7.longValue() : 0L;
        boolean cancellationCompleted = Boolean.TRUE.equals(results.get(8));
        boolean stagingTracked = Boolean.TRUE.equals(results.get(9));

        if (isCompleted || isFailed || cancellationCompleted) {
            // Задача завершена, но ключ не был очищен — чистим
            log.info("Очищаю протухший active_export для user {} (task {} завершена)", userId, taskId);
            releaseIfCurrent(userId, taskId);
            return null;
        }

        if (isProcessing) {
            // Задача в обработке — действительно активна
            return taskId;
        }

        if ((stagingTracked
                || queueSize + expressSize + processingQueueSize + expressProcessingQueueSize > 0)
                && jobPayloadExists) {
            // Очередь не пуста И наш payload жив — наша задача там
            return taskId;
        }

        // Payload отсутствует ИЛИ очередь пуста — наш taskId не найден
        log.info("Очищаю протухший active_export для user {} (task {} не найдена)", userId, taskId);
        releaseIfCurrent(userId, taskId);
        return null;
    }

    /**
     * Отменяет экспорт, только если сырое значение {@code active_export:{userId}}
     * равно {@code expectedTaskId}. Не использует {@link #getActiveExport(long)}:
     * тот удаляет ключ, если задача уже снята с очереди, но ещё не помечена processing.
     *
     * @return true, если отмена была принята
     */
    public boolean cancelExportIfCurrent(long userId, String expectedTaskId) {
        CancelRequestResult result = requestCancelIfCurrent(userId, expectedTaskId);
        completeCancelRequest(userId, expectedTaskId, result);
        return result.accepted();
    }

    /** Request cancellation before the bot updates the task message. */
    public CancelRequestResult requestCancelIfCurrent(long userId, String expectedTaskId) {
        return requestCancel(userId, expectedTaskId);
    }

    /** Atomically remove a still-queued task, persist cancellation, and append its event. */
    public void completeCancelRequest(long userId, String taskId, CancelRequestResult result) {
        completeCancelRequest(userId, taskId, result, false);
    }

    /**
     * Atomically finalizes a queued cancellation and publishes whether the bot
     * has finished all attempts to persist a task-message reference.
     */
    public void completeCancelRequest(long userId, String taskId, CancelRequestResult result,
                                      boolean queueMessageRefFinal) {
        if (result == null || !result.accepted()) {
            return;
        }
        boolean queueMessageRefFinalized = !queueMessageRefFinal
                || markQueueMessageRefFinal(taskId, false);
        if (queueMessageRefFinal && !queueMessageRefFinalized) {
            log.info("Ссылка taskId={} ещё может появиться; финальность отложена", taskId);
        }
        try {
            StatsEventPayload event = StatsEventPayload.builder()
                    .type(StatsEventType.EXPORT_CANCELLED)
                    .taskId(taskId)
                    .botUserId(userId)
                    .status("cancelled")
                    .source("bot")
                    .queueMessageRefFinal(queueMessageRefFinalized && queueMessageRefFinal
                            ? Boolean.TRUE : null)
                    .ts(Instant.now())
                    .build();
            String eventJson = objectMapper.writeValueAsString(event);
            Long completed = redis.execute(COMPLETE_QUEUED_CANCEL,
                    List.of(CANCEL_EXPORT_PREFIX + taskId, "job:completed:" + taskId,
                            JOB_JSON_PREFIX + taskId, "job_queue:" + taskId,
                            statsStreamKey, queueName, queueName + EXPRESS_QUEUE_SUFFIX,
                            "job:cancelled_event:" + taskId, "job:failed:" + taskId),
                    taskId, Instant.now().toString(), String.valueOf(TimeUnit.HOURS.toSeconds(24)),
                    eventJson, String.valueOf(statsStreamMaxLen));
            if (Long.valueOf(1L).equals(completed)) {
                log.info("Задача {} удалена из очереди и отмена зафиксирована атомарно", taskId);
            }
        } catch (Exception ex) {
            log.warn("Не удалось атомарно завершить отмену очереди taskId={}: {}",
                    taskId, ex.getMessage());
        }
    }

    public boolean isJobCancelled(String taskId) {
        try {
            return Boolean.TRUE.equals(redis.hasKey("job:cancelled_event:" + taskId))
                    && Boolean.TRUE.equals(redis.hasKey("job:completed:" + taskId));
        } catch (Exception ex) {
            log.warn("Не удалось проверить отмену taskId={}: {}", taskId, ex.getMessage());
            return false;
        }
    }

    public boolean isQueueProgressAllowed(long userId, String taskId, long chatId, int messageId) {
        try {
            @SuppressWarnings("unchecked")
            List<Object> state = redis.executePipelined(new SessionCallback<Object>() {
                @Override
                public Object execute(RedisOperations ops) {
                    ops.opsForValue().get(ACTIVE_EXPORT_PREFIX + userId);
                    ops.hasKey(CANCEL_EXPORT_PREFIX + taskId);
                    ops.hasKey("job:completed:" + taskId);
                    ops.hasKey("job:failed:" + taskId);
                    ops.hasKey("job:cancelled_event:" + taskId);
                    ops.opsForValue().get("queue_msg:" + taskId);
                    return null;
                }
            });
            return taskId.equals(state.get(0))
                    && !Boolean.TRUE.equals(state.get(1))
                    && !Boolean.TRUE.equals(state.get(2))
                    && !Boolean.TRUE.equals(state.get(3))
                    && !Boolean.TRUE.equals(state.get(4))
                    && (chatId + ":" + messageId).equals(state.get(5));
        } catch (Exception ex) {
            log.warn("Не удалось проверить разрешение queue update taskId={}: {}", taskId, ex.getMessage());
            return false;
        }
    }

    public boolean isJobCompleted(String taskId) {
        try {
            return Boolean.TRUE.equals(redis.hasKey("job:completed:" + taskId));
        } catch (Exception ex) {
            log.warn("Не удалось проверить завершение отмены taskId={}: {}", taskId, ex.getMessage());
            return false;
        }
    }

    public void cancelExport(long userId) {
        String taskId = currentExportReservation(userId);
        if (taskId == null) {
            log.warn("Нет активного экспорта для пользователя {}", userId);
            return;
        }
        CancelRequestResult result = requestCancelIfCurrent(userId, taskId);
        completeCancelRequest(userId, taskId, result);
    }

    private CancelRequestResult requestCancel(long userId, String taskId) {
        // A ready/staging list has no TTL. Cancellation must survive until the payload is finalized.
        // Treat unconfirmed delivery as too late even after the worker moves it to manual review.
        // A stale callback cannot cancel a newer task, and a send in flight is never called cancelled.
        Long result = redis.execute(CANCEL_IF_CURRENT,
                List.of(ACTIVE_EXPORT_PREFIX + userId, CANCEL_EXPORT_PREFIX + taskId,
                        "job:completed:" + taskId, "job:failed:" + taskId,
                        "job:sending:" + taskId, "job:cancelled_event:" + taskId,
                        "job:delivery-started:" + taskId, "recovery:review:blocked:" + taskId), taskId);
        if (Long.valueOf(2L).equals(result)) {
            return new CancelRequestResult(CancelStatus.TOO_LATE, false);
        }
        if (!Long.valueOf(1L).equals(result)) {
            return new CancelRequestResult(CancelStatus.NOT_ACTIVE, false);
        }

        log.info("Запрошена отмена экспорта {} для пользователя {}", taskId, userId);
        // Keep the payload in its ready queue until completeCancelRequest can
        // atomically remove it and persist the terminal event. If that commit
        // fails, the worker still receives the durable cancel flag and finalizes it.
        return new CancelRequestResult(CancelStatus.REQUESTED, false);
    }

    /**
     * Помещает subscription-задачу в low-priority очередь (queueName + "_subscription").
     * Отличия от обычного enqueue:
     *   - taskId имеет префикс "sub_" вместо "export_"
     *   - не выставляет active_export:<userId> блокировку (subscription — фоновая)
     *   - добавляет в job-JSON поля "source":"subscription" и "subscription_id":<id>
     *   - очередь {queueName}_subscription вместо main/express
     *
     * @param userId         пользователь, для которого подписка
     * @param userChatId     куда доставить результат (обычно = userId для ЛС)
     * @param chatIdentifier @username или t.me/... идентификатор целевого чата
     * @param fromDate       ISO-строка начала окна (не null)
     * @param toDate         ISO-строка конца окна (не null)
     * @param subscriptionId id подписки в БД для обратной связи
     * @return taskId созданной задачи
     */
    public String enqueueSubscription(long userId, long userChatId, String chatIdentifier,
                                      String fromDate, String toDate, long subscriptionId) {
        return enqueueSubscription(userId, userChatId, chatIdentifier, null, fromDate, toDate, subscriptionId);
    }

    public String enqueueSubscription(long userId, long userChatId, String chatIdentifier, Integer topicId,
                                      String fromDate, String toDate, long subscriptionId) {
        return enqueueSubscription(userId, userChatId, chatIdentifier, topicId, fromDate, toDate,
                subscriptionId, false);
    }

    public String enqueueSubscription(long userId, long userChatId, String chatIdentifier, Integer topicId,
                                      String fromDate, String toDate, long subscriptionId, boolean preserveLinks) {
        if (access != null && access.requiresPremium(userId, fromDate)) {
            fromDate = ExportAccess.firstFreeDate().atStartOfDay().format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            if (toDate != null && toDate.compareTo(fromDate) < 0) throw new ExportAccess.PremiumRequired();
        }
        String taskId = subscriptionTaskId(userId, subscriptionId, fromDate == null ? null : toDate);

        ExportJobPayload payload = ExportJobPayload.builder()
                .taskId(taskId)
                .userId(userId)
                .userChatId(userChatId)
                .language(Objects.requireNonNullElse(users.resolveLanguage(userId), BotLanguage.EN).getCode())
                .chatId(chatIdentifier)
                .topicId(topicId)
                .fromDate(fromDate)
                .toDate(toDate)
                .source(ExportSource.SUBSCRIPTION.name().toLowerCase())
                .subscriptionId(subscriptionId)
                .enqueuedAtMs(System.currentTimeMillis())
                .preserveLinks(preserveLinks ? Boolean.TRUE : null)
                .build();

        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new RuntimeException("Ошибка сериализации subscription-задачи", e);
        }

        String targetQueue = queueName + SUBSCRIPTION_QUEUE_SUFFIX;
        Long enqueued = redis.execute(ENQUEUE_SUBSCRIPTION,
                List.of(JOB_JSON_PREFIX + taskId, "job_queue:" + taskId, targetQueue,
                        "subscription:accepted:" + taskId, MAINTENANCE_KEY, targetQueue + "_processing"),
                json, Long.toString(TimeUnit.MINUTES.toSeconds(ACTIVE_EXPORT_TTL_MINUTES)));
        if (Long.valueOf(2L).equals(enqueued)) {
            return taskId;
        }
        if (Long.valueOf(-4L).equals(enqueued)) throw new WorkerUnavailableException();
        if (Long.valueOf(-5L).equals(enqueued)) {
            throw new java.util.concurrent.RejectedExecutionException("Subscription queue full");
        }
        if (Long.valueOf(-1L).equals(enqueued)) {
            throw new java.util.concurrent.RejectedExecutionException(
                    "Redis requires memory reserve for active export completion");
        }
        if (!Long.valueOf(1L).equals(enqueued)) {
            throw new IllegalStateException("Failed to atomically enqueue subscription task " + taskId);
        }
        log.info("Subscription task {} enqueued to {}", taskId, targetQueue);

        StatsStreamPublisher publisher = statsPublisherProvider.getIfAvailable();
        if (publisher != null) {
            try {
                publisher.publish(StatsEventPayload.builder()
                        .type(StatsEventType.EXPORT_STARTED)
                        .taskId(taskId)
                        .botUserId(userId)
                        .chatIdRaw(chatIdentifier)
                        .topicId(topicId)
                        .fromDate(fromDate)
                        .toDate(toDate)
                        .status("queued")
                        .source("subscription")
                        .ts(Instant.now())
                        .build());
            } catch (Exception ex) {
                log.debug("Публикация события статистики (subscription) не удалась: {}", ex.getMessage());
            }
        }

        return taskId;
    }

    String subscriptionTaskId(long owner, long subscriptionId, String end) {
        UUID run = end == null ? UUID.randomUUID()
                : UUID.nameUUIDFromBytes((queueName + ":" + owner + ":" + subscriptionId + ":" + end)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return "sub_" + run.toString().replace("-", "");
    }

    private void publishExportStarted(String taskId, long userId, Object chatId, Integer topicId,
                                      String fromDate, String toDate,
                                      String keywords, String excludeKeywords) {
        publishStats(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED)
                .taskId(taskId)
                .botUserId(userId)
                .chatIdRaw(String.valueOf(chatId))
                .topicId(topicId)
                .fromDate(fromDate)
                .toDate(toDate)
                .keywords(keywords)
                .excludeKeywords(excludeKeywords)
                .status("queued")
                .source("bot")
                .ts(Instant.now())
                .build());
    }

    private void publishStats(StatsEventPayload payload) {
        StatsStreamPublisher publisher = statsPublisherProvider.getIfAvailable();
        if (publisher == null) {
            return;
        }
        try {
            publisher.publish(payload);
        } catch (Exception ex) {
            log.debug("Публикация события статистики не удалась: {}", ex.getMessage());
        }
    }
}
