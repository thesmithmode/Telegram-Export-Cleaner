package com.tcleaner.dashboard.service.subscription;

import com.tcleaner.bot.BotI18n;
import com.tcleaner.bot.BotKeyboards;
import com.tcleaner.bot.BotMessenger;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Transactional
class SubscriptionConfirmationIntegrationTest {

    @Autowired
    private SubscriptionService subscriptionService;

    @Autowired
    private ChatSubscriptionRepository subscriptionRepo;

    @Autowired
    private BotUserRepository botUserRepo;

    @Autowired
    private ChatRepository chatRepo;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Autowired
    private BotUserUpserter botUsers;


    @Autowired
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    private static final long BOT_USER_ID = 42L;
    private long chatRefId;

    @BeforeEach
    void seed() {
        Instant now = Instant.now();

        BotUser user = BotUser.builder()
                .botUserId(BOT_USER_ID)
                .username("testuser")
                .displayName("Test User")
                .firstSeen(now)
                .lastSeen(now)
                .totalExports(0)
                .totalMessages(0L)
                .totalBytes(0L)
                .build();
        botUserRepo.save(user);

        Chat chat = Chat.builder()
                .canonicalChatId("-100123456789")
                .chatIdRaw("-100123456789")
                .chatTitle("Test Chat")
                .chatType("supergroup")
                .firstSeen(now)
                .lastSeen(now)
                .build();
        Chat savedChat = chatRepo.save(chat);
        chatRefId = savedChat.getId();
    }

    @Test
    void remindersAreClaimedOnceAtEachSixHourBoundaryBeforeExpiry() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        long id = sub.getId();
        Instant first = Instant.parse("2026-04-01T10:00:00Z");
        Instant lastConfirmation = first.minusSeconds(30 * 24 * 3600);
        sub.setLastConfirmAt(lastConfirmation);
        subscriptionRepo.saveAndFlush(sub);
        assertThat(subscriptionRepo.findDueForConfirmation(lastConfirmation.minusSeconds(1))).isEmpty();
        assertThat(subscriptionRepo.findDueForConfirmation(lastConfirmation)).containsExactly(sub);
        sub.setConfirmSentAt(first);
        sub.setConfirmToken("existing");
        subscriptionRepo.saveAndFlush(sub);

        for (int slot = 1; slot < 8; slot++) {
            Instant now = first.plusSeconds(slot * 6 * 3600);
            Instant archiveCutoff = now.minusSeconds(48 * 3600);
            Instant reminderCutoff = now.minusSeconds(6 * 3600);
            assertThat(subscriptionRepo.findDueForReminder(archiveCutoff, reminderCutoff.minusSeconds(1))).isEmpty();
            assertThat(subscriptionRepo.findDueForReminder(archiveCutoff, reminderCutoff))
                    .extracting(ChatSubscription::getId).containsExactly(id);
            assertThat(subscriptionService.claimConfirmationReminder(id, first, now, archiveCutoff, reminderCutoff)).isTrue();
            assertThat(subscriptionService.claimConfirmationReminder(id, first, now, archiveCutoff, reminderCutoff)).isFalse();
            var pending = subscriptionRepo.findById(id).orElseThrow();
            assertThat(pending.getConfirmSentAt()).isEqualTo(first);
            assertThat(pending.getConfirmToken()).isEqualTo("existing");
            assertThat(pending.getConfirmReminderAt()).isEqualTo(now);
        }
        assertThat(subscriptionRepo.findDueForReminder(first, first.plusSeconds(42 * 3600))).isEmpty();
        assertThat(subscriptionRepo.findDueForArchive(first)).extracting(ChatSubscription::getId).containsExactly(id);
    }

    @Test
    void savingAfterReminderStartsANewThirtyDayCycle() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        Instant initial = Instant.now().minusSeconds(7 * 3600);
        sub.setConfirmSentAt(initial);
        sub.setConfirmReminderAt(initial.plusSeconds(6 * 3600));
        sub.setConfirmToken("existing");
        subscriptionRepo.saveAndFlush(sub);

        var saved = subscriptionService.confirmReceived(sub.getId(), "existing");

        assertThat(saved.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(saved.getConfirmSentAt()).isNull();
        assertThat(saved.getConfirmReminderAt()).isNull();
        assertThat(saved.getConfirmToken()).isNull();
        assertThat(saved.getLastConfirmAt()).isAfter(initial);
        assertThat(subscriptionRepo.findDueForConfirmation(saved.getLastConfirmAt().minusSeconds(1))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void archiveActionIsImmediateAndBothActionsRejectExpiredRequests(boolean expired) {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        long id = sub.getId();
        Instant start = Instant.now().minusSeconds(expired ? 48 * 3600 : 7 * 3600);
        sub.setConfirmSentAt(start);
        sub.setConfirmReminderAt(start.plusSeconds(6 * 3600));
        sub.setConfirmToken("existing");
        sub.setDispatchPending(true);
        subscriptionRepo.saveAndFlush(sub);

        if (expired) {
            assertThatThrownBy(() -> subscriptionService.archiveFromConfirmation(id, "existing"))
                    .isInstanceOf(java.util.NoSuchElementException.class);
            assertThatThrownBy(() -> subscriptionService.confirmReceived(id, "existing"))
                    .isInstanceOf(java.util.NoSuchElementException.class);
            assertThat(subscriptionRepo.findById(id).orElseThrow().getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        } else {
            var archived = subscriptionService.archiveFromConfirmation(id, "existing");
            assertThat(archived.getStatus()).isEqualTo(SubscriptionStatus.ARCHIVED);
            assertThat(archived.isDispatchPending()).isFalse();
            assertThat(archived.getConfirmSentAt()).isNull();
            assertThat(archived.getConfirmReminderAt()).isNull();
            assertThat(archived.getConfirmToken()).isNull();
            assertThatThrownBy(() -> subscriptionService.confirmReceived(id, "existing"))
                    .isInstanceOf(java.util.NoSuchElementException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("archive scheduler rechecks the confirmation after finding overdue rows")
    void schedulerArchivesOnlyIfConfirmationRemainsOverdue(boolean ownerConfirmed) {
        ChatSubscription sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        Instant sentAt = Instant.now().minusSeconds(3600);
        sub.setConfirmSentAt(sentAt);
        subscriptionRepo.saveAndFlush(sub);
        long versionBefore = sub.getVersion();

        Instant now = sentAt.plusSeconds(49 * 3600);
        Instant cutoff = now.minus(SubscriptionService.CONFIRMATION_WINDOW);
        List<ChatSubscription> found = subscriptionRepo.findDueForArchive(cutoff);
        assertThat(found).containsExactly(sub);
        if (ownerConfirmed) {
            entityManager.detach(found.get(0));
            subscriptionService.confirmReceived(sub.getId());
            subscriptionRepo.flush();
            assertThat(found.get(0).getConfirmSentAt()).isEqualTo(sentAt);
        }

        var requests = new java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>();
        var http = new okhttp3.OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
            @Override public void callStart(okhttp3.Call call) { requests.add(call.request()); }
        }).build();
        var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var telegram = new org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient(http, "synthetic", url);
        var i18n = new BotI18n(new com.tcleaner.bot.BotI18nConfig().botMessageSource());
        var scheduler = new ConfirmationScheduler(subscriptionRepo, subscriptionService,
                new BotMessenger(telegram, "synthetic"), i18n, new BotKeyboards(i18n), botUsers,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        try {
            scheduler.archiveCandidates(found, cutoff);
            entityManager.clear();
            ChatSubscription result = subscriptionService.findById(sub.getId()).orElseThrow();
            assertThat(result.getStatus()).isEqualTo(
                    ownerConfirmed ? SubscriptionStatus.ACTIVE : SubscriptionStatus.ARCHIVED);
            assertThat(result.getVersion()).isEqualTo(versionBefore + 1);
            if (ownerConfirmed) {
                assertThat(result.getConfirmSentAt()).isNull();
                assertThat(result.getLastConfirmAt()).isAfter(sentAt);
                assertThat(requests).isEmpty();
            } else {
                assertThat(requests).hasSize(1);
                var body = new okio.Buffer();
                requests.getFirst().body().writeTo(body);
                var json = objectMapper.readTree(body.readUtf8());
                assertThat(json.path("chat_id").asText()).isEqualTo(Long.toString(BOT_USER_ID));
                assertThat(json.path("text").asText()).isEqualTo(i18n.msg(BotLanguage.EN, "bot.sub.archived"));
            }
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void failedConfirmationTransportLeavesTheRealSubscriptionDue() throws Exception {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        sub.setLastConfirmAt(Instant.now().minusSeconds(31L * 24 * 3600));
        subscriptionRepo.saveAndFlush(sub);
        var requests = new java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>();
        var http = new okhttp3.OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
            @Override public void callStart(okhttp3.Call call) { requests.add(call.request()); }
        }).build();
        var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var telegram = new org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient(http, "synthetic", url);
        var i18n = new BotI18n(new com.tcleaner.bot.BotI18nConfig().botMessageSource());
        var scheduler = new ConfirmationScheduler(subscriptionRepo, subscriptionService,
                new BotMessenger(telegram, "synthetic"), i18n, new BotKeyboards(i18n), botUsers,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        try {
            scheduler.sendConfirmationPrompts(Instant.now());
            entityManager.clear();
            var saved = subscriptionRepo.findById(sub.getId()).orElseThrow();
            assertThat(saved.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
            assertThat(saved.getConfirmSentAt()).isNull();
            assertThat(saved.getConfirmToken()).isNull();
            assertThat(requests).hasSize(1);
            var body = new okio.Buffer();
            requests.getFirst().body().writeTo(body);
            var json = objectMapper.readTree(body.readUtf8());
            assertThat(json.path("chat_id").asText()).isEqualTo(Long.toString(BOT_USER_ID));
            assertThat(json.path("text").asText()).contains("-100123456789").contains("09:00");
            assertThat(json.path("reply_markup").path("inline_keyboard").isArray()).isTrue();
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(BotMessenger.SendOutcome.class)
    void confirmationDeliveryOutcomeUpdatesRealSubscription(BotMessenger.SendOutcome outcome) {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        sub.setLastConfirmAt(Instant.now().minusSeconds(31L * 24 * 3600));
        subscriptionRepo.saveAndFlush(sub);
        entityManager.clear();
        Instant previousConfirmation = subscriptionRepo.findById(sub.getId()).orElseThrow().getLastConfirmAt();
        var snapshot = List.of(sub);
        var i18n = new BotI18n(new com.tcleaner.bot.BotI18nConfig().botMessageSource());
        var http = new okhttp3.OkHttpClient();
        var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var scheduler = new ConfirmationScheduler(subscriptionRepo, subscriptionService,
                new BotMessenger(new org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient(
                        http, "synthetic", url), "synthetic"), i18n, new BotKeyboards(i18n), botUsers,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        try {
            scheduler.applyConfirmationOutcome(snapshot, java.util.Map.of(sub.getId(), "token123"), outcome);
            entityManager.clear();
            var saved = subscriptionRepo.findById(sub.getId()).orElseThrow();
            if (outcome == BotMessenger.SendOutcome.DELIVERED) {
                assertThat(saved.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
                assertThat(saved.getConfirmSentAt()).isNotNull();
                assertThat(saved.getConfirmToken()).isEqualTo("token123");
            } else if (outcome == BotMessenger.SendOutcome.RECIPIENT_UNREACHABLE) {
                assertThat(saved.getStatus()).isEqualTo(SubscriptionStatus.ARCHIVED);
                assertThat(saved.getConfirmSentAt()).isNull();
                assertThat(saved.getConfirmToken()).isNull();
            } else {
                assertThat(saved.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
                assertThat(saved.getConfirmSentAt()).isNull();
                assertThat(saved.getConfirmToken()).isNull();
                assertThat(saved.getLastConfirmAt()).isEqualTo(previousConfirmation);
            }
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    @DisplayName("archiveUnreachableIfUnchanged: archives only the same active due request")
    void archiveUnreachableIfUnchangedUsesCompareAndSet() {
        ChatSubscription subscription = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "18:00",
                Instant.now().minusSeconds(3600));
        Instant expectedLastConfirmAt = Instant.now().minusSeconds(10L * 24 * 60 * 60);
        subscription.setLastConfirmAt(expectedLastConfirmAt);
        subscriptionRepo.saveAndFlush(subscription);
        long versionBefore = subscriptionRepo.findById(subscription.getId()).orElseThrow().getVersion();

        assertThat(subscriptionService.archiveUnreachableIfUnchanged(subscription.getId(), expectedLastConfirmAt))
                .isTrue();
        assertThat(subscriptionRepo.findById(subscription.getId()).orElseThrow().getStatus())
                .isEqualTo(SubscriptionStatus.ARCHIVED);
        assertThat(subscriptionRepo.findById(subscription.getId()).orElseThrow().getVersion())
                .isEqualTo(versionBefore + 1);
        assertThat(subscriptionService.archiveUnreachableIfUnchanged(subscription.getId(), expectedLastConfirmAt))
                .isFalse();
    }

}
