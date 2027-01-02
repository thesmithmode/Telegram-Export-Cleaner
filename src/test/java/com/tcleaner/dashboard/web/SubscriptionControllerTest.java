package com.tcleaner.dashboard.web;

import com.tcleaner.dashboard.DashboardHttpTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;

import static com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE;
import static com.tcleaner.dashboard.domain.SubscriptionStatus.ARCHIVED;
import static com.tcleaner.dashboard.domain.SubscriptionStatus.PAUSED;
import static org.assertj.core.api.Assertions.assertThat;

@DashboardHttpTest
class SubscriptionControllerTest extends SubscriptionHttpFixture {
    @Test
    void onlyVerifiedOwnerCanUseArchiveTransport() {
        var id = archive();
        http.as(ALICE).get().uri(API + "?page=0&status=ARCHIVED").exchange()
                .expectStatus().isForbidden();
        http.withCsrf(ALICE).patch().uri(API + "/" + id + "/restore")
                .contentType(MediaType.APPLICATION_JSON).body("{\"version\":\"" + REVISION + "\"}")
                .exchange().expectStatus().isForbidden();
        var saved = subscriptions.findById(id).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(ARCHIVED);
        assertThat(saved.getVersion()).isEqualTo(REVISION);
    }

    @Test
    void archivePreservesExactRevisionAboveJavascriptIntegerRange() {
        archive();
        http.as(ADMIN).get().uri(API + "?page=0&status=ARCHIVED").exchange()
                .expectStatus().isOk().expectBody()
                .jsonPath("$.counts.ALL").isEqualTo(1)
                .jsonPath("$.content[0].status").isEqualTo("ARCHIVED")
                .jsonPath("$.content[0].version").isEqualTo("9007199254740993");
    }

    @Test
    void scopeAndFilterAreAppliedBeforePaginationAndCounting() {
        addMany(1, ARCHIVED, 4);
        addMany(1, PAUSED, 3);
        addMany(1, ACTIVE, 2);
        add(2, ARCHIVED);
        http.controllers().as(ALICE).get().uri(API + "?page=0&size=1&status=ARCHIVED&userId=2").exchange()
                .expectStatus().isOk().expectBody()
                .jsonPath("$.counts.ALL").isEqualTo(9)
                .jsonPath("$.counts.ARCHIVED").isEqualTo(4)
                .jsonPath("$.counts.ACTIVE").isEqualTo(2)
                .jsonPath("$.counts.PAUSED").isEqualTo(3)
                .jsonPath("$.totalPages").isEqualTo(4)
                .jsonPath("$.content.length()").isEqualTo(1)
                .jsonPath("$.content[0].botUserId").isEqualTo(1)
                .jsonPath("$.content[0].status").isEqualTo("ARCHIVED");
    }

    @Test
    void userListIgnoresOtherUserIdAndDoesNotRevealForeignSchedule() {
        var own = add(1, ACTIVE);
        var other = add(2, ACTIVE);
        var browser = http.controllers().as(ALICE);
        browser.get().uri(API + "?userId=2").exchange().expectStatus().isOk()
                .expectHeader().contentType(MediaType.APPLICATION_JSON).expectBody()
                .jsonPath("$.length()").isEqualTo(1)
                .jsonPath("$[0].id").isEqualTo((int) own)
                .jsonPath("$[0].botUserId").isEqualTo(1);
        browser.get().uri(API + "/" + other).exchange().expectStatus().isNotFound();
        browser.get().uri(API + "/" + own).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.id").isEqualTo((int) own)
                .jsonPath("$.chatDisplay").isEqualTo("My Chat (100)");
    }

    @Test
    void ownerSeesAllOrOnlySelectedUserAndRejectsMissingSchedule() {
        var browser = http.as(ADMIN);
        browser.get().uri(API).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(0);
        add(1, ACTIVE);
        add(2, PAUSED);
        browser.get().uri(API).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(2);
        browser.get().uri(API + "?userId=2").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.length()").isEqualTo(1)
                .jsonPath("$[0].botUserId").isEqualTo(2);
        browser.get().uri(API + "/9999").exchange().expectStatus().isNotFound();
    }

    @Test
    void unboundAccountHasNoList() {
        http.controllers().as(UNBOUND).get().uri(API).exchange().expectStatus().isUnauthorized();
    }

    @Test
    void displayUsesUsernameThenNameThenId() {
        add(1, ACTIVE);
        var admin = http.as(ADMIN);
        admin.get().uri(API).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].chatDisplay").isEqualTo("My Chat (100)")
                .jsonPath("$[0].userDisplay").isEqualTo("@alice");
        db.update("UPDATE bot_users SET username=NULL WHERE bot_user_id=1");
        admin.get().uri(API).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].userDisplay").isEqualTo("Alice Smith");
        db.update("UPDATE bot_users SET display_name=NULL WHERE bot_user_id=1");
        admin.get().uri(API).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].userDisplay").isEqualTo("1");
    }

    @Test
    void displayOfAnOldSnapshotFallsBackToIdAfterChatDisappears() {
        var snapshot = subscriptions.findById(add(1, PAUSED)).orElseThrow();
        subscriptions.deleteById(snapshot.getId());
        chats.deleteById(chat.getId());
        assertThat(controller.describe(snapshot).chatDisplay()).isEqualTo(chat.getId().toString());
    }

    @Test
    void legacyChatDisplayNeverLeaksAnotherUsersNote() {
        chat.setCanonicalChatId("valid_chat");
        chat.setChatIdRaw("note-A https://t.me/valid_chat/371");
        chat.setTopicId(371);
        chats.save(chat);
        long id = add(1, ACTIVE);
        http.controllers().as(ALICE).get().uri(API + "/" + id).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.chatDisplay").isEqualTo("My Chat (@valid_chat/371)");
    }

    @Test
    void ownerCanReadBeyondFiveHundredRows() {
        long first = add(2, PAUSED);
        addMany(2, PAUSED, 500);
        http.as(ADMIN).get().uri(API + "?page=1&size=500").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.content.length()").isEqualTo(1)
                .jsonPath("$.content[0].id").isEqualTo((int) first)
                .jsonPath("$.totalPages").isEqualTo(2)
                .jsonPath("$.totalElements").isEqualTo(501)
                .jsonPath("$.number").isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"page=-1", "page=2147483647", "page=0&status=UNKNOWN"})
    void badOffsetsAndFiltersAreRejected(String query) {
        http.as(ADMIN).get().uri(API + "?" + query).exchange().expectStatus().isBadRequest();
    }

    @Test
    void pagedUserScopeAndPageSizeAreEnforced() {
        db.update("UPDATE recap_plans SET schedule_limit=5 WHERE id='free'");
        addMany(1, PAUSED, 498);
        addMany(1, ACTIVE, 3);
        add(2, ACTIVE);
        http.controllers().as(ALICE).get().uri(API + "?page=0&size=2000&userId=2").exchange()
                .expectStatus().isOk().expectBody()
                .jsonPath("$.content.length()").isEqualTo(500)
                .jsonPath("$.content[0].botUserId").isEqualTo(1)
                .jsonPath("$.totalElements").isEqualTo(501)
                .jsonPath("$.activeCount").isEqualTo(3)
                .jsonPath("$.scheduleLimit").isEqualTo(5)
                .jsonPath("$.scheduleUnlimited").isEqualTo(false);
    }

    @Test
    void unlimitedAccountAndAllUsersHaveDifferentQuotaMetadata() {
        db.update("INSERT INTO export_premium(owner,actor,god_mode,history_access) VALUES(1,'test',1,0)");
        http.controllers().as(ALICE).get().uri(API + "?page=0").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.scheduleUnlimited").isEqualTo(true)
                .jsonPath("$.scheduleLimit").doesNotExist();
        http.as(ADMIN).get().uri(API + "?page=0").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.scheduleUnlimited").doesNotExist().jsonPath("$.scheduleLimit").doesNotExist();
    }
}
