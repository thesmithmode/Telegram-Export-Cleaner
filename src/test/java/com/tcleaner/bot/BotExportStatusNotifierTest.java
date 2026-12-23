package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.events.StatsEventPayload;
import com.tcleaner.dashboard.events.StatsEventType;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BotExportStatusNotifierTest {

    @Test
    void maintenanceDoesNotDuplicateAccountTransitionNotice() {
        var producer = mock(ExportJobProducer.class);
        var notifier = new BotExportStatusNotifier(producer, mock(BotMessenger.class),
                new BotI18n(messageSource()), mock(BotUserUpserter.class));
        var alerts = mock(OwnerAlerts.class);
        org.springframework.test.util.ReflectionTestUtils.setField(notifier, "ownerAlerts", alerts);
        notifier.handle(StatsEventPayload.builder().type(StatsEventType.EXPORT_FAILED)
                .taskId("export_paused").botUserId(42L).source("bot").error("Maintenance")
                .queueMessageRefFinal(true).build());
        verify(alerts, never()).exportFailed(anyLong(), anyString());
    }

    @Test
    void failureWaitsForWorkerNoticeDecision() {
        var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        org.springframework.data.redis.core.ValueOperations<String,String> values =
                mock(org.springframework.data.redis.core.ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        String task = "export_1234567890abcdef";
        when(values.get("queue_msg:" + task)).thenReturn("42:7");
        when(values.get("failure_notice_pending:" + task)).thenReturn("42");
        var producer = new ExportJobProducer(redis, null, "queue", null, null, mock(ExportAccess.class));
        var messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()),
                mock(BotUserUpserter.class));
        var ownerAlerts = mock(OwnerAlerts.class);
        org.springframework.test.util.ReflectionTestUtils.setField(notifier, "ownerAlerts", ownerAlerts);
        assertThrows(IllegalStateException.class, () -> notifier.handle(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_FAILED).taskId(task).botUserId(42L).source("bot").build()));
        verify(ownerAlerts).exportFailed(42L, null);
        verify(messenger, never()).tryEditMessageWithOutcome(anyLong(), anyInt(), anyString(), any());
    }

    @Test
    void confirmedWorkerFailureKeepsItsOwnRecoveryButtonInsteadOfRepeatingTheError() {
        var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        org.springframework.data.redis.core.ValueOperations<String,String> values =
                mock(org.springframework.data.redis.core.ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        String task = "export_1234567890abcdef";
        when(values.get("queue_msg:" + task)).thenReturn("42:7");
        when(values.get("failure_notice:" + task)).thenReturn("42");
        var producer = new ExportJobProducer(redis, null, "queue", null, null, mock(ExportAccess.class));
        var messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        when(messenger.deleteSensitiveMessage(42L, 7)).thenReturn(true);
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()),
                mock(BotUserUpserter.class));
        notifier.handle(StatsEventPayload.builder().type(StatsEventType.EXPORT_FAILED)
                .taskId(task).botUserId(42L).source("bot").build());
        verify(messenger).deleteSensitiveMessage(42L, 7);
        verify(messenger, never()).tryEditMessageWithOutcome(anyLong(), anyInt(), anyString(), any());
    }

    @Test
    void undeletableCardDoesNotRepeatConfirmedFailureOrOfferASecondButton() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        var users = mock(BotUserUpserter.class);
        when(users.resolveLanguage(42L)).thenReturn(BotLanguage.RU);
        when(producer.getQueueMessageRef("task")).thenReturn(new ExportJobProducer.QueueMessageRef(42L, 7));
        when(producer.hasFailureNotice("task", 42L)).thenReturn(true);
        when(messenger.deleteSensitiveMessage(42L, 7)).thenReturn(false);
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()), users);
        notifier.handle(StatsEventPayload.builder().type(StatsEventType.EXPORT_FAILED)
                .taskId("task").botUserId(42L).source("bot").build());
        verify(messenger).tryEditMessageWithoutKeyboardWithOutcome(42L, 7, "Статус экспорта task в отдельном сообщении.");
        verify(messenger, never()).tryEditMessageWithOutcome(anyLong(), anyInt(), anyString(), any());
    }

    @Test
    void deliveredDocumentReplacesProgressWithoutAnotherCompletionBubble() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        when(producer.getQueueMessageRef("export_ok")).thenReturn(new ExportJobProducer.QueueMessageRef(42L, 7));
        when(messenger.deleteSensitiveMessage(42L, 7)).thenReturn(true);
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()),
                mock(BotUserUpserter.class));
        notifier.handle(StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId("export_ok").botUserId(42L).messagesCount(5L).source("bot").build());
        verify(messenger).deleteSensitiveMessage(42L, 7);
        verify(messenger, never()).tryEditMessageWithoutKeyboardWithOutcome(anyLong(), anyInt(), anyString());
    }

    @Test
    void confirmedEmptyNoticeRetiresProgressAndFailedDeletionFallsBackToEdit() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        var users = mock(BotUserUpserter.class);
        when(users.resolveLanguage(42L)).thenReturn(BotLanguage.EN);
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()), users);
        when(producer.getQueueMessageRef("delivered")).thenReturn(new ExportJobProducer.QueueMessageRef(42L, 7));
        when(producer.getQueueMessageRef("empty")).thenReturn(new ExportJobProducer.QueueMessageRef(42L, 8));
        when(messenger.deleteSensitiveMessage(42L, 7)).thenReturn(false);
        when(messenger.deleteSensitiveMessage(42L, 8)).thenReturn(true);
        notifier.handle(StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId("delivered").botUserId(42L).messagesCount(5L).source("bot").build());
        notifier.handle(StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId("empty").botUserId(42L).messagesCount(0L).source("bot").build());
        verify(messenger).deleteSensitiveMessage(42L, 7);
        verify(messenger).deleteSensitiveMessage(42L, 8);
        verify(messenger).tryEditMessageWithoutKeyboardWithOutcome(eq(42L), eq(7), anyString());
        verify(messenger, never()).tryEditMessageWithoutKeyboardWithOutcome(eq(42L), eq(8), anyString());
    }

    @Test
    void cleanupRequiresConfirmedBotNoticeAndMatchingChat() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        var users = mock(BotUserUpserter.class);
        when(users.resolveLanguage(anyLong())).thenReturn(BotLanguage.EN);
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()), users);
        when(producer.getQueueMessageRef("legacy")).thenReturn(new ExportJobProducer.QueueMessageRef(42L, 7));
        for (long count : new long[]{0, -1}) {
            notifier.handle(StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                    .taskId("legacy").botUserId(42L).messagesCount(count).build());
        }
        notifier.handle(StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId("legacy").botUserId(43L).source("bot").messagesCount(3L).build());
        verify(messenger, never()).deleteSensitiveMessage(anyLong(), anyInt());
    }

    @Test
    void terminalMessageThatExpiredWhileWaitingForTheLockIsNotEdited() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        when(producer.getQueueMessageRef("export_expired"))
                .thenReturn(new ExportJobProducer.QueueMessageRef(42L, 7)).thenReturn(null);
        when(producer.isQueueMessageRefFinal("export_expired")).thenReturn(true);
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()),
                mock(BotUserUpserter.class));
        assertDoesNotThrow(() -> notifier.handle(cancelledTask("export_expired")));
        verify(messenger, never()).tryEditMessageWithoutKeyboardWithOutcome(anyLong(), anyInt(), anyString());
    }

    @Test
    void apiAndLegacySubscriptionFailuresNeverWaitForAnInteractiveCard() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()),
                mock(BotUserUpserter.class));
        var event = StatsEventPayload.builder().type(StatsEventType.EXPORT_FAILED)
                .taskId("fixture").botUserId(42L).source("api").build();
        notifier.handle(event);
        event.setSource(null);
        event.setSubscriptionId(12L);
        notifier.handle(event);
        verify(producer, never()).isQueueMessageRefFinal(anyString());
        org.mockito.Mockito.verifyNoInteractions(messenger);
    }

    @Test
    void terminalEditResolvesTheLatestReferenceInsideTheTaskLock() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        var users = mock(BotUserUpserter.class);
        when(users.resolveLanguage(42L)).thenReturn(BotLanguage.EN);
        var reference = new java.util.concurrent.atomic.AtomicInteger(7);
        when(producer.getQueueMessageRef("export_lock")).thenAnswer(call ->
                new ExportJobProducer.QueueMessageRef(42L, reference.get()));
        doAnswer(call -> {
            reference.set(8);
            call.getArgument(1, Runnable.class).run();
            return null;
        }).when(messenger).withTaskMessageLock(anyString(), any(Runnable.class));
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()), users);
        notifier.handle(cancelledTask("export_lock"));
        verify(messenger).tryEditMessageWithoutKeyboardWithOutcome(42L, 8, "✅ Export export_lock cancelled.");
    }

    @Test
    void failedExportOffersASelectionButtonBoundToItsTask() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        var users = mock(BotUserUpserter.class);
        when(users.resolveLanguage(42L)).thenReturn(BotLanguage.EN);
        when(producer.getQueueMessageRef("export_one")).thenReturn(new ExportJobProducer.QueueMessageRef(42L, 7));
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()), users);
        notifier.handle(StatsEventPayload.builder().type(StatsEventType.EXPORT_FAILED)
                .taskId("export_one").botUserId(42L).build());

        verify(messenger).tryEditMessageWithOutcome(org.mockito.ArgumentMatchers.eq(42L),
                org.mockito.ArgumentMatchers.eq(7), anyString(), org.mockito.ArgumentMatchers.argThat(keyboard ->
                        keyboard != null && keyboard.getKeyboard().stream().flatMap(java.util.Collection::stream)
                                .anyMatch(button -> "range_again:export_one".equals(button.getCallbackData()))));
    }

    @Test
    void failedExportReplacesTheBusyTextWithoutDisclosingWorkerErrors() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        var users = mock(BotUserUpserter.class);
        when(users.resolveLanguage(42L)).thenReturn(BotLanguage.EN);
        var i18n = new BotI18n(messageSource());
        var notifier = new BotExportStatusNotifier(producer, messenger, i18n, users);
        var event = StatsEventPayload.builder().type(StatsEventType.EXPORT_FAILED)
                .taskId("export_fast").botUserId(42L).error("sensitive worker details").build();
        assertThrows(IllegalStateException.class, () -> notifier.handle(event));
        when(producer.getQueueMessageRef("export_fast")).thenReturn(new ExportJobProducer.QueueMessageRef(42L, 7));
        notifier.handle(event);
        verify(messenger).tryEditMessageWithOutcome(eq(42L), eq(7), eq(i18n.msg(BotLanguage.EN,
                "bot.task.failed", "export_fast")), any());
    }

    @Test
    void referenceStoredBetweenMissingReadAndFinalMarkerIsStillEdited() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        var users = mock(BotUserUpserter.class);
        when(users.resolveLanguage(42L)).thenReturn(BotLanguage.EN);
        when(producer.getQueueMessageRef("export_race")).thenReturn(null,
                new ExportJobProducer.QueueMessageRef(42L, 7));
        when(producer.isQueueMessageRefFinal("export_race")).thenReturn(true);
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()), users);
        notifier.handle(cancelledTask("export_race"));
        verify(messenger).tryEditMessageWithoutKeyboardWithOutcome(42L, 7, "✅ Export export_race cancelled.");
    }

    @Test
    void manualCompletionWaitsForReferenceUnlessItIsFinal() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()),
                mock(BotUserUpserter.class));
        var event = StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId("export_fast").botUserId(42L).source("bot").build();
        assertThrows(IllegalStateException.class, () -> notifier.handle(event));
        when(producer.isQueueMessageRefFinal("export_fast")).thenReturn(true);
        assertDoesNotThrow(() -> notifier.handle(event));
        event.setTaskId("export_subscription");
        event.setSource("subscription");
        assertDoesNotThrow(() -> notifier.handle(event));
        org.mockito.Mockito.verifyNoInteractions(messenger);
    }

    @Test
    void temporaryCompletionEditFailureRemainsRetryable() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        var users = mock(BotUserUpserter.class);
        when(users.resolveLanguage(42L)).thenReturn(BotLanguage.EN);
        when(producer.getQueueMessageRef("export_fast")).thenReturn(new ExportJobProducer.QueueMessageRef(42L, 7));
        when(messenger.tryEditMessageWithoutKeyboardWithOutcome(anyLong(), anyInt(), anyString()))
                .thenReturn(BotMessenger.EditOutcome.RETRYABLE_FAILURE, BotMessenger.EditOutcome.PERMANENT_FAILURE);
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()), users);
        var event = StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId("export_fast").botUserId(42L).source("bot").build();
        assertThrows(IllegalStateException.class, () -> notifier.handle(event));
        assertDoesNotThrow(() -> notifier.handle(event));
    }

    @Test
    void queueProgressUsesTheOwnersLanguageForBothMessageAndButton() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        var users = mock(BotUserUpserter.class);
        when(producer.isQueueProgressAllowed(42L, "fixture", 42L, 7)).thenReturn(true);
        when(users.resolveLanguage(42L)).thenReturn(BotLanguage.DE);
        var i18n = new BotI18n(messageSource());
        var notifier = new BotExportStatusNotifier(producer, messenger, i18n, users);

        notifier.updateQueuePosition("fixture", 42L, 42L, 7, 2, 4, "old label from worker");
        verify(messenger).editQueuePosition(org.mockito.ArgumentMatchers.eq(42L), org.mockito.ArgumentMatchers.eq(7),
                org.mockito.ArgumentMatchers.eq("🕐 Du bist in der Warteschlange: Platz 2/4. Bitte warten…"),
                org.mockito.ArgumentMatchers.argThat(keyboard -> keyboard.getKeyboard().getFirst().getFirst()
                        .getText().equals(i18n.msg(BotLanguage.DE, "bot.button.cancel_export"))));
    }

    @Test
    void queueBucketDoesNotRenderSampledRankAsAnExactPosition() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        var users = mock(BotUserUpserter.class);
        when(producer.isQueueProgressAllowed(42L, "fixture", 42L, 7)).thenReturn(true);
        when(users.resolveLanguage(42L)).thenReturn(BotLanguage.EN);
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()), users);

        notifier.updateQueuePosition("fixture", 42L, 42L, 7, 6, 100, "Cancel", "6-10");

        verify(messenger).editQueuePosition(org.mockito.ArgumentMatchers.eq(42L), org.mockito.ArgumentMatchers.eq(7),
                org.mockito.ArgumentMatchers.eq("🕐 You are around positions 6-10 in the queue. Please wait…"),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void cancellationEditsTaskMessageOnlyAfterTerminalEvent() {
        ExportJobProducer producer = mock(ExportJobProducer.class);
        BotMessenger messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        BotUserUpserter userUpserter = mock(BotUserUpserter.class);
        when(producer.getQueueMessageRef("export_1"))
                .thenReturn(new ExportJobProducer.QueueMessageRef(123L, 77));
        when(userUpserter.resolveLanguage(42L)).thenReturn(BotLanguage.RU);
        when(messenger.tryEditMessageWithoutKeyboardWithOutcome(123L, 77,
                "✅ Экспорт export_1 отменён.")).thenReturn(BotMessenger.EditOutcome.UPDATED);

        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                producer, messenger, new BotI18n(messageSource()), userUpserter);
        notifier.handle(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_CANCELLED)
                .taskId("export_1")
                .botUserId(42L)
                .build());

        verify(messenger).tryEditMessageWithoutKeyboardWithOutcome(
                123L, 77, "✅ Экспорт export_1 отменён.");
    }

    @Test
    void permanentTelegramRejectionDoesNotBlockCancellationEvent() {
        ExportJobProducer producer = mock(ExportJobProducer.class);
        BotMessenger messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        BotUserUpserter userUpserter = mock(BotUserUpserter.class);
        when(producer.getQueueMessageRef("export_missing_message"))
                .thenReturn(new ExportJobProducer.QueueMessageRef(123L, 80));
        when(userUpserter.resolveLanguage(42L)).thenReturn(BotLanguage.RU);
        when(messenger.tryEditMessageWithoutKeyboardWithOutcome(123L, 80,
                "✅ Экспорт export_missing_message отменён."))
                .thenReturn(BotMessenger.EditOutcome.PERMANENT_FAILURE);
        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                producer, messenger, new BotI18n(messageSource()), userUpserter);

        assertDoesNotThrow(() -> notifier.handle(cancelledTask("export_missing_message")));

        verify(messenger).tryEditMessageWithoutKeyboardWithOutcome(
                123L, 80, "✅ Экспорт export_missing_message отменён.");
    }

    @Test
    void transientTelegramFailureKeepsCancellationEventRetryable() {
        ExportJobProducer producer = mock(ExportJobProducer.class);
        BotMessenger messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        BotUserUpserter userUpserter = mock(BotUserUpserter.class);
        when(producer.getQueueMessageRef("export_temporary_failure"))
                .thenReturn(new ExportJobProducer.QueueMessageRef(123L, 81));
        when(userUpserter.resolveLanguage(42L)).thenReturn(BotLanguage.RU);
        when(messenger.tryEditMessageWithoutKeyboardWithOutcome(123L, 81,
                "✅ Экспорт export_temporary_failure отменён."))
                .thenReturn(BotMessenger.EditOutcome.RETRYABLE_FAILURE);
        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                producer, messenger, new BotI18n(messageSource()), userUpserter);

        assertThrows(IllegalStateException.class,
                () -> notifier.handle(cancelledTask("export_temporary_failure")));
    }

    @Test
    void cancellationRecoversWhenQueueMessageReferenceAppearsOnRetry() {
        ExportJobProducer producer = mock(ExportJobProducer.class);
        BotMessenger messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        BotUserUpserter userUpserter = mock(BotUserUpserter.class);
        when(producer.getQueueMessageRef("export_waiting_for_message"))
                .thenReturn(null)
                .thenReturn(new ExportJobProducer.QueueMessageRef(123L, 82));
        when(producer.isQueueMessageRefFinal("export_waiting_for_message")).thenReturn(false);
        when(userUpserter.resolveLanguage(42L)).thenReturn(BotLanguage.RU);
        when(messenger.tryEditMessageWithoutKeyboardWithOutcome(123L, 82,
                "✅ Экспорт export_waiting_for_message отменён."))
                .thenReturn(BotMessenger.EditOutcome.UPDATED);
        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                producer, messenger, new BotI18n(messageSource()), userUpserter);
        StatsEventPayload cancelled = cancelledTask("export_waiting_for_message");

        assertThrows(IllegalStateException.class, () -> notifier.handle(cancelled));
        assertDoesNotThrow(() -> notifier.handle(cancelled));

        verify(producer, org.mockito.Mockito.times(3)).getQueueMessageRef("export_waiting_for_message");
        verify(producer).isQueueMessageRefFinal("export_waiting_for_message");
        verify(messenger).tryEditMessageWithoutKeyboardWithOutcome(
                123L, 82, "✅ Экспорт export_waiting_for_message отменён.");
    }

    @Test
    void completionUpdatesTaskMessageAndRemovesCancelButton() {
        ExportJobProducer producer = mock(ExportJobProducer.class);
        BotMessenger messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        BotUserUpserter userUpserter = mock(BotUserUpserter.class);
        when(producer.getQueueMessageRef("export_2"))
                .thenReturn(new ExportJobProducer.QueueMessageRef(123L, 78));
        when(userUpserter.resolveLanguage(123L)).thenReturn(BotLanguage.RU);

        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                producer, messenger, new BotI18n(messageSource()), userUpserter);
        when(messenger.tryEditMessageWithoutKeyboardWithOutcome(123L, 78,
                "✅ Экспорт export_2 завершён.")).thenReturn(BotMessenger.EditOutcome.UPDATED);
        notifier.handle(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_COMPLETED)
                .taskId("export_2")
                .build());

        verify(messenger).tryEditMessageWithoutKeyboardWithOutcome(123L, 78, "✅ Экспорт export_2 завершён.");
    }

    @Test
    void failureRemovesCancelButtonAndInvalidOrNonterminalEventsAreIgnored() {
        ExportJobProducer producer = mock(ExportJobProducer.class);
        BotMessenger messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        BotUserUpserter userUpserter = mock(BotUserUpserter.class);
        when(producer.getQueueMessageRef("export_failed"))
                .thenReturn(new ExportJobProducer.QueueMessageRef(123L, 79));

        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                producer, messenger, new BotI18n(messageSource()), userUpserter);
        notifier.handle(StatsEventPayload.builder().type(StatsEventType.EXPORT_STARTED)
                .taskId("export_started").build());
        notifier.handle(StatsEventPayload.builder().type(StatsEventType.EXPORT_CANCELLED).build());
        notifier.handle(StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId(" ").build());
        notifier.handle(StatsEventPayload.builder().type(StatsEventType.EXPORT_FAILED)
                .taskId("export_failed").build());

        verify(producer, org.mockito.Mockito.times(2)).getQueueMessageRef("export_failed");
        verify(messenger).tryEditMessageWithOutcome(eq(123L), eq(79),
                eq(new BotI18n(messageSource()).msg(BotLanguage.EN, "bot.task.failed", "export_failed")), any());
        verify(userUpserter).resolveLanguage(123L);
        verify(producer, never()).getQueueMessageRef("export_started");
        verify(producer, never()).getQueueMessageRef(" ");
    }

    @Test
    void missingQueueMessageKeepsCancellationEventRetryable() {
        ExportJobProducer producer = mock(ExportJobProducer.class);
        BotMessenger messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                producer, messenger, new BotI18n(messageSource()), mock(BotUserUpserter.class));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> notifier.handle(StatsEventPayload.builder()
                        .type(StatsEventType.EXPORT_CANCELLED)
                        .taskId("export_waiting_for_message")
                        .build()));
    }

    @Test
    void finalMissingQueueMessageReferenceDoesNotBlockCancellationIngestion() {
        ExportJobProducer producer = mock(ExportJobProducer.class);
        BotMessenger messenger = mock(BotMessenger.class);
        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                producer, messenger, new BotI18n(messageSource()), mock(BotUserUpserter.class));
        StatsEventPayload cancelled = cancelledTask("export_no_future_message_ref");
        cancelled.setQueueMessageRefFinal(true);

        assertDoesNotThrow(() -> notifier.handle(cancelled));

        verify(producer).getQueueMessageRef("export_no_future_message_ref");
        verify(messenger, never()).tryEditMessageWithoutKeyboardWithOutcome(
                anyLong(), anyInt(), anyString());
    }

    @Test
    void expiredQueueMessageReferenceIsFinalEvenWhenEventPredatesTheMarker() {
        ExportJobProducer producer = mock(ExportJobProducer.class);
        BotMessenger messenger = mock(BotMessenger.class);
        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                producer, messenger, new BotI18n(messageSource()), mock(BotUserUpserter.class));
        StatsEventPayload cancelled = cancelledTask("export_expired_queue_message_ref");
        when(producer.isQueueMessageRefFinal("export_expired_queue_message_ref")).thenReturn(true);

        assertDoesNotThrow(() -> notifier.handle(cancelled));

        verify(producer, org.mockito.Mockito.times(2)).getQueueMessageRef("export_expired_queue_message_ref");
        verify(producer).isQueueMessageRefFinal("export_expired_queue_message_ref");
        verify(messenger, never()).tryEditMessageWithoutKeyboardWithOutcome(
                anyLong(), anyInt(), anyString());
    }

    @Test
    void temporaryRedisFailureWhileCheckingReferenceFinalityKeepsCancellationRetryable() {
        ExportJobProducer producer = mock(ExportJobProducer.class);
        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                producer, mock(BotMessenger.class), new BotI18n(messageSource()), mock(BotUserUpserter.class));
        when(producer.isQueueMessageRefFinal("export_ref_state_redis_failure"))
                .thenThrow(new IllegalStateException("Redis unavailable"));

        assertThrows(IllegalStateException.class,
                () -> notifier.handle(cancelledTask("export_ref_state_redis_failure")));
    }

    @Test
    void queueProgressIsDroppedAfterTerminalState() {
        ExportJobProducer producer = mock(ExportJobProducer.class);
        BotMessenger messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        when(producer.isQueueProgressAllowed(42L, "export_1", 123L, 77)).thenReturn(false);
        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                producer, messenger, new BotI18n(messageSource()), mock(BotUserUpserter.class));

        notifier.updateQueuePosition("export_1", 42L, 123L, 77, 3, 10, "Cancel export");

        verify(messenger, never()).editQueuePosition(anyLong(), anyInt(), anyString(), any());
    }

    @Test
    void announcesQueueProgressOnlyWithAValidCancellationButton() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        runTaskMessageActions(messenger);
        when(producer.isQueueProgressAllowed(42L, "fixture", 123L, 77)).thenReturn(true);
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()),
                mock(BotUserUpserter.class));

        notifier.updateQueuePosition("fixture", 42L, 123L, 77, 3, 10, "Cancel");
        notifier.updateQueuePosition("fixture", 42L, 123L, 77, 0, 10, "");
        notifier.updateQueuePosition("fixture", 42L, 123L, 77, 1, 10, null);
        var keyboard = org.mockito.ArgumentCaptor.forClass(
                org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup.class);
        verify(messenger).editQueuePosition(org.mockito.ArgumentMatchers.eq(123L), org.mockito.ArgumentMatchers.eq(77),
                org.mockito.ArgumentMatchers.contains("3/10"), keyboard.capture());
        org.junit.jupiter.api.Assertions.assertEquals("cancel_export:fixture",
                keyboard.getValue().getKeyboard().getFirst().getFirst().getCallbackData());
        org.junit.jupiter.api.Assertions.assertEquals("❌ Cancel export",
                keyboard.getValue().getKeyboard().getFirst().getFirst().getText());
        verify(messenger).editQueuePosition(org.mockito.ArgumentMatchers.eq(123L), org.mockito.ArgumentMatchers.eq(77),
                org.mockito.ArgumentMatchers.eq("⏳ Your export has started…"), org.mockito.ArgumentMatchers.isNull());
        verify(messenger).editQueuePosition(org.mockito.ArgumentMatchers.eq(123L), org.mockito.ArgumentMatchers.eq(77),
                org.mockito.ArgumentMatchers.contains("1/10"), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void completedExportWithoutAQueueMessageNeedsNoRetry() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        var notifier = new BotExportStatusNotifier(producer, messenger, new BotI18n(messageSource()),
                mock(BotUserUpserter.class));
        assertDoesNotThrow(() -> notifier.handle(StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId("fixture").build()));
        org.mockito.Mockito.verifyNoInteractions(messenger);
    }

    private static void runTaskMessageActions(BotMessenger messenger) {
        doAnswer(invocation -> {
            invocation.getArgument(1, Runnable.class).run();
            return null;
        }).when(messenger).withTaskMessageLock(anyString(), any(Runnable.class));
    }

    private static StatsEventPayload cancelledTask(String taskId) {
        return StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_CANCELLED)
                .taskId(taskId)
                .botUserId(42L)
                .build();
    }

    private static ReloadableResourceBundleMessageSource messageSource() {
        ReloadableResourceBundleMessageSource source = new ReloadableResourceBundleMessageSource();
        source.setBasename("classpath:bot_messages");
        source.setDefaultEncoding(StandardCharsets.UTF_8.name());
        source.setFallbackToSystemLocale(false);
        source.setDefaultLocale(Locale.ENGLISH);
        return source;
    }
}
