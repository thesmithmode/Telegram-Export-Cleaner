package com.tcleaner.dashboard.web;

import com.tcleaner.dashboard.DashboardDatabase;
import com.tcleaner.dashboard.DashboardHttp;
import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

abstract class SubscriptionHttpFixture {
    static final String API = "/dashboard/api/subscriptions";
    static final DashboardUserDetails ADMIN = DashboardTestUsers.admin();
    static final DashboardUserDetails ALICE = DashboardTestUsers.user("alice", 1);
    static final DashboardUserDetails BOB = DashboardTestUsers.user("bob", 2);
    static final DashboardUserDetails UNBOUND = DashboardTestUsers.unboundUser();
    static final long REVISION = 9007199254740993L;

    @RegisterExtension final DashboardHttp http = new DashboardHttp();
    @RegisterExtension final DashboardDatabase database = new DashboardDatabase();
    @Autowired ChatSubscriptionRepository subscriptions;
    @Autowired ChatRepository chats;
    @Autowired BotUserRepository users;
    @Autowired JdbcTemplate db;
    @Autowired SubscriptionController controller;

    final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    Chat chat;

    @BeforeEach
    void seedOwnersAndChat() {
        users.save(BotUser.builder().botUserId(1L).username("alice").displayName("Alice Smith")
                .firstSeen(now).lastSeen(now).build());
        users.save(BotUser.builder().botUserId(2L).username("bob").firstSeen(now).lastSeen(now).build());
        chat = chats.save(Chat.builder().canonicalChatId("100").chatIdRaw("100")
                .chatTitle("My Chat").firstSeen(now).lastSeen(now).build());
        assertThat(db.update("UPDATE recap_plans SET schedule_limit=1 WHERE id='free'")).isEqualTo(1);
    }

    ChatSubscription schedule(long owner, SubscriptionStatus status) {
        return ChatSubscription.builder().botUserId(owner).chatRefId(chat.getId())
                .periodHours(24).desiredTimeMsk("09:00").sinceDate(now.minusSeconds(3600))
                .status(status).lastConfirmAt(now).createdAt(now).updatedAt(now).build();
    }

    long add(long owner, SubscriptionStatus status) {
        return subscriptions.save(schedule(owner, status)).getId();
    }

    void addMany(long owner, SubscriptionStatus status, int count) {
        subscriptions.saveAll(IntStream.range(0, count).mapToObj(i -> schedule(owner, status)).toList());
    }

    long archive() {
        long id = add(1, SubscriptionStatus.ARCHIVED);
        assertThat(db.update("UPDATE chat_subscriptions SET version=? WHERE id=?", REVISION, id)).isEqualTo(1);
        return id;
    }
}
