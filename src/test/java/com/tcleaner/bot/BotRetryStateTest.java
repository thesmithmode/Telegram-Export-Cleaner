package com.tcleaner.bot;

import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.objects.ApiResponse;
import org.telegram.telegrambots.meta.api.objects.ResponseParameters;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BotRetryStateTest {
    private final SendMessage message = SendMessage.builder().chatId("42").text("fixture").build();

    @Test
    void definitiveRateLimitAllowsExactlyOneRetry() {
        var state = new BotRetryState(message, true);
        assertThat(state.retryAfter(failure(429, 1, true))).isEqualTo(Duration.ofSeconds(1));
        assertThat(state.retryAfter(failure(429, 1, true))).isNull();
    }

    @Test
    void terminalAndInteractiveMessagesHaveDifferentDelayLimits() {
        assertThat(new BotRetryState(message, true).retryAfter(failure(429, 6, true)))
                .isEqualTo(Duration.ofSeconds(6));
        assertThat(new BotRetryState(message, false).retryAfter(failure(429, 6, true))).isNull();
        for (Integer delay : new Integer[] {null, -1, 0, 61}) {
            assertThat(new BotRetryState(message, true).retryAfter(failure(429, delay, true))).isNull();
        }
    }

    @Test
    void missingParametersOtherStatusesAndCallbacksNeverRetry() {
        assertThat(new BotRetryState(message, true).retryAfter(failure(429, null, false))).isNull();
        assertThat(new BotRetryState(message, true).retryAfter(failure(503, 1, true))).isNull();
        var callback = AnswerCallbackQuery.builder().callbackQueryId("fixture").build();
        assertThat(new BotRetryState(callback, true).retryAfter(failure(429, 1, true))).isNull();
    }

    @Test
    void interactiveCheckoutRetriesOneExplicitPositiveDelayWithinBudget() {
        var checkout = org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery.builder()
                .preCheckoutQueryId("query").ok(true).build();
        var state = new BotInteractiveRetryState(checkout);
        assertThat(state.retryAfter(failure(429, 1, true), Duration.ofSeconds(10)))
                .isEqualTo(Duration.ofSeconds(1));
        assertThat(state.retryAfter(failure(429, 1, true), Duration.ofSeconds(9))).isNull();
        for (int status : new int[] {400, 429, 503}) {
            assertThat(new BotInteractiveRetryState(checkout)
                    .retryAfter(failure(status, null, false), Duration.ofSeconds(10))).isNull();
        }
        for (Integer delay : new Integer[] {null, -1, 0, 3}) {
            assertThat(new BotInteractiveRetryState(checkout)
                    .retryAfter(failure(429, delay, true), Duration.ofSeconds(10))).isNull();
        }
        assertThat(new BotInteractiveRetryState(checkout)
                .retryAfter(failure(429, 1, true), Duration.ofMillis(2800))).isNull();
    }

    @Test
    void interactiveInvoiceLinkRejectsDelaysAboveFiveSeconds() {
        var link = org.telegram.telegrambots.meta.api.methods.invoices.CreateInvoiceLink.builder()
                .title("title").description("description").payload("payload")
                .providerToken("").currency("XTR")
                .price(new org.telegram.telegrambots.meta.api.objects.payments.LabeledPrice("fixture", 1)).build();
        var state = new BotInteractiveRetryState(link);
        var rejected = failure(429, 6, true);
        assertSame(rejected, assertThrows(TelegramApiRequestException.class,
                () -> state.requireRetry(rejected, Duration.ofSeconds(10))));
    }

    @Test
    void interactiveRetryPropagatesTheSecondRejectionUnchanged() throws Exception {
        for (int status : new int[] {429, 502}) {
            var request = org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery.builder()
                    .preCheckoutQueryId("query").ok(true).build();
            var state = new BotInteractiveRetryState(request);
            assertThat(state.requireRetry(failure(429, 1, true), Duration.ofSeconds(10)))
                    .isEqualTo(Duration.ofSeconds(1));
            var second = failure(status, 1, true);
            assertSame(second, assertThrows(TelegramApiRequestException.class,
                    () -> state.requireRetry(second, Duration.ofSeconds(9))));
        }
    }

    @Test
    void interruptionStopsTheRetryAndPreservesTheOriginalRejection() {
        var rejected = failure(429, 1, true);
        var regular = new BotRetryState(message, false);
        assertThat(regular.retryAfter(rejected)).isEqualTo(Duration.ofSeconds(1));
        var state = new BotInteractiveRetryState(org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery
                .builder().preCheckoutQueryId("query").ok(true).build());
        try {
            Duration delay = state.requireRetry(rejected, Duration.ofSeconds(10));
            Thread.currentThread().interrupt();
            assertSame(rejected, assertThrows(TelegramApiRequestException.class,
                    () -> BotMessenger.waitForRetry(delay, rejected)));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } catch (TelegramApiRequestException unexpected) {
            throw new AssertionError(unexpected);
        } finally {
            Thread.interrupted();
        }
    }

    private TelegramApiRequestException failure(int code, Integer delay, boolean hasParameters) {
        var parameters = hasParameters ? new ResponseParameters(null, delay) : null;
        return new TelegramApiRequestException("failed", new ApiResponse<>(false, code, null, parameters, null));
    }
}
