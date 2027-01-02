package com.tcleaner.bot;

import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.objects.ApiResponse;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;

import static org.assertj.core.api.Assertions.assertThat;

class BotSendOutcomeTest {
    @Test
    void deliveryAndTelegramRejectionsHaveDistinctOutcomes() {
        assertThat(BotSendOutcome.delivery(new Message())).isEqualTo(BotMessenger.SendOutcome.DELIVERED);
        assertThat(BotSendOutcome.delivery(null)).isEqualTo(BotMessenger.SendOutcome.RETRYABLE_FAILURE);
        assertThat(BotSendOutcome.failure(request(429))).isEqualTo(BotMessenger.SendOutcome.RETRYABLE_FAILURE);
        assertThat(BotSendOutcome.failure(request(400))).isEqualTo(BotMessenger.SendOutcome.PERMANENT_FAILURE);
        assertThat(BotSendOutcome.failure(request(401))).isEqualTo(BotMessenger.SendOutcome.PERMANENT_FAILURE);
        assertThat(BotSendOutcome.failure(request(null))).isEqualTo(BotMessenger.SendOutcome.RETRYABLE_FAILURE);
        assertThat(BotSendOutcome.failure(request(403))).isEqualTo(BotMessenger.SendOutcome.RECIPIENT_UNREACHABLE);
        assertThat(BotSendOutcome.failure(request(302))).isEqualTo(BotMessenger.SendOutcome.RETRYABLE_FAILURE);
        assertThat(BotSendOutcome.failure(request(503))).isEqualTo(BotMessenger.SendOutcome.RETRYABLE_FAILURE);
        assertThat(BotSendOutcome.failure(new TelegramApiException("network down")))
                .isEqualTo(BotMessenger.SendOutcome.RETRYABLE_FAILURE);
    }

    @Test
    void trySendSucceedsOnlyForDeliveredOutcome() {
        assertThat(BotSendOutcome.isDelivered(BotMessenger.SendOutcome.DELIVERED)).isTrue();
        assertThat(BotSendOutcome.isDelivered(BotMessenger.SendOutcome.RETRYABLE_FAILURE)).isFalse();
        assertThat(BotSendOutcome.isDelivered(BotMessenger.SendOutcome.PERMANENT_FAILURE)).isFalse();
        assertThat(BotSendOutcome.isDelivered(BotMessenger.SendOutcome.RECIPIENT_UNREACHABLE)).isFalse();
    }

    @Test
    void sensitiveDeliveryRequiresAnAcknowledgedTelegramMessage() {
        assertThat(BotSendOutcome.sensitiveDelivery(null)).isFalse();
        assertThat(BotSendOutcome.sensitiveDelivery(new Message())).isTrue();
    }

    @Test
    void messageIdRequiresAConfirmedResponse() {
        var message = new Message();
        message.setMessageId(31);
        assertThat(BotSendOutcome.messageId(message)).isEqualTo(31);
        message.setMessageId(32);
        assertThat(BotSendOutcome.messageId(message)).isEqualTo(32);
        message.setMessageId(81);
        assertThat(BotSendOutcome.messageId(message)).isEqualTo(81);
        message.setMessageId(12345);
        assertThat(BotSendOutcome.messageId(message)).isEqualTo(12345);
        message.setMessageId(999);
        assertThat(BotSendOutcome.messageId(message)).isPositive();
        assertThat(BotSendOutcome.messageId(null)).isZero();
    }

    @Test
    void announcementsDistinguishRejectedAndUnconfirmedRequests() {
        assertThat(BotSendOutcome.announcementFailure(request(502)))
                .isEqualTo(new BotMessenger.AnnouncementResult("UNKNOWN", 0));
        assertThat(BotSendOutcome.announcementFailure(request(403)))
                .isEqualTo(new BotMessenger.AnnouncementResult("REJECTED", 0));
        for (Integer code : new Integer[] {null, 302, 399}) {
            assertThat(BotSendOutcome.announcementFailure(request(code)))
                    .isEqualTo(new BotMessenger.AnnouncementResult("UNKNOWN", 0));
        }
        assertThat(BotSendOutcome.announcementFailure(request(429)))
                .isEqualTo(new BotMessenger.AnnouncementResult("QUEUED", 60));
    }

    private static TelegramApiRequestException request(Integer code) {
        return new TelegramApiRequestException("request failed",
                new ApiResponse<>(false, code, "request failed", null, null));
    }
}
