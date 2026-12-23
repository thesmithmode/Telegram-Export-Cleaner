package com.tcleaner.bot;

import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tcleaner.dashboard.events.StatsStreamPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.doThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyList;

@ExtendWith(MockitoExtension.class)
@DisplayName("ExportJobProducer")
class ExportJobProducerTest {

    @Mock
    private StringRedisTemplate redis;

    @Mock
    private ValueOperations<String, String> valueOps;

    @Mock
    private ListOperations<String, String> listOps;

    @Mock
    private BotUserUpserter users;

    private ExportJobProducer jobProducer;

    @BeforeEach
    void setUp() {
        lenient().when(redis.opsForValue()).thenReturn(valueOps);
        lenient().when(redis.opsForList()).thenReturn(listOps);
        lenient().when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString()))
                .thenAnswer(call -> {
                    RedisScript<?> script = call.getArgument(0);
                    if (script.getScriptAsString().contains("subscription queue")) {
                        List<String> keys = call.getArgument(1);
                        listOps.rightPush(keys.get(2), call.getArgument(2));
                        return 1L;
                    }
                    return null;
                });
        @SuppressWarnings("unchecked")
        ObjectProvider<StatsStreamPublisher> noPublisher = mock(ObjectProvider.class);
        lenient().when(noPublisher.getIfAvailable()).thenReturn(null);
        jobProducer = new ExportJobProducer(redis,
                new ObjectMapper().registerModule(new JavaTimeModule()), "telegram_export", noPublisher, users, mock(ExportAccess.class));
    }

    private void stubInteractiveEnqueue(long outcome) {
        when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString(),
                eq("3600"), eq("604800"), eq("1000"))).thenAnswer(call -> {
                    if (outcome == 1) {
                        List<String> keys = call.getArgument(1);
                        listOps.rightPush(keys.get(6), call.<String>getArgument(3));
                    }
                    return outcome;
                });
    }

    @Test
    void distinguishesInvalidWorkerSessionFromGenericEnqueueFailure() {
        stubInteractiveEnqueue(-4L);

        assertThrows(ExportJobProducer.WorkerUnavailableException.class,
                () -> jobProducer.enqueue(17L, 17L, "@channel"));
        verify(listOps, never()).rightPush(anyString(), anyString());
    }

    @Test
    void enqueueUsesDurablePayloadWhenRedisLosesTheReply() {
        when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString(),
                eq("3600"), eq("604800"), eq("1000"))).thenAnswer(call -> {
                    List<String> keys = call.getArgument(1);
                    String payload = call.getArgument(3);
                    when(valueOps.get(keys.get(1))).thenReturn(payload);
                    throw new IllegalStateException("reply lost");
                });

        assertNotNull(jobProducer.enqueue(17L, 17L, "@channel"));
    }

    @Test
    void keepsOriginalFailureWhenItsRedisConfirmationAlsoFails() {
        RuntimeException lost = new IllegalStateException("reply lost");
        RuntimeException unavailable = new IllegalStateException("confirmation unavailable");
        when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString(),
                eq("3600"), eq("604800"), eq("1000"))).thenThrow(lost);
        when(valueOps.get(org.mockito.ArgumentMatchers.startsWith("job_json:"))).thenThrow(unavailable);

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> jobProducer.enqueue(17L, 17L, "@channel"));
        assertEquals(lost, thrown);
        assertEquals(List.of(unavailable), List.of(thrown.getSuppressed()));
    }

    @Test
    void enqueueHandlesARejectedRedisTransaction() {
        stubInteractiveEnqueue(-2L);
        assertThrows(org.springframework.dao.DataAccessResourceFailureException.class,
                () -> jobProducer.enqueue(17L, 17L, "@channel"));
    }

    @Test
    void enqueueRejectsBeforeReservationWhenRedisMemoryReserveIsLow() {
        when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString(),
                eq("3600"), eq("604800"), eq("1000"))).thenReturn(-3L);

        assertThrows(java.util.concurrent.RejectedExecutionException.class,
                () -> jobProducer.enqueue(17L, 17L, "@channel"));
        verify(valueOps, never()).setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class));

        ArgumentCaptor<RedisScript> script = ArgumentCaptor.forClass(RedisScript.class);
        verify(redis).execute(script.capture(), anyList(), anyString(), anyString(),
                eq("3600"), eq("604800"), eq("1000"));
        String lua = script.getValue().getScriptAsString();
        assertTrue(lua.contains("INFO', 'memory"));
        assertTrue(lua.contains("16777216"));
        assertTrue(lua.contains("0.20"));
        assertTrue(lua.contains("payload_bytes * 2"));
        assertTrue(lua.indexOf("if not has_memory_headroom") < lua.indexOf("redis.pcall('SET'"));
    }

    @Test
    void subscriptionQueueSizeDoesNotDependOnInteractiveJobs() {
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),
                eq(List.of("telegram_export_subscription", "telegram_export_subscription_processing"))))
                .thenReturn(null, 5L);
        assertEquals(0L, jobProducer.getSubscriptionQueueLength());
        assertEquals(5L, jobProducer.getSubscriptionQueueLength());
    }

    @Test
    void manualAndSubscriptionJobsUseTheirOwnLinkSettings() {
        when(users.preservesLinks(17L)).thenReturn(true);
        stubInteractiveEnqueue(1L);

        jobProducer.enqueue(17L, 17L, "@channel");
        jobProducer.enqueueSubscription(17L, 17L, "@channel", null, null, null, 5L, false);
        jobProducer.enqueueSubscription(17L, 17L, "@channel", null, null, null, 5L, true);

        verify(listOps).rightPush(eq("telegram_export"), argThat(json ->
                json.contains("\"preserve_links\":true")));
        verify(listOps).rightPush(eq("telegram_export_subscription"), argThat(json ->
                !json.contains("preserve_links")));
        verify(listOps).rightPush(eq("telegram_export_subscription"), argThat(json ->
                json.contains("\"preserve_links\":true")));
    }

    @Test
    void selectedLanguageTravelsWithInteractiveAndSubscriptionJobs() {
        when(users.resolveLanguage(17L)).thenReturn(com.tcleaner.core.BotLanguage.PT_BR);
        stubInteractiveEnqueue(1L);

        jobProducer.enqueue(17L, 17L, "@channel");
        jobProducer.enqueueSubscription(17L, 17L, "@channel", null, null, null, 5L, false);

        verify(listOps).rightPush(eq("telegram_export"), argThat(json -> json.contains("\"language\":\"pt-BR\"")));
        verify(listOps).rightPush(eq("telegram_export_subscription"),
                argThat(json -> json.contains("\"language\":\"pt-BR\"")));
    }

    @Test
    void shorterExportPreservesTheOriginalSelectionInQueuedPayload() throws Exception {
        stubInteractiveEnqueue(1L);
        var metadata = new com.tcleaner.ai.AiShorterExportService.Metadata("@fixture", 8, 900, 1234,
                "30d", "2026-03-01", "2026-03-21", "include terms", "exclude terms", true, "recovery-7");

        String taskId = jobProducer.enqueueShorter(17, 99, metadata);

        assertTrue(taskId.startsWith("export_"));
        var payload = new ObjectMapper().readTree(capturedQueuePayload());
        assertEquals("@fixture", payload.path("chat_id").asText());
        assertEquals(8, payload.path("topic_id").asInt());
        assertEquals(900, payload.path("limit").asInt());
        assertEquals(1234, payload.path("offset_id").asInt());
        assertEquals("30d", payload.path("period_preset").asText());
        assertEquals("2026-03-01", payload.path("from_date").asText());
        assertEquals("2026-03-21", payload.path("to_date").asText());
        assertEquals("include terms", payload.path("keywords").asText());
        assertEquals("exclude terms", payload.path("exclude_keywords").asText());
        assertEquals("recovery-7", payload.path("recovery_id").asText());
        assertTrue(payload.path("preserve_links").asBoolean());
    }

    @Test
    void shorterExportWithCachedSourceUsesExpressQueueAndPreservesExplicitFalse() throws Exception {
        stubInteractiveEnqueue(1L);
        when(valueOps.get("canonical:@fixture")).thenReturn("-123");
        when(valueOps.get("cache:ranges:-123")).thenReturn("[[1, 200]]");
        var metadata = new com.tcleaner.ai.AiShorterExportService.Metadata("@fixture", null, null, null,
                "24h", "2026-03-01T00:00:00", "2026-03-02T00:00:00", null, null, false, "recovery-7");

        jobProducer.enqueueShorter(17, 17, metadata);

        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(listOps).rightPush(eq("telegram_export_express"), captor.capture());
        var payload = new ObjectMapper().readTree(captor.getValue());
        assertTrue(payload.has("preserve_links"));
        assertFalse(payload.path("preserve_links").asBoolean());
        assertEquals(0, payload.path("offset_id").asInt());
        assertEquals(0, payload.path("limit").asInt());
        verify(users, never()).preservesLinks(17L);
    }

    @Test
    void shorterExportWithoutAnOwnerOrChatDoesNotTouchRedis() {
        var source = new com.tcleaner.ai.AiShorterExportService.Metadata("@fixture", null, null, null,
                "24h", null, null, null, null, null, null);
        var noChat = new com.tcleaner.ai.AiShorterExportService.Metadata(null, null, null, null,
                "24h", null, null, null, null, null, null);
        assertThrows(IllegalArgumentException.class, () -> jobProducer.enqueueShorter(0, 17, source));
        assertThrows(IllegalArgumentException.class, () -> jobProducer.enqueueShorter(17, 17, noChat));
        org.mockito.Mockito.verifyNoInteractions(redis);
    }

    private String capturedQueuePayload() {
        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(listOps).rightPush(eq("telegram_export"), captor.capture());
        return captor.getValue();
    }

    private List<Object> pipelineResult(boolean processing, boolean completed, boolean failed,
                                        long queue, long express, boolean payload) {
        List<Object> res = new ArrayList<>();
        res.add(processing);
        res.add(completed);
        res.add(failed);
        res.add(queue);
        res.add(express);
        res.add(payload);
        res.add(0L);
        res.add(0L);
        res.add(false);
        res.add(false);
        return res;
    }

    @Nested
    @DisplayName("Защита от дубликатов (SET NX)")
    class DuplicateProtectionTests {

        @Test
        @DisplayName("должен добавить первый экспорт успешно")
        void shouldEnqueueFirstExport() {
            long userId = 12345L;

            stubInteractiveEnqueue(1L);

            String taskId = jobProducer.enqueue(userId, userId, 123456789L);

            assertNotNull(taskId);
            assertTrue(taskId.startsWith("export_"));
            verify(listOps).rightPush(anyString(), anyString());
        }

        @Test
        @DisplayName("должен отклонить второй экспорт при активном первом (SET NX)")
        void shouldRejectDuplicateExport() {
            long userId = 54321L;

            stubInteractiveEnqueue(0L);
            when(valueOps.get("active_export:" + userId)).thenReturn("export_existing");

            assertThrows(
                    IllegalStateException.class,
                    () -> jobProducer.enqueue(userId, userId, 987654321L)
            );

            verify(listOps, never()).rightPush(anyString(), anyString());
        }

        @Test
        @DisplayName("Неоднозначная ошибка Redis не снимает бронь")
        void shouldKeepReservationOnAmbiguousRedisFailure() {
            long userId = 55555L;
            stubInteractiveEnqueue(1L);
            when(listOps.rightPush(anyString(), anyString()))
                    .thenThrow(new RuntimeException("Redis down"));

            assertThrows(RuntimeException.class, () -> jobProducer.enqueue(userId, userId, 111L));

            verify(redis, never()).execute(any(RedisScript.class), eq(List.of("active_export:" + userId)), anyString());
        }
    }

    @Nested
    @DisplayName("Функция отмены (cancel)")
    class CancelTests {

        @Test
        @DisplayName("должен установить флаг отмены в Redis")
        void shouldSetCancelFlag() {
            long userId = 11111L;
            String taskId = "export_abc123";

            when(valueOps.get("active_export:" + userId)).thenReturn(taskId);

            when(redis.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(1L);
            jobProducer.cancelExport(userId);

            verify(redis).execute(any(RedisScript.class), eq(List.of("active_export:" + userId,
                    "cancel_export:" + taskId, "job:completed:" + taskId, "job:failed:" + taskId,
                    "job:sending:" + taskId, "job:cancelled_event:" + taskId, "job:delivery-started:" + taskId,
                    "recovery:review:blocked:" + taskId)),
                    eq(taskId));
        }

        @Test
        @DisplayName("Очередная отмена завершается одной Lua-фиксацией со статусом и событием")
        void queuedCancelUsesAtomicTerminalAndEventScript() throws Exception {
            String taskId = "export_known_queue";
            when(redis.execute(any(RedisScript.class), eq(List.of(
                    "queue_msg:" + taskId, "queue_msg_ref_state:" + taskId)),
                    eq("false"), eq("604800"))).thenReturn(1L);
            when(redis.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(1L);
            when(redis.execute(any(RedisScript.class), anyList(), eq(taskId), anyString(),
                    eq("86400"), anyString(), eq("100000"))).thenReturn(1L);

            ExportJobProducer.CancelRequestResult result = jobProducer.requestCancelIfCurrent(35L, taskId);

            assertTrue(result.accepted());
            assertFalse(result.removedFromQueue());
            jobProducer.completeCancelRequest(35L, taskId, result, true);

            ArgumentCaptor<String> eventPayload = ArgumentCaptor.forClass(String.class);
            verify(redis).execute(any(RedisScript.class), eq(List.of(
                            "cancel_export:" + taskId, "job:completed:" + taskId,
                            "job_json:" + taskId, "job_queue:" + taskId, "stats:events",
                            "telegram_export", "telegram_export_express",
                            "job:cancelled_event:" + taskId, "job:failed:" + taskId)),
                    eq(taskId), anyString(), eq("86400"), eventPayload.capture(), eq("100000"));
            assertTrue(new ObjectMapper().readTree(eventPayload.getValue())
                    .path("queue_message_ref_final").asBoolean());
        }

        @Test
        @DisplayName("queued cancellation waits for an in-flight initial message before marking ref final")
        void queuedCancellationDoesNotMarkPendingMessageRefFinal() throws Exception {
            String taskId = "export_pending_queue_ref";
            when(redis.execute(any(RedisScript.class), anyList(), eq("false"), eq("604800")))
                    .thenReturn(0L);
            when(redis.execute(any(RedisScript.class), eq(List.of(
                            "cancel_export:" + taskId, "job:completed:" + taskId,
                            "job_json:" + taskId, "job_queue:" + taskId, "stats:events",
                            "telegram_export", "telegram_export_express",
                            "job:cancelled_event:" + taskId, "job:failed:" + taskId)),
                    eq(taskId), anyString(), eq("86400"), anyString(), eq("100000"))).thenReturn(1L);
            ExportJobProducer.CancelRequestResult result = new ExportJobProducer.CancelRequestResult(
                    ExportJobProducer.CancelStatus.REQUESTED, false);

            jobProducer.completeCancelRequest(35L, taskId, result, true);

            ArgumentCaptor<String> eventPayload = ArgumentCaptor.forClass(String.class);
            verify(redis).execute(any(RedisScript.class), eq(List.of(
                            "cancel_export:" + taskId, "job:completed:" + taskId,
                            "job_json:" + taskId, "job_queue:" + taskId, "stats:events",
                            "telegram_export", "telegram_export_express",
                            "job:cancelled_event:" + taskId, "job:failed:" + taskId)),
                    eq(taskId), anyString(), eq("86400"), eventPayload.capture(), eq("100000"));
            assertFalse(new ObjectMapper().readTree(eventPayload.getValue())
                    .path("queue_message_ref_final").asBoolean());
        }

        @Test
        @DisplayName("Redis failure during queued cancellation finalization is contained")
        void queuedCancelFinalizationFailureDoesNotEscape() {
            String taskId = "export_finalize_failure";
            ExportJobProducer.CancelRequestResult result = new ExportJobProducer.CancelRequestResult(
                    ExportJobProducer.CancelStatus.REQUESTED, false);
            when(redis.execute(any(RedisScript.class), anyList(), eq(taskId), anyString(),
                    eq("86400"), anyString(), eq("100000")))
                    .thenThrow(new RuntimeException("Redis unavailable"));

            assertDoesNotThrow(() -> jobProducer.completeCancelRequest(35L, taskId, result));

            verify(redis).execute(any(RedisScript.class), anyList(), eq(taskId), anyString(),
                    eq("86400"), anyString(), eq("100000"));
        }

        @Test
        @DisplayName("Известная очередь не подтверждает остановку, если payload не найден")
        void knownQueueMissingPayloadDoesNotMarkTaskStopped() {
            String taskId = "export_queue_race";
            when(redis.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(1L);

            ExportJobProducer.CancelRequestResult result = jobProducer.requestCancelIfCurrent(36L, taskId);

            assertTrue(result.accepted());
            assertFalse(result.removedFromQueue());
            verify(redis, never()).execute(any(RedisScript.class), anyList(), eq(taskId),
                    anyString(), eq("86400"), anyString(), eq("100000"));
        }

        @Test
        @DisplayName("должен обработать отмену несуществующего экспорта без ошибки")
        void shouldHandleCancelOfNonexistentExport() {
            long userId = 22222L;

            when(valueOps.get("active_export:" + userId)).thenReturn(null);

            assertDoesNotThrow(() -> jobProducer.cancelExport(userId));
            verify(valueOps, never()).set(anyString(), eq("1"), anyLong(), any(TimeUnit.class));
        }

        @Test
        @DisplayName("Запрос отмены оставляет поиск задачи атомарному финализатору")
        void requestDoesNotRemoveFromQueueBeforeFinalization() {
            long userId = 33333L;
            String taskId = "export_fallback";

            when(redis.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(1L);
            ExportJobProducer.CancelRequestResult result = jobProducer.requestCancelIfCurrent(userId, taskId);

            assertTrue(result.accepted());
            verify(listOps, never()).remove(anyString(), anyLong(), anyString());
        }

        @Test
        @DisplayName("Fallback request does not claim the task was removed")
        void fallbackRequestWaitsForFinalizer() {
            String taskId = "export_fallback_main";
            when(redis.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(1L);

            ExportJobProducer.CancelRequestResult result = jobProducer.requestCancelIfCurrent(33L, taskId);

            assertEquals(ExportJobProducer.CancelStatus.REQUESTED, result.status());
            assertFalse(result.removedFromQueue());
        }

        @Test
        @DisplayName("Fallback request does not claim express queue removal")
        void fallbackExpressRequestWaitsForFinalizer() {
            String taskId = "export_fallback_express";
            when(redis.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(1L);

            ExportJobProducer.CancelRequestResult result = jobProducer.requestCancelIfCurrent(34L, taskId);

            assertEquals(ExportJobProducer.CancelStatus.REQUESTED, result.status());
            assertFalse(result.removedFromQueue());
        }

        @Test
        @DisplayName("cancelExportIfCurrent: ключа нет → false, ничего не удаляет")
        void cancelIfCurrentMissingKeyDoesNotDelete() {
            assertFalse(jobProducer.cancelExportIfCurrent(9L, "export_abc"));

            verify(valueOps, never()).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
            verify(redis, never()).delete(anyString());
        }

        @Test
        @DisplayName("cancelExportIfCurrent: чужой taskId → false, ничего не удаляет")
        void cancelIfCurrentMismatchDoesNotDelete() {
            assertFalse(jobProducer.cancelExportIfCurrent(9L, "export_other"));

            verify(valueOps, never()).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
            verify(redis, never()).delete(anyString());
        }

        @Test
        @DisplayName("cancelExportIfCurrent: совпавший taskId ставит флаг отмены")
        void cancelIfCurrentMatchSetsFlag() {
            when(redis.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(1L);
            assertTrue(jobProducer.cancelExportIfCurrent(9L, "export_abc"));

            verify(redis).execute(any(RedisScript.class), eq(List.of("active_export:9", "cancel_export:export_abc",
                    "job:completed:export_abc", "job:failed:export_abc", "job:sending:export_abc",
                    "job:cancelled_event:export_abc", "job:delivery-started:export_abc",
                    "recovery:review:blocked:export_abc")),
                    eq("export_abc"));
            verify(redis, never()).delete("active_export:9");
        }
    }

    @Test
    @DisplayName("Устаревший callback не удаляет payload или очередь новой задачи")
    void staleCancellationDoesNotTouchAnotherExport() {
        when(redis.execute(any(RedisScript.class), anyList(), eq("export_old")))
                .thenReturn(0L);
        assertFalse(jobProducer.cancelExportIfCurrent(19L, "export_old"));
        verify(listOps, never()).remove(anyString(), anyLong(), anyString());
        verify(redis, never()).delete(anyString());
    }

    @Test
    @DisplayName("Отмена уже отправляемого результата отклоняется без снятия active_export")
    void cancellationIsRejectedAfterResultSendingStarts() {
        when(redis.execute(any(RedisScript.class), anyList(), eq("export_sending")))
                .thenReturn(2L);

        ExportJobProducer.CancelRequestResult result =
                jobProducer.requestCancelIfCurrent(9L, "export_sending");

        assertEquals(ExportJobProducer.CancelStatus.TOO_LATE, result.status());
        assertFalse(result.accepted());
        ArgumentCaptor<RedisScript> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redis).execute(scriptCaptor.capture(), anyList(), eq("export_sending"));
        assertTrue(scriptCaptor.getValue().getScriptAsString().contains("EXISTS', KEYS[5]"));
        verify(valueOps, never()).set(eq("cancel_export:export_sending"), anyString(), anyLong(), any());
        verify(redis, never()).delete("active_export:9");
        verify(listOps, never()).remove(anyString(), anyLong(), anyString());
    }

    @Nested
    @DisplayName("getActiveExport — все ветки")
    class GetActiveExportTests {

        @Test
        @DisplayName("нет active_export ключа → null")
        void whenNoActiveExport_returnsNull() {
            when(valueOps.get("active_export:1")).thenReturn(null);

            assertNull(jobProducer.getActiveExport(1L));
        }

        @Test
        @DisplayName("задача completed → очистить active_export, вернуть null")
        void whenTaskCompleted_clearsAndReturnsNull() {
            when(valueOps.get("active_export:2")).thenReturn("export_abc");
            when(redis.executePipelined(any(SessionCallback.class)))
                    .thenReturn(pipelineResult(false, true, false, 0L, 0L, false));

            assertNull(jobProducer.getActiveExport(2L));
            verify(redis).execute(any(RedisScript.class), eq(List.of("active_export:2")), eq("export_abc"));
        }

        @Test
        @DisplayName("задача failed → очистить active_export, вернуть null")
        void whenTaskFailed_clearsAndReturnsNull() {
            when(valueOps.get("active_export:3")).thenReturn("export_abc");
            when(redis.executePipelined(any(SessionCallback.class)))
                    .thenReturn(pipelineResult(false, false, true, 0L, 0L, false));

            assertNull(jobProducer.getActiveExport(3L));
            verify(redis).execute(any(RedisScript.class), eq(List.of("active_export:3")), eq("export_abc"));
        }

        @Test
        @DisplayName("задача processing → вернуть taskId (не очищать)")
        void whenTaskProcessing_returnsTaskId() {
            when(valueOps.get("active_export:4")).thenReturn("export_xyz");
            when(redis.executePipelined(any(SessionCallback.class)))
                    .thenReturn(pipelineResult(true, false, false, 0L, 0L, false));

            assertEquals("export_xyz", jobProducer.getActiveExport(4L));
            verify(redis, never()).delete(anyString());
        }

        @Test
        @DisplayName("задача в очереди + payload жив → вернуть taskId")
        void whenInQueueWithPayload_returnsTaskId() {
            when(valueOps.get("active_export:5")).thenReturn("export_pqr");
            when(redis.executePipelined(any(SessionCallback.class)))
                    .thenReturn(pipelineResult(false, false, false, 1L, 0L, true));

            assertEquals("export_pqr", jobProducer.getActiveExport(5L));
        }

        @Test
        @DisplayName("express-очередь непуста + payload → вернуть taskId")
        void whenInExpressQueueWithPayload_returnsTaskId() {
            when(valueOps.get("active_export:6")).thenReturn("export_exp");
            when(redis.executePipelined(any(SessionCallback.class)))
                    .thenReturn(pipelineResult(false, false, false, 0L, 2L, true));

            assertEquals("export_exp", jobProducer.getActiveExport(6L));
        }

        @Test
        @DisplayName("Задача сразу после BLMOVE в staging остаётся активной до processing marker")
        void jobMovedToStagingBeforeProcessingMarkerIsStillActive() {
            when(valueOps.get("active_export:9")).thenReturn("export_staging");
            List<Object> state = pipelineResult(false, false, false, 0L, 0L, true);
            state.set(6, 1L);
            when(redis.executePipelined(any(SessionCallback.class))).thenReturn(state);

            assertEquals("export_staging", jobProducer.getActiveExport(9L));
            verify(redis, never()).execute(any(RedisScript.class),
                    eq(List.of("active_export:9")), eq("export_staging"));
        }

        @Test
        @DisplayName("Некорректные размеры очереди считаются нулевыми, staging без payload очищается")
        void malformedQueueSizesAndStagingWithoutPayloadAreTreatedAsMissing() {
            when(valueOps.get("active_export:11")).thenReturn("export_stale_staging");
            List<Object> state = pipelineResult(false, false, false, 0L, 0L, false);
            state.set(3, "not-a-number");
            state.set(4, "not-a-number");
            state.set(6, "not-a-number");
            state.set(7, "not-a-number");
            state.set(9, true);
            when(redis.executePipelined(any(SessionCallback.class))).thenReturn(state);

            assertNull(jobProducer.getActiveExport(11L));

            verify(redis).execute(any(RedisScript.class), eq(List.of("active_export:11")),
                    eq("export_stale_staging"));
        }

        @Test
        @DisplayName("Отменённая задача не остаётся активной")
        void cancelledMarkerClearsActiveExport() {
            when(valueOps.get("active_export:10")).thenReturn("export_cancelled");
            List<Object> state = pipelineResult(false, false, false, 0L, 0L, true);
            state.set(8, true);
            when(redis.executePipelined(any(SessionCallback.class))).thenReturn(state);

            assertNull(jobProducer.getActiveExport(10L));
            verify(redis).execute(any(RedisScript.class),
                    eq(List.of("active_export:10")), eq("export_cancelled"));
        }

        @Test
        @DisplayName("очередь пуста, payload удалён → очистить, null")
        void whenQueueEmptyAndPayloadGone_clearsAndReturnsNull() {
            when(valueOps.get("active_export:7")).thenReturn("export_gone");
            when(redis.executePipelined(any(SessionCallback.class)))
                    .thenReturn(pipelineResult(false, false, false, 0L, 0L, false));

            assertNull(jobProducer.getActiveExport(7L));
            verify(redis).execute(any(RedisScript.class), eq(List.of("active_export:7")), eq("export_gone"));
        }

        @Test
        @DisplayName("очередь непуста, но payload удалён → очистить, null")
        void whenQueueNonEmptyButPayloadGone_clearsAndReturnsNull() {
            when(valueOps.get("active_export:8")).thenReturn("export_stale");
            when(redis.executePipelined(any(SessionCallback.class)))
                    .thenReturn(pipelineResult(false, false, false, 5L, 0L, false));

            assertNull(jobProducer.getActiveExport(8L));
            verify(redis).execute(any(RedisScript.class), eq(List.of("active_export:8")), eq("export_stale"));
        }
    }

    @Nested
    @DisplayName("Queue progress cancellation guard")
    class QueueProgressGuardTests {

        private List<Object> state(String activeTask, boolean cancellationRequested,
                                   boolean completed, boolean failed, boolean cancelled,
                                   String queueMessageRef) {
            return List.of(activeTask, cancellationRequested, completed, failed, cancelled,
                    queueMessageRef);
        }

        @Test
        @DisplayName("Только текущая незавершённая задача может обновлять позицию очереди")
        void queuePositionRequiresCurrentLiveTaskAndMatchingMessage() {
            String taskId = "export_progress";
            when(redis.executePipelined(any(SessionCallback.class)))
                    .thenReturn(state(taskId, false, false, false, false, "123:45"))
                    .thenReturn(state("export_new", false, false, false, false, "123:45"))
                    .thenReturn(state(taskId, true, false, false, false, "123:45"))
                    .thenReturn(state(taskId, false, true, false, false, "123:45"))
                    .thenReturn(state(taskId, false, false, true, false, "123:45"))
                    .thenReturn(state(taskId, false, false, false, true, "123:45"))
                    .thenReturn(state(taskId, false, false, false, false, "123:46"));

            assertTrue(jobProducer.isQueueProgressAllowed(123L, taskId, 123L, 45));
            assertFalse(jobProducer.isQueueProgressAllowed(123L, taskId, 123L, 45));
            assertFalse(jobProducer.isQueueProgressAllowed(123L, taskId, 123L, 45));
            assertFalse(jobProducer.isQueueProgressAllowed(123L, taskId, 123L, 45));
            assertFalse(jobProducer.isQueueProgressAllowed(123L, taskId, 123L, 45));
            assertFalse(jobProducer.isQueueProgressAllowed(123L, taskId, 123L, 45));
            assertFalse(jobProducer.isQueueProgressAllowed(123L, taskId, 123L, 45));
        }

        @Test
        @DisplayName("Сбой Redis запрещает запоздалое обновление очереди")
        void redisFailureRejectsQueuePositionUpdate() {
            when(redis.executePipelined(any(SessionCallback.class)))
                    .thenThrow(new RuntimeException("Redis unavailable"));

            assertFalse(jobProducer.isQueueProgressAllowed(123L, "export_progress", 123L, 45));
        }
    }

    @Nested
    @DisplayName("isLikelyCached — все ветки")
    class IsLikelyCachedTests {

        @Test
        @DisplayName("canonical найден + ranges непустые → true")
        void whenCanonicalAndRangesExist_returnsTrue() {
            when(valueOps.get("canonical:@chat")).thenReturn("123456");
            when(valueOps.get("cache:ranges:123456")).thenReturn("[1,100]");

            assertTrue(jobProducer.isLikelyCached("@chat"));
        }

        @Test
        @DisplayName("canonical отсутствует, прямой ranges непустой → true")
        void whenNoCanonicalButDirectRangesExist_returnsTrue() {
            when(valueOps.get("canonical:123")).thenReturn(null);
            when(valueOps.get("cache:ranges:123")).thenReturn("[50,200]");

            assertTrue(jobProducer.isLikelyCached("123"));
        }

        @Test
        @DisplayName("ranges = '[]' → false")
        void whenRangesEmpty_returnsFalse() {
            when(valueOps.get("canonical:@chan")).thenReturn(null);
            when(valueOps.get("cache:ranges:@chan")).thenReturn("[]");

            assertFalse(jobProducer.isLikelyCached("@chan"));
        }

        @Test
        @DisplayName("ranges = null → false")
        void whenRangesNull_returnsFalse() {
            when(valueOps.get("canonical:@xx")).thenReturn(null);
            when(valueOps.get("cache:ranges:@xx")).thenReturn(null);

            assertFalse(jobProducer.isLikelyCached("@xx"));
        }

        @Test
        @DisplayName("Redis exception → false, не бросает")
        void whenRedisThrows_returnsFalseWithoutThrowing() {
            when(valueOps.get(anyString())).thenThrow(new RuntimeException("connection refused"));

            assertFalse(jobProducer.isLikelyCached("@broken"));
        }
    }

    @Nested
    @DisplayName("Subscription-очередь (enqueueSubscription)")
    class SubscriptionQueueTests {

        @Test
        @DisplayName("taskId начинается с 'sub_' и задача попадает в очередь telegram_export_subscription")
        void shouldEnqueueToSubscriptionQueueWithSubPrefix() {
            long userId = 99001L;
            long userChatId = 99001L;
            long subscriptionId = 42L;

            String taskId = jobProducer.enqueueSubscription(
                    userId, userChatId, "@testchannel",
                    "2026-01-01", "2026-01-31", subscriptionId
            );

            assertNotNull(taskId);
            assertTrue(taskId.startsWith("sub_"), "taskId должен начинаться с 'sub_', получено: " + taskId);
            verify(listOps).rightPush(eq("telegram_export_subscription"), anyString());
        }

        @Test
        @DisplayName("payload, metadata, and queue insertion use one atomic Redis script")
        void enqueuesSubscriptionAtomically() {
            jobProducer.enqueueSubscription(99004L, 99004L, "@atomic", null, null, 56L);

            ArgumentCaptor<RedisScript> script = ArgumentCaptor.forClass(RedisScript.class);
            verify(redis).execute(script.capture(), anyList(), anyString(), eq("3600"));
            assertTrue(script.getValue().getScriptAsString().contains("RPUSH"));
            assertTrue(script.getValue().getScriptAsString().contains("SET', KEYS[1]"));
            assertTrue(script.getValue().getScriptAsString().contains("SET', KEYS[2]"));
        }

        @Test
        @DisplayName("subscription admission rejects before writing when Redis headroom is low")
        void rejectsWhenRedisMemoryReserveIsLow() {
            when(redis.execute(any(RedisScript.class), anyList(), anyString(), eq("3600")))
                    .thenReturn(-1L);

            assertThrows(java.util.concurrent.RejectedExecutionException.class,
                    () -> jobProducer.enqueueSubscription(99005L, 99005L, "@pressure",
                            null, null, null, 57L));
            verify(listOps, never()).rightPush(anyString(), anyString());

            ArgumentCaptor<RedisScript> script = ArgumentCaptor.forClass(RedisScript.class);
            verify(redis).execute(script.capture(), anyList(), anyString(), eq("3600"));
            assertTrue(script.getValue().getScriptAsString().contains("INFO', 'memory"));
            assertTrue(script.getValue().getScriptAsString().contains("16777216"));
            assertTrue(script.getValue().getScriptAsString().contains("payload_bytes * 2"));
        }

        @Test
        @DisplayName("job-JSON содержит source=subscription и subscription_id")
        void shouldIncludeSourceAndSubscriptionIdInJson() throws Exception {
            long userId = 99002L;
            long userChatId = 99002L;
            long subscriptionId = 77L;
            ObjectMapper mapper = new ObjectMapper();

            jobProducer.enqueueSubscription(
                    userId, userChatId, "@anotherchannel", 317,
                    "2026-02-01", "2026-02-28", subscriptionId
            );

            verify(listOps).rightPush(
                    eq("telegram_export_subscription"),
                    argThat(json -> {
                        try {
                            Map<String, Object> parsed = mapper.readValue(json, new TypeReference<>() {});
                            return "subscription".equals(parsed.get("source"))
                                    && Integer.valueOf(317).equals(parsed.get("topic_id"))
                                    && subscriptionId == ((Number) parsed.get("subscription_id")).longValue();
                        } catch (Exception ex) {
                            return false;
                        }
                    })
            );
        }

        @Test
        @DisplayName("active_export:<userId> НЕ выставляется при enqueueSubscription")
        void shouldNotSetActiveExportLock() {
            long userId = 99003L;
            long subscriptionId = 55L;

            jobProducer.enqueueSubscription(
                    userId, userId, "@lockchannel",
                    "2026-03-01", "2026-03-31", subscriptionId
            );

            verify(valueOps, never()).setIfAbsent(
                    eq("active_export:" + userId),
                    anyString(),
                    anyLong(),
                    any(TimeUnit.class)
            );
        }
    }

    @Nested
    @DisplayName("enqueue-оверлоады (делегирующие)")
    class EnqueueOverloadTests {

        @Test
        @DisplayName("enqueue(long,long,long) делегирует во внутренний метод")
        void enqueueWithLongChatId() {
            stubInteractiveEnqueue(1L);
            String taskId = jobProducer.enqueue(1L, 1L, 100L);
            assertTrue(taskId.startsWith("export_"));
        }

        @Test
        @DisplayName("enqueue(long,long,long,String,String) делегирует во внутренний метод")
        void enqueueWithLongChatIdAndDates() {
            stubInteractiveEnqueue(1L);
            String taskId = jobProducer.enqueue(2L, 2L, 200L, "2026-01-01", "2026-01-31");
            assertTrue(taskId.startsWith("export_"));
        }

        @Test
        @DisplayName("enqueue(long,long,String) делегирует во внутренний метод")
        void enqueueWithStringChatId() {
            stubInteractiveEnqueue(1L);
            String taskId = jobProducer.enqueue(3L, 3L, "@chan");
            assertTrue(taskId.startsWith("export_"));
        }

        @Test
        @DisplayName("enqueue(long,long,String,String,String) делегирует во внутренний метод")
        void enqueueWithStringChatIdAndDates() {
            stubInteractiveEnqueue(1L);
            String taskId = jobProducer.enqueue(4L, 4L, "@chan2", "2026-02-01", "2026-02-28");
            assertTrue(taskId.startsWith("export_"));
        }
    }

    @Nested
    @DisplayName("publishStats + enqueueSubscription с реальным publisher")
    class StatsPublishTests {

        private StatsStreamPublisher publisherMock;
        private ExportJobProducer producerWithPublisher;

        @BeforeEach
        void setUpWithPublisher() {
            publisherMock = mock(StatsStreamPublisher.class);
            @SuppressWarnings("unchecked")
            ObjectProvider<StatsStreamPublisher> provider = mock(ObjectProvider.class);
            lenient().when(provider.getIfAvailable()).thenReturn(publisherMock);
            producerWithPublisher = new ExportJobProducer(redis,
                    new ObjectMapper().registerModule(new JavaTimeModule()), "telegram_export", provider,
                    mock(BotUserUpserter.class), mock(ExportAccess.class));
        }

        @Test
        @DisplayName("queued cancellation stores its event atomically without async publisher")
        void cancelExportUsesDurableCancellationStreamWrite() {
            String taskId = "export_stat_test";
            when(valueOps.get("active_export:100")).thenReturn(taskId);

            when(redis.execute(any(RedisScript.class), anyList(), eq(taskId))).thenReturn(1L);
            when(redis.execute(any(RedisScript.class), anyList(), eq(taskId), anyString(),
                    eq("86400"), anyString(), eq("100000"))).thenReturn(1L);
            producerWithPublisher.cancelExport(100L);

            verify(publisherMock, never()).publish(argThat(payloadEvent ->
                    payloadEvent.getType() == com.tcleaner.dashboard.events.StatsEventType.EXPORT_CANCELLED));
            verify(redis).execute(argThat(script -> script.getScriptAsString().contains("XADD")),
                    eq(List.of("cancel_export:" + taskId, "job:completed:" + taskId,
                            "job_json:" + taskId, "job_queue:" + taskId, "stats:events",
                            "telegram_export", "telegram_export_express",
                            "job:cancelled_event:" + taskId, "job:failed:" + taskId)),
                    eq(taskId), anyString(), eq("86400"), anyString(), eq("100000"));
        }

        @Test
        @DisplayName("cancel claimed task does not publish terminal event before worker stops")
        void cancelClaimedTaskWaitsForWorkerEvent() {
            String taskId = "export_claimed_test";
            when(valueOps.get("active_export:102")).thenReturn(taskId);
            when(redis.execute(any(RedisScript.class), anyList(), eq(taskId))).thenReturn(1L);

            producerWithPublisher.cancelExport(102L);

            verify(publisherMock, never()).publish(any());
        }

        @Test
        @DisplayName("Событие запуска подписки сохраняет тему")
        void enqueueSubscriptionPublishesStats() {
            producerWithPublisher.enqueueSubscription(
                    200L, 200L, "@statchan", 317, "2026-01-01", "2026-01-31", 10L);

            verify(publisherMock).publish(argThat(event -> Integer.valueOf(317).equals(event.getTopicId())));
        }

        @Test
        @DisplayName("publishStats: publisher.publish бросает exception — глотается, нет propagation")
        void publishStatsSwallowsException() {
            doThrow(new RuntimeException("stream down")).when(publisherMock).publish(any());
            stubInteractiveEnqueue(1L);
            assertDoesNotThrow(() -> producerWithPublisher.enqueue(
                    101L, 101L, "@stats_failure", "2026-01-01", "2026-01-31"));
            verify(publisherMock).publish(any());
        }
    }

    @Nested
    @DisplayName("Вспомогательные методы")
    class UtilityTests {

        @Test
        @DisplayName("isJobCompleted возвращает terminal marker")
        void isJobCompletedReadsTerminalMarker() {
            when(redis.hasKey("job:completed:export_abc")).thenReturn(true);

            assertTrue(jobProducer.isJobCompleted("export_abc"));
        }

        @Test
        @DisplayName("isJobCompleted не прерывает обработчик при ошибке Redis")
        void isJobCompletedHandlesRedisFailure() {
            when(redis.hasKey("job:completed:export_abc"))
                    .thenThrow(new RuntimeException("redis unavailable"));

            assertFalse(jobProducer.isJobCompleted("export_abc"));
        }

        @Test
        @DisplayName("isJobCancelled requires the terminal marker and durable event marker")
        void isJobCancelledReadsDurableMarker() {
            when(redis.hasKey("job:cancelled_event:export_abc")).thenReturn(true);
            when(redis.hasKey("job:completed:export_abc")).thenReturn(true);

            assertTrue(jobProducer.isJobCancelled("export_abc"));
        }

        @Test
        void eventMarkerWithoutTerminalStateDoesNotConfirmCancellation() {
            when(redis.hasKey("job:cancelled_event:export_partial")).thenReturn(true);
            when(redis.hasKey("job:completed:export_partial")).thenReturn(false);

            assertFalse(jobProducer.isJobCancelled("export_partial"));
        }

        @Test
        @DisplayName("isJobCancelled fails closed when Redis cannot read durable markers")
        void isJobCancelledHandlesRedisFailure() {
            when(redis.hasKey("job:cancelled_event:export_unavailable"))
                    .thenThrow(new RuntimeException("Redis unavailable"));

            assertFalse(jobProducer.isJobCancelled("export_unavailable"));
        }

        @Test
        @DisplayName("completeCancelRequest игнорирует отсутствующий результат")
        void completeCancelRequestIgnoresNullResult() {
            assertDoesNotThrow(() -> jobProducer.completeCancelRequest(9L, "export_abc", null));

            verify(valueOps, never()).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
            verify(redis, never()).delete(anyString());
        }

        @Test
        @DisplayName("getQueueMessageRef отклоняет отсутствующую и некорректную ссылку")
        void getQueueMessageRefRejectsMalformedValues() {
            when(valueOps.get("queue_msg:export_ref"))
                    .thenReturn(null, "", " ", ":12", "12:", "x:12", "12:x", "123:45");

            assertNull(jobProducer.getQueueMessageRef("export_ref"));
            assertNull(jobProducer.getQueueMessageRef("export_ref"));
            assertNull(jobProducer.getQueueMessageRef("export_ref"));
            assertNull(jobProducer.getQueueMessageRef("export_ref"));
            assertNull(jobProducer.getQueueMessageRef("export_ref"));
            assertNull(jobProducer.getQueueMessageRef("export_ref"));
            assertNull(jobProducer.getQueueMessageRef("export_ref"));
            assertEquals(new ExportJobProducer.QueueMessageRef(123L, 45),
                    jobProducer.getQueueMessageRef("export_ref"));
        }

        @Test
        @DisplayName("queue message ref is stored only while task owns the active marker")
        void queueMessageRefIsBoundToCurrentTask() {
            when(redis.execute(any(RedisScript.class),
                    eq(List.of("active_export:9", "queue_msg:export_abc",
                            "queue_msg_ref_state:export_abc")),
                    eq("export_abc"), eq("123:45"), eq("7200"), eq("604800"))).thenReturn(1L);

            assertTrue(jobProducer.storeQueueMsgIdIfCurrent(9L, "export_abc", 123L, 45));
        }

        @Test
        @DisplayName("missing message ref is final only after the initial send attempt finishes")
        void queueMessageRefFinalityWaitsForPendingInitialSend() {
            when(redis.execute(any(RedisScript.class),
                    eq(List.of("queue_msg:export_pending", "queue_msg_ref_state:export_pending")),
                    eq("false"), eq("604800"))).thenReturn(0L);

            assertFalse(jobProducer.markQueueMessageRefFinal("export_pending", false));
        }

        @Test
        @DisplayName("a persisted ref remains final after its short-lived message key expires")
        void storedQueueMessageRefIsFinalAfterExpiry() {
            when(valueOps.get("queue_msg_ref_state:export_expired")).thenReturn("stored");

            assertTrue(jobProducer.isQueueMessageRefFinal("export_expired"));
        }

        @Test
        void pendingQueueMessageRefCanStillAppearLater() {
            when(valueOps.get("queue_msg_ref_state:export_pending")).thenReturn("pending");

            assertFalse(jobProducer.isQueueMessageRefFinal("export_pending"));
        }

        @Test
        void failedInitialTelegramSendFinalizesTheAbsentQueueReference() {
            when(valueOps.get("queue_msg_ref_state:export_failed_send")).thenReturn("missing_final");

            assertTrue(jobProducer.isQueueMessageRefFinal("export_failed_send"));
        }

        @Test
        @DisplayName("an expired pending marker means no future message reference can arrive")
        void missingQueueMessageRefStateIsFinalAfterExpiry() {
            when(valueOps.get("queue_msg_ref_state:export_expired_pending")).thenReturn(null);

            assertTrue(jobProducer.isQueueMessageRefFinal("export_expired_pending"));
        }

        @Test
        @DisplayName("getQueueLength: null sizes → 0")
        void getQueueLength_withNullSizes_returnsZero() {
            when(listOps.size("telegram_export")).thenReturn(null);
            when(listOps.size("telegram_export_express")).thenReturn(null);
            when(listOps.size("telegram_export_subscription")).thenReturn(null);

            assertEquals(0L, jobProducer.getQueueLength());
        }

        @Test
        @DisplayName("getQueueLength: суммирует все три очереди")
        void getQueueLength_sumsAllQueues() {
            when(listOps.size("telegram_export")).thenReturn(2L);
            when(listOps.size("telegram_export_express")).thenReturn(3L);
            when(listOps.size("telegram_export_subscription")).thenReturn(1L);

            assertEquals(6L, jobProducer.getQueueLength());
        }

        @Test
        @DisplayName("getUserQueueLength: считает express/main, исключая фоновые subscription jobs")
        void getUserQueueLength_excludesSubscriptionQueue() {
            when(listOps.size("telegram_export")).thenReturn(2L);
            when(listOps.size("telegram_export_express")).thenReturn(3L);
            lenient().when(listOps.size("telegram_export_subscription")).thenReturn(1L);

            assertEquals(5L, jobProducer.getUserQueueLength());
            verify(listOps, never()).size("telegram_export_subscription");
        }

        @Test
        @DisplayName("getUserQueueLength: null размер одной очереди трактуется как 0")
        void getUserQueueLength_withNullSize_usesOtherQueueSize() {
            when(listOps.size("telegram_export")).thenReturn(null, 2L);
            when(listOps.size("telegram_export_express")).thenReturn(3L, (Long) null);

            assertEquals(3L, jobProducer.getUserQueueLength());
            assertEquals(2L, jobProducer.getUserQueueLength());
            verify(listOps, never()).size("telegram_export_subscription");
        }

        @Test
        @DisplayName("hasActiveProcessingJob: ключ есть → true")
        void hasActiveProcessingJob_whenKeyExists_returnsTrue() {
            when(redis.hasKey("active_processing_job")).thenReturn(Boolean.TRUE);

            assertTrue(jobProducer.hasActiveProcessingJob());
        }

        @Test
        @DisplayName("hasActiveProcessingJob: null от Redis → false")
        void hasActiveProcessingJob_whenKeyMissing_returnsFalse() {
            when(redis.hasKey("active_processing_job")).thenReturn(null);

            assertFalse(jobProducer.hasActiveProcessingJob());
        }

        @Test
        @DisplayName("storeQueueMsgId: сохраняет key=queue_msg:<taskId> value=chatId:msgId")
        void storeQueueMsgId_storesCorrectKeyAndValue() {
            when(redis.execute(any(RedisScript.class),
                    eq(List.of("queue_msg:export_abc", "queue_msg_ref_state:export_abc")),
                    eq("99:42"), eq("7200"), eq("604800"))).thenReturn(1L);

            assertTrue(jobProducer.storeQueueMsgId("export_abc", 99L, 42));

            verify(redis).execute(any(RedisScript.class),
                    eq(List.of("queue_msg:export_abc", "queue_msg_ref_state:export_abc")),
                    eq("99:42"), eq("7200"), eq("604800"));
        }

        @Test
        @DisplayName("При первом сбое EVAL ссылка на отправленное сообщение сохраняется повторно")
        void storeQueueMsgIdRecoversFromFirstEvalTimeout() {
            var keys = List.of("queue_msg:export_abc", "queue_msg_ref_state:export_abc");
            when(redis.execute(any(RedisScript.class), eq(keys), eq("99:42"), eq("7200"), eq("604800")))
                    .thenThrow(new org.springframework.dao.QueryTimeoutException("first EVAL timed out"))
                    .thenReturn(1L);

            assertTrue(jobProducer.storeQueueMsgId("export_abc", 99L, 42));
            verify(redis, org.mockito.Mockito.times(2)).execute(any(RedisScript.class),
                    eq(keys), eq("99:42"), eq("7200"), eq("604800"));
        }

        @Test
        @DisplayName("storeQueueMsgId: сообщает о неудачной записи ссылки")
        void storeQueueMsgIdReturnsFalseWhenRedisWriteFails() {
            when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString(), anyString()))
                    .thenThrow(new RuntimeException("Redis unavailable"));

            assertFalse(jobProducer.storeQueueMsgId("export_abc", 99L, 42));
        }
    }

    @Test
    void delayedWeeklyDispatchIsClampedAtTheCurrentUtcBoundary() {
        var access = mock(ExportAccess.class);
        org.springframework.test.util.ReflectionTestUtils.setField(jobProducer, "access", access);
        String old = ExportAccess.firstFreeDate().minusDays(1) + "T12:00:00";
        String start = ExportAccess.firstFreeDate() + "T00:00:00";
        when(access.requiresPremium(17L, old)).thenReturn(true);
        jobProducer.enqueueSubscription(17L, 17L, "@channel", null, old, start, 5L, false);
        verify(listOps).rightPush(eq("telegram_export_subscription"), argThat(json ->
                json.contains("\"from_date\":\"" + start + "\"") && !json.contains(old)));
        assertThrows(ExportAccess.PremiumRequired.class,
                () -> jobProducer.enqueueSubscription(17L, 17L, "@channel", null, old, old, 5L, false));
    }
}
