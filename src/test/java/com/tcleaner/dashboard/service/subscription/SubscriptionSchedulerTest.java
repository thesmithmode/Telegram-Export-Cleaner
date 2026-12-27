package com.tcleaner.dashboard.service.subscription;

import com.tcleaner.bot.ExportJobProducer;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

import org.mockito.ArgumentCaptor;
import static org.mockito.ArgumentMatchers.isNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("SubscriptionScheduler")
class SubscriptionSchedulerTest {

    private static final ZoneId MSK = ZoneId.of("Europe/Moscow");
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    @Mock private ChatSubscriptionRepository repository;
    @Mock private SubscriptionService subscriptionService;
    @Mock private ExportJobProducer jobProducer;
    @Mock private ChatRepository chatRepository;

    private SubscriptionScheduler scheduler;

    @BeforeEach
    void init() {
        scheduler = new SubscriptionScheduler(repository, subscriptionService, jobProducer, chatRepository,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    }

    // ------------------------------------------------------------------ helpers

    private static ChatSubscription activeSub(long id, long botUserId, long chatRefId,
                                               int periodHours, String desiredTimeMsk,
                                               Instant sinceDate, Instant lastSuccessAt) {
        return ChatSubscription.builder()
                .id(id).version(1L)
                .botUserId(botUserId)
                .chatRefId(chatRefId)
                .periodHours(periodHours)
                .desiredTimeMsk(desiredTimeMsk)
                .sinceDate(sinceDate)
                .status(SubscriptionStatus.ACTIVE)
                .consecutiveFailures(0)
                .lastSuccessAt(lastSuccessAt)
                .lastConfirmAt(Instant.now())
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();
    }

    private static Chat chat(long id, String chatIdRaw) {
        return Chat.builder()
                .id(id)
                .canonicalChatId(chatIdRaw)
                .chatIdRaw(chatIdRaw)
                .firstSeen(Instant.now())
                .lastSeen(Instant.now())
                .build();
    }

    /**
     * Возвращает строку "HH:mm" для текущего момента + offsetMinutes по МСК.
     * Используется для построения desiredTimeMsk, гарантированно попадающего в окно.
     */
    private static String mskHhMm(int offsetMinutes) {
        ZonedDateTime target = ZonedDateTime.now(MSK).plusMinutes(offsetMinutes);
        return HHMM.format(target);
    }

    // ------------------------------------------------------------------ тесты

    @Test
    void restorationSkipsPastSlotsIncludingTheCurrentMinuteAndKeepsTheMoscowPhase() {
        var row = ChatSubscription.builder().periodHours(24).desiredTimeMsk("09:00").build();
        Instant nine = Instant.parse("2026-03-10T06:00:00Z");
        Instant tomorrow = nine.plus(Duration.ofDays(1));
        assertThat(SubscriptionScheduler.nextRestoreSlot(row, nine.minusSeconds(1))).isEqualTo(nine);
        assertThat(SubscriptionScheduler.nextRestoreSlot(row, nine)).isEqualTo(tomorrow);
        assertThat(SubscriptionScheduler.nextRestoreSlot(row, nine.plusSeconds(21600))).isEqualTo(tomorrow);
        row.setLastRunAt(nine.minus(Duration.ofDays(28)));
        row.setPeriodHours(168);
        assertThat(SubscriptionScheduler.nextRestoreSlot(row, nine.plusSeconds(1)))
                .isEqualTo(nine.plus(Duration.ofDays(7)));
        row.setPeriodHours(24);
        row.setRestoreRunAt(tomorrow);
        assertThat(scheduler.isDue(row, nine.plusSeconds(21600))).isFalse();
        assertThat(scheduler.isDue(row, tomorrow.minusSeconds(1))).isFalse();
        assertThat(scheduler.isDue(row, tomorrow)).isTrue();
        row.setLastRunAt(nine.minus(Duration.ofDays(1)));
        row.setLastSuccessAt(row.getLastRunAt());
        assertThat(SubscriptionScheduler.rangeStart(row, tomorrow)).isEqualTo(nine);
        row.setLastRunAt(nine.plusSeconds(60));
        row.setLastSuccessAt(row.getLastRunAt());
        assertThat(SubscriptionScheduler.rangeStart(row, tomorrow)).isEqualTo(nine.plusSeconds(61));
    }

    @Test
    void lateClaimAfterMidnightKeepsTheEveningSlotDateOnRestore() {
        // March 10, 00:00 Moscow. The March 9 export was delayed until the next tick.
        Instant midnight = Instant.parse("2026-03-09T21:00:00Z");
        var row = ChatSubscription.builder().periodHours(24).desiredTimeMsk("23:59")
                .lastRunAt(midnight).build();
        Instant tonight = Instant.parse("2026-03-10T20:59:00Z");
        assertThat(SubscriptionScheduler.nextRestoreSlot(row, midnight.plusSeconds(60))).isEqualTo(tonight);
        assertThat(SubscriptionScheduler.nextRestoreSlot(row, tonight)).isEqualTo(tonight.plus(Duration.ofDays(1)));
        row.setPeriodHours(48);
        assertThat(SubscriptionScheduler.nextRestoreSlot(row, midnight.plusSeconds(60)))
                .isEqualTo(tonight.plus(Duration.ofDays(1)));
        row.setPeriodHours(168);
        row.setDesiredTimeMsk("20:00");
        row.setLastRunAt(midnight.plus(Duration.ofHours(1)));
        assertThat(SubscriptionScheduler.nextRestoreSlot(row, midnight.plus(Duration.ofDays(10))))
                .isEqualTo(Instant.parse("2026-03-23T17:00:00Z"));
    }

    @Test
    void restoreBeforeMidnightDoesNotRepeatAnAlreadyClaimedSlot() {
        Instant midnight = Instant.parse("2026-03-09T21:00:00Z");
        var row = ChatSubscription.builder().periodHours(24).desiredTimeMsk("00:00")
                .lastRunAt(midnight.minusSeconds(300)).build();
        assertThat(SubscriptionScheduler.nextRestoreSlot(row, midnight.minusSeconds(180)))
                .isEqualTo(midnight.plus(Duration.ofDays(1)));
        row.setDesiredTimeMsk("00:04");
        // 23:55 is outside the early window for 00:04. The next slot is still available.
        assertThat(SubscriptionScheduler.nextRestoreSlot(row, midnight.minusSeconds(180)))
                .isEqualTo(midnight.plusSeconds(240));
        row.setLastRunAt(midnight.minusSeconds(60));
        assertThat(SubscriptionScheduler.nextRestoreSlot(row, midnight.minusSeconds(30)))
                .isEqualTo(midnight.plus(Duration.ofDays(1)).plusSeconds(240));
    }

    @Test
    void midnightEarlyDispatchAndLateEveningDispatchBelongToDifferentDays() {
        Instant previous = Instant.parse("2026-03-09T20:55:00Z");
        var row = ChatSubscription.builder().periodHours(48).desiredTimeMsk("00:00").lastRunAt(previous).build();
        assertThat(SubscriptionScheduler.nextRestoreSlot(row, previous.plusSeconds(3600)))
                .isEqualTo(Instant.parse("2026-03-11T21:00:00Z"));
        row.setDesiredTimeMsk("23:55");
        assertThat(SubscriptionScheduler.nextRestoreSlot(row, previous.plusSeconds(3600)))
                .isEqualTo(Instant.parse("2026-03-11T20:55:00Z"));
    }

    @Test
    void skipsWhenSubscriptionBacklogIsFull() {
        when(jobProducer.getSubscriptionQueueLength()).thenReturn(100L);

        scheduler.runDueSubscriptions();

        verify(repository, never()).findDueForRun(any());
    }

    @Test
    @DisplayName("runDueSubscriptions: idle + кандидат в окне → enqueue вызван + claimRun вызван")
    void enqueuedAndRunStartedWhenIdleAndInWindow() {
        // Воркер свободен

        // Подписка: sinceDate = 25 ч назад, period = 24h → период истёк
        // desiredTimeMsk = текущее МСК + 4 мин → 5-минутное окно уже открылось.
        Instant sinceDate = Instant.now().minusSeconds(25 * 3600L);
        String desiredTime = mskHhMm(4);

        ChatSubscription sub = activeSub(1L, 100L, 200L, 24, desiredTime, sinceDate, null);
        when(repository.findDueForRun(any())).thenReturn(List.of(sub));

        Chat testChat = chat(200L, "@testchat");
        when(chatRepository.findAllById(any())).thenReturn(List.of(testChat));
        when(subscriptionService.claimRun(anyLong(), eq(1L), any(), any())).thenReturn(true);
        when(jobProducer.enqueueSubscription(anyLong(), anyLong(), anyString(), isNull(), anyString(), anyString(), anyLong(), eq(false)))
                .thenReturn("sub_abc123");

        scheduler.runDueSubscriptions();

        verify(jobProducer).enqueueSubscription(eq(100L), eq(100L), eq("@testchat"), isNull(), any(), any(), eq(1L), eq(false));
        verify(subscriptionService).claimRun(eq(1L), eq(1L), any(), any());
    }

    @Test
    void savedTopicSubscriptionPreservesTheTopicWhenEnqueued() {
        var sub = activeSub(1L, 100L, 200L, 24, mskHhMm(4),
                Instant.now().minusSeconds(25 * 3600L), null);
        var target = chat(200L, "@testchat");
        target.setTopicId(317);
        sub.setPreserveLinks(true);
        when(subscriptionService.claimRun(eq(1L), eq(1L), any(), any())).thenReturn(true);
        when(repository.findDueForRun(any())).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenReturn(List.of(target));

        scheduler.runDueSubscriptions();

        verify(jobProducer).enqueueSubscription(eq(100L), eq(100L), eq("@testchat"), eq(317),
                anyString(), anyString(), eq(1L), eq(true));
    }

    @Test
    @DisplayName("runDueSubscriptions: fromIso/toIso без наносекунд (формат YYYY-MM-DDTHH:MM:SS) — совместим с Python валидатором")
    void enqueuedDateFormatHasNoNanoseconds() {

        Instant sinceDate = Instant.now().minusSeconds(25 * 3600L);
        String desiredTime = mskHhMm(4);
        ChatSubscription sub = activeSub(1L, 100L, 200L, 24, desiredTime, sinceDate, null);
        when(repository.findDueForRun(any())).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenReturn(List.of(chat(200L, "@testchat")));
        when(subscriptionService.claimRun(anyLong(), eq(1L), any(), any())).thenReturn(true);
        when(jobProducer.enqueueSubscription(anyLong(), anyLong(), anyString(), isNull(), anyString(), anyString(), anyLong(), eq(false)))
                .thenReturn("sub_abc");

        scheduler.runDueSubscriptions();

        ArgumentCaptor<String> fromCap = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> toCap = ArgumentCaptor.forClass(String.class);
        verify(jobProducer).enqueueSubscription(anyLong(), anyLong(), anyString(), isNull(),
                fromCap.capture(), toCap.capture(), anyLong(), eq(false));

        String regex = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}";
        assertThat(fromCap.getValue()).matches(regex).doesNotContain(".");
        assertThat(toCap.getValue()).matches(regex).doesNotContain(".");
    }

    @Test
    @DisplayName("runDueSubscriptions: кандидат ВНЕ окна desired_time (target=23:00 МСК, now=07:00 МСК) → isInDesiredWindow=false")
    void skipsWhenOutsideDesiredWindow() {
        // desired_time_msk = "23:00" МСК
        // windowStart = 23:00 МСК - 5min = 22:55 МСК
        // now = 07:00 МСК → задолго до окна → isInDesiredWindow должен вернуть false
        String desiredTime = "23:00";
        Instant sinceDate = Instant.parse("2026-04-22T00:00:00Z");

        ChatSubscription sub = activeSub(2L, 100L, 200L, 24, desiredTime, sinceDate, null);

        // Фиксируем now = 07:00 МСК текущего дня (детерминировано, независимо от реального времени теста)
        Instant nowMsk7am = ZonedDateTime.now(MSK)
                .withHour(7).withMinute(0).withSecond(0).withNano(0)
                .toInstant();

        // Прямой вызов package-private метода — unit-тест логики окна
        boolean inWindow = scheduler.isInDesiredWindow(sub, nowMsk7am);

        org.assertj.core.api.Assertions.assertThat(inWindow).isFalse();
    }

    @Test
    @DisplayName("runDueSubscriptions: период ещё не прошёл (lastSuccessAt=5ч назад при period=24h) → skip")
    void skipsWhenPeriodNotElapsed() {

        // desiredTimeMsk = текущее МСК + 4 мин → 5-минутное окно уже открыто
        String desiredTime = mskHhMm(4);
        Instant sinceDate = Instant.now().minusSeconds(26 * 3600L);
        // lastSuccessAt = всего 5 часов назад, period = 24h → 19 часов ещё не прошло
        Instant lastSuccessAt = Instant.now().minusSeconds(5 * 3600L);

        ChatSubscription sub = activeSub(3L, 100L, 200L, 24, desiredTime, sinceDate, lastSuccessAt);
        when(repository.findDueForRun(any())).thenReturn(List.of(sub));

        scheduler.runDueSubscriptions();

        verify(jobProducer, never()).enqueueSubscription(anyLong(), anyLong(), anyString(), isNull(), anyString(), anyString(), anyLong(), eq(false));
        verify(subscriptionService, never()).claimRun(anyLong(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("runDueSubscriptions: после неоднозначного ответа Redis резерв остаётся для повтора")
    void leavesPendingAfterUncertainQueueResponse() {

        // Подписка в допустимом окне и период истёк
        Instant sinceDate = Instant.now().minusSeconds(25 * 3600L);
        String desiredTime = mskHhMm(4);
        ChatSubscription sub = activeSub(4L, 100L, 200L, 24, desiredTime, sinceDate, null);

        when(repository.findDueForRun(any())).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenReturn(List.of(chat(200L, "@boom")));
        when(subscriptionService.claimRun(anyLong(), eq(1L), any(), any())).thenReturn(true);
        when(jobProducer.enqueueSubscription(anyLong(), anyLong(), anyString(), isNull(), anyString(), anyString(), anyLong(), eq(false)))
                .thenThrow(new RuntimeException("Redis недоступен"));

        scheduler.runDueSubscriptions();

        verify(subscriptionService).claimRun(eq(4L), eq(1L), any(), any());
        verify(subscriptionService, never()).finishDispatch(anyLong(), any());
        verify(subscriptionService, never()).recordFailure(anyLong());
    }

    @Test
    @DisplayName("isInDesiredWindow: после desired_time окно остаётся открытым до конца суток — catch-up при занятом воркере")
    void isInDesiredWindow_afterDesiredTime_remainsOpen() {
        // desiredTimeMsk = "09:00" МСК, windowStart = 08:55.
        // now = 13:00 МСК — воркер был занят, но окно не должно закрываться +5 мин.
        // isPeriodElapsed гарантирует, что после успешного run подписка не выстрелит повторно.
        String desiredTime = "09:00";
        Instant sinceDate = Instant.now().minusSeconds(25 * 3600L);
        ChatSubscription sub = activeSub(10L, 100L, 200L, 24, desiredTime, sinceDate, null);

        Instant nowMsk13 = ZonedDateTime.now(MSK)
                .withHour(13).withMinute(0).withSecond(0).withNano(0)
                .toInstant();

        boolean inWindow = scheduler.isInDesiredWindow(sub, nowMsk13);

        org.assertj.core.api.Assertions.assertThat(inWindow).isTrue();
    }

    @Test
    @DisplayName("runDueSubscriptions: fromIso/toIso передаются в UTC — Python worker (ensure_utc) получает правильное окно")
    void enqueuedDateRangeIsUtc() {

        Instant sinceDate = Instant.now().minusSeconds(25 * 3600L);
        String desiredTime = mskHhMm(4);
        ChatSubscription sub = activeSub(20L, 100L, 200L, 24, desiredTime, sinceDate, null);
        when(repository.findDueForRun(any())).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenReturn(List.of(chat(200L, "@testchat")));
        when(subscriptionService.claimRun(anyLong(), eq(1L), any(), any())).thenReturn(true);
        when(jobProducer.enqueueSubscription(anyLong(), anyLong(), anyString(), isNull(), anyString(), anyString(), anyLong(), eq(false)))
                .thenReturn("sub_utc");

        Instant before = Instant.now();
        scheduler.runDueSubscriptions();
        Instant after = Instant.now();

        ArgumentCaptor<String> fromCap = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> toCap = ArgumentCaptor.forClass(String.class);
        verify(jobProducer).enqueueSubscription(anyLong(), anyLong(), anyString(), isNull(),
                fromCap.capture(), toCap.capture(), anyLong(), eq(false));

        LocalDateTime toLdt = LocalDateTime.parse(toCap.getValue(), DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        LocalDateTime fromLdt = LocalDateTime.parse(fromCap.getValue(), DateTimeFormatter.ISO_LOCAL_DATE_TIME);

        // Интерпретируем как UTC (контракт с Python ensure_utc: naive → UTC)
        Instant toInstant = toLdt.toInstant(ZoneOffset.UTC);
        Instant fromInstant = fromLdt.toInstant(ZoneOffset.UTC);

        // toIso ≈ now (±1 сек на усечение). Если код пишет МСК — отклонение будет ±3 часа.
        assertThat(toInstant).isBetween(before.minusSeconds(2), after.plusSeconds(2));
        // fromIso = toIso − periodHours
        assertThat(Duration.between(fromInstant, toInstant)).isEqualTo(Duration.ofHours(24));
    }

    @Test
    @DisplayName("isPeriodElapsed: первый запуск (anchor=null) ВНЕ desired-окна → НЕ истёк")
    void isPeriodElapsed_firstRunOutsideDesiredWindow_returnsFalse() {
        // Подписка создана в 04:00 МСК с desiredTimeMsk=10:00 (окно 09:55-16:00).
        // sinceDate=4ч назад → now>sinceDate=true. До фикса возвращалось true,
        // подписка сразу же выстреливала в случайное время первого tick'а.
        ZonedDateTime zDt = ZonedDateTime.now(MSK).withHour(4).withMinute(0).withSecond(0).withNano(0);
        Instant now = zDt.toInstant();
        Instant sinceDate = now.minusSeconds(3600);   // 1 час до now (=03:00 МСК)
        ChatSubscription sub = ChatSubscription.builder()
                .id(50L).botUserId(100L).chatRefId(200L)
                .periodHours(24).desiredTimeMsk("10:00").sinceDate(sinceDate)
                .status(SubscriptionStatus.ACTIVE).consecutiveFailures(0)
                .lastRunAt(null).lastSuccessAt(null).lastFailureAt(null)
                .lastConfirmAt(now)
                .createdAt(now).updatedAt(now)
                .build();

        boolean elapsed = scheduler.isPeriodElapsed(sub, now);

        assertThat(elapsed).isFalse();
    }

    @Test
    @DisplayName("isPeriodElapsed: первый запуск (anchor=null) В desired-окне → истёк")
    void isPeriodElapsed_firstRunInsideDesiredWindow_returnsTrue() {
        // desiredTimeMsk=now+4мин → 5-минутное окно уже открыто.
        Instant now = Instant.now();
        Instant sinceDate = now.minusSeconds(3600);
        ChatSubscription sub = ChatSubscription.builder()
                .id(51L).botUserId(100L).chatRefId(200L)
                .periodHours(24).desiredTimeMsk(mskHhMm(4)).sinceDate(sinceDate)
                .status(SubscriptionStatus.ACTIVE).consecutiveFailures(0)
                .lastRunAt(null).lastSuccessAt(null).lastFailureAt(null)
                .lastConfirmAt(now)
                .createdAt(now).updatedAt(now)
                .build();

        boolean elapsed = scheduler.isPeriodElapsed(sub, now);

        assertThat(elapsed).isTrue();
    }

    @Test
    @DisplayName("isPeriodElapsed: lastRunAt только что (lastSuccessAt=null) → НЕ истёк — защита от 5-мин цикла")
    void isPeriodElapsed_guardsAgainstReEnqueueByLastRunAt() {
        Instant sinceDate = Instant.now().minusSeconds(25 * 3600L);
        ChatSubscription sub = ChatSubscription.builder()
                .id(11L).botUserId(100L).chatRefId(200L)
                .periodHours(24).desiredTimeMsk("09:00").sinceDate(sinceDate)
                .status(SubscriptionStatus.ACTIVE).consecutiveFailures(0)
                .lastRunAt(Instant.now().minusSeconds(60))   // запустили минуту назад
                .lastSuccessAt(null)                          // success ещё не пришёл
                .lastConfirmAt(Instant.now())
                .createdAt(Instant.now()).updatedAt(Instant.now())
                .build();

        boolean elapsed = scheduler.isPeriodElapsed(sub, Instant.now());

        assertThat(elapsed).isFalse();
    }

    @Test
    @DisplayName("isPeriodElapsed: lastFailureAt только что → НЕ истёк (не ретраим каждые 5 мин)")
    void isPeriodElapsed_guardsByLastFailureAt() {
        Instant sinceDate = Instant.now().minusSeconds(25 * 3600L);
        ChatSubscription sub = ChatSubscription.builder()
                .id(12L).botUserId(100L).chatRefId(200L)
                .periodHours(24).desiredTimeMsk("09:00").sinceDate(sinceDate)
                .status(SubscriptionStatus.ACTIVE).consecutiveFailures(1)
                .lastRunAt(Instant.now().minusSeconds(120))
                .lastFailureAt(Instant.now().minusSeconds(60))
                .lastSuccessAt(null)
                .lastConfirmAt(Instant.now())
                .createdAt(Instant.now()).updatedAt(Instant.now())
                .build();

        boolean elapsed = scheduler.isPeriodElapsed(sub, Instant.now());

        assertThat(elapsed).isFalse();
    }

    @Test
    @DisplayName("isPeriodElapsed: повторный запуск открывается не раньше чем за 5 минут")
    void recurringRunUsesFiveMinuteEarlyBuffer() {
        Instant lastSuccess = ZonedDateTime.of(2026, 1, 14, 9, 0, 0, 0, MSK).toInstant();
        ChatSubscription sub = activeSub(220L, 1L, 1L, 24, "09:00",
                lastSuccess.minus(Duration.ofHours(24)), lastSuccess);
        Instant beforeBuffer = ZonedDateTime.of(2026, 1, 15, 8, 54, 59, 0, MSK).toInstant();
        Instant insideBuffer = ZonedDateTime.of(2026, 1, 15, 8, 55, 1, 0, MSK).toInstant();

        assertThat(scheduler.isInDesiredWindow(sub, beforeBuffer)).isFalse();
        assertThat(scheduler.isPeriodElapsed(sub, beforeBuffer)).isFalse();
        assertThat(scheduler.isInDesiredWindow(sub, insideBuffer)).isTrue();
        assertThat(scheduler.isPeriodElapsed(sub, insideBuffer)).isTrue();
    }

    @Test
    @DisplayName("isPeriodElapsed/firstRun: желаемое окно открывается за 5 минут до desired_time")
    void firstRunUsesFiveMinuteEarlyBuffer() {
        Instant beforeBuffer = ZonedDateTime.of(2026, 1, 15, 9, 0, 0, 0, MSK).toInstant();
        Instant insideBuffer = ZonedDateTime.of(2026, 1, 15, 9, 1, 1, 0, MSK).toInstant();
        ChatSubscription sub = ChatSubscription.builder()
                .id(221L).botUserId(1L).chatRefId(1L)
                .periodHours(24).desiredTimeMsk("09:06").sinceDate(beforeBuffer.minusSeconds(3600))
                .status(SubscriptionStatus.ACTIVE).consecutiveFailures(0)
                .lastConfirmAt(beforeBuffer).createdAt(beforeBuffer).updatedAt(beforeBuffer)
                .build();

        assertThat(scheduler.isPeriodElapsed(sub, beforeBuffer)).isFalse();
        assertThat(scheduler.isPeriodElapsed(sub, insideBuffer)).isTrue();
    }

    // ─── isInDesiredWindow: полуночный разворот (desired≈00:03) ─────────────────

    @Test
    @DisplayName("isInDesiredWindow: midnight crossover — currentMsk=23:59, desired=00:03 → в окне")
    void isInDesiredWindow_midnightCrossover_beforeMidnight_inWindow() {
        ChatSubscription sub = activeSub(200L, 1L, 1L, 24, "00:03",
                Instant.now().minusSeconds(3600), null);
        // 23:59 МСК — до полуночи, но после windowStart (23:58)
        Instant now = ZonedDateTime.of(2026, 1, 15, 23, 59, 0, 0, MSK).toInstant();
        assertThat(scheduler.isInDesiredWindow(sub, now)).isTrue();
    }

    @Test
    @DisplayName("isInDesiredWindow: midnight crossover — currentMsk=04:00, desired=00:03 → в окне (до windowEnd 06:03)")
    void isInDesiredWindow_midnightCrossover_afterMidnight_inWindow() {
        ChatSubscription sub = activeSub(201L, 1L, 1L, 24, "00:03",
                Instant.now().minusSeconds(3600), null);
        Instant now = ZonedDateTime.of(2026, 1, 15, 4, 0, 0, 0, MSK).toInstant();
        assertThat(scheduler.isInDesiredWindow(sub, now)).isTrue();
    }

    @Test
    @DisplayName("isInDesiredWindow: midnight crossover — currentMsk=12:00, desired=00:03 → вне окна")
    void isInDesiredWindow_midnightCrossover_midday_outOfWindow() {
        ChatSubscription sub = activeSub(202L, 1L, 1L, 24, "00:03",
                Instant.now().minusSeconds(3600), null);
        Instant now = ZonedDateTime.of(2026, 1, 15, 12, 0, 0, 0, MSK).toInstant();
        assertThat(scheduler.isInDesiredWindow(sub, now)).isFalse();
    }

    @Test
    void actualSchedulerAgreesWithDisplayedSubscriptionPollingSlots() throws Exception {
        var fixture = java.nio.file.Path.of("src/test/resources/dashboard/subscription-next-run.json");
        var examples = new com.fasterxml.jackson.databind.ObjectMapper().readTree(fixture.toFile());
        for (var sample : examples) {
            Instant last = Instant.parse(sample.get(2).asText());
            Instant now = Instant.parse(sample.get(3).asText());
            Instant expected = Instant.parse(sample.get(4).asText());
            var sub = activeSub(1L, 1L, 1L, sample.get(1).asInt(), sample.get(0).asText(), last, last);
            sub.setLastRunAt(last);
            Instant tick = Instant.ofEpochSecond(Math.ceilDiv(now.getEpochSecond(), 300) * 300);
            while (tick.isBefore(expected) && !(scheduler.isInDesiredWindow(sub, tick) && scheduler.isPeriodElapsed(sub, tick))) {
                tick = tick.plusSeconds(300);
            }
            assertThat(tick).as("first eligible poll %s", sample).isEqualTo(expected);
            assertThat(scheduler.isInDesiredWindow(sub, tick) && scheduler.isPeriodElapsed(sub, tick)).isTrue();
        }
    }

    @Test
    void earlyMidnightDispatchCannotDriftEarlierEachDay() {
        Instant first = ZonedDateTime.of(2026, 1, 15, 23, 58, 0, 0, MSK).toInstant();
        ChatSubscription sub = activeSub(204L, 1L, 1L, 24, "00:03", first.minusSeconds(86400), first);
        Instant next = first.plusSeconds(86400);
        Instant early = next.minusSeconds(300);
        assertThat(scheduler.isInDesiredWindow(sub, early) && scheduler.isPeriodElapsed(sub, early)).isFalse();
        assertThat(scheduler.isInDesiredWindow(sub, next) && scheduler.isPeriodElapsed(sub, next)).isTrue();
    }

    @Test
    void midnightBufferDoesNotExpandForAPreviousRunJustAfterMidnight() {
        Instant first = ZonedDateTime.of(2026, 1, 15, 0, 0, 0, 0, MSK).toInstant();
        ChatSubscription sub = activeSub(205L, 1L, 1L, 24, "00:03", first.minusSeconds(86400), first);
        Instant start = first.plusSeconds(86400 - 120);
        assertThat(scheduler.isInDesiredWindow(sub, start.minusSeconds(1))).isFalse();
        assertThat(scheduler.isInDesiredWindow(sub, start) && scheduler.isPeriodElapsed(sub, start)).isTrue();
    }

    @Test
    void recurringMidnightSlotCanCatchUpAfterTheFirstRunWindow() {
        Instant noon = ZonedDateTime.of(2026, 1, 15, 12, 0, 0, 0, MSK).toInstant();
        Instant last = noon.minusSeconds(36 * 3600);
        ChatSubscription sub = activeSub(203L, 1L, 1L, 24, "00:03", last.minusSeconds(86400), last);
        assertThat(scheduler.isPeriodElapsed(sub, noon)).isTrue();
        assertThat(scheduler.isInDesiredWindow(sub, noon)).isTrue();
        sub.setLastSuccessAt(null);
        sub.setLastRunAt(last);
        assertThat(scheduler.isInDesiredWindow(sub, noon)).isTrue();
        sub.setLastRunAt(noon.minusSeconds(3600));
        assertThat(scheduler.isPeriodElapsed(sub, noon)).isFalse();
    }

    // ─── isInStrictFirstRunWindow через isPeriodElapsed (anchor=null) ────────

    @Test
    @DisplayName("isPeriodElapsed/firstRun: desired=00:03 midnight crossover, current=23:59 → в окне → true")
    void isPeriodElapsed_firstRun_midnightCrossover_windowStart_inWindow() {
        Instant now = ZonedDateTime.of(2026, 1, 15, 23, 59, 0, 0, MSK).toInstant();
        Instant sinceDate = now.minusSeconds(3600);
        ChatSubscription sub = ChatSubscription.builder()
                .id(210L).botUserId(1L).chatRefId(1L)
                .periodHours(24).desiredTimeMsk("00:03").sinceDate(sinceDate)
                .status(SubscriptionStatus.ACTIVE).consecutiveFailures(0)
                .lastConfirmAt(now).createdAt(now).updatedAt(now)
                .build();
        assertThat(scheduler.isPeriodElapsed(sub, now)).isTrue();
    }

    @Test
    @DisplayName("isPeriodElapsed/firstRun: desired=00:03, current=04:00 (до windowEnd 06:03) → в окне → true")
    void isPeriodElapsed_firstRun_midnightCrossover_windowEnd_inWindow() {
        Instant now = ZonedDateTime.of(2026, 1, 15, 4, 0, 0, 0, MSK).toInstant();
        Instant sinceDate = now.minusSeconds(3600);
        ChatSubscription sub = ChatSubscription.builder()
                .id(211L).botUserId(1L).chatRefId(1L)
                .periodHours(24).desiredTimeMsk("00:03").sinceDate(sinceDate)
                .status(SubscriptionStatus.ACTIVE).consecutiveFailures(0)
                .lastConfirmAt(now).createdAt(now).updatedAt(now)
                .build();
        assertThat(scheduler.isPeriodElapsed(sub, now)).isTrue();
    }

    @Test
    @DisplayName("isPeriodElapsed/firstRun: desired=00:03, current=12:00 → вне окна → false")
    void isPeriodElapsed_firstRun_midnightCrossoverWindowStart_outOfWindow() {
        Instant now = ZonedDateTime.of(2026, 1, 15, 12, 0, 0, 0, MSK).toInstant();
        Instant sinceDate = now.minusSeconds(3600);
        ChatSubscription sub = ChatSubscription.builder()
                .id(212L).botUserId(1L).chatRefId(1L)
                .periodHours(24).desiredTimeMsk("00:03").sinceDate(sinceDate)
                .status(SubscriptionStatus.ACTIVE).consecutiveFailures(0)
                .lastConfirmAt(now).createdAt(now).updatedAt(now)
                .build();
        assertThat(scheduler.isPeriodElapsed(sub, now)).isFalse();
    }

    @Test
    @DisplayName("isPeriodElapsed/firstRun: desired=20:00 (windowEnd crosses midnight), current=21:00 → в окне → true")
    void isPeriodElapsed_firstRun_windowEndCrossesMidnight_inWindow() {
        // desired=20:00, windowStart=19:55, windowEnd=02:00
        // windowEnd.isBefore(desired) → true (02:00 < 20:00)
        Instant now = ZonedDateTime.of(2026, 1, 15, 21, 0, 0, 0, MSK).toInstant();
        Instant sinceDate = now.minusSeconds(3600);
        ChatSubscription sub = ChatSubscription.builder()
                .id(213L).botUserId(1L).chatRefId(1L)
                .periodHours(24).desiredTimeMsk("20:00").sinceDate(sinceDate)
                .status(SubscriptionStatus.ACTIVE).consecutiveFailures(0)
                .lastConfirmAt(now).createdAt(now).updatedAt(now)
                .build();
        assertThat(scheduler.isPeriodElapsed(sub, now)).isTrue();
    }

    @Test
    @DisplayName("isPeriodElapsed/firstRun: desired=20:00 (windowEnd crosses midnight), current=01:00 → в окне → true")
    void isPeriodElapsed_firstRun_windowEndCrossesMidnight_earlyMorning_inWindow() {
        Instant now = ZonedDateTime.of(2026, 1, 15, 1, 0, 0, 0, MSK).toInstant();
        Instant sinceDate = now.minusSeconds(3600);
        ChatSubscription sub = ChatSubscription.builder()
                .id(214L).botUserId(1L).chatRefId(1L)
                .periodHours(24).desiredTimeMsk("20:00").sinceDate(sinceDate)
                .status(SubscriptionStatus.ACTIVE).consecutiveFailures(0)
                .lastConfirmAt(now).createdAt(now).updatedAt(now)
                .build();
        assertThat(scheduler.isInDesiredWindow(sub, now)).isTrue();
        assertThat(scheduler.isPeriodElapsed(sub, now)).isTrue();
    }

    @Test
    @DisplayName("isPeriodElapsed/firstRun: desired=20:00 (windowEnd crosses midnight), current=05:00 → вне окна → false")
    void isPeriodElapsed_firstRun_windowEndCrossesMidnight_outOfWindow() {
        Instant now = ZonedDateTime.of(2026, 1, 15, 5, 0, 0, 0, MSK).toInstant();
        Instant sinceDate = now.minusSeconds(3600);
        ChatSubscription sub = ChatSubscription.builder()
                .id(215L).botUserId(1L).chatRefId(1L)
                .periodHours(24).desiredTimeMsk("20:00").sinceDate(sinceDate)
                .status(SubscriptionStatus.ACTIVE).consecutiveFailures(0)
                .lastConfirmAt(now).createdAt(now).updatedAt(now)
                .build();
        assertThat(scheduler.isPeriodElapsed(sub, now)).isFalse();
    }

    @Test
    @DisplayName("isPeriodElapsed/firstRun: normal desired=12:00, current=10:00 (before windowStart 11:55) → false")
    void isPeriodElapsed_firstRun_normalCase_beforeWindow() {
        Instant now = ZonedDateTime.of(2026, 1, 15, 10, 0, 0, 0, MSK).toInstant();
        Instant sinceDate = now.minusSeconds(3600);
        ChatSubscription sub = ChatSubscription.builder()
                .id(216L).botUserId(1L).chatRefId(1L)
                .periodHours(24).desiredTimeMsk("12:00").sinceDate(sinceDate)
                .status(SubscriptionStatus.ACTIVE).consecutiveFailures(0)
                .lastConfirmAt(now).createdAt(now).updatedAt(now)
                .build();
        assertThat(scheduler.isPeriodElapsed(sub, now)).isFalse();
    }

    @Test
    @DisplayName("isPeriodElapsed/firstRun: normal desired=12:00, current=20:00 (past windowEnd 18:00) → false")
    void isPeriodElapsed_firstRun_normalCase_afterWindow() {
        Instant now = ZonedDateTime.of(2026, 1, 15, 20, 0, 0, 0, MSK).toInstant();
        Instant sinceDate = now.minusSeconds(3600);
        ChatSubscription sub = ChatSubscription.builder()
                .id(217L).botUserId(1L).chatRefId(1L)
                .periodHours(24).desiredTimeMsk("12:00").sinceDate(sinceDate)
                .status(SubscriptionStatus.ACTIVE).consecutiveFailures(0)
                .lastConfirmAt(now).createdAt(now).updatedAt(now)
                .build();
        assertThat(scheduler.isPeriodElapsed(sub, now)).isFalse();
    }

    @Test
    @DisplayName("runDueSubscriptions: чат не найден в БД → recordFailure вызван, остальные подписки продолжают обрабатываться")
    void recordsFailureWhenChatNotFound() {

        Instant sinceDate = Instant.now().minusSeconds(25 * 3600L);
        String desiredTime = mskHhMm(4);

        // Первая подписка: чат не найден
        ChatSubscription sub1 = activeSub(5L, 100L, 999L, 24, desiredTime, sinceDate, null);
        // Вторая подписка: чат найден, всё OK
        ChatSubscription sub2 = activeSub(6L, 200L, 300L, 24, desiredTime, sinceDate, null);

        when(repository.findDueForRun(any())).thenReturn(List.of(sub1, sub2));
        when(subscriptionService.finishDispatch(eq(5L), any())).thenReturn(true);
        when(subscriptionService.finishDispatch(eq(6L), any())).thenReturn(true);
        // Chat для chatRefId=300 найден, для 999 — нет (batch findAllById возвращает только 300)
        when(chatRepository.findAllById(any())).thenReturn(List.of(chat(300L, "@ok")));
        when(subscriptionService.claimRun(anyLong(), eq(1L), any(), any())).thenReturn(true);
        when(jobProducer.enqueueSubscription(anyLong(), anyLong(), anyString(), isNull(), anyString(), anyString(), anyLong(), eq(false)))
                .thenReturn("sub_ok");

        scheduler.runDueSubscriptions();

        verify(subscriptionService).recordFailure(5L);
        verify(subscriptionService).claimRun(eq(6L), eq(1L), any(), any());
    }

    // ─── Round 2 coverage: error-paths runDueSubscriptions ────────────────────

    @Test
    @DisplayName("runDueSubscriptions: пустой список кандидатов → ранний выход, enqueue не вызывается")
    void emptyCandidatesEarlyReturn() {
        when(repository.findDueForRun(any())).thenReturn(List.of());

        scheduler.runDueSubscriptions();

        verify(chatRepository, never()).findAllById(any());
        verify(jobProducer, never()).enqueueSubscription(anyLong(), anyLong(), anyString(), isNull(),
                anyString(), anyString(), anyLong(), eq(false));
    }

    @Test
    @DisplayName("runDueSubscriptions: chatRepository.findAllById бросает exception → errors++ и graceful return")
    void chatRepositoryFailureIsGraceful() {
        ChatSubscription sub = activeSub(7L, 70L, 700L, 24, mskHhMm(4),
                Instant.now().minusSeconds(25 * 3600L), null);
        when(repository.findDueForRun(any())).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenThrow(new RuntimeException("DB down"));

        scheduler.runDueSubscriptions();

        verify(jobProducer, never()).enqueueSubscription(anyLong(), anyLong(), anyString(), isNull(),
                anyString(), anyString(), anyLong(), eq(false));
        verify(subscriptionService, never()).claimRun(anyLong(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("processCandidate: recordFailure сам бросает exception → swallowed, не пробрасывается")
    void recordFailureExceptionIsGraceful() {
        ChatSubscription sub = activeSub(8L, 80L, 800L, 24, mskHhMm(4),
                Instant.now().minusSeconds(25 * 3600L), null);
        when(repository.findDueForRun(any())).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenReturn(List.of());
        when(subscriptionService.claimRun(anyLong(), eq(1L), any(), any())).thenReturn(true);
        when(subscriptionService.finishDispatch(eq(8L), any())).thenReturn(true);
        org.mockito.Mockito.doThrow(new RuntimeException("DB write failed"))
                .when(subscriptionService).recordFailure(8L);

        // Не должно бросить наружу — внутренний try/catch ловит
        scheduler.runDueSubscriptions();

        verify(subscriptionService).recordFailure(8L);
    }

    @Test
    @DisplayName("runDueSubscriptions: критическая ошибка (repository.findDueForRun throws) → проглатывается")
    void criticalErrorIsGraceful() {
        when(repository.findDueForRun(any())).thenThrow(new RuntimeException("DB connection lost"));

        // Не должно бросить наружу
        scheduler.runDueSubscriptions();

        verify(chatRepository, never()).findAllById(any());
    }

    @Test
    void exactFiveMinuteBoundaryIsEligibleForFirstAndRecurringRuns() {
        Instant now = ZonedDateTime.of(2026, 1, 15, 8, 55, 0, 0, MSK).toInstant();
        var sub = activeSub(222L, 1L, 1L, 24, "09:00", now.minus(Duration.ofHours(30)), null);
        assertThat(scheduler.isInDesiredWindow(sub, now)).isTrue();
        assertThat(scheduler.isPeriodElapsed(sub, now)).isTrue();
        sub.setLastSuccessAt(now.minus(Duration.ofHours(24)).plusSeconds(300));
        assertThat(scheduler.isPeriodElapsed(sub, now)).isTrue();
    }

    @Test
    void concurrentSchedulerThatSelectedTheSameVersionCannotEnqueueTwice() {
        var sub = activeSub(234L, 80L, 800L, 24, mskHhMm(4),
                Instant.now().minus(Duration.ofHours(25)), null);
        sub.setVersion(5L);
        var newer = activeSub(234L, 80L, 800L, 24, sub.getDesiredTimeMsk(), sub.getSinceDate(), null);
        newer.setVersion(6L);
        newer.setLastRunAt(Instant.now());
        when(repository.findDueForRun(any())).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenReturn(List.of(chat(800L, "@chat800")));
        org.mockito.Mockito.lenient().when(repository.findById(234L)).thenReturn(Optional.of(newer));
        var realService = new SubscriptionService(repository);
        var staleScheduler = new SubscriptionScheduler(repository, realService, jobProducer, chatRepository,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        staleScheduler.runDueSubscriptions();

        verify(jobProducer, never()).enqueueSubscription(anyLong(), anyLong(), anyString(), isNull(),
                anyString(), anyString(), anyLong(), eq(false));
        verify(repository).claimRun(eq(234L), eq(5L), any(), any());
        verify(repository, never()).save(any(ChatSubscription.class));
    }

    @Test
    void failedClaimCannotCountAsAnExportFailureOrSendAJob() {
        var sub = activeSub(235L, 80L, 800L, 24, mskHhMm(4),
                Instant.now().minus(Duration.ofHours(25)), null);
        when(repository.findDueForRun(any())).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenReturn(List.of(chat(800L, "@chat800")));
        when(subscriptionService.claimRun(eq(235L), eq(1L), any(), any())).thenThrow(new IllegalStateException("DB unavailable"));
        scheduler.runDueSubscriptions();
        verify(subscriptionService, never()).recordFailure(anyLong());
        verify(jobProducer, never()).enqueueSubscription(anyLong(), anyLong(), anyString(), isNull(),
                anyString(), anyString(), anyLong(), eq(false));
    }

    @Test
    void onlySuccessfulEnqueuesConsumeTheLastQueueSlot() {
        var since = Instant.now().minus(Duration.ofHours(25));
        var time = mskHhMm(4);
        var missing = activeSub(1L, 10L, 999L, 24, time, since, null);
        var eligible = activeSub(2L, 20L, 800L, 24, time, since, null);
        var deferred = activeSub(3L, 30L, 800L, 24, time, since, null);
        when(jobProducer.getSubscriptionQueueLength()).thenReturn(99L);
        when(repository.findDueForRun(any())).thenReturn(List.of(missing, eligible, deferred));
        when(chatRepository.findAllById(any())).thenReturn(List.of(chat(800L, "@chat800")));
        when(subscriptionService.claimRun(anyLong(), eq(1L), any(), any())).thenReturn(true);
        when(subscriptionService.finishDispatch(eq(1L), any())).thenReturn(false);

        scheduler.runDueSubscriptions();

        verify(subscriptionService).finishDispatch(eq(1L), any());
        verify(subscriptionService, never()).recordFailure(anyLong());
        verify(jobProducer).enqueueSubscription(eq(20L), eq(20L), eq("@chat800"), isNull(), any(), any(), eq(2L), eq(false));
        verify(subscriptionService, never()).claimRun(eq(3L), anyLong(), any(), any());
    }

    @Test
    void expiredAccessClosesThePendingDispatchWithoutPenalizingTheSubscription() {
        var claimed = Instant.now().minus(Duration.ofDays(5));
        var sub = activeSub(440L, 80L, 800L, 24, "10:00", claimed.minus(Duration.ofDays(1)), null);
        sub.setDispatchPending(true);
        sub.setDispatchPeriodHours(24);
        sub.setLastRunAt(claimed);
        when(subscriptionService.mayDispatchPending(440L, 1L)).thenReturn(true);
        when(repository.findDueForRun(any())).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenReturn(List.of(chat(800L, "@chat800")));
        when(jobProducer.enqueueSubscription(eq(80L), eq(80L), eq("@chat800"), isNull(), any(), any(), eq(440L), eq(false)))
                .thenThrow(new com.tcleaner.bot.ExportAccess.PremiumRequired());

        scheduler.runDueSubscriptions();

        verify(subscriptionService).finishDispatch(440L, claimed);
        verify(subscriptionService, never()).recordFailure(anyLong());
    }

    @Test
    void pendingRunBypassesCurrentTimeWindowAndRetriesTheOriginalInterval() {
        var sub = activeSub(440L, 80L, 800L, 24, mskHhMm(360),
                Instant.now().minus(Duration.ofHours(25)), null);
        Instant claimed = Instant.now().minus(Duration.ofMinutes(10));
        sub.setDispatchPending(true);
        sub.setDispatchPeriodHours(24);
        sub.setPeriodHours(48);
        sub.setPreserveLinks(true);
        sub.setLastRunAt(claimed);
        when(subscriptionService.mayDispatchPending(sub.getId(), 1L)).thenReturn(true);
        when(repository.findDueForRun(any())).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenReturn(List.of(chat(800L, "@chat800")));
        scheduler.runDueSubscriptions();
        LocalDateTime end = LocalDateTime.ofInstant(claimed, ZoneOffset.UTC)
                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        DateTimeFormatter fmt = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
        verify(jobProducer).enqueueSubscription(80L, 80L, "@chat800", null,
                fmt.format(end.minusHours(24)), fmt.format(end), 440L, false);
        verify(subscriptionService).finishDispatch(440L, claimed);
        verify(subscriptionService, never()).recordFailure(anyLong());
    }

    @Test
    void pendingRunBeyondRetryHorizonCannotBeReplayedAfterDeduplicationExpires() {
        var sub = activeSub(441L, 80L, 800L, 24, mskHhMm(4),
                Instant.now().minus(Duration.ofDays(10)), null);
        Instant claimed = Instant.now().minus(Duration.ofDays(8));
        sub.setDispatchPending(true);
        sub.setDispatchPeriodHours(24);
        sub.setPeriodHours(48);
        sub.setPreserveLinks(true);
        sub.setLastRunAt(claimed);
        when(subscriptionService.mayDispatchPending(sub.getId(), 1L)).thenReturn(true);
        when(repository.findDueForRun(any())).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenReturn(List.of(chat(800L, "@chat800")));
        scheduler.runDueSubscriptions();
        verify(subscriptionService).finishDispatch(441L, claimed);
        verify(jobProducer, never()).enqueueSubscription(anyLong(), anyLong(), anyString(), isNull(),
                anyString(), anyString(), anyLong(), eq(false));
    }

    @Test
    void pauseDuringRecoveryInvalidatesThePendingSnapshot() {
        var sub = activeSub(442L, 80L, 800L, 24, mskHhMm(4),
                Instant.now().minus(Duration.ofDays(10)), null);
        sub.setDispatchPending(true);
        sub.setLastRunAt(Instant.now());
        when(repository.findDueForRun(any())).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenReturn(List.of(chat(800L, "@chat800")));
        scheduler.runDueSubscriptions();
        verify(subscriptionService).mayDispatchPending(442L, 1L);
        verify(jobProducer, never()).enqueueSubscription(anyLong(), anyLong(), anyString(), isNull(),
                anyString(), anyString(), anyLong(), eq(false));
    }

    @Test
    void firstRunWaitsForStartAndOlderFailuresDoNotDelayTheNextRun() {
        Instant now = Instant.parse("2026-03-22T07:00:00Z");
        var sub = activeSub(1L, 100L, 200L, 24, "10:00", now.plusSeconds(60), null);
        assertThat(scheduler.isPeriodElapsed(sub, now)).isFalse();

        sub.setSinceDate(now.minusSeconds(400000));
        sub.setLastSuccessAt(now.minusSeconds(90000));
        sub.setLastFailureAt(now.minusSeconds(180000));
        assertThat(scheduler.isPeriodElapsed(sub, now)).isTrue();
        sub.setLastFailureAt(now.minusSeconds(300));
        assertThat(scheduler.isPeriodElapsed(sub, now)).isFalse();
        sub.setLastFailureAt(null);
        sub.setLastRunAt(now.minusSeconds(300));
        assertThat(scheduler.isPeriodElapsed(sub, now)).isFalse();
    }

    @Test
    void delayedCompletionDoesNotMoveTheNextCalendarWindow() {
        Instant first = Instant.parse("2026-03-21T06:55:00Z");
        var sub = activeSub(1L, 100L, 200L, 24, "10:00",
                first.minus(Duration.ofHours(24)), first.plus(Duration.ofMinutes(30)));
        sub.setLastRunAt(first);
        Instant next = first.plus(Duration.ofDays(1));
        assertThat(scheduler.isInDesiredWindow(sub, next.minusSeconds(1))).isFalse();
        assertThat(scheduler.isInDesiredWindow(sub, next)).isTrue();
        assertThat(scheduler.isPeriodElapsed(sub, next)).isTrue();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = { -240, 0, 1500 })
    void successiveInclusiveExportsStartOneSecondAfterPreviousEnd(int driftSeconds) {
        Instant previousEnd = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                .minus(Duration.ofDays(1)).minusSeconds(driftSeconds);
        var sub = activeSub(1L, 100L, 200L, 24, mskHhMm(4),
                previousEnd.minus(Duration.ofDays(2)), previousEnd.plusSeconds(5));
        sub.setLastRunAt(previousEnd);
        when(repository.findDueForRun(any())).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenReturn(List.of(chat(200L, "@testchat")));
        when(subscriptionService.claimRun(anyLong(), eq(1L), any(), any())).thenReturn(true);

        scheduler.runDueSubscriptions();

        String start = DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(
                LocalDateTime.ofInstant(previousEnd.plusSeconds(1), ZoneOffset.UTC));
        verify(jobProducer).enqueueSubscription(eq(100L), eq(100L), eq("@testchat"), isNull(),
                eq(start), anyString(), eq(1L), eq(false));
    }

    @Test
    void rangeStartDoesNotExtendUnconfirmedOrExpiredRuns() {
        Instant end = Instant.parse("2026-03-22T06:55:00Z");
        Instant regular = end.minus(Duration.ofHours(24));
        var sub = activeSub(1L, 100L, 200L, 24, "10:00", regular.minusSeconds(1), null);
        assertThat(SubscriptionScheduler.rangeStart(sub, end)).isEqualTo(regular);
        Instant previous = end.minus(Duration.ofHours(48));
        sub.setLastRunAt(previous);
        assertThat(SubscriptionScheduler.rangeStart(sub, end)).isEqualTo(regular);
        sub.setLastSuccessAt(previous.minusSeconds(1));
        assertThat(SubscriptionScheduler.rangeStart(sub, end)).isEqualTo(regular);
        sub.setLastSuccessAt(previous.plusSeconds(5));
        assertThat(SubscriptionScheduler.rangeStart(sub, end)).isEqualTo(previous.plusSeconds(1));
        sub.setLastFailureAt(previous.plusSeconds(10));
        assertThat(SubscriptionScheduler.rangeStart(sub, end)).isEqualTo(regular);
        sub.setLastFailureAt(previous.minusSeconds(3600));
        assertThat(SubscriptionScheduler.rangeStart(sub, end)).isEqualTo(previous.plusSeconds(1));
        assertThat(SubscriptionScheduler.rangeStart(sub, end.plusSeconds(1))).isEqualTo(regular.plusSeconds(1));
        sub.setLastRunAt(end);
        sub.setLastSuccessAt(end);
        assertThat(SubscriptionScheduler.rangeStart(sub, end)).isEqualTo(regular);
    }

    @Test
    void maintenanceDoesNotClaimScheduledWindows() {
        when(jobProducer.maintenanceSeconds()).thenReturn(90L);
        scheduler.runDueSubscriptions();
        verify(repository, never()).findDueForRun(any());
        verify(jobProducer, never()).getSubscriptionQueueLength();
    }

    @Test
    void oneHundredDueJobsCannotCrowdOutAnotherOwner() {
        var due = new java.util.ArrayList<ChatSubscription>();
        var since = Instant.now().minus(Duration.ofHours(25));
        var time = mskHhMm(4);
        for (int i=1; i<=101; i++) due.add(activeSub(i, i<=100 ? 10L : 20L, 800L, 24, time, since, null));
        when(repository.findDueForRun(any())).thenReturn(due);
        when(chatRepository.findAllById(any())).thenReturn(List.of(chat(800L, "@chat800")));
        when(subscriptionService.claimRun(anyLong(), eq(1L), any(), any())).thenReturn(true);
        scheduler.runDueSubscriptions();
        var owners = ArgumentCaptor.forClass(Long.class);
        verify(jobProducer, org.mockito.Mockito.times(100)).enqueueSubscription(owners.capture(), anyLong(),
                anyString(), isNull(), any(), any(), anyLong(), eq(false));
        assertThat(owners.getAllValues()).startsWith(10L,20L);
    }

    @Test
    void oneSlotPerCycleRotatesAmongOwners() {
        var since = Instant.now().minus(Duration.ofHours(25));
        String time = mskHhMm(4);
        var due = List.of(activeSub(1L, 10L, 800L, 24, time, since, null),
                activeSub(2L, 10L, 800L, 24, time, since, null),
                activeSub(3L, 20L, 800L, 24, time, since, null));
        when(jobProducer.getSubscriptionQueueLength()).thenReturn(99L);
        when(repository.findDueForRun(any())).thenReturn(due);
        when(chatRepository.findAllById(any())).thenReturn(List.of(chat(800L, "@chat800")));
        when(subscriptionService.claimRun(anyLong(), eq(1L), any(), any())).thenReturn(true);
        scheduler.runDueSubscriptions();
        scheduler.runDueSubscriptions();
        var owners = ArgumentCaptor.forClass(Long.class);
        verify(jobProducer, org.mockito.Mockito.times(2)).enqueueSubscription(owners.capture(), anyLong(),
                anyString(), isNull(), any(), any(), anyLong(), eq(false));
        assertThat(owners.getAllValues()).containsExactly(10L, 20L);
    }
}
