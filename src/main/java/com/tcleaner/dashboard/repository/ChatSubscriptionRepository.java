package com.tcleaner.dashboard.repository;

import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

@Repository
public interface ChatSubscriptionRepository extends JpaRepository<ChatSubscription, Long> {

    // Reserve the SQLite writer before reading a snapshot that will be updated.
    @Modifying
    @Query(value = "UPDATE chat_subscriptions SET id=id WHERE 0", nativeQuery = true)
    void reserveWriter();

    /** The current paid period determines the allowance. Future periods do not apply yet. */
    @Query(value = """
            SELECT MAX(COALESCE((SELECT schedule_limit FROM recap_plans WHERE id='free'),1),
                COALESCE((SELECT MAX(schedule_limit) FROM recap_orders
                 WHERE owner = :owner AND charge IS NOT NULL AND refunded = 0
                   AND expires > unixepoch() AND expires <= unixepoch() + 2592000), 1))
            """, nativeQuery = true)
    int scheduleLimit(@Param("owner") long owner);

    @Query(value = "SELECT EXISTS(SELECT 1 FROM god_mode WHERE owner=:owner)", nativeQuery = true)
    boolean hasGodMode(@Param("owner") long owner);

    long countByBotUserIdAndStatus(Long botUserId, SubscriptionStatus status);

    @Query(value = """
            SELECT bot_user_id FROM chat_subscriptions WHERE status='ACTIVE'
            GROUP BY bot_user_id HAVING COUNT(*) > 1
            """, nativeQuery = true)
    List<Long> ownersWithMultipleSchedules();

    @Query(value = """
            SELECT o.id FROM recap_orders o JOIN recap_recurring r
              ON r.owner=o.owner AND r.charge=o.contract_charge AND r.expires=o.expires
            WHERE o.owner=:owner AND o.refunded=0 AND o.charge IS NOT NULL
              AND o.expires<=unixepoch() AND r.cancelled=0
            ORDER BY o.created DESC LIMIT 1
            """, nativeQuery = true)
    String expiredRenewableOrder(@Param("owner") long owner);

    @Query(value = """
            SELECT s.* FROM chat_subscriptions s JOIN recap_orders old
              ON old.id=s.limit_pause_order AND old.owner=s.bot_user_id AND old.refunded=0
            WHERE s.status='PAUSED' AND EXISTS (
                SELECT 1 FROM recap_orders paid WHERE paid.owner=old.owner
                  AND paid.contract_charge=old.contract_charge AND paid.charge IS NOT NULL
                  AND paid.refunded=0 AND paid.expires>old.expires
                  AND paid.expires>unixepoch() AND paid.expires<=unixepoch()+2592000)
            ORDER BY s.bot_user_id,s.created_at,s.id
            """, nativeQuery = true)
    List<ChatSubscription> renewedSchedules();

    Page<ChatSubscription> findAllByStatus(SubscriptionStatus status, Pageable pageable);

    Page<ChatSubscription> findAllByBotUserIdAndStatus(Long botUserId, SubscriptionStatus status, Pageable pageable);

    long countByStatus(SubscriptionStatus status);

    List<ChatSubscription> findAllByBotUserIdAndStatus(Long botUserId, SubscriptionStatus status);

    List<ChatSubscription> findAllByBotUserId(Long botUserId);

    Page<ChatSubscription> findAllByBotUserId(Long botUserId, Pageable pageable);

    List<ChatSubscription> findAllByStatus(SubscriptionStatus status);

    @Query("SELECT s FROM ChatSubscription s "
            + "WHERE s.status = com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE "
            + "AND (s.dispatchPending = true OR s.lastSuccessAt IS NULL OR s.lastSuccessAt < :cutoffTs) ORDER BY s.lastRunAt,s.id")
    List<ChatSubscription> findDueForRun(@Param("cutoffTs") Instant cutoffTs);

    @Query("SELECT s FROM ChatSubscription s "
            + "WHERE s.status = com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE "
            + "AND s.lastConfirmAt <= :confirmCutoff AND s.confirmSentAt IS NULL ORDER BY s.lastConfirmAt,s.id")
    List<ChatSubscription> findDueForConfirmation(@Param("confirmCutoff") Instant confirmCutoff);

    @Query("SELECT s FROM ChatSubscription s "
            + "WHERE s.status = com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE "
            + "AND s.confirmSentAt > :archiveCutoff "
            + "AND COALESCE(s.confirmReminderAt, s.confirmSentAt) <= :reminderCutoff "
            + "ORDER BY s.confirmSentAt,s.id")
    List<ChatSubscription> findDueForReminder(@Param("archiveCutoff") Instant archiveCutoff,
                                              @Param("reminderCutoff") Instant reminderCutoff);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE ChatSubscription s SET s.confirmReminderAt = :now, s.version = s.version + 1 "
            + "WHERE s.id = :id AND s.status = com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE "
            + "AND s.confirmSentAt = :sentAt AND s.confirmSentAt > :archiveCutoff "
            + "AND COALESCE(s.confirmReminderAt, s.confirmSentAt) <= :reminderCutoff")
    int claimConfirmationReminder(@Param("id") long id, @Param("sentAt") Instant sentAt,
                                  @Param("now") Instant now, @Param("archiveCutoff") Instant archiveCutoff,
                                  @Param("reminderCutoff") Instant reminderCutoff);

    @Query("SELECT c FROM Chat c WHERE c.id IN :ids")
    List<com.tcleaner.dashboard.domain.Chat> confirmationChats(@Param("ids") List<Long> ids);

    @Query("SELECT s FROM ChatSubscription s "
            + "WHERE s.status = com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE "
            + "AND s.confirmSentAt IS NOT NULL AND s.confirmSentAt <= :archiveCutoff")
    List<ChatSubscription> findDueForArchive(@Param("archiveCutoff") Instant archiveCutoff);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE ChatSubscription s SET s.lastRunAt = :startedAt, s.restoreRunAt = null, s.dispatchPending = true, s.dispatchRevoked = false, s.updatedAt = :startedAt, "
            + "s.dispatchFromAt = :fromAt, s.dispatchPeriodHours = s.periodHours, s.dispatchPreserveLinks = s.preserveLinks, "
            + "s.version = s.version + 1 WHERE s.id = :id AND s.version = :expectedVersion AND s.dispatchPending = false "
            + "AND s.status = com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE")
    int claimRun(@Param("id") long id, @Param("expectedVersion") long expectedVersion,
                 @Param("startedAt") Instant startedAt, @Param("fromAt") Instant fromAt);

    boolean existsByIdAndVersionAndStatusAndDispatchPendingTrue(long id, long version, SubscriptionStatus status);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE ChatSubscription s SET s.dispatchPending = false, s.version = s.version + 1 "
            + "WHERE s.id = :id AND s.lastRunAt = :startedAt AND s.dispatchPending = true")
    int finishDispatch(@Param("id") long id, @Param("startedAt") Instant startedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE ChatSubscription s SET s.confirmSentAt = :sentAt, s.confirmReminderAt = null, s.confirmToken = :token, s.updatedAt = :sentAt, "
            + "s.version = s.version + 1 "
            + "WHERE s.id = :id AND s.status = com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE "
            + "AND s.lastConfirmAt = :expectedLastConfirmAt AND s.confirmSentAt IS NULL")
    int markConfirmSentIfUnchanged(@Param("id") long id,
                                  @Param("expectedLastConfirmAt") Instant expectedLastConfirmAt,
                                  @Param("sentAt") Instant sentAt, @Param("token") String token);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE ChatSubscription s SET s.status = com.tcleaner.dashboard.domain.SubscriptionStatus.ARCHIVED, "
            + "s.dispatchPending = false, s.updatedAt = :archivedAt, s.version = s.version + 1 WHERE s.id = :id "
            + "AND s.status = com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE "
            + "AND s.lastConfirmAt = :expectedLastConfirmAt AND s.confirmSentAt IS NULL")
    int archiveUnreachableIfUnchanged(@Param("id") long id,
                                      @Param("expectedLastConfirmAt") Instant expectedLastConfirmAt,
                                      @Param("archivedAt") Instant archivedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE ChatSubscription s SET s.status = com.tcleaner.dashboard.domain.SubscriptionStatus.ARCHIVED, "
            + "s.dispatchPending = false, s.updatedAt = :archivedAt, s.version = s.version + 1 WHERE s.id = :id "
            + "AND s.status = com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE "
            + "AND s.confirmSentAt = :expectedConfirmSentAt AND s.confirmSentAt <= :archiveCutoff")
    int archiveIfStillDue(@Param("id") long id,
                          @Param("expectedConfirmSentAt") Instant expectedConfirmSentAt,
                          @Param("archiveCutoff") Instant archiveCutoff,
                          @Param("archivedAt") Instant archivedAt);
}
