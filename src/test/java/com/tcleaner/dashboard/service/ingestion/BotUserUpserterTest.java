package com.tcleaner.dashboard.service.ingestion;

import com.tcleaner.core.TelegramExporter;
import com.tcleaner.dashboard.domain.BotUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Идемпотентность upsert {@link BotUser}: первое появление сохраняет {@code firstSeen},
 * повторные вызовы обновляют только {@code lastSeen}+denorm-метаданные без сдвига first_seen.
 */
@SpringBootTest
@Transactional
@DisplayName("BotUserUpserter")
class BotUserUpserterTest {

    @Autowired
    private BotUserUpserter upserter;

    @Autowired
    private jakarta.persistence.EntityManager entityManager;

    @MockitoBean
    private TelegramExporter mockExporter;

    @Test
    @DisplayName("первый upsert создаёт запись с firstSeen = seenAt и нулевыми счётчиками")
    void firstUpsertCreatesRecord() {
        Instant ts = Instant.parse("2026-04-15T10:00:00Z");
        BotUser user = upserter.upsert(42L, "alice", "Alice A", ts);

        assertThat(user.getBotUserId()).isEqualTo(42L);
        assertThat(user.getUsername()).isEqualTo("alice");
        assertThat(user.getDisplayName()).isEqualTo("Alice A");
        assertThat(user.getFirstSeen()).isEqualTo(ts);
        assertThat(user.getLastSeen()).isEqualTo(ts);
        assertThat(user.getTotalExports()).isZero();
        assertThat(user.getTotalMessages()).isZero();
        assertThat(user.getTotalBytes()).isZero();
    }

    @Test
    @DisplayName("повторный upsert не меняет firstSeen, обновляет lastSeen и username")
    void subsequentUpsertUpdatesButPreservesFirstSeen() {
        Instant t1 = Instant.parse("2026-04-15T10:00:00Z");
        Instant t2 = Instant.parse("2026-04-15T11:00:00Z");

        upserter.upsert(42L, "old", "Old Name", t1);
        BotUser user = upserter.upsert(42L, "new", "New Name", t2);

        assertThat(user.getFirstSeen()).isEqualTo(t1);
        assertThat(user.getLastSeen()).isEqualTo(t2);
        assertThat(user.getUsername()).isEqualTo("new");
        assertThat(user.getDisplayName()).isEqualTo("New Name");
    }

    @Test
    @DisplayName("blank username/displayName не перетирают существующие значения")
    void blankFieldsPreserveExisting() {
        Instant ts = Instant.parse("2026-04-15T10:00:00Z");
        upserter.upsert(42L, "alice", "Alice", ts);
        BotUser user = upserter.upsert(42L, "  ", null, ts.plusSeconds(60));

        assertThat(user.getUsername()).isEqualTo("alice");
        assertThat(user.getDisplayName()).isEqualTo("Alice");
    }

    @Test
    @DisplayName("событие с устаревшим ts не откатывает lastSeen назад")
    void staleEventDoesNotRegressLastSeen() {
        Instant t1 = Instant.parse("2026-04-15T11:00:00Z");
        Instant tStale = Instant.parse("2026-04-15T10:00:00Z");

        upserter.upsert(42L, "alice", "A", t1);
        BotUser user = upserter.upsert(42L, "old", "Old Name", tStale);

        assertThat(user.getLastSeen()).isEqualTo(t1);
        assertThat(user.getFirstSeen()).isEqualTo(t1);
        assertThat(user.getUsername()).isEqualTo("alice");
        assertThat(user.getDisplayName()).isEqualTo("A");
    }

    @Test
    void onlyCurrentProfileCanReleaseUsername() {
        Instant latest = Instant.parse("2026-04-15T10:00:00Z");
        upserter.upsertProfile(42L, "alice", "Alice", latest);
        BotUser stale = upserter.upsertProfile(42L, null, "Old", latest.minusSeconds(1));
        assertThat(stale.getUsername()).isEqualTo("alice");
        BotUser current = upserter.upsertProfile(42L, "  ", "Alice", latest.plusSeconds(1));
        assertThat(current.getUsername()).isNull();
        assertThat(current.getDisplayName()).isEqualTo("Alice");
    }

    @Test
    void delayedProfileUpdatesUsernameAfterLaterExportWithoutProfile() {
        Instant first = Instant.parse("2026-04-15T10:00:00Z");
        upserter.upsertProfile(42L, "old", "Old Name", first);
        upserter.upsert(42L, null, null, first.plusSeconds(2));
        BotUser user = upserter.upsertProfile(42L, "new", "New Name", first.plusSeconds(1));
        entityManager.flush();
        entityManager.clear();
        user = entityManager.find(BotUser.class, 42L);
        assertThat(user.getUsername()).isEqualTo("new");
        assertThat(user.getDisplayName()).isEqualTo("New Name");
        assertThat(user.getLastSeen()).isEqualTo(first.plusSeconds(2));
        assertThat(user.getProfileSeenAt()).isEqualTo(first.plusSeconds(1));
        assertThat(upserter.upsertProfile(42L, "older", "Older", first).getUsername()).isEqualTo("new");
        assertThat(upserter.upsertProfile(42L, null, null, first.plusSeconds(3)).getUsername()).isNull();
        assertThat(upserter.upsertProfile(42L, "new", "New Name", first.plusSeconds(1)).getUsername()).isNull();
        assertThat(upserter.upsert(42L, "new", null, first.plusSeconds(1)).getUsername()).isNull();
        assertThat(upserter.upsert(42L, null, "Updated", first.plusSeconds(4)).getUsername()).isNull();
        assertThat(upserter.upsert(42L, "restored", null, first.plusSeconds(5)).getDisplayName())
                .isEqualTo("Updated");
        assertThat(upserter.upsertProfile(42L, null, "Old", first.plusSeconds(3)).getUsername())
                .isEqualTo("restored");
    }

    @Test
    void partialUpdatesDoNotHideAChangeToTheOtherField() {
        Instant first = Instant.parse("2026-04-15T10:00:00Z");
        upserter.upsertProfile(42L, "old", "Old Name", first);
        upserter.upsert(42L, null, "Latest Name", first.plusSeconds(2));
        entityManager.flush();
        entityManager.clear();

        BotUser user = upserter.upsertProfile(42L, null, "Earlier Name", first.plusSeconds(1));
        assertThat(user.getUsername()).isNull();
        assertThat(user.getDisplayName()).isEqualTo("Latest Name");
        assertThat(user.getLastSeen()).isEqualTo(first.plusSeconds(2));

        upserter.upsert(42L, "latest", null, first.plusSeconds(4));
        entityManager.flush();
        entityManager.clear();
        user = upserter.upsertProfile(42L, "earlier", "New Name", first.plusSeconds(3));
        assertThat(user.getUsername()).isEqualTo("latest");
        assertThat(user.getDisplayName()).isEqualTo("New Name");
        assertThat(user.getLastSeen()).isEqualTo(first.plusSeconds(4));
    }

    @Test
    void migratedUserWithoutProfileTimestampAcceptsDelayedProfile() {
        Instant first = Instant.parse("2026-04-15T10:00:00Z");
        BotUser legacy = upserter.upsert(42L, "old", "Old", first);
        legacy.setProfileSeenAt(null);
        upserter.upsert(42L, null, null, first.plusSeconds(2));
        entityManager.flush();
        entityManager.clear();
        BotUser updated = upserter.upsertProfile(42L, "new", "New", first.plusSeconds(1));
        assertThat(updated.getUsername()).isEqualTo("new");
        assertThat(updated.getLastSeen()).isEqualTo(first.plusSeconds(2));
    }

    @Test
    void delayedEventCanFillUnknownDetails() {
        Instant latest = Instant.parse("2026-04-15T10:00:00Z");
        upserter.upsert(42L, null, null, latest);
        BotUser user = upserter.upsert(42L, "alice", "A", latest.minusSeconds(10));
        assertThat(user.getUsername()).isEqualTo("alice");
        assertThat(user.getDisplayName()).isEqualTo("A");
        assertThat(user.getLastSeen()).isEqualTo(latest);
    }

    @Test
    @DisplayName("null seenAt подставляет текущее время")
    void nullSeenAtUsesNow() {
        Instant before = Instant.now();
        BotUser user = upserter.upsert(42L, "a", "A", null);
        Instant after = Instant.now();

        assertThat(user.getFirstSeen()).isBetween(before, after);
    }

    @Test
    void recordingASeenUserDoesNotOverwriteTheChosenLanguageInTheDatabase() {
        upserter.setLanguage(42L, "pt-BR");
        upserter.upsert(42L, "alice", "Alice", Instant.now());
        assertThat(upserter.resolveLanguage(42L)).isEqualTo(com.tcleaner.core.BotLanguage.PT_BR);
    }

    // ─── language ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("getLanguage — Optional.empty() если BotUser отсутствует")
    void getLanguageEmptyWhenMissing() {
        assertThat(upserter.getLanguage(9999L)).isEmpty();
    }

    @Test
    @DisplayName("getLanguage — Optional.empty() если language == null")
    void getLanguageEmptyWhenNullField() {
        upserter.upsert(42L, "alice", "A", Instant.now());
        assertThat(upserter.getLanguage(42L)).isEmpty();
    }

    @Test
    @DisplayName("getLanguage — Optional.empty() если language blank")
    void getLanguageEmptyWhenBlank() {
        upserter.upsert(42L, "alice", "A", Instant.now());
        upserter.setLanguage(42L, "   ");
        assertThat(upserter.getLanguage(42L)).isEmpty();
    }

    @Test
    @DisplayName("setLanguage создаёт BotUser если отсутствует")
    void setLanguageCreatesUserIfMissing() {
        upserter.setLanguage(777L, "fa");
        assertThat(upserter.getLanguage(777L)).contains("fa");
    }

    @Test
    @DisplayName("setLanguage обновляет существующего BotUser, не меняя firstSeen")
    void setLanguageUpdatesExisting() {
        Instant t1 = Instant.parse("2026-04-15T10:00:00Z");
        upserter.upsert(42L, "alice", "A", t1);
        upserter.setLanguage(42L, "ru");
        upserter.setLanguage(42L, "en");

        assertThat(upserter.getLanguage(42L)).contains("en");
    }

    @Test
    void whitespaceDisplayNameDoesNotEraseAStoredName() {
        Instant first = Instant.parse("2026-04-15T10:00:00Z");
        upserter.upsert(42L, "fixture", "Fixture User", first);
        var latest = upserter.upsert(42L, null, " ", first.plusSeconds(60));
        assertThat(latest.getDisplayName()).isEqualTo("Fixture User");
        assertThat(latest.getLastSeen()).isEqualTo(first.plusSeconds(60));
    }

    @Test
    void linkPreferenceAndLanguageSurviveIndependentUpdates() {
        assertThat(upserter.preservesLinks(9001L)).isFalse();
        upserter.setPreserveLinks(9001L, true);
        assertThat(upserter.getLanguage(9001L)).isEmpty();
        upserter.setLanguage(9001L, "pt-BR");
        assertThat(upserter.preservesLinks(9001L)).isTrue();
        upserter.setPreserveLinks(9001L, false);
        assertThat(upserter.preservesLinks(9001L)).isFalse();
        assertThat(upserter.resolveLanguage(9001L)).isEqualTo(com.tcleaner.core.BotLanguage.PT_BR);
    }
}
