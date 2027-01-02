package com.tcleaner.bot;

import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.objects.ApiResponse;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TerminalEditOutcomeTest {
    @Test
    void privateAnswerAcceptsOnlyAlreadyAppliedFailures() {
        var unchanged = new TelegramApiRequestException("failed",
                new ApiResponse<>(false, 400, "Bad Request: message is not modified", null, null));
        assertThat(BotEditFailureClassifier.isAlreadyApplied(unchanged)).isTrue();
        assertThat(BotEditFailureClassifier.isAlreadyApplied(new TelegramApiException("connection lost"))).isFalse();
        assertThat(BotEditFailureClassifier.isAlreadyApplied(new TelegramApiException())).isFalse();
        assertThat(BotEditFailureClassifier.isAlreadyApplied(new IllegalStateException("MESSAGE IS NOT MODIFIED"))).isTrue();
        assertThat(BotEditFailureClassifier.sensitiveEditResult(null)).isTrue();
        assertThat(BotEditFailureClassifier.sensitiveEditResult(unchanged)).isTrue();
        assertThat(BotEditFailureClassifier.sensitiveEditResult(new TelegramApiException("connection lost"))).isFalse();
        assertThat(BotEditFailureClassifier.sensitiveEditResult(new TelegramApiException())).isFalse();
    }
    @Test
    void keyboardCleanupDistinguishesTransientAndPermanentFailuresAndConfirmedMessages() {
        var unchanged = new TelegramApiRequestException("failed",
                new ApiResponse<>(false, 400, "message is not modified", null, null));
        assertThat(BotEditFailureClassifier.cleanupResult(null, new TelegramApiException("temporary"))).isFalse();
        assertThat(BotEditFailureClassifier.cleanupResult(null, unchanged)).isTrue();
        assertThat(BotEditFailureClassifier.cleanupResult(null, null)).isFalse();
        assertThat(BotEditFailureClassifier.cleanupResult(
                new org.telegram.telegrambots.meta.api.objects.message.Message(), null)).isTrue();
    }
    @Test
    void permanentTelegramRejectionAllowsIngestionAndAcknowledgement() {
        var response = new ApiResponse<>(false, 400, "Bad Request: message to edit not found", null, null);
        var failure = new TelegramApiRequestException("editMessageText failed", response);
        var outcome = BotEditFailureClassifier.classify(failure);
        assertThat(outcome).isEqualTo(BotMessenger.EditOutcome.PERMANENT_FAILURE);
        assertThatCode(() -> BotExportStatusNotifier.requireTerminalEdit(outcome)).doesNotThrowAnyException();
    }

    @Test
    void retryableTelegramFailuresRemainPending() {
        var rateLimited = new TelegramApiRequestException("rate limited",
                new ApiResponse<>(false, 429, "Too Many Requests", null, null));
        var unavailable = new TelegramApiException("network unavailable");
        for (var failure : new TelegramApiException[] { rateLimited, unavailable }) {
            var outcome = BotEditFailureClassifier.classify(failure);
            assertThat(outcome).isEqualTo(BotMessenger.EditOutcome.RETRYABLE_FAILURE);
            assertThatThrownBy(() -> BotExportStatusNotifier.requireTerminalEdit(outcome))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Temporary Telegram failure while editing terminal status");
        }
    }

    @Test
    void transientEditRejectionsRemainEligibleForRetry() {
        for (Integer status : new Integer[] {429, 503, 302, null}) {
            var failure = new TelegramApiRequestException("editMessageText failed",
                    new ApiResponse<>(false, status, "temporary failure", null, null));
            assertThat(BotEditFailureClassifier.classify(failure))
                    .isEqualTo(BotMessenger.EditOutcome.RETRYABLE_FAILURE);
        }
        assertThat(BotEditFailureClassifier.classify(new TelegramApiException()))
                .isEqualTo(BotMessenger.EditOutcome.RETRYABLE_FAILURE);
    }

    @Test
    void alreadyModifiedResponseIsSuccessful() {
        var failure = new TelegramApiRequestException("message is not modified",
                new ApiResponse<>(false, 400, "Bad Request: message is not modified", null, null));
        assertThat(BotEditFailureClassifier.classify(failure)).isEqualTo(BotMessenger.EditOutcome.UPDATED);
        assertThat(BotEditFailureClassifier.classify(new TelegramApiException("Bad Request: message is not modified")))
                .isEqualTo(BotMessenger.EditOutcome.UPDATED);
    }
}
