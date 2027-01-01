package com.tcleaner.dashboard.service.ingestion;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.repository.BotUserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

/**
 * Idempotent upsert для {@link BotUser} по {@code botUserId}.
 * Первое появление выставляет {@code firstSeen} и инициализирует счётчики нулями;
 * повторное — обновляет {@code username}/{@code displayName}/{@code lastSeen}, не трогая
 * {@code firstSeen} и денормализованные {@code total*}-поля (их правит ingestion-сервис
 * при обработке {@code export.*}-событий).
 */
@Component
public class BotUserUpserter {

    private static final Logger log = LoggerFactory.getLogger(BotUserUpserter.class);

    private final BotUserRepository repository;

    public BotUserUpserter(BotUserRepository repository) {
        this.repository = repository;
    }

    @Transactional
    public BotUser upsert(long botUserId, String username, String displayName, Instant seenAt) {
        return upsert(botUserId, username, displayName, seenAt, false);
    }

    @Transactional
    public BotUser upsertProfile(long botUserId, String username, String displayName, Instant seenAt) {
        return upsert(botUserId, username, displayName, seenAt, true);
    }

    private BotUser upsert(long botUserId, String username, String displayName, Instant seenAt, boolean profile) {
        Instant ts = seenAt != null ? seenAt : Instant.now();
        BotUser user = repository.findById(botUserId).orElseGet(() -> BotUser.builder()
                .botUserId(botUserId)
                .firstSeen(ts)
                .lastSeen(ts)
                .totalExports(0)
                .totalMessages(0L)
                .totalBytes(0L)
                .build());
        boolean current = user.getLastSeen() == null || !ts.isBefore(user.getLastSeen());
        // A partial observation must not advance the clock of the missing field.
        // Only a complete Telegram profile can confirm removal of a username.
        boolean hasUsername = username != null && !username.isBlank();
        if ((profile || hasUsername)
                && (user.getProfileSeenAt() == null || !ts.isBefore(user.getProfileSeenAt()))) {
            user.setUsername(hasUsername ? username : null);
            user.setProfileSeenAt(ts);
        }
        if (displayName != null && !displayName.isBlank()
                && (user.getDisplayNameSeenAt() == null || !ts.isBefore(user.getDisplayNameSeenAt()))) {
            user.setDisplayName(displayName);
            user.setDisplayNameSeenAt(ts);
        }
        if (current) {
            user.setLastSeen(ts);
        }
        return repository.save(user);
    }

    /**
     * Язык, ранее выбранный пользователем, или {@link Optional#empty()} если запись
     * ещё не существует либо language == null. Бот использует это для решения
     * "показать клавиатуру выбора языка при /start или сразу HELP".
     */
    @Transactional(readOnly = true)
    public Optional<String> getLanguage(long botUserId) {
        return repository.findById(botUserId)
                .map(BotUser::getLanguage)
                .filter(code -> code != null && !code.isBlank());
    }

    @Transactional(readOnly = true)
    public BotLanguage resolveLanguage(long botUserId) {
        return getLanguage(botUserId)
                .flatMap(BotLanguage::fromCode)
                .orElse(BotLanguage.EN);
    }

    @Transactional(readOnly = true)
    public boolean preservesLinks(long botUserId) {
        return repository.findById(botUserId).map(BotUser::isPreserveLinks).orElse(false);
    }

    @Transactional
    public void setPreserveLinks(long botUserId, boolean preserveLinks) {
        BotUser user = repository.findById(botUserId)
                .orElseGet(() -> upsert(botUserId, null, null, Instant.now()));
        user.setPreserveLinks(preserveLinks);
        repository.save(user);
    }

    @Transactional
    public void setLanguage(long botUserId, String code) {
        repository.reserveWriter();
        Instant ts = Instant.now();
        Optional<BotUser> existing = repository.findById(botUserId);
        BotUser user = existing.orElseGet(() -> BotUser.builder()
                .botUserId(botUserId)
                .firstSeen(ts)
                .lastSeen(ts)
                .totalExports(0)
                .totalMessages(0L)
                .totalBytes(0L)
                .build());
        user.setLanguage(code);
        repository.save(user);
        if (existing.isEmpty()) {
            log.info("BotUser создан через setLanguage: botUserId={} code={}", botUserId, code);
        } else {
            log.info("BotUser язык обновлён: botUserId={} code={}", botUserId, code);
        }
    }
}
