package com.tcleaner.dashboard.service.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.dto.CacheMetricsDto;
import com.tcleaner.dashboard.repository.ChatRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import io.lettuce.core.AclSetuserArgs;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.protocol.CommandType;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Transactional
@DisplayName("CacheMetricsService")
class CacheMetricsServiceTest {
    @Autowired private ChatRepository chatRepo;
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private ValueOperations<String, String> ops;
    private CacheMetricsService service;

    private RedisStandaloneConfiguration configuration() {
        var config = new RedisStandaloneConfiguration(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")));
        config.setDatabase(14);
        return config;
    }

    @BeforeEach
    void setUp() {
        factory = new LettuceConnectionFactory(configuration());
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        ops = redis.opsForValue();
        clearKeys();
        service = new CacheMetricsService(redis, chatRepo, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        try {
            if (redis != null) clearKeys();
        } finally {
            if (factory != null) factory.destroy();
        }
    }

    private void clearKeys() {
        redis.delete(List.of(CacheMetricsService.SNAPSHOT_KEY, "canonical:-1001", "canonical:-1001:type",
                "canonical:-1002", "canonical:-1002:type", "canonical:-999", "canonical:-999:type",
                "canonical:1", "canonical:1:type"));
    }

    private static Chat.ChatBuilder chat(String id) {
        return Chat.builder().canonicalChatId(id).chatIdRaw(id).firstSeen(Instant.now()).lastSeen(Instant.now());
    }

    private CacheMetricsDto readWithoutMultiGet(String snapshot) {
        String user = "metrics-" + UUID.randomUUID();
        String password = UUID.randomUUID().toString();
        var config = configuration();
        config.setUsername(user);
        config.setPassword(password);
        var restricted = new LettuceConnectionFactory(config);
        var admin = RedisClient.create(RedisURI.create(config.getHostName(), config.getPort()));
        try (var connection = admin.connect()) {
            var commands = connection.sync();
            var permissions = new AclSetuserArgs().on().addPassword(password).allKeys()
                    .addCommand(CommandType.GET).addCommand(CommandType.SELECT).addCommand(CommandType.PING);
            assertThat(commands.aclSetuser(user, permissions)).isEqualTo("OK");
            try {
                restricted.afterPropertiesSet();
                var reader = new StringRedisTemplate(restricted);
                assertThat(reader.opsForValue().get(CacheMetricsService.SNAPSHOT_KEY)).isEqualTo(snapshot);
                org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        reader.opsForValue().multiGet(List.of("canonical:-1001", "canonical:-1001:type")))
                        .hasStackTraceContaining("NOPERM");
                return new CacheMetricsService(reader, chatRepo, new ObjectMapper()).get();
            } finally {
                commands.aclDeluser(user);
            }
        } finally {
            restricted.destroy();
            admin.shutdown();
        }
    }

    @Test
    @DisplayName("нет снапшота → available=false")
    void missingSnapshotUnavailable() {

        CacheMetricsDto dto = service.get();

        assertThat(dto.available()).isFalse();
        assertThat(dto.topChats()).isEmpty();
        assertThat(dto.usedBytes()).isZero();
    }

    @Test
    @DisplayName("битый JSON → available=false, без исключения")
    void corruptJson() {
        ops.set(CacheMetricsService.SNAPSHOT_KEY, "{not-json");

        CacheMetricsDto dto = service.get();
        assertThat(dto.available()).isFalse();
    }

    @Test
    @DisplayName("Redis-ошибка → available=false (fallback)")
    void redisFailure() {
        redis.opsForList().leftPush(CacheMetricsService.SNAPSHOT_KEY, "wrong-type");

        CacheMetricsDto dto = service.get();
        assertThat(dto.available()).isFalse();
    }

    @Test
    @DisplayName("валидный снапшот + enrichment из ChatRepository")
    void enrichedFromRepository() {
        String json = """
                {
                  "used_bytes": 1500,
                  "limit_bytes": 10000,
                  "pct": 15.0,
                  "total_chats": 2,
                  "total_messages": 30,
                  "generated_at": 1700000000.5,
                  "top_chats": [
                    {"chat_id": -1001, "topic_id": 0, "msg_count": 20,
                     "size_bytes": 1000, "last_accessed": 1700000000.0, "pct": 66.67},
                    {"chat_id": -1002, "topic_id": 0, "msg_count": 10,
                     "size_bytes": 500, "last_accessed": 1699000000.0, "pct": 33.33}
                  ],
                  "heatmap": {
                    "hot": {"chat_count": 1, "size_bytes": 1000},
                    "warm": {"chat_count": 1, "size_bytes": 500},
                    "cold": {"chat_count": 0, "size_bytes": 0}
                  }
                }
                """;
        ops.set(CacheMetricsService.SNAPSHOT_KEY, json);
        chatRepo.saveAllAndFlush(List.of(
                chat("-1001")
                        .chatTitle("Group A").chatType("supergroup").build(),
                chat("-1002")
                        .chatTitle("Channel B").chatType("channel").build()));
        // 2 chats × 2 keys (canonical + canonical:type) = 4 nulls (Redis unset)

        CacheMetricsDto dto = service.get();

        assertThat(dto.available()).isTrue();
        assertThat(dto.usedBytes()).isEqualTo(1500);
        assertThat(dto.limitBytes()).isEqualTo(10000);
        assertThat(dto.totalChats()).isEqualTo(2);
        assertThat(dto.topChats()).hasSize(2);
        assertThat(dto.topChats().get(0).title()).isEqualTo("Group A");
        assertThat(dto.topChats().get(0).chatType()).isEqualTo("supergroup");
        assertThat(dto.topChats().get(1).title()).isEqualTo("Channel B");
        assertThat(dto.heatmap()).hasSize(3);
        assertThat(dto.chatTypeSegmentation()).containsKeys("supergroup", "channel");
        assertThat(dto.chatTypeSegmentation().get("supergroup").sizeBytes()).isEqualTo(1000);
    }

    @Test
    @DisplayName("чат не найден в ChatRepository → сегментация 'unknown', title=null")
    void unknownChatFallsBackToUnknownSegment() {
        String json = """
                {
                  "used_bytes": 100, "limit_bytes": 1000, "pct": 10.0,
                  "total_chats": 1, "total_messages": 5, "generated_at": 0,
                  "top_chats": [
                    {"chat_id": -999, "topic_id": 0, "msg_count": 5,
                     "size_bytes": 100, "last_accessed": 0, "pct": 100.0}
                  ],
                  "heatmap": {}
                }
                """;
        ops.set(CacheMetricsService.SNAPSHOT_KEY, json);

        CacheMetricsDto dto = service.get();

        assertThat(dto.topChats().get(0).title()).isNull();
        assertThat(dto.topChats().get(0).chatType()).isNull();
        assertThat(dto.chatTypeSegmentation()).containsKey("unknown");
    }

    @Test
    @DisplayName("Redis canonical:{id} → username в DTO, canonical:{id}:type перекрывает DB")
    void redisCanonicalMappingsEnrichUsernameAndType() {
        String json = """
                {
                  "used_bytes": 100, "limit_bytes": 1000, "pct": 10.0,
                  "total_chats": 1, "total_messages": 5, "generated_at": 0,
                  "top_chats": [
                    {"chat_id": -1001, "topic_id": 0, "msg_count": 5,
                     "size_bytes": 100, "last_accessed": 0, "pct": 100.0}
                  ],
                  "heatmap": {}
                }
                """;
        ops.set(CacheMetricsService.SNAPSHOT_KEY, json);
        // batch multiGet: [canonical:-1001, canonical:-1001:type] → ["groupa", "channel"]
        ops.set("canonical:-1001", "groupa");
        ops.set("canonical:-1001:type", "channel");
        chatRepo.saveAllAndFlush(List.of(
                chat("-1001")
                        .chatTitle("Group A").chatType("supergroup").build()));

        CacheMetricsDto dto = service.get();

        assertThat(dto.topChats().get(0).username()).isEqualTo("groupa");
        assertThat(dto.topChats().get(0).title()).isEqualTo("Group A");
        assertThat(dto.topChats().get(0).chatType()).isEqualTo("channel");
        assertThat(dto.chatTypeSegmentation()).containsKey("channel");
    }

    @Test
    @DisplayName("canonical:{id} содержит numeric-id → username=null (не путать с id)")
    void redisCanonicalNumericIsNotUsername() {
        String json = """
                {
                  "used_bytes": 100, "limit_bytes": 1000, "pct": 10.0,
                  "total_chats": 1, "total_messages": 5, "generated_at": 0,
                  "top_chats": [
                    {"chat_id": -1001, "topic_id": 0, "msg_count": 5,
                     "size_bytes": 100, "last_accessed": 0, "pct": 100.0}
                  ],
                  "heatmap": {}
                }
                """;
        ops.set(CacheMetricsService.SNAPSHOT_KEY, json);
        // canonical:-1001 = "-1001" → numeric-id, должно фильтроваться → username=null
        ops.set("canonical:-1001", "-1001");

        CacheMetricsDto dto = service.get();
        assertThat(dto.topChats().get(0).username()).isNull();
    }

    @ParameterizedTest(name = "blank username #{index} -> null")
    @ValueSource(strings = {
            "   ",
            "\t",
            "\n",
            " \t\n ",
            "\u00A0",
            "\u00A0\u00A0\u00A0",
            "\u2003",
            " \u00A0\t ",
            "\u200B",
            "\u200B\u200C\u200D",
            "\uFEFF",
            " \u200B "
    })
    @DisplayName("blank/whitespace + zero-width (NBSP, em-space, ZWSP, ZWNJ, ZWJ, BOM) -> null")
    void blankUsernameBecomesNull(String blank) {
        String json = """
                {
                  "used_bytes": 100, "limit_bytes": 1000, "pct": 10.0,
                  "total_chats": 1, "total_messages": 5, "generated_at": 0,
                  "top_chats": [
                    {"chat_id": -1001, "topic_id": 0, "msg_count": 5,
                     "size_bytes": 100, "last_accessed": 0, "pct": 100.0}
                  ],
                  "heatmap": {}
                }
                """;
        ops.set(CacheMetricsService.SNAPSHOT_KEY, json);
        ops.set("canonical:-1001", blank);

        CacheMetricsDto dto = service.get();
        assertThat(dto.topChats().get(0).username()).isNull();
    }

    @Test
    @DisplayName("Redis вернул пустую строку → username=null (документирует, не регрессирует)")
    void emptyUsernameBecomesNull() {
        // Пустая строка нуллировалась и до isBlank()-фикса: allMatch(isDigit) на пустом стриме
        // возвращает true (vacuous truth) → попадала в digit-фильтр. Sentinel на whitespace —
        // в blankUsernameBecomesNull. Этот тест фиксирует поведение для empty-string чтобы
        // будущая правка digit-фильтра не сломала контракт молча.
        String json = """
                {
                  "used_bytes": 100, "limit_bytes": 1000, "pct": 10.0,
                  "total_chats": 1, "total_messages": 5, "generated_at": 0,
                  "top_chats": [
                    {"chat_id": -1001, "topic_id": 0, "msg_count": 5,
                     "size_bytes": 100, "last_accessed": 0, "pct": 100.0}
                  ],
                  "heatmap": {}
                }
                """;
        ops.set(CacheMetricsService.SNAPSHOT_KEY, json);
        ops.set("canonical:-1001", "");

        CacheMetricsDto dto = service.get();
        assertThat(dto.topChats().get(0).username()).isNull();
    }

    @Test
    @DisplayName("top_chats=null → enrichment пропущен, heatmap всё равно строится")
    void nullTopChatsStillBuildsDto() {
        String json = """
                {"used_bytes":100,"limit_bytes":1000,"pct":10.0,
                 "total_chats":0,"total_messages":0,"generated_at":0,
                 "top_chats":null,
                 "heatmap":{"hot":{"chat_count":1,"size_bytes":50}}}""";
        ops.set(CacheMetricsService.SNAPSHOT_KEY, json);

        CacheMetricsDto dto = service.get();

        assertThat(dto.available()).isTrue();
        assertThat(dto.topChats()).isEmpty();
        assertThat(dto.heatmap()).hasSize(1);
        assertThat(dto.chatTypeSegmentation()).isEmpty();
    }

    @Test
    @DisplayName("top_chats=[] (пустой массив) → enrichment пропущен")
    void emptyTopChatsSkipsEnrichment() {
        String json = """
                {"used_bytes":0,"limit_bytes":0,"pct":0,"total_chats":0,"total_messages":0,
                 "generated_at":0,"top_chats":[],"heatmap":{}}""";
        ops.set(CacheMetricsService.SNAPSHOT_KEY, json);

        CacheMetricsDto dto = service.get();

        assertThat(dto.available()).isTrue();
        assertThat(dto.topChats()).isEmpty();
    }

    @Test
    @DisplayName("heatmap=null → пустой heatmap-список, без NPE")
    void nullHeatmapBecomesEmpty() {
        String json = """
                {"used_bytes":0,"limit_bytes":0,"pct":0,"total_chats":0,"total_messages":0,
                 "generated_at":0,"top_chats":[],"heatmap":null}""";
        ops.set(CacheMetricsService.SNAPSHOT_KEY, json);

        CacheMetricsDto dto = service.get();

        assertThat(dto.available()).isTrue();
        assertThat(dto.heatmap()).isEmpty();
    }

    @Test
    @DisplayName("Redis multiGet бросает exception → redisOk=false, enrichment работает через DB")
    void multiGetFailureFallsBackToDb() {
        String json = """
                {"used_bytes":100,"limit_bytes":1000,"pct":10.0,
                 "total_chats":1,"total_messages":5,"generated_at":0,
                 "top_chats":[{"chat_id":-1001,"topic_id":0,"msg_count":5,
                               "size_bytes":100,"last_accessed":0,"pct":100.0}],
                 "heatmap":{}}""";
        ops.set(CacheMetricsService.SNAPSHOT_KEY, json);
        ops.set("canonical:-1001", "visible_if_mget_allowed");
        chatRepo.saveAllAndFlush(List.of(
                chat("-1001")
                        .chatTitle("DB Chat").chatType("group").build()));

        CacheMetricsDto dto = readWithoutMultiGet(json);

        assertThat(dto.topChats().get(0).username()).isNull();
        assertThat(dto.topChats().get(0).chatType()).isEqualTo("group");
        assertThat(dto.topChats().get(0).title()).isEqualTo("DB Chat");
    }

    @Test
    @DisplayName("Redis multiGet вернул размер != ожидаемого → redisOk=false (degrade без IOOBE)")
    void multiGetSizeMismatchSkipsRedis() throws Exception {
        String json = """
                {"used_bytes":100,"limit_bytes":1000,"pct":10.0,
                 "total_chats":1,"total_messages":5,"generated_at":0,
                 "top_chats":[{"chat_id":-1001,"topic_id":0,"msg_count":5,
                               "size_bytes":100,"last_accessed":0,"pct":100.0}],
                 "heatmap":{}}""";
        var snapshot = new ObjectMapper().readValue(json, CacheMetricsService.RawSnapshot.class);
        CacheMetricsDto dto = CacheMetricsService.assemble(snapshot, Map.of(), List.of("partial"));
        assertThat(dto.available()).isTrue();
        assertThat(dto.topChats()).hasSize(1);
        assertThat(dto.topChats().get(0).username()).isNull();
    }

    @Test
    @DisplayName("topic_id != 0 (форум-чат) → topicId передаётся в DTO")
    void nonZeroTopicPassedThrough() {
        String json = """
                {"used_bytes":0,"limit_bytes":0,"pct":0,"total_chats":0,"total_messages":0,
                 "generated_at":0,
                 "top_chats":[{"chat_id":-1001,"topic_id":42,"msg_count":5,
                               "size_bytes":100,"last_accessed":0,"pct":50.0}],
                 "heatmap":{}}""";
        ops.set(CacheMetricsService.SNAPSHOT_KEY, json);

        CacheMetricsDto dto = service.get();

        assertThat(dto.topChats().get(0).topicId()).isEqualTo(42);
    }

    @Test
    @DisplayName("redisType=blank → fallback на DB chat_type")
    void blankRedisTypeFallsBackToDb() {
        String json = """
                {"used_bytes":0,"limit_bytes":0,"pct":0,"total_chats":0,"total_messages":0,
                 "generated_at":0,
                 "top_chats":[{"chat_id":-1001,"topic_id":0,"msg_count":5,
                               "size_bytes":100,"last_accessed":0,"pct":100.0}],
                 "heatmap":{}}""";
        ops.set(CacheMetricsService.SNAPSHOT_KEY, json);
        // canonical:-1001 = null, canonical:-1001:type = "  " (blank) → fallback to DB
        ops.set("canonical:-1001:type", "   ");
        chatRepo.saveAllAndFlush(List.of(
                chat("-1001").chatType("dbtype").build()));

        CacheMetricsDto dto = service.get();

        assertThat(dto.topChats().get(0).chatType()).isEqualTo("dbtype");
    }

    @Test
    @DisplayName("username начинается с '-' → отбрасывается (chat_id-формат, не username)")
    void usernameStartingWithMinusBecomesNull() {
        String json = """
                {"used_bytes":0,"limit_bytes":0,"pct":0,"total_chats":0,"total_messages":0,
                 "generated_at":0,
                 "top_chats":[{"chat_id":-1001,"topic_id":0,"msg_count":5,
                               "size_bytes":100,"last_accessed":0,"pct":100.0}],
                 "heatmap":{}}""";
        ops.set(CacheMetricsService.SNAPSHOT_KEY, json);
        ops.set("canonical:-1001", "-something");

        CacheMetricsDto dto = service.get();

        assertThat(dto.topChats().get(0).username()).isNull();
    }

    @Test
    @DisplayName("topic_id=0 → API отдаёт null (нет топика)")
    void zeroTopicBecomesNull() {
        String json = """
                {"used_bytes":0,"limit_bytes":0,"pct":0,"total_chats":0,"total_messages":0,
                 "generated_at":0,
                 "top_chats":[{"chat_id":1,"topic_id":0,"msg_count":0,"size_bytes":0,
                               "last_accessed":0,"pct":0}],
                 "heatmap":{}}""";
        ops.set(CacheMetricsService.SNAPSHOT_KEY, json);

        CacheMetricsDto dto = service.get();
        assertThat(dto.topChats().get(0).topicId()).isNull();
    }
}
