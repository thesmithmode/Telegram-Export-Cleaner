package com.tcleaner.dashboard.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

import java.time.Instant;

@Entity
@Table(name = "chat_subscriptions")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString
public class ChatSubscription {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id", nullable = false, updatable = false)
    private Long id;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "bot_user_id", nullable = false)
    private Long botUserId;

    @Column(name = "chat_ref_id", nullable = false)
    private Long chatRefId;

    @Column(name = "period_hours", nullable = false)
    private Integer periodHours;

    @Column(name = "desired_time_msk", nullable = false)
    private String desiredTimeMsk;

    @Column(name = "preserve_links", nullable = false)
    private boolean preserveLinks;

    @Column(name = "since_date", nullable = false)
    private Instant sinceDate;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private SubscriptionStatus status;

    /** Only an automatic pause awaiting the same contract's renewal can be undone. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @ToString.Exclude
    @Column(name = "limit_pause_order")
    private String limitPauseOrder;

    /** First scheduled slot after archive restoration. Consumed atomically with the run claim. */
    @Column(name = "restore_run_at")
    private Instant restoreRunAt;

    @Column(name = "last_run_at")
    private Instant lastRunAt;

    @Column(name = "dispatch_pending", nullable = false)
    private boolean dispatchPending;

    /** A resumed schedule keeps its period anchor but cannot authorize the stopped run. */
    @Column(name = "dispatch_revoked", nullable = false)
    private boolean dispatchRevoked;

    @Column(name = "dispatch_from_at")
    private Instant dispatchFromAt;

    @Column(name = "dispatch_period_hours")
    private Integer dispatchPeriodHours;

    @Column(name = "dispatch_preserve_links", nullable = false)
    private boolean dispatchPreserveLinks;

    @Column(name = "last_success_at")
    private Instant lastSuccessAt;

    @Column(name = "last_failure_at")
    private Instant lastFailureAt;

    @Column(name = "consecutive_failures", nullable = false)
    private int consecutiveFailures;

    @Column(name = "last_confirm_at", nullable = false)
    private Instant lastConfirmAt;

    @Column(name = "confirm_sent_at")
    private Instant confirmSentAt;

    @Column(name = "confirm_reminder_at")
    private Instant confirmReminderAt;

    @ToString.Exclude
    @Column(name = "confirm_token")
    private String confirmToken;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @jakarta.persistence.PrePersist
    protected void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
        if (lastConfirmAt == null) {
            lastConfirmAt = now;
        }
    }

    @jakarta.persistence.PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }
}
