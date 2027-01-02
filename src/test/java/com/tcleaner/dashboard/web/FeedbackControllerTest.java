package com.tcleaner.dashboard.web;

import com.tcleaner.bot.SupportMessages;
import com.tcleaner.dashboard.DashboardHttp;
import com.tcleaner.dashboard.DashboardHttpTest;
import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.FeedbackFixture;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.service.FeedbackService.Result;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DashboardHttpTest
@Import(FeedbackFixture.OfflineTelegram.class)
class FeedbackControllerTest extends FeedbackFixture {
    private static final String URL = "/dashboard/api/me/feedback";
    private static final DashboardUserDetails ALICE = DashboardTestUsers.user("alice", 42L);
    @RegisterExtension final DashboardHttp http = new DashboardHttp();

    private void post(DashboardUserDetails user, String text, int status) {
        http.controllers().withCsrf(user).post().uri(URL).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("message", text)).exchange().expectStatus().isEqualTo(status);
    }

    @Test
    void successfulSubmissionHasNoResponseBodyAndSelfFeedbackIsForbidden() {
        var accepted = FeedbackController.response(Result.SENT);
        assertThat(accepted.getStatusCode().value()).isEqualTo(204);
        assertThat(accepted.getBody()).isNull();
        assertThatThrownBy(() -> FeedbackController.response(Result.FORBIDDEN))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(403));
    }

    @Test
    void validationRejectsBlanksAndOversizeBeforeArchiving() {
        post(ALICE, "   ", 400);
        post(ALICE, "a".repeat(2001), 400);
        assertThat(history.history(42, Long.MAX_VALUE)).isEmpty();
        assertThat(limiter.get(42L)).isNull();
    }

    @Test
    void bindingIsRequiredForUserAndAdmin() {
        post(DashboardTestUsers.unboundUser(), "hi", 401);
        http.withCsrf(DashboardTestUsers.admin()).post().uri(URL).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("message", "hi")).exchange().expectStatus().isUnauthorized();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM support_messages", Long.class)).isZero();
    }

    @Test
    void transportRequiresAdminSessionAndCsrfToken() {
        http.withCsrf(null).post().uri(URL).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("message", "hi")).exchange().expectStatus().is3xxRedirection();
        http.withCsrf(ALICE).post().uri(URL).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("message", "hi")).exchange().expectStatus().isForbidden();
        http.as(DashboardTestUsers.admin()).post().uri(URL).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("message", "hi")).exchange().expectStatus().isForbidden();
        assertThat(history.history(42, Long.MAX_VALUE)).isEmpty();
    }

    @Test
    void occupiedSlotReturns429WithoutWritingAnotherMessage() {
        limiter.put(42L, Boolean.TRUE);
        post(ALICE, "duplicate", 429);
        assertThat(history.history(42, Long.MAX_VALUE)).isEmpty();
        assertThat(limiter.get(42L, Boolean.class)).isTrue();
    }

    @Test
    void blockingAndUnblockingAffectsTheNextRequest() {
        assertThat(feedback.moderate(999L, 999L, 42L, true)).isTrue();
        post(ALICE, "blocked", 403);
        assertThat(history.history(42, Long.MAX_VALUE)).isEmpty();
        assertThat(feedback.moderate(999L, 999L, 42L, false)).isTrue();
        post(ALICE, "allowed", 503);
        assertThat(history.history(42, Long.MAX_VALUE)).extracting(SupportMessages.Entry::text)
                .containsExactly("allowed");
    }

    @Test
    void failedDeliveryReturns503AndAllowsImmediateRetryAtTheSizeLimit() {
        String max = "a".repeat(2000);
        post(ALICE, "first", 503);
        post(ALICE, max, 503);
        assertThat(history.history(42, Long.MAX_VALUE)).extracting(SupportMessages.Entry::text)
                .containsExactly(max, "first");
        assertThat(limiter.get(42L)).isNull();
    }
}
