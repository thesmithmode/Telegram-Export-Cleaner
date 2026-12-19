package com.tcleaner.dashboard.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

import java.time.Instant;

/**
 * Агрегат по пользователю Telegram-бота.
 * Счётчики {@code totalExports/Messages/Bytes} денормализованы —
 * обновляются ingestion-сервисом вместе с insert в {@link ExportEvent}.
 * PK — Telegram user_id; автоинкремент не используем.
 */
@Entity
@Table(name = "bot_users")
@org.hibernate.annotations.DynamicUpdate
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString
public class BotUser {

    @Id
    @Column(name = "bot_user_id", nullable = false, updatable = false)
    private Long botUserId;

    @Column(name = "username")
    private String username;

    @Column(name = "display_name")
    private String displayName;

    // The original profile clock tracks username observations, including removal.
    @Column(name = "profile_seen_at")
    private Instant profileSeenAt;

    @Column(name = "display_name_seen_at")
    private Instant displayNameSeenAt;

    @Column(name = "first_seen", nullable = false)
    private Instant firstSeen;

    @Column(name = "last_seen", nullable = false)
    private Instant lastSeen;

    @Column(name = "total_exports", nullable = false)
    private int totalExports;

    @Column(name = "total_messages", nullable = false)
    private long totalMessages;

    @Column(name = "total_bytes", nullable = false)
    private long totalBytes;

    /**
     * Предпочитаемый язык UI (ISO 639-1, опционально с региональным суффиксом: "pt-BR").
     * NULL — язык ещё не выбран. См. {@link com.tcleaner.core.BotLanguage}.
     */
    @Column(name = "language", length = 5)
    private String language;

    @Column(name = "preserve_links", nullable = false)
    private boolean preserveLinks;

    @Column(name = "feedback_blocked", nullable = false)
    private boolean feedbackBlocked;
}
