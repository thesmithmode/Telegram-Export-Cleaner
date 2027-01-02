package com.tcleaner.bot;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.DeleteMessage;
import org.telegram.telegrambots.meta.api.methods.commands.SetMyCommands;
import org.telegram.telegrambots.meta.api.methods.groupadministration.GetChat;
import org.telegram.telegrambots.meta.api.methods.menubutton.SetChatMenuButton;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.invoices.CreateInvoiceLink;
import org.telegram.telegrambots.meta.api.methods.invoices.SendInvoice;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.ApiResponse;
import org.telegram.telegrambots.meta.api.objects.chat.ChatFullInfo;
import org.telegram.telegrambots.meta.api.objects.commands.BotCommand;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("BotMessenger")
class BotMessengerTest {

    @Mock
    private TelegramClient mockTelegramClient;

    private BotMessenger botMessenger;

    private void setupMessenger() {
        botMessenger = new BotMessenger(mockTelegramClient, "synthetic");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void blockedRedisCannotHoldCheckoutOrRetryPastAdmissionDeadline(boolean retry) throws Exception {
        var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var slots = new java.util.concurrent.atomic.AtomicInteger();
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                eq(List.of("{tec-bot-api}:global")))).thenAnswer(invocation -> {
            if (retry && slots.getAndIncrement() == 0) return 0L;
            entered.countDown();
            release.await(8, TimeUnit.SECONDS);
            return 0L;
        });
        if (retry) {
            var limited = telegramRequestExceptionWithRetry(429, 1);
            when(mockTelegramClient.execute(any(AnswerPreCheckoutQuery.class)))
                    .thenThrow(limited);
        }
        var outbound = new BotMessenger(mockTelegramClient, "synthetic", redis);
        var budget = Duration.ofMillis(retry ? 4000 : 3000);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var result = pool.submit(() -> assertThrows(TelegramApiException.class,
                    () -> outbound.executeInteractive(checkoutAnswer(), budget)));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                result.get(2, TimeUnit.SECONDS);
            } finally { release.countDown(); }
        }
        verify(mockTelegramClient, times(retry ? 1 : 0)).execute(any(AnswerPreCheckoutQuery.class));
    }

    @Test
    void blockedDnsCannotHoldCheckoutOrSendAfterExpiry() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var http = new okhttp3.OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
                .eventListener(new okhttp3.EventListener() {
                    @Override public void callFailed(okhttp3.Call call, java.io.IOException error) {
                        finished.countDown();
                    }
                    @Override public void requestHeadersStart(okhttp3.Call call) { requests.incrementAndGet(); }
                }).dns(host -> {
                    entered.countDown();
                    try { release.await(8, TimeUnit.SECONDS); }
                    catch (InterruptedException interrupted) { throw new java.net.UnknownHostException(); }
                    return List.of(java.net.InetAddress.getByName("127.0.0.1"));
                }).build();
        var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "synthetic.invalid", 12345, false);
        var outbound = new BotMessenger(new DeadlineTelegramClient(http, "synthetic", url), "synthetic");
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var result = pool.submit(() -> assertThrows(TelegramApiException.class,
                    () -> outbound.executeInteractive(checkoutAnswer(), Duration.ofMillis(2500))));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                result.get(3500, TimeUnit.MILLISECONDS);
            } finally { release.countDown(); }
        }
        assertTrue(finished.await(3, TimeUnit.SECONDS));
        assertEquals(0, requests.get());
    }

    @Test
    void expiredDeadlineDoesNotEvenEnqueueHttpRequest() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var http = new okhttp3.OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
            @Override public void callStart(okhttp3.Call call) { calls.incrementAndGet(); }
        }).build();
        var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var client = new DeadlineTelegramClient(http, "synthetic", url);
        assertThrows(TelegramApiException.class, () -> client.executeWithin(checkoutAnswer(), System.nanoTime() - 1));
        assertEquals(0, calls.get());
    }

    @Test
    void unexpectedSlotFailureRetainsCauseAndDoesNotSend() {
        var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        var failure = new IllegalStateException("slot script failed");
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                eq(List.of("{tec-bot-api}:global")))).thenThrow(failure);
        var outbound = new BotMessenger(mockTelegramClient, "synthetic", redis);
        var error = assertThrows(TelegramApiException.class,
                () -> outbound.executeInteractive(checkoutAnswer(), Duration.ofSeconds(10)));
        assertSame(failure, error.getCause());
        org.mockito.Mockito.verifyNoInteractions(mockTelegramClient);
    }

    @Test
    void interruptedWaitCancelsPendingOperationAndKeepsInterrupt() {
        var pending = new java.util.concurrent.CompletableFuture<Boolean>();
        Thread.currentThread().interrupt();
        try {
            assertThrows(TelegramApiException.class,
                    () -> DeadlineTelegramClient.awaitUntil(pending, System.nanoTime() + TimeUnit.SECONDS.toNanos(1)));
            assertTrue(Thread.currentThread().isInterrupted());
            assertTrue(pending.isCancelled());
        } finally { Thread.interrupted(); }
    }

    @Test
    void realClientStopsSlowPreCheckoutWithinBudgetWithoutReplaying() throws Exception {
        try (var listener = new java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"));
             var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var accepted = pool.submit(listener::accept);
            var requests = new java.util.concurrent.atomic.AtomicInteger();
            var http = new okhttp3.OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
                @Override public void requestHeadersStart(okhttp3.Call call) { requests.incrementAndGet(); }
            }).build();
            var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", listener.getLocalPort(), false);
            var outbound = new BotMessenger(new DeadlineTelegramClient(http, "synthetic", url), "synthetic");
            long started = System.nanoTime();
            assertThrows(TelegramApiException.class,
                    () -> outbound.executeInteractive(checkoutAnswer(), Duration.ofMillis(2500)));
            assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofMillis(3500)) < 0);
            try (var connection = accepted.get(1, TimeUnit.SECONDS)) {
                assertEquals(1, requests.get());
            }
        }
    }

    @Test
    void interactiveRequestDoesNotWaitBehindOccupiedHttpDispatcher() throws Exception {
        try (var listener = new java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"));
             var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var dispatcher = new okhttp3.Dispatcher();
            dispatcher.setMaxRequests(1);
            var interactiveStarted = new CountDownLatch(1);
            var http = new okhttp3.OkHttpClient.Builder().dispatcher(dispatcher)
                    .eventListener(new okhttp3.EventListener() {
                        @Override public void requestHeadersStart(okhttp3.Call call) {
                            if (!call.request().url().encodedPath().equals("/held")) interactiveStarted.countDown();
                        }
                    }).build();
            String base = "http://127.0.0.1:" + listener.getLocalPort();
            var held = http.newCall(new okhttp3.Request.Builder().url(base + "/held").build());
            held.enqueue(new okhttp3.Callback() {
                public void onFailure(okhttp3.Call call, java.io.IOException error) { }
                public void onResponse(okhttp3.Call call, okhttp3.Response response) { response.close(); }
            });
            try (var connection = listener.accept()) {
                var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", listener.getLocalPort(), false);
                var outbound = new BotMessenger(new DeadlineTelegramClient(http, "synthetic", url), "synthetic");
                var result = pool.submit(() -> assertThrows(TelegramApiException.class,
                        () -> outbound.executeInteractive(checkoutAnswer(), Duration.ofMillis(2500))));
                assertTrue(interactiveStarted.await(2, TimeUnit.SECONDS));
                result.get(4, TimeUnit.SECONDS);
            } finally {
                held.cancel();
                dispatcher.executorService().shutdownNow();
            }
        }
    }

    private static AnswerPreCheckoutQuery checkoutAnswer() {
        return AnswerPreCheckoutQuery.builder().preCheckoutQueryId("query").ok(true).build();
    }

    @Test
    void preCheckoutKeepsOriginal429WhenRetrySlotIsTooLate() throws TelegramApiException {
        var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                eq(List.of("{tec-bot-api}:global")))).thenReturn(0L, 15_000L);
        var outbound = new BotMessenger(mockTelegramClient, "synthetic", redis);
        var answer = checkoutAnswer();
        var limited = telegramRequestExceptionWithRetry(429, 1);
        when(mockTelegramClient.execute(answer)).thenThrow(limited);

        assertSame(limited, assertThrows(TelegramApiRequestException.class,
                () -> outbound.executeInteractive(answer, Duration.ofSeconds(10))));
        verify(redis, times(2)).execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                eq(List.of("{tec-bot-api}:global")));
        verify(mockTelegramClient).execute(answer);
    }



    @Test
    void preCheckoutRetriesOnlyAnExplicit429WhileBudgetRemains() throws Exception {
        setupMessenger();
        var limited = telegramRequestExceptionWithRetry(429, 1);
        when(mockTelegramClient.execute(any(org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery.class)))
                .thenThrow(limited).thenReturn(true);
        var answer = org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery.builder()
                .preCheckoutQueryId("query").ok(true).build();
        assertTrue(botMessenger.executeInteractive(answer, java.time.Duration.ofSeconds(10)));
        verify(mockTelegramClient, times(2)).execute(any(org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery.class));
    }

    @Test
    void interactiveInvoicesUseChatLimiterAndLinksAndPreCheckoutUseGlobalLimiter() throws Exception {
        var redis = org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        var globalKey = List.of("{tec-bot-api}:global");
        var invoiceKeys = List.of("{tec-bot-api}:global", "{tec-bot-api}:chat:42");
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                org.mockito.ArgumentMatchers.eq(invoiceKeys))).thenReturn(0L);
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                org.mockito.ArgumentMatchers.eq(globalKey))).thenReturn(0L, 0L);
        var outbound = new BotMessenger(mockTelegramClient, "synthetic", redis);
        when(mockTelegramClient.execute(any(SendInvoice.class))).thenReturn(new Message());
        when(mockTelegramClient.execute(any(CreateInvoiceLink.class))).thenReturn("https://t.me/invoice");
        when(mockTelegramClient.execute(any(org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery.class)))
                .thenReturn(true);

        var invoice = SendInvoice.builder().chatId("42").title("title").description("description")
                .payload("payload").currency("XTR").providerToken("")
                .price(org.telegram.telegrambots.meta.api.objects.payments.LabeledPrice.builder()
                        .label("fixture").amount(1).build()).build();
        var link = CreateInvoiceLink.builder().title("title").description("description").payload("payload")
                .providerToken("").currency("XTR").price(new org.telegram.telegrambots.meta.api.objects.payments.LabeledPrice(
                        "fixture", 1)).build();
        var answer = org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery.builder()
                .preCheckoutQueryId("query").ok(true).build();
        outbound.executeInteractive(invoice, java.time.Duration.ofSeconds(3));
        outbound.executeInteractive(link, java.time.Duration.ofSeconds(3));
        outbound.executeInteractive(answer, java.time.Duration.ofSeconds(3));

        verify(redis).execute(any(org.springframework.data.redis.core.script.RedisScript.class), eq(invoiceKeys));
        verify(redis, times(2)).execute(any(org.springframework.data.redis.core.script.RedisScript.class), eq(globalKey));
        verify(mockTelegramClient).execute(any(SendInvoice.class));
        verify(mockTelegramClient).execute(any(CreateInvoiceLink.class));
        verify(mockTelegramClient).execute(any(org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery.class));
    }

    @Test
    void preCheckoutAdmissionKeepsNetworkMarginInsideRemainingWindow() throws Exception {
        var redis = org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                org.mockito.ArgumentMatchers.eq(List.of("{tec-bot-api}:global")))).thenReturn(600L);
        var outbound = new BotMessenger(mockTelegramClient, "synthetic", redis);
        var answer = org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery.builder()
                .preCheckoutQueryId("query").ok(true).build();
        org.junit.jupiter.api.Assertions.assertThrows(org.telegram.telegrambots.meta.exceptions.TelegramApiException.class,
                () -> outbound.executeInteractive(answer, java.time.Duration.ofMillis(2500)));
        verify(redis).execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                org.mockito.ArgumentMatchers.eq(List.of("{tec-bot-api}:global")));
        org.mockito.Mockito.verifyNoInteractions(mockTelegramClient);
    }

    private static TelegramApiRequestException telegramRequestException(Integer errorCode, String description) {
        var response = new ApiResponse<>(false, errorCode, description, null, null);
        return new TelegramApiRequestException("editMessageText failed", response);
    }

    private static TelegramApiRequestException telegramRequestExceptionWithRetry(Integer errorCode, Integer delay) {
        var parameters = new org.telegram.telegrambots.meta.api.objects.ResponseParameters(null, delay);
        var response = new ApiResponse<>(false, errorCode, null, parameters, null);
        return new TelegramApiRequestException("preCheckout failed", response);
    }









    @Nested
    @DisplayName("getChatInfo()")
    class GetChatInfoTests {

        @Test
        @DisplayName("успешный getChat возвращает ChatFullInfo")
        void shouldReturnChatInfo() throws TelegramApiException {
            setupMessenger();
            ChatFullInfo info = ChatFullInfo.builder()
                    .id(-100123L)
                    .type("supergroup")
                    .userName("public_chat")
                    .title("Public Chat")
                    .build();
            when(mockTelegramClient.execute(any(GetChat.class))).thenReturn(info);

            ChatFullInfo result = botMessenger.getChatInfo("@public_chat");

            assertEquals(info, result);
            ArgumentCaptor<GetChat> captor = ArgumentCaptor.forClass(GetChat.class);
            verify(mockTelegramClient).execute(captor.capture());
            assertEquals("@public_chat", captor.getValue().getChatId());
        }

    }




}
