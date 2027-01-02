package com.tcleaner.dashboard.service.subscription;

import com.tcleaner.bot.BotI18n;
import com.tcleaner.bot.BotKeyboards;
import com.tcleaner.bot.BotMessenger;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

@org.springframework.boot.test.context.SpringBootTest
@org.springframework.transaction.annotation.Transactional
class ConfirmationSchedulerPersistenceTest {
    @org.springframework.beans.factory.annotation.Autowired SubscriptionService service;
    @org.springframework.beans.factory.annotation.Autowired ChatSubscriptionRepository subscriptions;
    @org.springframework.beans.factory.annotation.Autowired com.tcleaner.dashboard.repository.BotUserRepository users;
    @org.springframework.beans.factory.annotation.Autowired com.tcleaner.dashboard.repository.ChatRepository chats;
    @org.springframework.beans.factory.annotation.Autowired BotUserUpserter botUsers;
    @org.springframework.beans.factory.annotation.Autowired jakarta.persistence.EntityManager entityManager;
    @org.springframework.beans.factory.annotation.Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test
    void emptyTickDoesNotIssueTelegramRequests() {
        Instant now = Instant.now();
        org.assertj.core.api.Assertions.assertThat(subscriptions.findDueForConfirmation(now.minusSeconds(30L * 86400))).isEmpty();
        org.assertj.core.api.Assertions.assertThat(subscriptions.findDueForArchive(now.minusSeconds(48L * 3600))).isEmpty();
        org.assertj.core.api.Assertions.assertThat(subscriptions.findDueForReminder(
                now.minusSeconds(48L * 3600), now.minusSeconds(6L * 3600))).isEmpty();
        var requests = new java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>();
        var http = new okhttp3.OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
            @Override public void callStart(okhttp3.Call call) { requests.add(call.request()); }
        }).build();
        var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var i18n = new BotI18n(new com.tcleaner.bot.BotI18nConfig().botMessageSource());
        var scheduler = new ConfirmationScheduler(subscriptions, service,
                new BotMessenger(new org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient(
                        http, "synthetic", url), "synthetic"), i18n, new BotKeyboards(i18n), botUsers,
                new SimpleMeterRegistry());
        try {
            scheduler.tick();
            org.assertj.core.api.Assertions.assertThat(requests).isEmpty();
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void closedRateLimiterLeavesEachOwnerDueAndContinuesTheBatch() {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var due = new java.util.ArrayList<ChatSubscription>();
        for (int i = 1; i <= 2; i++) {
            long owner = 100L + i;
            users.save(com.tcleaner.dashboard.domain.BotUser.builder().botUserId(owner).firstSeen(now)
                    .lastSeen(now).totalExports(0).totalMessages(0L).totalBytes(0L).build());
            var chat = chats.save(Chat.builder().canonicalChatId("-10012345678" + i)
                    .chatIdRaw("-10012345678" + i).firstSeen(now).lastSeen(now).build());
            due.add(subscriptions.save(ChatSubscription.builder().botUserId(owner).chatRefId(chat.getId())
                    .periodHours(24).desiredTimeMsk("10:30").sinceDate(now)
                    .lastConfirmAt(now.minusSeconds(31L * 86400))
                    .status(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE).build()));
        }
        subscriptions.flush();
        var factory = new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory();
        factory.afterPropertiesSet();
        var redis = new org.springframework.data.redis.core.StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        factory.destroy();
        var requests = new java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>();
        var http = new okhttp3.OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
            @Override public void callStart(okhttp3.Call call) { requests.add(call.request()); }
        }).build();
        var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var i18n = new BotI18n(new com.tcleaner.bot.BotI18nConfig().botMessageSource());
        var metrics = new SimpleMeterRegistry();
        var scheduler = new ConfirmationScheduler(subscriptions, service,
                new BotMessenger(new org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient(
                        http, "synthetic", url), "synthetic", redis), i18n,
                new BotKeyboards(i18n), botUsers, metrics);
        try {
            scheduler.sendConfirmationPrompts(now);
            org.assertj.core.api.Assertions.assertThat(metrics.get("subscription.confirmation.errors").counter().count())
                    .isEqualTo(2.0);
            org.assertj.core.api.Assertions.assertThat(requests).isEmpty();
            entityManager.clear();
            for (var row : due) {
                var saved = subscriptions.findById(row.getId()).orElseThrow();
                org.assertj.core.api.Assertions.assertThat(saved.getConfirmSentAt()).isNull();
                org.assertj.core.api.Assertions.assertThat(saved.getConfirmToken()).isNull();
            }
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void separateOwnersUseTheirLanguageAndRecordTheirOwnDelivery() throws Exception {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var due = new java.util.ArrayList<ChatSubscription>();
        for (int i = 1; i <= 2; i++) {
            long owner = 100L + i;
            users.save(com.tcleaner.dashboard.domain.BotUser.builder().botUserId(owner)
                    .language(i == 1 ? "ru" : null).firstSeen(now).lastSeen(now)
                    .totalExports(0).totalMessages(0L).totalBytes(0L).build());
            var chat = chats.save(Chat.builder().canonicalChatId("-10012345678" + i)
                    .chatIdRaw("-10012345678" + i).chatTitle("test").chatType("supergroup")
                    .firstSeen(now).lastSeen(now).build());
            due.add(subscriptions.save(ChatSubscription.builder().botUserId(owner).chatRefId(chat.getId())
                    .periodHours(24).desiredTimeMsk("10:30").sinceDate(now).lastConfirmAt(now.minusSeconds(31L * 86400))
                    .status(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE).build()));
        }
        subscriptions.flush();
        var requests = new java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>();
        var http = new okhttp3.OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
            @Override public void callStart(okhttp3.Call call) { requests.add(call.request()); }
        }).build();
        var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var i18n = new BotI18n(new com.tcleaner.bot.BotI18nConfig().botMessageSource());
        var scheduler = new ConfirmationScheduler(subscriptions, service,
                new BotMessenger(new org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient(
                        http, "synthetic", url), "synthetic"), i18n, new BotKeyboards(i18n), botUsers,
                new SimpleMeterRegistry());
        try {
            scheduler.sendConfirmationPrompts(now);
            org.assertj.core.api.Assertions.assertThat(requests).hasSize(2);
            var sentTokens = new java.util.HashMap<Long, String>();
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            for (var request : requests) {
                var body = new okio.Buffer();
                request.body().writeTo(body);
                var json = mapper.readTree(body.readUtf8());
                long owner = Long.parseLong(json.path("chat_id").asText());
                BotLanguage lang = owner == 101L ? BotLanguage.RU : BotLanguage.EN;
                org.assertj.core.api.Assertions.assertThat(json.path("text").asText())
                        .contains(i18n.msg(lang, "bot.sub.confirm.request"));
                String callback = json.path("reply_markup").path("inline_keyboard").get(0).get(0)
                        .path("callback_data").asText();
                sentTokens.put(owner, callback.substring(callback.lastIndexOf(':') + 1));
            }
            org.assertj.core.api.Assertions.assertThat(sentTokens).containsOnlyKeys(101L, 102L);
            for (var sub : due) {
                scheduler.applyConfirmationOutcome(List.of(sub), java.util.Map.of(sub.getId(),
                        sentTokens.get(sub.getBotUserId())), BotMessenger.SendOutcome.DELIVERED);
            }
            entityManager.clear();
            for (var row : due) {
                var saved = subscriptions.findById(row.getId()).orElseThrow();
                org.assertj.core.api.Assertions.assertThat(saved.getConfirmSentAt()).isNotNull();
                org.assertj.core.api.Assertions.assertThat(saved.getConfirmToken()).isEqualTo(sentTokens.get(row.getBotUserId()));
            }
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void archiveFailureDoesNotStopTheNextOwner() throws Exception {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        Instant sent = now.minusSeconds(72 * 3600);
        var due = new java.util.ArrayList<ChatSubscription>();
        for (int i = 1; i <= 2; i++) {
            long owner = 100L + i;
            users.save(com.tcleaner.dashboard.domain.BotUser.builder().botUserId(owner).firstSeen(now)
                    .lastSeen(now).totalExports(0).totalMessages(0L).totalBytes(0L).build());
            var chat = chats.save(Chat.builder().canonicalChatId("-10012345678" + i)
                    .chatIdRaw("-10012345678" + i).chatTitle("test").chatType("supergroup")
                    .firstSeen(now).lastSeen(now).build());
            due.add(subscriptions.save(ChatSubscription.builder().botUserId(owner).chatRefId(chat.getId())
                    .periodHours(24).desiredTimeMsk("10:30").sinceDate(now).lastConfirmAt(sent.minusSeconds(86400))
                    .confirmSentAt(sent).confirmToken("token" + i)
                    .status(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE).build()));
        }
        subscriptions.flush();
        jdbc.execute("CREATE TEMP TRIGGER deny_first_archive BEFORE UPDATE OF status ON chat_subscriptions "
                + "WHEN OLD.id = " + due.getFirst().getId() + " AND NEW.status = 'ARCHIVED' "
                + "BEGIN SELECT RAISE(FAIL, 'archive denied'); END");
        var requests = new java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>();
        var http = new okhttp3.OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
            @Override public void callStart(okhttp3.Call call) { requests.add(call.request()); }
        }).build();
        var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var i18n = new BotI18n(new com.tcleaner.bot.BotI18nConfig().botMessageSource());
        var scheduler = new ConfirmationScheduler(subscriptions, service,
                new BotMessenger(new org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient(
                        http, "synthetic", url), "synthetic"), i18n, new BotKeyboards(i18n), botUsers,
                new SimpleMeterRegistry());
        try {
            scheduler.archiveCandidates(due, now.minusSeconds(48 * 3600));
            entityManager.clear();
            org.assertj.core.api.Assertions.assertThat(subscriptions.findById(due.getFirst().getId()).orElseThrow().getStatus())
                    .isEqualTo(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE);
            org.assertj.core.api.Assertions.assertThat(subscriptions.findById(due.getLast().getId()).orElseThrow().getStatus())
                    .isEqualTo(com.tcleaner.dashboard.domain.SubscriptionStatus.ARCHIVED);
            org.assertj.core.api.Assertions.assertThat(requests).hasSize(1);
            var body = new okio.Buffer();
            requests.getFirst().body().writeTo(body);
            var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body.readUtf8());
            org.assertj.core.api.Assertions.assertThat(json.path("chat_id").asText()).isEqualTo("102");
            org.assertj.core.api.Assertions.assertThat(json.path("text").asText())
                    .isEqualTo(i18n.msg(BotLanguage.EN, "bot.sub.archived"));
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS deny_first_archive");
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void expiredRequestsSendOneArchiveNoticePerOwner() throws Exception {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        Instant sent = now.minusSeconds(72 * 3600);
        users.save(com.tcleaner.dashboard.domain.BotUser.builder().botUserId(101L).firstSeen(now)
                .lastSeen(now).totalExports(0).totalMessages(0L).totalBytes(0L).build());
        var due = new java.util.ArrayList<ChatSubscription>();
        for (int i = 1; i <= 2; i++) {
            var chat = chats.save(Chat.builder().canonicalChatId("-10012345678" + i)
                    .chatIdRaw("-10012345678" + i).chatTitle("test").chatType("supergroup")
                    .firstSeen(now).lastSeen(now).build());
            var sub = subscriptions.save(ChatSubscription.builder().botUserId(101L).chatRefId(chat.getId())
                    .periodHours(24).desiredTimeMsk("10:30").sinceDate(now).lastConfirmAt(sent.minusSeconds(86400))
                    .confirmSentAt(sent).confirmToken("token" + i)
                    .status(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE).build());
            due.add(sub);
        }
        subscriptions.flush();
        var requests = new java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>();
        var http = new okhttp3.OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
            @Override public void callStart(okhttp3.Call call) { requests.add(call.request()); }
        }).build();
        var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var i18n = new BotI18n(new com.tcleaner.bot.BotI18nConfig().botMessageSource());
        var scheduler = new ConfirmationScheduler(subscriptions, service,
                new BotMessenger(new org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient(
                        http, "synthetic", url), "synthetic"), i18n, new BotKeyboards(i18n), botUsers,
                new SimpleMeterRegistry());
        try {
            scheduler.archiveUnconfirmed(now);
            entityManager.clear();
            for (var row : due) {
                org.assertj.core.api.Assertions.assertThat(subscriptions.findById(row.getId()).orElseThrow().getStatus())
                        .isEqualTo(com.tcleaner.dashboard.domain.SubscriptionStatus.ARCHIVED);
            }
            org.assertj.core.api.Assertions.assertThat(requests).hasSize(1);
            var body = new okio.Buffer();
            requests.getFirst().body().writeTo(body);
            var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body.readUtf8());
            org.assertj.core.api.Assertions.assertThat(json.path("chat_id").asText()).isEqualTo("101");
            org.assertj.core.api.Assertions.assertThat(json.path("text").asText())
                    .isEqualTo(i18n.msg(BotLanguage.EN, "bot.sub.archived.batch", 2));
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void reminderClaimsOnceAndRetainsItsDeadlineAfterRealConnectionFailure() throws Exception {
        Instant first = Instant.parse("2026-04-01T10:00:00Z");
        Instant now = first.plusSeconds(6 * 3600);
        users.save(com.tcleaner.dashboard.domain.BotUser.builder().botUserId(101L).firstSeen(first)
                .lastSeen(first).totalExports(0).totalMessages(0L).totalBytes(0L).build());
        var chat = chats.save(Chat.builder().canonicalChatId("-100123456789")
                .chatIdRaw("-100123456789").chatTitle("test").chatType("supergroup")
                .firstSeen(first).lastSeen(first).build());
        var sub = service.create(101L, chat.getId(), 24, "09:00", null);
        sub.setLastConfirmAt(first.minusSeconds(31L * 86400));
        sub.setConfirmSentAt(first);
        sub.setConfirmToken("existing");
        subscriptions.saveAndFlush(sub);
        var requests = new java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>();
        var http = new okhttp3.OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
            @Override public void callStart(okhttp3.Call call) { requests.add(call.request()); }
        }).build();
        var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var i18n = new BotI18n(new com.tcleaner.bot.BotI18nConfig().botMessageSource());
        var metrics = new SimpleMeterRegistry();
        var scheduler = new ConfirmationScheduler(subscriptions, service,
                new BotMessenger(new org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient(
                        http, "synthetic", url), "synthetic"), i18n, new BotKeyboards(i18n), botUsers, metrics);
        try {
            scheduler.sendConfirmationReminders(now);
            scheduler.sendConfirmationReminders(now);
            scheduler.recordReminderOutcome(BotMessenger.SendOutcome.RECIPIENT_UNREACHABLE);
            entityManager.clear();
            var saved = subscriptions.findById(sub.getId()).orElseThrow();
            org.assertj.core.api.Assertions.assertThat(saved.getStatus())
                    .isEqualTo(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE);
            org.assertj.core.api.Assertions.assertThat(saved.getConfirmSentAt()).isEqualTo(first);
            org.assertj.core.api.Assertions.assertThat(saved.getConfirmToken()).isEqualTo("existing");
            org.assertj.core.api.Assertions.assertThat(saved.getConfirmReminderAt()).isEqualTo(now);
            org.assertj.core.api.Assertions.assertThat(requests).hasSize(1);
            var body = new okio.Buffer();
            requests.getFirst().body().writeTo(body);
            String json = body.readUtf8();
            org.assertj.core.api.Assertions.assertThat(json).contains("2026-04-03 10:00 UTC", "existing");
            org.assertj.core.api.Assertions.assertThat(metrics.get("subscription.confirmation.errors").counter().count())
                    .isEqualTo(2.0);
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void deliveredBatchRecordsEachPreparedConfirmation() {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        users.save(com.tcleaner.dashboard.domain.BotUser.builder().botUserId(101L).firstSeen(now)
                .lastSeen(now).totalExports(0).totalMessages(0L).totalBytes(0L).build());
        var due = new java.util.ArrayList<ChatSubscription>();
        for (int i = 1; i <= 20; i++) {
            var chat = chats.save(Chat.builder().canonicalChatId("-10012345" + i)
                    .chatIdRaw("-10012345" + i).chatTitle("test").chatType("supergroup")
                    .firstSeen(now).lastSeen(now).build());
            due.add(subscriptions.save(ChatSubscription.builder().botUserId(101L).chatRefId(chat.getId())
                    .periodHours(24).desiredTimeMsk("10:30").sinceDate(now).lastConfirmAt(now.minusSeconds(31L * 86400))
                    .status(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE).build()));
        }
        subscriptions.flush();
        var i18n = new BotI18n(new com.tcleaner.bot.BotI18nConfig().botMessageSource());
        var card = new ConfirmationCard(i18n, new BotKeyboards(i18n)).prepare(due, java.util.Map.of(), BotLanguage.RU, false);
        var http = new okhttp3.OkHttpClient();
        var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var messenger = new BotMessenger(new org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient(
                http, "synthetic", url), "synthetic");
        var scheduler = new ConfirmationScheduler(subscriptions, service, messenger, i18n,
                new BotKeyboards(i18n), botUsers, new SimpleMeterRegistry());
        try {
            scheduler.applyConfirmationOutcome(due, card.tokens(), BotMessenger.SendOutcome.DELIVERED);
            entityManager.clear();
            for (var row : due) {
                var saved = subscriptions.findById(row.getId()).orElseThrow();
                org.assertj.core.api.Assertions.assertThat(saved.getConfirmSentAt()).isNotNull();
                org.assertj.core.api.Assertions.assertThat(saved.getConfirmToken()).isEqualTo(card.tokens().get(row.getId()));
            }
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void successfulDeliveryDoesNotRestoreChangedConfirmationState() {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        users.save(com.tcleaner.dashboard.domain.BotUser.builder().botUserId(101L).firstSeen(now)
                .lastSeen(now).totalExports(0).totalMessages(0L).totalBytes(0L).build());
        var chat = chats.save(Chat.builder().canonicalChatId("-100123456789")
                .chatIdRaw("-100123456789").chatTitle("test").chatType("supergroup")
                .firstSeen(now).lastSeen(now).build());
        var sub = service.create(101L, chat.getId(), 24, "09:00", null);
        sub.setLastConfirmAt(now.minusSeconds(31L * 86400));
        subscriptions.saveAndFlush(sub);
        entityManager.detach(sub);
        var current = subscriptions.findById(sub.getId()).orElseThrow();
        current.setLastConfirmAt(now);
        subscriptions.saveAndFlush(current);
        var i18n = new BotI18n(new com.tcleaner.bot.BotI18nConfig().botMessageSource());
        var http = new okhttp3.OkHttpClient();
        var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var messenger = new BotMessenger(new org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient(
                http, "synthetic", url), "synthetic");
        var scheduler = new ConfirmationScheduler(subscriptions, service, messenger, i18n,
                new BotKeyboards(i18n), botUsers, new SimpleMeterRegistry());
        try {
            scheduler.applyConfirmationOutcome(List.of(sub), java.util.Map.of(sub.getId(), "stale"),
                    BotMessenger.SendOutcome.DELIVERED);
            entityManager.clear();
            var saved = subscriptions.findById(sub.getId()).orElseThrow();
            org.assertj.core.api.Assertions.assertThat(saved.getStatus())
                    .isEqualTo(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE);
            org.assertj.core.api.Assertions.assertThat(saved.getLastConfirmAt()).isEqualTo(now);
            org.assertj.core.api.Assertions.assertThat(saved.getConfirmSentAt()).isNull();
            org.assertj.core.api.Assertions.assertThat(saved.getConfirmToken()).isNull();
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }
}

class ConfirmationCardTest {
    private final BotI18n i18n = new BotI18n(new com.tcleaner.bot.BotI18nConfig().botMessageSource());
    private final ConfirmationCard cards = new ConfirmationCard(i18n, new BotKeyboards(i18n));

    @Test
    void reminderPreservesDeadlineAndTruncatesTheChatLabel() {
        var row = ChatSubscription.builder().id(1L).botUserId(101L).chatRefId(8L)
                .periodHours(24).desiredTimeMsk("10:30").confirmToken("existing")
                .confirmSentAt(Instant.parse("2026-04-01T10:00:00Z")).build();
        var card = cards.prepare(List.of(row), java.util.Map.of(8L,
                Chat.builder().id(8L).chatIdRaw("x".repeat(100)).topicId(11).build()), BotLanguage.EN, true);
        org.assertj.core.api.Assertions.assertThat(card.text()).isEqualTo(
                i18n.msg(BotLanguage.EN, "bot.sub.confirm.reminder") + "\n\n" + "x".repeat(95)
                        + "… / 11 · " + i18n.msg(BotLanguage.EN, "bot.subui.period.0")
                        + " · 10:30 MSK · 2026-04-03 10:00 UTC");
        org.assertj.core.api.Assertions.assertThat(card.tokens()).containsEntry(1L, "existing");
        org.assertj.core.api.Assertions.assertThat(card.keyboard().getKeyboard().getFirst().getFirst().getCallbackData())
                .contains("existing");
    }

    @Test
    void promptsUseDifferentButtonsForTheSameSchedule() {
        var row = ChatSubscription.builder().id(Long.MAX_VALUE).botUserId(101L).build();
        var first = cards.prepare(List.of(row), java.util.Map.of(), BotLanguage.EN, false);
        var second = cards.prepare(List.of(row), java.util.Map.of(), BotLanguage.EN, false);
        var callbacks = java.util.stream.Stream.of(first, second)
                .map(card -> card.keyboard().getKeyboard().getFirst().getFirst().getCallbackData()).toList();
        org.assertj.core.api.Assertions.assertThat(callbacks).doesNotHaveDuplicates()
                .allMatch(value -> value.startsWith("sub_confirm:") && value.length() <= 64);
    }

    @Test
    void groupsLimitEachOwnerAndRenderIndependentButtons() {
        var due = new java.util.ArrayList<ChatSubscription>();
        for (int i = 1; i <= 100; i++) {
            due.add(ChatSubscription.builder().id((long) i).botUserId(101L).chatRefId((long) i)
                    .periodHours(24).desiredTimeMsk("10:30").build());
        }
        var groups = ConfirmationCard.groups(due);
        org.assertj.core.api.Assertions.assertThat(groups).containsOnlyKeys(101L);
        var card = cards.prepare(groups.get(101L), java.util.Map.of(1L,
                Chat.builder().id(1L).chatIdRaw("@test").topicId(11).build()), BotLanguage.RU, false);
        String daily = i18n.msg(BotLanguage.RU, "bot.subui.period.0");
        org.assertj.core.api.Assertions.assertThat(card.text()).contains("1. @test / 11 · " + daily + " · 10:30 МСК", "20. #20")
                .doesNotContain("21. #21");
        var rows = card.keyboard().getKeyboard();
        org.assertj.core.api.Assertions.assertThat(rows).hasSize(20);
        org.assertj.core.api.Assertions.assertThat(rows.getFirst().getFirst().getText()).isEqualTo("1. " + i18n.msg(BotLanguage.RU, "bot.button.sub_confirm"));
        org.assertj.core.api.Assertions.assertThat(rows.stream().flatMap(List::stream).map(b -> b.getCallbackData()).toList())
                .hasSize(40).doesNotHaveDuplicates().allMatch(v -> v.length() <= 64);
        org.assertj.core.api.Assertions.assertThat(card.tokens()).hasSize(20);
    }

    @Test
    void singlePromptShowsChatTimeAndFrequency() {
        var row = ChatSubscription.builder().id(1L).botUserId(101L).chatRefId(8L)
                .periodHours(168).desiredTimeMsk("23:55").build();
        var card = cards.prepare(List.of(row), java.util.Map.of(8L,
                Chat.builder().id(8L).chatIdRaw("@news").build()), BotLanguage.RU, false);
        org.assertj.core.api.Assertions.assertThat(card.text()).isEqualTo(
                i18n.msg(BotLanguage.RU, "bot.sub.confirm.request") + "\n\n@news · "
                        + i18n.msg(BotLanguage.RU, "bot.subui.period.3") + " · 23:55 МСК");
    }
}
