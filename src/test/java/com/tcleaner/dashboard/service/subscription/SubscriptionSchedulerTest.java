package com.tcleaner.dashboard.service.subscription;

import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

import static org.assertj.core.api.Assertions.assertThat;

@org.springframework.boot.test.context.SpringBootTest
@DisplayName("SubscriptionScheduler")
class SubscriptionSchedulerTest {

    private static final ZoneId MSK = ZoneId.of("Europe/Moscow");
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    @org.springframework.beans.factory.annotation.Autowired
    private SubscriptionScheduler scheduler;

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

    // ─── Round 2 coverage: error-paths runDueSubscriptions ────────────────────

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


}
