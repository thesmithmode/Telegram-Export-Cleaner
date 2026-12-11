package com.tcleaner.dashboard.service.subscription;

import com.tcleaner.bot.BotI18n;
import com.tcleaner.bot.BotKeyboards;
import com.tcleaner.bot.BotMessenger;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.objects.ApiResponse;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ConfirmationScheduler")
class ConfirmationSchedulerTest {

    private static final long BOT_USER_ID_1 = 101L;
    private static final long BOT_USER_ID_2 = 102L;
    private static final long SUB_ID_1 = 1L;
    private static final long SUB_ID_2 = 2L;

    @Mock private ChatSubscriptionRepository repository;
    @Mock private SubscriptionService subscriptionService;
    @Mock private BotMessenger messenger;
    @Mock private BotI18n i18n;
    @Mock private BotKeyboards keyboards;
    @Mock private BotUserUpserter userUpserter;

    private ConfirmationScheduler scheduler;

    @BeforeEach
    void initScheduler() {
        scheduler = new ConfirmationScheduler(repository, subscriptionService, messenger,
                i18n, keyboards, userUpserter, new SimpleMeterRegistry());
    }

    // ------------------------------------------------------------------ helpers

    private static ChatSubscription sub(long id, long botUserId) {
        return ChatSubscription.builder()
                .id(id)
                .botUserId(botUserId)
                .lastConfirmAt(Instant.now().minusSeconds(10L * 24 * 60 * 60))
                .build();
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("tick: пустые выборки репозитория → никаких вызовов messenger")
    void tick_emptyRepositoryResults_noMessengerCalls() {
        when(repository.findDueForConfirmation(any())).thenReturn(List.of());
        when(repository.findDueForArchive(any())).thenReturn(List.of());

        scheduler.tick();

        verify(messenger, never()).sendWithKeyboard(anyLong(), anyString(), any());
        verify(messenger, never()).trySend(anyLong(), anyString());
        verify(subscriptionService, never()).archiveIfStillDue(anyLong(), any(), any());
    }

    @Test
    @DisplayName("sendConfirmationPrompts: для найденных подписок отправляет сообщение и фиксирует его условно")
    void sendConfirmationPrompts_foundSubscriptions_sendsMessageAndMarksConfirmSent() {
        ChatSubscription sub1 = sub(SUB_ID_1, BOT_USER_ID_1);
        ChatSubscription sub2 = sub(SUB_ID_2, BOT_USER_ID_2);
        when(repository.findDueForConfirmation(any())).thenReturn(List.of(sub1, sub2));
        successfulConfirmationSend();
        when(subscriptionService.markConfirmSentIfUnchanged(anyLong(), any(), anyString())).thenReturn(true);

        InlineKeyboardMarkup kb = mock(InlineKeyboardMarkup.class);
        when(userUpserter.resolveLanguage(BOT_USER_ID_1)).thenReturn(BotLanguage.RU);
        when(userUpserter.resolveLanguage(BOT_USER_ID_2)).thenReturn(BotLanguage.RU);
        when(keyboards.subConfirmKeyboard(eq(BotLanguage.RU), eq(SUB_ID_1), anyString())).thenReturn(kb);
        when(keyboards.subConfirmKeyboard(eq(BotLanguage.RU), eq(SUB_ID_2), anyString())).thenReturn(kb);
        when(i18n.msg(eq(BotLanguage.RU), eq("bot.sub.confirm.request"))).thenReturn("Подтвердите подписку");

        scheduler.sendConfirmationPrompts(Instant.now());

        verify(messenger).trySendWithKeyboardOutcome(BOT_USER_ID_1, "Подтвердите подписку", kb);
        verify(messenger).trySendWithKeyboardOutcome(BOT_USER_ID_2, "Подтвердите подписку", kb);
        verify(subscriptionService).markConfirmSentIfUnchanged(eq(SUB_ID_1), eq(sub1.getLastConfirmAt()), anyString());
        verify(subscriptionService).markConfirmSentIfUnchanged(eq(SUB_ID_2), eq(sub2.getLastConfirmAt()), anyString());
    }

    @Test
    @DisplayName("sendConfirmationPrompts: exception в messenger оставляет confirmation due")
    void sendConfirmationPrompts_messengerThrows_leavesConfirmationDue() {
        ChatSubscription sub1 = sub(SUB_ID_1, BOT_USER_ID_1);
        ChatSubscription sub2 = sub(SUB_ID_2, BOT_USER_ID_2);
        when(repository.findDueForConfirmation(any())).thenReturn(List.of(sub1, sub2));

        InlineKeyboardMarkup kb = mock(InlineKeyboardMarkup.class);
        when(userUpserter.resolveLanguage(BOT_USER_ID_1)).thenReturn(BotLanguage.RU);
        when(userUpserter.resolveLanguage(BOT_USER_ID_2)).thenReturn(BotLanguage.RU);
        when(keyboards.subConfirmKeyboard(eq(BotLanguage.RU), eq(SUB_ID_1), anyString())).thenReturn(kb);
        when(keyboards.subConfirmKeyboard(eq(BotLanguage.RU), eq(SUB_ID_2), anyString())).thenReturn(kb);
        when(i18n.msg(eq(BotLanguage.RU), eq("bot.sub.confirm.request"))).thenReturn("Подтвердите подписку");

        doThrow(new RuntimeException("boom"))
                .when(messenger).trySendWithKeyboardOutcome(eq(BOT_USER_ID_1), anyString(), any());
        when(messenger.trySendWithKeyboardOutcome(eq(BOT_USER_ID_2), anyString(), any()))
                .thenReturn(BotMessenger.SendOutcome.DELIVERED);
        when(subscriptionService.markConfirmSentIfUnchanged(anyLong(), any(), anyString())).thenReturn(true);

        scheduler.sendConfirmationPrompts(Instant.now());

        verify(subscriptionService, never()).markConfirmSentIfUnchanged(eq(SUB_ID_1), any(), anyString());
        verify(subscriptionService).markConfirmSentIfUnchanged(eq(SUB_ID_2), any(), anyString());
        verify(messenger).trySendWithKeyboardOutcome(BOT_USER_ID_2, "Подтвердите подписку", kb);
    }

    @Test
    @DisplayName("временный отказ Telegram оставляет confirmation due и не запускает archive deadline")
    void temporaryTelegramFailureLeavesConfirmationDue() throws Exception {
        TelegramClient telegram = mock(TelegramClient.class);
        TelegramApiRequestException refusal = telegramFailure(429);
        when(telegram.execute(any(SendMessage.class))).thenThrow(refusal);
        ConfirmationScheduler schedulerWithTelegram = schedulerWithTelegram(telegram);
        when(repository.findDueForConfirmation(any())).thenReturn(List.of(sub(SUB_ID_1, BOT_USER_ID_1)));
        when(userUpserter.resolveLanguage(BOT_USER_ID_1)).thenReturn(BotLanguage.RU);
        when(keyboards.subConfirmKeyboard(eq(BotLanguage.RU), eq(SUB_ID_1), anyString()))
                .thenReturn(mock(InlineKeyboardMarkup.class));
        when(i18n.msg(eq(BotLanguage.RU), eq("bot.sub.confirm.request"))).thenReturn("confirm");

        schedulerWithTelegram.sendConfirmationPrompts(Instant.now());

        verify(subscriptionService, never()).markConfirmSentIfUnchanged(eq(SUB_ID_1), any(), anyString());
    }

    @Test
    @DisplayName("успешная отправка confirmation запускает archive deadline")
    void successfulTelegramDeliveryStartsArchiveDeadline() throws Exception {
        TelegramClient telegram = mock(TelegramClient.class);
        when(telegram.execute(any(SendMessage.class))).thenReturn(new Message());
        ConfirmationScheduler schedulerWithTelegram = schedulerWithTelegram(telegram);
        when(repository.findDueForConfirmation(any())).thenReturn(List.of(sub(SUB_ID_1, BOT_USER_ID_1)));
        when(userUpserter.resolveLanguage(BOT_USER_ID_1)).thenReturn(BotLanguage.RU);
        when(keyboards.subConfirmKeyboard(eq(BotLanguage.RU), eq(SUB_ID_1), anyString()))
                .thenReturn(mock(InlineKeyboardMarkup.class));
        when(i18n.msg(eq(BotLanguage.RU), eq("bot.sub.confirm.request"))).thenReturn("confirm");

        schedulerWithTelegram.sendConfirmationPrompts(Instant.now());

        verify(subscriptionService).markConfirmSentIfUnchanged(eq(SUB_ID_1), any(), anyString());
    }

    @Test
    @DisplayName("успешная отправка не восстанавливает deadline, если подтверждение изменилось во время доставки")
    void successfulDeliveryDoesNotRestoreChangedConfirmationState() throws Exception {
        TelegramClient telegram = mock(TelegramClient.class);
        when(telegram.execute(any(SendMessage.class))).thenReturn(new Message());
        ConfirmationScheduler schedulerWithTelegram = schedulerWithTelegram(telegram);
        ChatSubscription subscription = sub(SUB_ID_1, BOT_USER_ID_1);
        when(repository.findDueForConfirmation(any())).thenReturn(List.of(subscription));
        when(userUpserter.resolveLanguage(BOT_USER_ID_1)).thenReturn(BotLanguage.RU);
        when(keyboards.subConfirmKeyboard(eq(BotLanguage.RU), eq(SUB_ID_1), anyString()))
                .thenReturn(mock(InlineKeyboardMarkup.class));
        when(i18n.msg(eq(BotLanguage.RU), eq("bot.sub.confirm.request"))).thenReturn("confirm");
        when(subscriptionService.markConfirmSentIfUnchanged(eq(SUB_ID_1), eq(subscription.getLastConfirmAt()), anyString()))
                .thenReturn(false);

        schedulerWithTelegram.sendConfirmationPrompts(Instant.now());

        verify(subscriptionService).markConfirmSentIfUnchanged(eq(SUB_ID_1), eq(subscription.getLastConfirmAt()), anyString());
        verify(subscriptionService, never()).archiveUnreachableIfUnchanged(eq(SUB_ID_1), any());
    }

    @Test
    @DisplayName("403 от Telegram архивирует недоступного получателя сразу")
    void blockedTelegramRecipientIsArchivedImmediately() throws Exception {
        TelegramClient telegram = mock(TelegramClient.class);
        TelegramApiRequestException refusal = telegramFailure(403);
        when(telegram.execute(any(SendMessage.class))).thenThrow(refusal);
        ConfirmationScheduler schedulerWithTelegram = schedulerWithTelegram(telegram);
        when(repository.findDueForConfirmation(any())).thenReturn(List.of(sub(SUB_ID_1, BOT_USER_ID_1)));
        when(userUpserter.resolveLanguage(BOT_USER_ID_1)).thenReturn(BotLanguage.RU);
        when(keyboards.subConfirmKeyboard(eq(BotLanguage.RU), eq(SUB_ID_1), anyString()))
                .thenReturn(mock(InlineKeyboardMarkup.class));
        when(i18n.msg(eq(BotLanguage.RU), eq("bot.sub.confirm.request"))).thenReturn("confirm");

        schedulerWithTelegram.sendConfirmationPrompts(Instant.now());

        verify(subscriptionService, never()).markConfirmSentIfUnchanged(eq(SUB_ID_1), any(), anyString());
        verify(subscriptionService).archiveUnreachableIfUnchanged(eq(SUB_ID_1), any());
    }

    @Test
    @DisplayName("400 от Telegram не архивирует адресата и не запускает confirmation deadline")
    void permanentRequestErrorLeavesConfirmationDue() throws Exception {
        TelegramClient telegram = mock(TelegramClient.class);
        TelegramApiRequestException refusal = telegramFailure(400);
        when(telegram.execute(any(SendMessage.class))).thenThrow(refusal);
        ConfirmationScheduler schedulerWithTelegram = schedulerWithTelegram(telegram);
        when(repository.findDueForConfirmation(any())).thenReturn(List.of(sub(SUB_ID_1, BOT_USER_ID_1)));
        when(userUpserter.resolveLanguage(BOT_USER_ID_1)).thenReturn(BotLanguage.RU);
        when(keyboards.subConfirmKeyboard(eq(BotLanguage.RU), eq(SUB_ID_1), anyString()))
                .thenReturn(mock(InlineKeyboardMarkup.class));
        when(i18n.msg(eq(BotLanguage.RU), eq("bot.sub.confirm.request"))).thenReturn("confirm");

        schedulerWithTelegram.sendConfirmationPrompts(Instant.now());

        verify(subscriptionService, never()).markConfirmSentIfUnchanged(eq(SUB_ID_1), any(), anyString());
        verify(subscriptionService, never()).archiveUnreachableIfUnchanged(eq(SUB_ID_1), any());
    }

    private ConfirmationScheduler schedulerWithTelegram(TelegramClient telegram) {
        return new ConfirmationScheduler(repository, subscriptionService,
                new BotMessenger(telegram, "synthetic"), i18n, keyboards, userUpserter,
                new SimpleMeterRegistry());
    }

    private void successfulConfirmationSend() {
        when(messenger.trySendWithKeyboardOutcome(anyLong(), anyString(), any()))
                .thenReturn(BotMessenger.SendOutcome.DELIVERED);
    }

    private static TelegramApiRequestException telegramFailure(int status) {
        ApiResponse<?> response = mock(ApiResponse.class);
        when(response.getErrorCode()).thenReturn(status);
        when(response.getErrorDescription()).thenReturn("synthetic refusal");
        return new TelegramApiRequestException("synthetic failure", response);
    }

    @Test
    @DisplayName("archiveUnconfirmed: условный archive + уведомление пользователя")
    void archiveUnconfirmed_foundSubscriptions_archivesAndNotifiesUser() {
        ChatSubscription sub1 = sub(SUB_ID_1, BOT_USER_ID_1);
        sub1.setConfirmSentAt(Instant.now().minusSeconds(72 * 3600));
        when(repository.findDueForArchive(any())).thenReturn(List.of(sub1));
        when(subscriptionService.archiveIfStillDue(eq(SUB_ID_1), any(), any())).thenReturn(true);

        when(userUpserter.resolveLanguage(BOT_USER_ID_1)).thenReturn(BotLanguage.RU);
        when(i18n.msg(eq(BotLanguage.RU), eq("bot.sub.archived"))).thenReturn("Подписка архивирована");

        scheduler.archiveUnconfirmed(Instant.now());

        verify(subscriptionService).archiveIfStillDue(eq(SUB_ID_1), any(), any());
        verify(messenger).trySend(BOT_USER_ID_1, "Подписка архивирована");
    }

    @Test
    @DisplayName("archiveUnconfirmed: exception в archive → уведомление НЕ шлётся, но процесс продолжается")
    void archiveUnconfirmed_archiveThrows_notificationNotSentButContinues() {
        ChatSubscription sub1 = sub(SUB_ID_1, BOT_USER_ID_1);
        ChatSubscription sub2 = sub(SUB_ID_2, BOT_USER_ID_2);
        sub1.setConfirmSentAt(Instant.now().minusSeconds(72 * 3600));
        sub2.setConfirmSentAt(Instant.now().minusSeconds(72 * 3600));
        when(repository.findDueForArchive(any())).thenReturn(List.of(sub1, sub2));

        doThrow(new RuntimeException("db error"))
                .when(subscriptionService).archiveIfStillDue(eq(SUB_ID_1), any(), any());
        when(subscriptionService.archiveIfStillDue(eq(SUB_ID_2), any(), any())).thenReturn(true);

        when(userUpserter.resolveLanguage(BOT_USER_ID_2)).thenReturn(BotLanguage.RU);
        when(i18n.msg(eq(BotLanguage.RU), eq("bot.sub.archived"))).thenReturn("Подписка архивирована");

        scheduler.archiveUnconfirmed(Instant.now());

        // sub1: archive бросил исключение — уведомление не должно быть отправлено
        verify(messenger, never()).trySend(eq(BOT_USER_ID_1), anyString());
        // sub2: обработана успешно
        verify(subscriptionService).archiveIfStillDue(eq(SUB_ID_2), any(), any());
        verify(messenger).trySend(BOT_USER_ID_2, "Подписка архивирована");
    }

    @Test
    @DisplayName("resolveLang: если юзер выбрал ru → возвращает BotLanguage.RU; если не выбран → EN fallback")
    void resolveLang_ruLanguageSelected_returnsBotLanguageRu_andFallbackToEnWhenAbsent() {
        ChatSubscription subWithRu = sub(SUB_ID_1, BOT_USER_ID_1);
        ChatSubscription subWithNoLang = sub(SUB_ID_2, BOT_USER_ID_2);
        when(repository.findDueForConfirmation(any())).thenReturn(List.of(subWithRu, subWithNoLang));
        successfulConfirmationSend();
        when(subscriptionService.markConfirmSentIfUnchanged(anyLong(), any(), anyString())).thenReturn(true);

        InlineKeyboardMarkup kb = mock(InlineKeyboardMarkup.class);
        when(userUpserter.resolveLanguage(BOT_USER_ID_1)).thenReturn(BotLanguage.RU);
        when(userUpserter.resolveLanguage(BOT_USER_ID_2)).thenReturn(BotLanguage.EN);
        when(keyboards.subConfirmKeyboard(eq(BotLanguage.RU), eq(SUB_ID_1), anyString())).thenReturn(kb);
        when(keyboards.subConfirmKeyboard(eq(BotLanguage.EN), eq(SUB_ID_2), anyString())).thenReturn(kb);
        when(i18n.msg(eq(BotLanguage.RU), eq("bot.sub.confirm.request"))).thenReturn("ru-text");
        when(i18n.msg(eq(BotLanguage.EN), eq("bot.sub.confirm.request"))).thenReturn("en-text");

        scheduler.sendConfirmationPrompts(Instant.now());

        // Для sub1 использован RU
        verify(keyboards).subConfirmKeyboard(eq(BotLanguage.RU), eq(SUB_ID_1), anyString());
        verify(messenger).trySendWithKeyboardOutcome(BOT_USER_ID_1, "ru-text", kb);
        // Для sub2 использован EN (fallback)
        verify(keyboards).subConfirmKeyboard(eq(BotLanguage.EN), eq(SUB_ID_2), anyString());
        verify(messenger).trySendWithKeyboardOutcome(BOT_USER_ID_2, "en-text", kb);
    }

    @Test
    void twoPromptsForTheSameSubscriptionCannotShareTheSameConfirmationButton() {
        var sender = new ConfirmationScheduler(repository, subscriptionService, messenger,
                i18n, new BotKeyboards(i18n), userUpserter, new SimpleMeterRegistry());
        var sub = sub(Long.MAX_VALUE, BOT_USER_ID_1);
        when(repository.findDueForConfirmation(any())).thenReturn(List.of(sub));
        when(userUpserter.resolveLanguage(BOT_USER_ID_1)).thenReturn(BotLanguage.EN);
        when(i18n.msg(eq(BotLanguage.EN), anyString())).thenReturn("Confirm");
        successfulConfirmationSend();
        sender.sendConfirmationPrompts(Instant.now());
        sub.setLastConfirmAt(Instant.now());
        sender.sendConfirmationPrompts(Instant.now());
        var captured = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger, org.mockito.Mockito.times(2)).trySendWithKeyboardOutcome(
                eq(BOT_USER_ID_1), eq("Confirm"), captured.capture());
        var callbacks = captured.getAllValues().stream()
                .map(k -> k.getKeyboard().getFirst().getFirst().getCallbackData()).toList();
        org.assertj.core.api.Assertions.assertThat(callbacks).doesNotHaveDuplicates()
                .allMatch(value -> value.startsWith("sub_confirm:") && value.length() <= 64);
    }
}
