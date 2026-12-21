package com.tcleaner.dashboard.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tcleaner.bot.BotExportStatusNotifier;
import com.tcleaner.bot.BotI18n;
import com.tcleaner.bot.BotMessenger;
import com.tcleaner.bot.ExportJobProducer;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.ApiResponse;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Проверяет десериализацию, ACK-стратегию и event-driven восстановление transient-событий из Redis PEL.
 */
@DisplayName("StatsStreamConsumer")
class StatsStreamConsumerTest {

    private ObjectMapper mapper;
    private StringRedisTemplate redis;
    private StreamOperations<String, String, String> streamOps;
    private StatsStreamProperties props;
    private TaskScheduler retryScheduler;
    private AtomicReference<StatsEventPayload> captured;
    private StatsStreamConsumer consumer;

    @Test
    void lostReadReplySchedulesOneDelayedPendingRecovery() {
        Instant before = Instant.now().plusSeconds(30);
        consumer.recoverPendingAfterReadFailure();
        consumer.recoverPendingAfterReadFailure();
        var when = org.mockito.ArgumentCaptor.forClass(Instant.class);
        var action = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(retryScheduler).schedule(action.capture(), when.capture());
        assertThat(when.getValue()).isAfterOrEqualTo(before);
        verify(redis, never()).opsForStream();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = StatsEventType.class,
            names = {"EXPORT_CANCELLED", "EXPORT_FAILED", "EXPORT_COMPLETED"})
    @SuppressWarnings({"unchecked", "rawtypes"})
    void failedTerminalNotificationRemainsPendingForRetry(StatsEventType type) throws Exception {
        BotExportStatusNotifier notifier = mock(BotExportStatusNotifier.class);
        AtomicBoolean firstDeliveryFails = new AtomicBoolean(true);
        org.mockito.Mockito.doAnswer(invocation -> {
            if (firstDeliveryFails.getAndSet(false)) {
                throw new IllegalStateException("Telegram unavailable");
            }
            return null;
        }).when(notifier).handle(any(StatsEventPayload.class));
        ObjectProvider<BotExportStatusNotifier> notifierProvider = mock(ObjectProvider.class);
        when(notifierProvider.getIfAvailable()).thenReturn(notifier);
        var ingestion = mock(ExportEventIngestionService.class);
        ObjectProvider<ExportEventIngestionService> ingestionProvider = mock(ObjectProvider.class);
        when(ingestionProvider.getIfAvailable()).thenReturn(ingestion);
        consumer = new StatsStreamConsumer(mapper, redis, props, ingestionProvider,
                notifierProvider, retryScheduler);

        StatsEventPayload terminal = StatsEventPayload.builder()
                .type(type)
                .taskId("export_retry_notification")
                .build();
        MapRecord<String, String, String> record = StreamRecords.newRecord()
                .in(props.key())
                .withId(RecordId.of("0-99"))
                .ofMap(Map.of("payload", mapper.writeValueAsString(terminal)));

        consumer.onMessage(record);

        verify(ingestion, never()).ingest(any());
        verify(streamOps, never()).acknowledge(props.key(), props.group(), "0-99");
        var retryAction = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(retryScheduler).schedule(retryAction.capture(), any(Instant.class));

        when(streamOps.claim(
                eq(props.key()), eq(props.group()), eq(props.consumer()),
                eq(Duration.ofSeconds(30)), eq(RecordId.of("0-99"))))
                .thenReturn(List.of(record));
        retryAction.getValue().run();

        verify(notifier, times(2)).handle(any(StatsEventPayload.class));
        verify(ingestion, times(1)).ingest(any());
        verify(streamOps).acknowledge(props.key(), props.group(), "0-99");
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void permanentTelegramRejectionStillIngestsAndAcksCancellationOnce() throws Exception {
        TelegramClient telegramClient = mock(TelegramClient.class);
        ApiResponse<?> response = mock(ApiResponse.class);
        when(response.getErrorCode()).thenReturn(400);
        when(response.getErrorDescription()).thenReturn("Bad Request: message to edit not found");
        TelegramApiRequestException telegramFailure =
                new TelegramApiRequestException("editMessageText failed", response);
        when(telegramClient.execute(any(EditMessageText.class)))
                .thenThrow(telegramFailure);

        ExportJobProducer jobProducer = mock(ExportJobProducer.class);
        when(jobProducer.getQueueMessageRef("export_missing_telegram_message"))
                .thenReturn(new ExportJobProducer.QueueMessageRef(123L, 77));
        BotUserUpserter userUpserter = mock(BotUserUpserter.class);
        when(userUpserter.resolveLanguage(42L)).thenReturn(BotLanguage.RU);
        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                jobProducer, new BotMessenger(telegramClient, "synthetic"), new BotI18n(testMessageSource()), userUpserter);
        ObjectProvider<BotExportStatusNotifier> notifierProvider = mock(ObjectProvider.class);
        when(notifierProvider.getIfAvailable()).thenReturn(notifier);

        ExportEventIngestionService ingestionService = mock(ExportEventIngestionService.class);
        ObjectProvider<ExportEventIngestionService> ingestionProvider = mock(ObjectProvider.class);
        when(ingestionProvider.getIfAvailable()).thenReturn(ingestionService);
        StatsStreamConsumer consumerWithNotifier = new StatsStreamConsumer(
                mapper, redis, props, ingestionProvider, notifierProvider, retryScheduler);
        StatsEventPayload cancelled = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_CANCELLED)
                .taskId("export_missing_telegram_message")
                .botUserId(42L)
                .ts(Instant.parse("2026-04-15T12:00:00Z"))
                .build();
        MapRecord<String, String, String> record = StreamRecords.newRecord()
                .in(props.key())
                .withId(RecordId.of("0-100"))
                .ofMap(Map.of("payload", mapper.writeValueAsString(cancelled)));

        consumerWithNotifier.onMessage(record);

        var order = inOrder(ingestionService, streamOps);
        order.verify(ingestionService).ingest(any(StatsEventPayload.class));
        order.verify(streamOps).acknowledge(props.key(), props.group(), "0-100");
        verify(ingestionService, times(1)).ingest(any(StatsEventPayload.class));
        verify(streamOps, times(1)).acknowledge(props.key(), props.group(), "0-100");
        verify(retryScheduler, never()).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void queuedCancellationWithoutFutureMessageRefIsIngestedAndAckedWithoutRetry() throws Exception {
        ExportJobProducer jobProducer = mock(ExportJobProducer.class);
        BotMessenger messenger = mock(BotMessenger.class);
        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                jobProducer, messenger, new BotI18n(testMessageSource()), mock(BotUserUpserter.class));
        ObjectProvider<BotExportStatusNotifier> notifierProvider = mock(ObjectProvider.class);
        when(notifierProvider.getIfAvailable()).thenReturn(notifier);

        ExportEventIngestionService ingestionService = mock(ExportEventIngestionService.class);
        ObjectProvider<ExportEventIngestionService> ingestionProvider = mock(ObjectProvider.class);
        when(ingestionProvider.getIfAvailable()).thenReturn(ingestionService);
        StatsStreamConsumer consumerWithNotifier = new StatsStreamConsumer(
                mapper, redis, props, ingestionProvider, notifierProvider, retryScheduler);
        StatsEventPayload cancelled = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_CANCELLED)
                .taskId("export_queued_without_message_ref")
                .botUserId(42L)
                .queueMessageRefFinal(true)
                .ts(Instant.parse("2026-04-15T12:00:00Z"))
                .build();
        MapRecord<String, String, String> record = StreamRecords.newRecord()
                .in(props.key())
                .withId(RecordId.of("0-101"))
                .ofMap(Map.of("payload", mapper.writeValueAsString(cancelled)));

        consumerWithNotifier.onMessage(record);

        var order = inOrder(ingestionService, streamOps);
        order.verify(ingestionService).ingest(any(StatsEventPayload.class));
        order.verify(streamOps).acknowledge(props.key(), props.group(), "0-101");
        verify(ingestionService, times(1)).ingest(any(StatsEventPayload.class));
        verify(streamOps, times(1)).acknowledge(props.key(), props.group(), "0-101");
        verify(messenger, never()).tryEditMessageWithoutKeyboardWithOutcome(anyLong(), anyInt(), anyString());
        verify(retryScheduler, never()).schedule(any(Runnable.class), any(Instant.class));
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        redis = mock(StringRedisTemplate.class);
        streamOps = mock(StreamOperations.class);
        retryScheduler = mock(TaskScheduler.class);
        when(redis.opsForStream()).thenReturn((StreamOperations) streamOps);
        props = new StatsStreamProperties("stats:events", "dashboard-writer", "java-bot-1", 1000, true);

        captured = new AtomicReference<>();
        @SuppressWarnings("unchecked")
        ObjectProvider<com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService> noIngestion =
                mock(ObjectProvider.class);
        when(noIngestion.getIfAvailable()).thenReturn(null);
        consumer = new StatsStreamConsumer(mapper, redis, props, noIngestion, retryScheduler) {
            @Override
            void handle(StatsEventPayload payload) {
                captured.set(payload);
            }
        };
    }

    private static ReloadableResourceBundleMessageSource testMessageSource() {
        ReloadableResourceBundleMessageSource source = new ReloadableResourceBundleMessageSource();
        source.setBasename("classpath:bot_messages");
        source.setDefaultEncoding(StandardCharsets.UTF_8.name());
        source.setFallbackToSystemLocale(false);
        source.setDefaultLocale(Locale.ENGLISH);
        return source;
    }

    @Test
    @DisplayName("успешная обработка → handle + XACK без фонового retry")
    void handlesAndAcks() throws Exception {
        StatsEventPayload original = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED)
                .taskId("task-123")
                .botUserId(42L)
                .ts(Instant.parse("2026-04-15T12:00:00Z"))
                .build();
        MapRecord<String, String, String> record = StreamRecords.newRecord()
                .in(props.key())
                .withId(RecordId.of("0-1"))
                .ofMap(Map.of("payload", mapper.writeValueAsString(original)));

        consumer.onMessage(record);

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().getType()).isEqualTo(StatsEventType.EXPORT_STARTED);
        assertThat(captured.get().getTaskId()).isEqualTo("task-123");
        verify(streamOps, times(1)).acknowledge(props.key(), props.group(), "0-1");
        verify(retryScheduler, never()).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void jsonNullIsAcknowledgedWithoutDispatchOrRetry() {
        var ingestion = mock(org.springframework.beans.factory.ObjectProvider.class);
        var notifier = mock(org.springframework.beans.factory.ObjectProvider.class);
        var live = new StatsStreamConsumer(mapper, redis, props, ingestion, notifier, retryScheduler);
        live.onMessage(StreamRecords.newRecord().in(props.key()).withId(RecordId.of("0-5"))
                .ofMap(Map.of("payload", " null ")));
        verify(streamOps).acknowledge(props.key(), props.group(), "0-5");
        org.mockito.Mockito.verifyNoInteractions(ingestion, notifier, retryScheduler);
    }

    @Test
    @DisplayName("битый JSON → не падает, всё равно XACK")
    void broken_json_still_acks() {
        MapRecord<String, String, String> record = StreamRecords.newRecord()
                .in(props.key())
                .withId(RecordId.of("0-2"))
                .ofMap(Map.of("payload", "{not-json"));

        consumer.onMessage(record);

        assertThat(captured.get()).isNull();
        verify(streamOps, times(1)).acknowledge(anyString(), anyString(), any(String[].class));
    }

    @Test
    @DisplayName("отсутствует payload field → пропуск + XACK")
    void missing_payload_field_acks() {
        MapRecord<String, String, String> record = StreamRecords.newRecord()
                .in(props.key())
                .withId(RecordId.of("0-3"))
                .ofMap(Map.of("other", "x"));

        consumer.onMessage(record);

        assertThat(captured.get()).isNull();
        verify(streamOps).acknowledge(props.key(), props.group(), "0-3");
    }

    @Test
    @DisplayName("blank payload (whitespace) → poison-ACK, handle не вызывается")
    void blankPayloadAcksAsPoison() {
        MapRecord<String, String, String> record = StreamRecords.newRecord()
                .in(props.key())
                .withId(RecordId.of("0-4"))
                .ofMap(Map.of("payload", "   "));

        consumer.onMessage(record);

        assertThat(captured.get()).isNull();
        verify(streamOps).acknowledge(props.key(), props.group(), "0-4");
    }

    @Test
    @DisplayName("transient exception → НЕТ ACK и планируется один retry")
    @SuppressWarnings("unchecked")
    void transientExceptionInHandleSkipsAckAndSchedulesRetry() throws Exception {
        ObjectProvider<com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService> noIngestion =
                mock(ObjectProvider.class);
        when(noIngestion.getIfAvailable()).thenReturn(null);
        StatsStreamConsumer throwingConsumer =
                new StatsStreamConsumer(mapper, redis, props, noIngestion, retryScheduler) {
                    @Override
                    void handle(StatsEventPayload payload) {
                        throw new RuntimeException("DB transient error");
                    }
                };

        StatsEventPayload original = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED).taskId("task-x").ts(Instant.now()).build();
        MapRecord<String, String, String> record = StreamRecords.newRecord()
                .in(props.key())
                .withId(RecordId.of("0-5"))
                .ofMap(Map.of("payload", mapper.writeValueAsString(original)));

        throwingConsumer.onMessage(record);
        throwingConsumer.onMessage(record);

        verify(streamOps, never()).acknowledge(anyString(), anyString(), any(String[].class));
        verify(retryScheduler, times(1)).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("адресный retry → XCLAIM конкретного id → успешный XACK")
    @SuppressWarnings("unchecked")
    void recordRetryClaimsKnownIdAndAcks() throws Exception {
        AtomicReference<Runnable> scheduled = new AtomicReference<>();
        when(retryScheduler.schedule(any(Runnable.class), any(Instant.class)))
                .thenAnswer(invocation -> {
                    scheduled.set(invocation.getArgument(0));
                    return null;
                });

        ObjectProvider<com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService> noIngestion =
                mock(ObjectProvider.class);
        when(noIngestion.getIfAvailable()).thenReturn(null);
        AtomicInteger attempts = new AtomicInteger();
        StatsStreamConsumer retryingConsumer =
                new StatsStreamConsumer(mapper, redis, props, noIngestion, retryScheduler) {
                    @Override
                    void handle(StatsEventPayload payload) {
                        if (attempts.getAndIncrement() == 0) {
                            throw new RuntimeException("DB transient error");
                        }
                        captured.set(payload);
                    }
                };

        StatsEventPayload original = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED)
                .taskId("task-record-retry")
                .ts(Instant.now())
                .build();
        MapRecord<String, String, String> record = StreamRecords.newRecord()
                .in(props.key())
                .withId(RecordId.of("0-11"))
                .ofMap(Map.of("payload", mapper.writeValueAsString(original)));

        retryingConsumer.onMessage(record);
        assertThat(scheduled.get()).isNotNull();
        when(streamOps.claim(
                eq(props.key()), eq(props.group()), eq(props.consumer()),
                eq(Duration.ofSeconds(30)), eq(RecordId.of("0-11"))))
                .thenReturn(List.of(record));

        scheduled.get().run();

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().getTaskId()).isEqualTo("task-record-retry");
        verify(streamOps).claim(
                eq(props.key()), eq(props.group()), eq(props.consumer()),
                eq(Duration.ofSeconds(30)), eq(RecordId.of("0-11")));
        verify(streamOps).acknowledge(props.key(), props.group(), "0-11");
    }

    @Test
    @DisplayName("адресный XCLAIM слишком ранний → проверяется только этот id и retry переносится")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void recordRetryReschedulesWhenKnownIdIsStillFresh() {
        when(streamOps.claim(
                eq(props.key()), eq(props.group()), eq(props.consumer()),
                eq(Duration.ofSeconds(30)), eq(RecordId.of("0-12"))))
                .thenReturn(List.of());
        PendingMessages pending = pendingWith("0-12", Duration.ofSeconds(5));
        when(streamOps.pending(eq(props.key()), eq(props.group()), any(Range.class), anyLong()))
                .thenReturn(pending);

        consumer.retryPendingRecord("0-12");

        verify(retryScheduler, times(1)).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("адресный XCLAIM race после 30 секунд → retry переносится минимум на секунду")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void recordRetryReschedulesAfterMinimumIdleRace() {
        when(streamOps.claim(
                eq(props.key()), eq(props.group()), eq(props.consumer()),
                eq(Duration.ofSeconds(30)), eq(RecordId.of("0-13"))))
                .thenReturn(List.of());
        PendingMessages pending = pendingWith("0-13", Duration.ofSeconds(31));
        when(streamOps.pending(eq(props.key()), eq(props.group()), any(Range.class), anyLong()))
                .thenReturn(pending);

        consumer.retryPendingRecord("0-13");

        verify(retryScheduler, times(1)).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("адресный retry уже ACK-записи → прекращается без нового scheduler")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void recordRetryStopsWhenIdIsNoLongerPending() {
        when(streamOps.claim(
                eq(props.key()), eq(props.group()), eq(props.consumer()),
                eq(Duration.ofSeconds(30)), eq(RecordId.of("0-14"))))
                .thenReturn(List.of());
        PendingMessages pending = mock(PendingMessages.class);
        when(pending.isEmpty()).thenReturn(true);
        when(streamOps.pending(eq(props.key()), eq(props.group()), any(Range.class), anyLong()))
                .thenReturn(pending);

        consumer.retryPendingRecord("0-14");

        verify(retryScheduler, never()).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("адресный retry терпим к null-ответам Redis во время ACK race")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void recordRetryStopsOnNullClaimAndPendingResponses() {
        when(streamOps.claim(
                eq(props.key()), eq(props.group()), eq(props.consumer()),
                eq(Duration.ofSeconds(30)), eq(RecordId.of("0-18"))))
                .thenReturn(null);
        when(streamOps.pending(eq(props.key()), eq(props.group()), any(Range.class), anyLong()))
                .thenReturn(null);

        consumer.retryPendingRecord("0-18");

        verify(retryScheduler, never()).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("ошибка Redis при адресном retry → повтор планируется снова")
    void recordRetryRedisFailureReschedules() {
        when(streamOps.claim(
                eq(props.key()), eq(props.group()), eq(props.consumer()),
                eq(Duration.ofSeconds(30)), eq(RecordId.of("0-15"))))
                .thenThrow(new RuntimeException("Redis down"));

        consumer.retryPendingRecord("0-15");

        verify(retryScheduler, times(1)).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("ошибка TaskScheduler не оставляет record-id навечно заблокированным")
    @SuppressWarnings("unchecked")
    void recordRetrySchedulerFailureReleasesDeduplicationGuard() throws Exception {
        when(retryScheduler.schedule(any(Runnable.class), any(Instant.class)))
                .thenThrow(new RuntimeException("scheduler down"));
        ObjectProvider<com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService> noIngestion =
                mock(ObjectProvider.class);
        when(noIngestion.getIfAvailable()).thenReturn(null);
        StatsStreamConsumer throwingConsumer =
                new StatsStreamConsumer(mapper, redis, props, noIngestion, retryScheduler) {
                    @Override
                    void handle(StatsEventPayload payload) {
                        throw new RuntimeException("DB transient error");
                    }
                };
        StatsEventPayload original = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED).taskId("task-scheduler").ts(Instant.now()).build();
        MapRecord<String, String, String> record = StreamRecords.newRecord()
                .in(props.key())
                .withId(RecordId.of("0-16"))
                .ofMap(Map.of("payload", mapper.writeValueAsString(original)));

        throwingConsumer.onMessage(record);
        throwingConsumer.onMessage(record);

        verify(retryScheduler, times(2)).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("невалидный id адресного retry игнорируется")
    void recordRetryRejectsInvalidIds() {
        consumer.retryPendingRecord(null);
        consumer.retryPendingRecord("");
        consumer.retryPendingRecord("   ");

        verify(streamOps, never()).claim(
                anyString(), anyString(), anyString(), any(Duration.class), any(RecordId.class));
    }

    @Test
    @DisplayName("startup → один recovery retry для хвоста прошлого процесса")
    void startupSchedulesSingleRecovery() {
        consumer.recoverPendingOnStartup();
        consumer.recoverPendingOnStartup();

        verify(retryScheduler, times(1)).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("startup recovery runnable выполняет XPENDING и снимает scheduler guard")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void startupRecoveryRunnableExecutesPendingCheck() {
        AtomicReference<Runnable> scheduled = new AtomicReference<>();
        when(retryScheduler.schedule(any(Runnable.class), any(Instant.class)))
                .thenAnswer(invocation -> {
                    scheduled.set(invocation.getArgument(0));
                    return null;
                });
        PendingMessages pending = mock(PendingMessages.class);
        when(pending.isEmpty()).thenReturn(true);
        when(streamOps.pending(eq(props.key()), eq(props.group()), any(Range.class), anyLong()))
                .thenReturn(pending);

        consumer.recoverPendingOnStartup();
        assertThat(scheduled.get()).isNotNull();
        scheduled.get().run();
        consumer.recoverPendingOnStartup();

        verify(streamOps, times(1)).pending(eq(props.key()), eq(props.group()), any(Range.class), anyLong());
        verify(retryScheduler, times(2)).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("ошибка TaskScheduler startup recovery снимает scheduler guard")
    void startupRecoverySchedulerFailureReleasesGuard() {
        when(retryScheduler.schedule(any(Runnable.class), any(Instant.class)))
                .thenThrow(new RuntimeException("scheduler down"));

        consumer.recoverPendingOnStartup();
        consumer.recoverPendingOnStartup();

        verify(retryScheduler, times(2)).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("stale PEL → XCLAIM → повторная обработка → XACK")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void retryPendingClaimsStaleAndProcesses() throws Exception {
        PendingMessages pending = pendingWith("0-9", Duration.ofMinutes(1));
        when(streamOps.pending(eq(props.key()), eq(props.group()), any(Range.class), anyLong()))
                .thenReturn(pending);

        StatsEventPayload original = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED)
                .taskId("task-retry")
                .ts(Instant.now())
                .build();
        MapRecord<String, String, String> record = StreamRecords.newRecord()
                .in(props.key())
                .withId(RecordId.of("0-9"))
                .ofMap(Map.of("payload", mapper.writeValueAsString(original)));
        when(streamOps.claim(
                eq(props.key()), eq(props.group()), eq(props.consumer()),
                eq(Duration.ofSeconds(30)), eq(RecordId.of("0-9"))))
                .thenReturn(List.of(record));

        consumer.retryPending();

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().getTaskId()).isEqualTo("task-retry");
        verify(streamOps).acknowledge(props.key(), props.group(), "0-9");
        verify(retryScheduler, never()).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("свежий PEL младше 30 секунд → не claim, retry только пока pending реально существует")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void retryPendingSkipsFreshEntriesAndReschedules() {
        PendingMessages pending = pendingWith("0-10", Duration.ofSeconds(5));
        when(streamOps.pending(eq(props.key()), eq(props.group()), any(Range.class), anyLong()))
                .thenReturn(pending);

        consumer.retryPending();

        verify(streamOps, never()).claim(
                anyString(), anyString(), anyString(), any(Duration.class), any(RecordId.class));
        verify(retryScheduler, times(1)).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("пустой PEL → retry ничего не делает и больше не планируется")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void retryPendingEmptyIsNoop() {
        PendingMessages pending = mock(PendingMessages.class);
        when(pending.isEmpty()).thenReturn(true);
        when(streamOps.pending(eq(props.key()), eq(props.group()), any(Range.class), anyLong()))
                .thenReturn(pending);

        consumer.retryPending();

        verify(streamOps, never()).claim(
                anyString(), anyString(), anyString(), any(Duration.class), any(RecordId.class));
        verify(retryScheduler, never()).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("выключенный stream не трогает Redis и scheduler")
    void disabledStreamSkipsEveryRecoveryEntryPoint() {
        StatsStreamProperties disabled = new StatsStreamProperties(
                props.key(), props.group(), props.consumer(), props.maxlen(), false);
        StatsStreamConsumer disabledConsumer = new StatsStreamConsumer(
                mapper, redis, disabled, mockedNullProvider(), retryScheduler);

        disabledConsumer.retryPending();
        disabledConsumer.retryPendingRecord("0-1");
        disabledConsumer.recoverPendingOnStartup();

        verify(streamOps, never()).pending(anyString(), anyString(), any(Range.class), anyLong());
        verify(retryScheduler, never()).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("null от XPENDING считается неполным recovery и планирует повтор")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void retryPendingNullSchedulesRecovery() {
        when(streamOps.pending(eq(props.key()), eq(props.group()), any(Range.class), anyLong()))
                .thenReturn(null);

        consumer.retryPending();

        verify(streamOps, never()).claim(
                anyString(), anyString(), anyString(), any(Duration.class), any(RecordId.class));
        verify(retryScheduler, times(1)).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("null от XCLAIM переводит stale id в адресный retry")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void retryPendingNullClaimSchedulesRecordRetry() {
        PendingMessages pending = pendingWith("0-17", Duration.ofMinutes(1));
        when(streamOps.pending(eq(props.key()), eq(props.group()), any(Range.class), anyLong()))
                .thenReturn(pending);
        when(streamOps.claim(
                eq(props.key()), eq(props.group()), eq(props.consumer()),
                eq(Duration.ofSeconds(30)), eq(RecordId.of("0-17"))))
                .thenReturn(null);

        consumer.retryPending();

        verify(retryScheduler).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("полная страница PEL → recovery продолжается строго после последнего id")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void retryPendingPaginatesWithoutStarvingTail() {
        AtomicReference<Runnable> lastScheduled = new AtomicReference<>();
        when(retryScheduler.schedule(any(Runnable.class), any(Instant.class)))
                .thenAnswer(invocation -> {
                    lastScheduled.set(invocation.getArgument(0));
                    return null;
                });
        PendingMessages firstPage = pendingPage(100, Duration.ofSeconds(5));
        PendingMessages emptyPage = mock(PendingMessages.class);
        when(emptyPage.isEmpty()).thenReturn(true);
        when(streamOps.pending(eq(props.key()), eq(props.group()), any(Range.class), anyLong()))
                .thenReturn(firstPage, emptyPage);

        consumer.retryPending();
        assertThat(lastScheduled.get()).isNotNull();
        lastScheduled.get().run();

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<Range<String>> ranges = org.mockito.ArgumentCaptor.forClass(Range.class);
        verify(streamOps, times(2)).pending(eq(props.key()), eq(props.group()), ranges.capture(), anyLong());
        Range<String> continuation = ranges.getAllValues().get(1);
        assertThat(continuation.getLowerBound().getValue()).contains("0-100");
        assertThat(continuation.getLowerBound().isInclusive()).isFalse();
    }

    @Test
    @DisplayName("ошибка Redis при retry PEL → scheduler не падает и повторяет позже")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void retryPendingRedisFailureIsGraceful() {
        when(streamOps.pending(eq(props.key()), eq(props.group()), any(Range.class), anyLong()))
                .thenThrow(new RuntimeException("Redis down"));

        consumer.retryPending();

        verify(retryScheduler, times(1)).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("XACK бросает exception → consumer не падает и планирует retry")
    void xackFailureIsGracefulAndSchedulesRetry() {
        doThrow(new RuntimeException("Redis down"))
                .when(streamOps).acknowledge(anyString(), anyString(), any(String[].class));

        MapRecord<String, String, String> record = StreamRecords.newRecord()
                .in(props.key())
                .withId(RecordId.of("0-6"))
                .ofMap(Map.of("payload", "{not-json"));

        consumer.onMessage(record);

        verify(streamOps).acknowledge(props.key(), props.group(), "0-6");
        verify(retryScheduler, times(1)).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    @DisplayName("handle с доступным ingestion service → service.ingest вызван")
    @SuppressWarnings("unchecked")
    void handleWithIngestionServiceDelegates() throws Exception {
        com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService realService =
                mock(com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService.class);
        ObjectProvider<com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService> provider =
                mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(realService);

        StatsStreamConsumer realConsumer = new StatsStreamConsumer(mapper, redis, props, provider, retryScheduler);

        StatsEventPayload original = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED).taskId("task-real").ts(Instant.now()).build();
        MapRecord<String, String, String> record = StreamRecords.newRecord()
                .in(props.key())
                .withId(RecordId.of("0-7"))
                .ofMap(Map.of("payload", mapper.writeValueAsString(original)));

        realConsumer.onMessage(record);

        verify(realService).ingest(any(StatsEventPayload.class));
        verify(streamOps).acknowledge(props.key(), props.group(), "0-7");
    }

    @Test
    @DisplayName("handle без ingestion service → log.debug, не падает")
    void handleWithoutIngestionServiceIsSilent() throws Exception {
        StatsStreamConsumer defaultConsumer = new StatsStreamConsumer(
                mapper, redis, props, mockedNullProvider(), retryScheduler);

        StatsEventPayload original = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED).taskId("task-no-svc").ts(Instant.now()).build();
        MapRecord<String, String, String> record = StreamRecords.newRecord()
                .in(props.key())
                .withId(RecordId.of("0-8"))
                .ofMap(Map.of("payload", mapper.writeValueAsString(original)));

        defaultConsumer.onMessage(record);

        verify(streamOps).acknowledge(props.key(), props.group(), "0-8");
    }

    @SuppressWarnings("unchecked")
    private PendingMessages pendingWith(String id, Duration idle) {
        PendingMessages pending = mock(PendingMessages.class);
        PendingMessage message = mock(PendingMessage.class);
        when(pending.isEmpty()).thenReturn(false);
        when(pending.iterator()).thenReturn(List.of(message).iterator());
        when(message.getElapsedTimeSinceLastDelivery()).thenReturn(idle);
        when(message.getId()).thenReturn(RecordId.of(id));
        return pending;
    }

    @SuppressWarnings("unchecked")
    private PendingMessages pendingPage(int count, Duration idle) {
        PendingMessages pending = mock(PendingMessages.class);
        List<PendingMessage> messages = java.util.stream.IntStream.rangeClosed(1, count)
                .mapToObj(index -> {
                    PendingMessage message = mock(PendingMessage.class);
                    when(message.getElapsedTimeSinceLastDelivery()).thenReturn(idle);
                    when(message.getId()).thenReturn(RecordId.of("0-" + index));
                    return message;
                })
                .toList();
        when(pending.isEmpty()).thenReturn(false);
        when(pending.iterator()).thenAnswer(ignored -> messages.iterator());
        return pending;
    }

    @SuppressWarnings("unchecked")
    private ObjectProvider<com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService> mockedNullProvider() {
        ObjectProvider<com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService> p =
                mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(null);
        return p;
    }
}
