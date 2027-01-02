package com.tcleaner.dashboard.web;

import com.tcleaner.dashboard.DashboardHttpTest;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.dto.CreateSubscriptionRequest;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

import static com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE;
import static com.tcleaner.dashboard.domain.SubscriptionStatus.ARCHIVED;
import static com.tcleaner.dashboard.domain.SubscriptionStatus.PAUSED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DashboardHttpTest
class SubscriptionMutationTest extends SubscriptionHttpFixture {
    @Autowired SubscriptionService service;

    private RestTestClient session(DashboardUserDetails user) {
        return (user == ADMIN ? http : http.controllers()).withCsrf(user);
    }

    private RestTestClient.ResponseSpec create(DashboardUserDetails user, String input, int period) {
        var request = new CreateSubscriptionRequest(input, period, "09:00", now.minusSeconds(3600));
        return session(user).post().uri(API).contentType(MediaType.APPLICATION_JSON).body(request).exchange();
    }

    private RestTestClient.ResponseSpec restore(DashboardUserDetails user, long id, String version) {
        return session(user).patch().uri(API + "/" + id + "/restore")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("version", version)).exchange();
    }

    @Test
    void ownerRestoresArchivedRevisionWithoutRounding() {
        long id = archive();
        restore(ADMIN, id, "9007199254740993").expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("ACTIVE");
        var saved = subscriptions.findById(id).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(ACTIVE);
        assertThat(saved.getVersion()).isEqualTo(REVISION + 1);
    }

    @Test
    void onlyMatchingUserCanRestoreAndMustProvideCurrentVersion() {
        long id = archive();
        restore(BOB, id, Long.toString(REVISION)).expectStatus().isNotFound();
        restore(ADMIN, id, "9007199254740992").expectStatus().isEqualTo(409);
        restore(ALICE, id, "invalid").expectStatus().isBadRequest();
        assertThat(subscriptions.findById(id).orElseThrow().getStatus()).isEqualTo(ARCHIVED);
        restore(ALICE, id, Long.toString(REVISION)).expectStatus().isOk();
        assertThat(subscriptions.findById(id).orElseThrow().getStatus()).isEqualTo(ACTIVE);
        restore(ALICE, id, Long.toString(REVISION)).expectStatus().isEqualTo(409);
    }

    @Test
    void newSubscriptionUsesPrincipalCanonicalChatAndSubmittedSchedule() {
        var result = create(ALICE, "@valid_chat", 24).expectStatus().isCreated()
                .expectHeader().contentType(MediaType.APPLICATION_JSON);
        var all = subscriptions.findAll();
        assertThat(all).hasSize(1);
        var created = all.getFirst();
        result.expectHeader().valueEquals("Location", API + "/" + created.getId()).expectBody()
                .jsonPath("$.id").isEqualTo(created.getId().intValue())
                .jsonPath("$.botUserId").isEqualTo(1)
                .jsonPath("$.status").isEqualTo("ACTIVE");
        assertThat(created.getBotUserId()).isEqualTo(1L);
        assertThat(created.getPeriodHours()).isEqualTo(24);
        assertThat(created.getDesiredTimeMsk()).isEqualTo("09:00");
        assertThat(created.getSinceDate()).isEqualTo(now.minusSeconds(3600));
        var actualChat = chats.findById(created.getChatRefId()).orElseThrow();
        assertThat(actualChat.getCanonicalChatId()).isEqualTo("valid_chat");
        assertThat(actualChat.getChatIdRaw()).isEqualTo("@valid_chat");
    }

    @Test
    void unboundAndAdminCannotCreateASchedule() {
        create(ADMIN, "@valid_chat", 24).expectStatus().isForbidden();
        create(UNBOUND, "@valid_chat", 24).expectStatus().isUnauthorized();
        assertThat(chats.count()).isOne();
        assertThat(subscriptions.count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"100", "bad chat id with spaces", "https://t.me/valid_chat/12345678901",
            "https://t.me/valid_chat/0", "https://t.me/joinchat/invite"})
    void invalidChatNeverReachesSharedStorage(String identifier) {
        create(ALICE, identifier, 24).expectStatus().isBadRequest();
        assertThat(chats.count()).isOne();
        assertThat(subscriptions.count()).isZero();
    }

    @Test
    void invalidPeriodIsRejectedEvenForValidChat() {
        create(ALICE, "@valid_chat", 999).expectStatus().isBadRequest();
        assertThat(subscriptions.count()).isZero();
    }

    @Test
    void constraintFailureDuringInsertReturnsConflictWithoutReplacingOldSchedule() {
        create(ALICE, "@valid_chat", 24).expectStatus().isCreated();
        long id = subscriptions.findAll().getFirst().getId();
        service.pause(id);
        db.execute("CREATE UNIQUE INDEX unique_owner_chat ON chat_subscriptions(bot_user_id,chat_ref_id)");
        try {
            create(ALICE, "@valid_chat", 48).expectStatus().isEqualTo(409);
            assertThat(subscriptions.count()).isOne();
            var original = subscriptions.findById(id).orElseThrow();
            assertThat(original.getPeriodHours()).isEqualTo(24);
            assertThat(original.getStatus()).isEqualTo(PAUSED);
        } finally {
            db.execute("DROP INDEX unique_owner_chat");
        }
    }

    @Test
    void unrelatedDatabaseFailureDuringInsertRemainsInternalError() {
        db.execute("CREATE TRIGGER reject_schedule BEFORE INSERT ON chat_subscriptions BEGIN SELECT RAISE(ABORT, 'unavailable'); END");
        try {
            create(ALICE, "@valid_chat", 24).expectStatus().is5xxServerError();
            assertThat(subscriptions.count()).isZero();
        } finally {
            db.execute("DROP TRIGGER reject_schedule");
        }
    }

    @Test
    void createAndResumeReportSameLimitAndPreservePausedSchedule() {
        add(1, ACTIVE);
        long paused = add(1, PAUSED);
        create(ALICE, "@valid_chat", 24).expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.code").isEqualTo("SCHEDULE_LIMIT");
        session(ALICE).patch().uri(API + "/" + paused + "/resume").exchange().expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.code").isEqualTo("SCHEDULE_LIMIT");
        assertThat(subscriptions.count()).isEqualTo(2);
        assertThat(subscriptions.findById(paused).orElseThrow().getStatus()).isEqualTo(PAUSED);
    }

    @Test
    void ownerAndBoundUserCanPauseResumeAndDelete() {
        checkLifecycle(ADMIN, 2);
        checkLifecycle(ALICE, 1);
    }

    private void checkLifecycle(DashboardUserDetails actor, long owner) {
        var id = add(owner, ACTIVE);
        var client = session(actor);
        client.patch().uri(API + "/" + id + "/pause").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.id").isEqualTo((int) id).jsonPath("$.status").isEqualTo("PAUSED");
        assertThat(subscriptions.findById(id).orElseThrow().getStatus()).isEqualTo(PAUSED);
        client.patch().uri(API + "/" + id + "/resume").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.id").isEqualTo((int) id).jsonPath("$.status").isEqualTo("ACTIVE");
        assertThat(subscriptions.findById(id).orElseThrow().getStatus()).isEqualTo(ACTIVE);
        client.delete().uri(API + "/" + id).exchange().expectStatus().isNoContent();
        assertThat(subscriptions.existsById(id)).isFalse();
    }

    @Test
    void archivedScheduleMustBeExplicitlyRestored() {
        var id = archive();
        session(ALICE).patch().uri(API + "/" + id + "/resume").exchange().expectStatus().isEqualTo(409);
        session(ADMIN).patch().uri(API + "/" + id + "/pause").exchange().expectStatus().isEqualTo(409);
        assertThat(subscriptions.findById(id).orElseThrow().getStatus()).isEqualTo(ARCHIVED);
    }

    @Test
    void foreignAndAbsentSchedulesAreIndistinguishable() {
        var id = add(2, ACTIVE);
        var browser = session(ALICE);
        for (long target : new long[] {id, id + 1}) {
            browser.patch().uri(API + "/" + target + "/pause").exchange().expectStatus().isNotFound();
            browser.patch().uri(API + "/" + target + "/resume").exchange().expectStatus().isNotFound();
            browser.delete().uri(API + "/" + target).exchange().expectStatus().isNotFound();
        }
        assertThat(subscriptions.findById(id).orElseThrow().getStatus()).isEqualTo(ACTIVE);
    }

    @Test
    void deletionBetweenAuthorizationAndMutationMapsToNotFound() {
        long id = add(1, ACTIVE);
        var visible = controller.get(ALICE, id);
        service.delete(id);
        var pause = assertThrows(ResponseStatusException.class,
                () -> SubscriptionController.mutate(() -> service.pause(visible.id())));
        var resume = assertThrows(ResponseStatusException.class,
                () -> SubscriptionController.mutate(() -> service.resume(visible.id())));
        var delete = assertThrows(ResponseStatusException.class,
                () -> SubscriptionController.mutate(() -> {
                    service.delete(visible.id());
                    return null;
                }));
        assertThat(pause.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(resume.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(subscriptions.count()).isZero();
    }
}
