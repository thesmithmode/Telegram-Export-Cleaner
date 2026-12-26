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
    @ValueSource(ints = {408, 503})
    void telegramHttpLayerDoesNotReplayUnconfirmedPosts(int status) throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                requests.incrementAndGet();
                exchange.getResponseHeaders().add("Retry-After", "0");
                byte[] body = ("{\"ok\":false,\"error_code\":" + status + ",\"description\":\"unknown\"}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", server.getAddress().getPort(), false);
            var outbound = new BotMessenger(new DeadlineTelegramClient(new okhttp3.OkHttpClient(), "synthetic", url), "synthetic");
            assertThrows(TelegramApiException.class, () -> outbound.sendOwnerAlert(
                    SendMessage.builder().chatId("123").text("synthetic").build()));
            int ownerRequests = requests.getAndSet(0);
            assertThrows(TelegramApiException.class, () -> outbound.executeInteractive(checkoutAnswer(), Duration.ofSeconds(5)));
            assertEquals(List.of(1, 1), List.of(ownerRequests, requests.get()));
        } finally { server.stop(0); }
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
                    return List.of(java.net.InetAddress.getLoopbackAddress());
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
    void realClientPreservesExplicitRetryAfterAndOnlyRetriesOnce() throws Exception {
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                requests.incrementAndGet();
                byte[] body = """
                        {"ok":false,"error_code":429,"description":"limited","parameters":{"retry_after":1}}
                        """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(429, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", server.getAddress().getPort(), false);
            var client = new DeadlineTelegramClient(new okhttp3.OkHttpClient(), "synthetic", url);
            var outbound = new BotMessenger(client, "synthetic");
            var failure = assertThrows(TelegramApiRequestException.class,
                    () -> outbound.executeInteractive(checkoutAnswer(), Duration.ofSeconds(10)));
            assertEquals(429, failure.getErrorCode());
            assertEquals(2, requests.get());
        } finally { server.stop(0); }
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
    void invoiceLinkRejectsRetryAfterAboveFiveSeconds() throws TelegramApiException {
        setupMessenger();
        var link = CreateInvoiceLink.builder().title("title").description("description").payload("payload")
                .providerToken("").currency("XTR").price(new org.telegram.telegrambots.meta.api.objects.payments.LabeledPrice(
                        "fixture", 1)).build();
        var rejected = telegramRequestExceptionWithRetry(429, 6);
        when(mockTelegramClient.execute(link)).thenThrow(rejected);
        assertSame(rejected, assertThrows(TelegramApiRequestException.class,
                () -> botMessenger.executeInteractive(link, Duration.ofSeconds(10))));
        verify(mockTelegramClient).execute(link);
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
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            try {
                Thread.sleep(4000);
                byte[] body = "{\"ok\":true,\"result\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (java.io.IOException ignored) {
                // The client may have closed the timed-out request.
            } finally { exchange.close(); }
        });
        server.start();
        try {
            var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", server.getAddress().getPort(), false);
            var client = new DeadlineTelegramClient(new okhttp3.OkHttpClient(), "synthetic", url);
            var outbound = new BotMessenger(client, "synthetic");
            long started = System.nanoTime();
            assertThrows(TelegramApiException.class, () -> outbound.executeInteractive(checkoutAnswer(), Duration.ofMillis(2500)));
            assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofMillis(3500)) < 0);
            assertEquals(1, requests.get());
        } finally { server.stop(0); }
    }

    @Test
    void interactiveRequestDoesNotWaitBehindOccupiedHttpDispatcher() throws Exception {
        var held = new java.util.concurrent.CountDownLatch(1);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var serverPool = java.util.concurrent.Executors.newCachedThreadPool();
        server.setExecutor(serverPool);
        server.createContext("/", exchange -> {
            try {
                if (exchange.getRequestURI().getPath().equals("/held")) {
                    entered.countDown();
                    held.await();
                }
                byte[] body = "{\"ok\":true,\"result\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        });
        server.start();
        var dispatcher = new okhttp3.Dispatcher();
        dispatcher.setMaxRequests(1);
        var http = new okhttp3.OkHttpClient.Builder().dispatcher(dispatcher).build();
        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            http.newCall(new okhttp3.Request.Builder().url(base + "/held").build()).enqueue(new okhttp3.Callback() {
                public void onFailure(okhttp3.Call call, java.io.IOException error) { }
                public void onResponse(okhttp3.Call call, okhttp3.Response response) { response.close(); }
            });
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
            var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", server.getAddress().getPort(), false);
            var outbound = new BotMessenger(new DeadlineTelegramClient(http, "synthetic", url), "synthetic");
            var result = pool.submit(() -> outbound.executeInteractive(checkoutAnswer(), Duration.ofMillis(2500)));
            try { assertTrue(result.get(3, java.util.concurrent.TimeUnit.SECONDS)); }
            finally { held.countDown(); }
        } finally {
            held.countDown();
            server.stop(0);
            serverPool.shutdownNow();
            dispatcher.executorService().shutdownNow();
        }
    }

    @Test
    void announcementsTreatServerErrorsAsUncertainAndClientErrorsAsRejected() throws Exception {
        setupMessenger();
        var serverError = telegramRequestException(502, "bad gateway");
        var forbidden = telegramRequestException(403, "blocked");
        when(mockTelegramClient.execute(any(SendMessage.class)))
                .thenThrow(serverError).thenThrow(forbidden);
        assertEquals("UNKNOWN", botMessenger.announce(42, "fixture").status());
        assertEquals("REJECTED", botMessenger.announce(43, "fixture").status());
        verify(mockTelegramClient, times(2)).execute(any(SendMessage.class));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {302, 399})
    void announcementsKeepUnconfirmedDeliveryUnknown(Integer status) throws TelegramApiException {
        setupMessenger();
        var failure = telegramRequestException(status, "unconfirmed");
        when(mockTelegramClient.execute(any(SendMessage.class))).thenThrow(failure);

        assertEquals(new BotMessenger.AnnouncementResult("UNKNOWN", 0), botMessenger.announce(42, "fixture"));
        verify(mockTelegramClient).execute(any(SendMessage.class));
    }

    private static AnswerPreCheckoutQuery checkoutAnswer() {
        return AnswerPreCheckoutQuery.builder().preCheckoutQueryId("query").ok(true).build();
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 429, 503})
    void preCheckoutDoesNotReplayARejectionWithoutParameters(int status) throws TelegramApiException {
        setupMessenger();
        var answer = checkoutAnswer();
        var failure = telegramRequestException(status, "request failed");
        when(mockTelegramClient.execute(answer)).thenThrow(failure);

        assertSame(failure, assertThrows(TelegramApiRequestException.class,
                () -> botMessenger.executeInteractive(answer, Duration.ofSeconds(10))));
        verify(mockTelegramClient).execute(answer);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {0, -1})
    void preCheckoutRequiresPositiveRetryAfter(Integer delay) throws TelegramApiException {
        setupMessenger();
        var answer = checkoutAnswer();
        var failure = telegramRequestExceptionWithRetry(429, delay);
        when(mockTelegramClient.execute(answer)).thenThrow(failure);

        assertSame(failure, assertThrows(TelegramApiRequestException.class,
                () -> botMessenger.executeInteractive(answer, Duration.ofSeconds(10))));
        verify(mockTelegramClient).execute(answer);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 2})
    void preCheckoutSkipsAdmissionWhenOnlyNetworkMarginRemains(int seconds) {
        var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        var outbound = new BotMessenger(mockTelegramClient, "synthetic", redis);

        assertThrows(TelegramApiException.class,
                () -> outbound.executeInteractive(checkoutAnswer(), Duration.ofSeconds(seconds)));
        org.mockito.Mockito.verifyNoInteractions(redis, mockTelegramClient);
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 502})
    void preCheckoutPropagatesSecondRejectionWithoutAThirdAttempt(int status) throws TelegramApiException {
        setupMessenger();
        var answer = checkoutAnswer();
        var limited = telegramRequestExceptionWithRetry(429, 1);
        var second = telegramRequestException(status, "retry failed");
        when(mockTelegramClient.execute(answer)).thenThrow(limited).thenThrow(second);

        assertSame(second, assertThrows(TelegramApiRequestException.class,
                () -> botMessenger.executeInteractive(answer, Duration.ofSeconds(10))));
        verify(mockTelegramClient, times(2)).execute(answer);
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
    void interruptedPreCheckoutWaitPreservesInterruptAndOriginalRejection() throws TelegramApiException {
        setupMessenger();
        var answer = checkoutAnswer();
        var limited = telegramRequestExceptionWithRetry(429, 1);
        when(mockTelegramClient.execute(answer)).thenAnswer(call -> {
            Thread.currentThread().interrupt();
            throw limited;
        });

        try {
            assertSame(limited, assertThrows(TelegramApiRequestException.class,
                    () -> botMessenger.executeInteractive(answer, Duration.ofSeconds(10))));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        verify(mockTelegramClient).execute(answer);
    }

    @Test
    void preCheckout429RetryCannotOutliveItsRemainingWindow() throws Exception {
        setupMessenger();
        var limited = telegramRequestExceptionWithRetry(429, 1);
        when(mockTelegramClient.execute(any(org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery.class)))
                .thenThrow(limited);
        var answer = org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery.builder()
                .preCheckoutQueryId("query").ok(true).build();
        org.junit.jupiter.api.Assertions.assertThrows(org.telegram.telegrambots.meta.exceptions.TelegramApiException.class,
                () -> botMessenger.executeInteractive(answer, java.time.Duration.ofMillis(2800)));
        verify(mockTelegramClient).execute(any(org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery.class));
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
    void preCheckoutRejectsRateLimitDelayAboveTwoSecondsWithoutRetry() throws Exception {
        setupMessenger();
        var limited = telegramRequestExceptionWithRetry(429, 3);
        when(mockTelegramClient.execute(any(org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery.class)))
                .thenThrow(limited);
        var answer = org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery.builder()
                .preCheckoutQueryId("query").ok(true).build();
        org.junit.jupiter.api.Assertions.assertThrows(org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException.class,
                () -> botMessenger.executeInteractive(answer, java.time.Duration.ofSeconds(10)));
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

    @SuppressWarnings("unchecked")
    private static TelegramApiRequestException telegramRequestException(Integer errorCode, String description) {
        ApiResponse<?> response = mock(ApiResponse.class);
        when(response.getErrorCode()).thenReturn(errorCode);
        when(response.getErrorDescription()).thenReturn(description);
        return new TelegramApiRequestException("editMessageText failed", response);
    }

    @SuppressWarnings("unchecked")
    private static TelegramApiRequestException telegramRequestExceptionWithRetry(Integer errorCode, Integer delay) {
        ApiResponse<?> response = mock(ApiResponse.class);
        var parameters = org.mockito.Mockito.mock(org.telegram.telegrambots.meta.api.objects.ResponseParameters.class);
        when(response.getErrorCode()).thenReturn(errorCode);
        when(response.getParameters()).thenReturn(parameters);
        when(parameters.getRetryAfter()).thenReturn(delay);
        return new TelegramApiRequestException("preCheckout failed", response);
    }

    @Test
    void keyboardCleanupRetriesTransientFailuresAndStopsOnPermanentRejection() throws TelegramApiException {
        setupMessenger();
        var unchanged = telegramRequestException(400, "message is not modified");
        when(mockTelegramClient.execute(any(org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageReplyMarkup.class)))
                .thenThrow(new TelegramApiException("temporary"))
                .thenThrow(unchanged)
                .thenReturn(null)
                .thenReturn(new Message());
        org.junit.jupiter.api.Assertions.assertFalse(botMessenger.removeInlineKeyboard(42, 4));
        assertTrue(botMessenger.removeInlineKeyboard(42, 4));
        org.junit.jupiter.api.Assertions.assertFalse(botMessenger.removeInlineKeyboard(42, 5));
        assertTrue(botMessenger.removeInlineKeyboard(42, 5));
    }

    @Test
    void outgoingMessagesAndEditsShareTheRedisChatSlot() throws TelegramApiException {
        var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        var keys = List.of("{tec-bot-api}:global", "{tec-bot-api}:chat:42");
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                org.mockito.ArgumentMatchers.eq(keys))).thenReturn(1L, 0L, 0L, 0L);
        var outbound = new BotMessenger(mockTelegramClient, "synthetic", redis);
        var message = new Message();
        message.setMessageId(31);
        when(mockTelegramClient.execute(any(SendMessage.class))).thenReturn(message);
        when(mockTelegramClient.execute(any(EditMessageText.class))).thenReturn(message);

        assertEquals(31, outbound.sendGetId(42L, "fixture"));
        assertTrue(outbound.tryEditMessage(42L, 31, "edited", null));
        var sent = org.mockito.ArgumentCaptor.forClass(SendMessage.class);
        var edited = org.mockito.ArgumentCaptor.forClass(EditMessageText.class);
        verify(mockTelegramClient).execute(sent.capture());
        verify(mockTelegramClient).execute(edited.capture());
        assertEquals(Boolean.TRUE, sent.getValue().getDisableWebPagePreview());
        assertEquals(Boolean.TRUE, edited.getValue().getDisableWebPagePreview());
        outbound.awaitBotApiSlot("42");
        verify(redis, times(4)).execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                org.mockito.ArgumentMatchers.eq(keys));
    }

    @Test
    void privateAnswerEditKeepsPlainTextAndTreatsAnAlreadyAppliedEditAsSuccess() throws TelegramApiException {
        setupMessenger();
        var controls = InlineKeyboardMarkup.builder().keyboard(List.of()).build();
        var applied = new Message();
        when(mockTelegramClient.execute(any(EditMessageText.class)))
                .thenReturn(applied)
                .thenThrow(telegramRequestException(400, "Bad Request: message is not modified"))
                .thenThrow(new TelegramApiException("connection lost"))
                .thenThrow(new TelegramApiException());

        assertTrue(botMessenger.tryEditSensitiveText(42, 31, "answer <a>", controls));
        assertTrue(botMessenger.tryEditSensitiveText(42, 31, "answer <a>", controls));
        org.junit.jupiter.api.Assertions.assertFalse(botMessenger.tryEditSensitiveText(42, 31, "answer <a>", controls));
        org.junit.jupiter.api.Assertions.assertFalse(botMessenger.tryEditSensitiveText(42, 31, "answer <a>", controls));
        var edit = ArgumentCaptor.forClass(EditMessageText.class);
        verify(mockTelegramClient, times(4)).execute(edit.capture());
        for (var sent : edit.getAllValues()) {
            assertEquals(31, sent.getMessageId());
            assertEquals("answer <a>", sent.getText());
            assertEquals(controls, sent.getReplyMarkup());
        }
    }

    @Test
    void queueEditsUseDroppableBackgroundAdmission() throws TelegramApiException {
        setupMessenger();
        var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        var keys = List.of("{tec-bot-api}:global", "{tec-bot-api}:chat:42", "{tec-bot-api}:background");
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                org.mockito.ArgumentMatchers.eq(keys), org.mockito.ArgumentMatchers.eq("background")))
                .thenReturn(200L, null, 0L)
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("fixture"));
        var outbound = new BotMessenger(mockTelegramClient, "synthetic", redis);

        outbound.editQueuePosition(42, 3, "busy", null);
        outbound.editQueuePosition(42, 3, "unknown", null);
        outbound.editQueuePosition(42, 3, "admitted", null);
        outbound.editQueuePosition(42, 3, "outage", null);
        verify(mockTelegramClient).execute(any(EditMessageText.class));
        botMessenger.editQueuePosition(42, 3, "standalone", null);
        verify(mockTelegramClient, times(2)).execute(any(EditMessageText.class));
    }

    @Test
    void rateLimiterFailsOpenOnRedisOutageButDoesNotWaitAnUnboundedTime() throws TelegramApiException {
        var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        var keys = List.of("{tec-bot-api}:global");
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                org.mockito.ArgumentMatchers.eq(keys)))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("fixture"))
                .thenReturn(null, 10_000L);
        var outbound = new BotMessenger(mockTelegramClient, "synthetic", redis);

        assertDoesNotThrow(() -> outbound.awaitBotApiSlot(null));
        assertDoesNotThrow(() -> outbound.awaitBotApiSlot(null));
        org.junit.jupiter.api.Assertions.assertThrows(
                TelegramApiException.class, () -> outbound.awaitBotApiSlot(null));
    }

    @Test
    void interruptedSlotWaitPreservesInterruptAndDoesNotSend() {
        var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        var keys = List.of("{tec-bot-api}:global", "{tec-bot-api}:chat:42");
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                org.mockito.ArgumentMatchers.eq(keys))).thenReturn(1L);
        var outbound = new BotMessenger(mockTelegramClient, "synthetic", redis);
        Thread.currentThread().interrupt();
        try {
            org.junit.jupiter.api.Assertions.assertThrows(
                    TelegramApiException.class, () -> outbound.awaitBotApiSlot("42"));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        org.mockito.Mockito.verifyNoInteractions(mockTelegramClient);
    }

    @Test
    void interruptionDuringExplicit429DoesNotReplayTheMessage() throws TelegramApiException {
        setupMessenger();
        var exception = mock(TelegramApiRequestException.class);
        var parameters = mock(org.telegram.telegrambots.meta.api.objects.ResponseParameters.class);
        when(exception.getErrorCode()).thenReturn(429);
        when(exception.getParameters()).thenReturn(parameters);
        when(parameters.getRetryAfter()).thenReturn(1);
        when(mockTelegramClient.execute(any(SendMessage.class))).thenThrow(exception);
        Thread.currentThread().interrupt();
        try {
            assertEquals(0, botMessenger.sendGetId(42L, "interrupted"));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        verify(mockTelegramClient).execute(any(SendMessage.class));
    }

    @Test
    void missing429ParametersDoesNotReplayTheMessage() throws TelegramApiException {
        setupMessenger();
        var exception = mock(TelegramApiRequestException.class);
        when(exception.getErrorCode()).thenReturn(429);
        when(mockTelegramClient.execute(any(SendMessage.class))).thenThrow(exception);
        assertEquals(0, botMessenger.sendGetId(42L, "no delay"));
        verify(mockTelegramClient).execute(any(SendMessage.class));
    }

    @Test
    void retriesAnExplicitShortRateLimit() throws TelegramApiException {
        setupMessenger();
        var exception = mock(TelegramApiRequestException.class);
        var parameters = mock(org.telegram.telegrambots.meta.api.objects.ResponseParameters.class);
        when(exception.getErrorCode()).thenReturn(429);
        when(exception.getParameters()).thenReturn(parameters);
        when(parameters.getRetryAfter()).thenReturn(1);
        var message = new Message();
        message.setMessageId(31);
        when(mockTelegramClient.execute(any(SendMessage.class))).thenThrow(exception).thenReturn(message);

        assertEquals(31, botMessenger.sendGetId(42L, "retry"));
        verify(mockTelegramClient, times(2)).execute(any(SendMessage.class));
    }

    @Test
    void retriesATerminalMessageWithRetryAfterAboveFiveSeconds() throws TelegramApiException {
        setupMessenger();
        var exception = mock(TelegramApiRequestException.class);
        var parameters = mock(org.telegram.telegrambots.meta.api.objects.ResponseParameters.class);
        when(exception.getErrorCode()).thenReturn(429);
        when(exception.getParameters()).thenReturn(parameters);
        when(parameters.getRetryAfter()).thenReturn(6);
        var message = new Message();
        message.setMessageId(32);
        when(mockTelegramClient.execute(any(SendMessage.class))).thenThrow(exception).thenReturn(message);

        assertEquals(32, botMessenger.sendGetId(42L, "retry after 6 seconds"));
        verify(mockTelegramClient, times(2)).execute(any(SendMessage.class));
    }

    @Test
    void interactiveReplyDoesNotWaitBehindATerminalRetryBudget() throws TelegramApiException {
        setupMessenger();
        var exception = mock(TelegramApiRequestException.class);
        var parameters = mock(org.telegram.telegrambots.meta.api.objects.ResponseParameters.class);
        when(exception.getErrorCode()).thenReturn(429);
        when(exception.getParameters()).thenReturn(parameters);
        when(parameters.getRetryAfter()).thenReturn(6);
        when(mockTelegramClient.execute(any(SendMessage.class))).thenThrow(exception);

        botMessenger.send(42L, "interactive reply");
        verify(mockTelegramClient).execute(any(SendMessage.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @org.junit.jupiter.params.provider.ValueSource(ints = {-1, 0, 61})
    void doesNotRetryAnInvalidOrLongTelegramDelay(Integer delay) throws TelegramApiException {
        setupMessenger();
        var exception = mock(TelegramApiRequestException.class);
        var parameters = mock(org.telegram.telegrambots.meta.api.objects.ResponseParameters.class);
        when(exception.getErrorCode()).thenReturn(429);
        when(exception.getParameters()).thenReturn(parameters);
        when(parameters.getRetryAfter()).thenReturn(delay);
        when(mockTelegramClient.execute(any(SendMessage.class))).thenThrow(exception);

        assertEquals(0, botMessenger.sendGetId(42L, "rejected"));
        verify(mockTelegramClient).execute(any(SendMessage.class));
    }

    @Test
    void doesNotReplayAStaleCallbackAfterRateLimiting() throws TelegramApiException {
        setupMessenger();
        var exception = mock(TelegramApiRequestException.class);
        var parameters = mock(org.telegram.telegrambots.meta.api.objects.ResponseParameters.class);
        when(exception.getErrorCode()).thenReturn(429);
        when(exception.getParameters()).thenReturn(parameters);
        when(parameters.getRetryAfter()).thenReturn(1);
        when(mockTelegramClient.execute(any(AnswerCallbackQuery.class))).thenThrow(exception);

        botMessenger.answerCallback("fixture");

        verify(mockTelegramClient).execute(any(AnswerCallbackQuery.class));
    }

    @Test
    void returnsTheIdOnlyForDeliveredMessages() throws TelegramApiException {
        setupMessenger();
        var sent = new Message();
        sent.setMessageId(81);
        when(mockTelegramClient.execute(any(SendMessage.class))).thenReturn(sent, null, sent);
        assertEquals(81, botMessenger.sendGetId(12L, "queued"));
        assertEquals(0, botMessenger.sendGetId(12L, "failed"));
        assertDoesNotThrow(() -> botMessenger.send(12L, "delivered"));
    }

    @Test
    void transientEditRejectionsLeaveTerminalUpdateEligibleForRetry() throws TelegramApiException {
        setupMessenger();
        var throttled = telegramRequestException(429, "try later");
        var unavailable = telegramRequestException(503, "temporarily unavailable");
        var redirected = telegramRequestException(302, "temporary redirect");
        var missingStatus = telegramRequestException(null, "missing status");
        when(mockTelegramClient.execute(any(EditMessageText.class)))
                .thenThrow(throttled, unavailable, redirected, missingStatus, new TelegramApiException());
        for (int attempt = 0; attempt < 5; attempt++) {
            org.junit.jupiter.api.Assertions.assertFalse(botMessenger.tryEditMessageWithoutKeyboard(12L, 8, "done"));
        }
    }

    @Test
    void confirmationSendOutcomesSeparateDeliveryAndTelegramRejections() throws TelegramApiException {
        setupMessenger();
        var delivered = new org.telegram.telegrambots.meta.api.objects.message.Message();
        var throttled = telegramRequestException(429, "try later");
        var badRequest = telegramRequestException(400, "bad request");
        var unauthorized = telegramRequestException(401, "unauthorized");
        var unknownStatus = telegramRequestException(null, "unknown request error");
        var blocked = telegramRequestException(403, "bot was blocked by the user");
        when(mockTelegramClient.execute(any(SendMessage.class)))
                .thenReturn(delivered)
                .thenReturn(null)
                .thenThrow(throttled, badRequest, unauthorized, unknownStatus, blocked,
                        telegramRequestException(302, "redirect"), telegramRequestException(503, "upstream unavailable"))
                .thenThrow(new TelegramApiException("network down"));

        assertEquals(BotMessenger.SendOutcome.DELIVERED,
                botMessenger.trySendWithKeyboardOutcome(12L, "confirm", null));
        assertEquals(BotMessenger.SendOutcome.RETRYABLE_FAILURE,
                botMessenger.trySendWithKeyboardOutcome(12L, "confirm", null));
        assertEquals(BotMessenger.SendOutcome.RETRYABLE_FAILURE,
                botMessenger.trySendWithKeyboardOutcome(12L, "confirm", null));
        assertEquals(BotMessenger.SendOutcome.PERMANENT_FAILURE,
                botMessenger.trySendWithKeyboardOutcome(12L, "confirm", null));
        assertEquals(BotMessenger.SendOutcome.PERMANENT_FAILURE,
                botMessenger.trySendWithKeyboardOutcome(12L, "confirm", null));
        assertEquals(BotMessenger.SendOutcome.RETRYABLE_FAILURE,
                botMessenger.trySendWithKeyboardOutcome(12L, "confirm", null));
        assertEquals(BotMessenger.SendOutcome.RECIPIENT_UNREACHABLE,
                botMessenger.trySendWithKeyboardOutcome(12L, "confirm", null));
        assertEquals(BotMessenger.SendOutcome.RETRYABLE_FAILURE,
                botMessenger.trySendWithKeyboardOutcome(12L, "confirm", null));
        assertEquals(BotMessenger.SendOutcome.RETRYABLE_FAILURE,
                botMessenger.trySendWithKeyboardOutcome(12L, "confirm", null));
        assertEquals(BotMessenger.SendOutcome.RETRYABLE_FAILURE,
                botMessenger.trySendWithKeyboardOutcome(12L, "confirm", null));
    }

    @Test
    void actionWithoutATaskIdRunsWithoutRegisteringATaskLock() {
        setupMessenger();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        botMessenger.withTaskMessageLock(null, calls::incrementAndGet);
        botMessenger.withTaskMessageLock(" ", calls::incrementAndGet);
        assertEquals(2, calls.get());
    }

    @Test
    void sensitiveDeletionIgnoresInvalidMessageIds() throws TelegramApiException {
        setupMessenger();
        botMessenger.deleteSensitiveMessage(0, 8);
        botMessenger.deleteSensitiveMessage(12, 0);
        verify(mockTelegramClient, org.mockito.Mockito.never()).execute(any(DeleteMessage.class));
        botMessenger.deleteSensitiveMessage(12, 8);
        verify(mockTelegramClient).execute(any(DeleteMessage.class));
    }

    @Nested
    @DisplayName("send()")
    class SendTests {

        @Test
        @DisplayName("должен отправить простое сообщение")
        void shouldSendSimpleMessage() throws TelegramApiException {
            setupMessenger();
            long chatId = 12345L;
            String text = "Тестовое сообщение";

            botMessenger.send(chatId, text);

            verify(mockTelegramClient, times(1)).execute(any(SendMessage.class));
        }

        @Test
        @DisplayName("должен использовать правильный chat ID")
        void shouldUseCorrectChatId() throws TelegramApiException {
            setupMessenger();
            long chatId = 98765L;
            String text = "Test";

            botMessenger.send(chatId, text);

            ArgumentCaptor<SendMessage> captor = ArgumentCaptor.forClass(SendMessage.class);
            verify(mockTelegramClient).execute(captor.capture());
            assertEquals(String.valueOf(chatId), captor.getValue().getChatId());
        }

        @Test
        @DisplayName("должен передать текст без изменений")
        void shouldPassTextUnchanged() throws TelegramApiException {
            setupMessenger();
            String text = "Важное сообщение **с форматированием**";

            botMessenger.send(12345L, text);

            ArgumentCaptor<SendMessage> captor = ArgumentCaptor.forClass(SendMessage.class);
            verify(mockTelegramClient).execute(captor.capture());
            assertEquals(text, captor.getValue().getText());
        }

        @Test
        @DisplayName("должен вызвать execute с SendMessage")
        void shouldCallExecuteWithSendMessage() throws TelegramApiException {
            setupMessenger();

            botMessenger.send(12345L, "Text");

            ArgumentCaptor<SendMessage> captor = ArgumentCaptor.forClass(SendMessage.class);
            verify(mockTelegramClient).execute(captor.capture());
            assertNotNull(captor.getValue());
        }
    }

    @Nested
    @DisplayName("sendWithKeyboard()")
    class SendWithKeyboardTests {

        @Test
        @DisplayName("должен отправить сообщение с клавиатурой")
        void shouldSendMessageWithKeyboard() throws TelegramApiException {
            setupMessenger();
            long chatId = 12345L;
            String text = "Выбери опцию";
            InlineKeyboardMarkup keyboard = mock(InlineKeyboardMarkup.class);

            botMessenger.sendWithKeyboard(chatId, text, keyboard);

            verify(mockTelegramClient).execute(any(SendMessage.class));
        }

        @Test
        @DisplayName("должен прикрепить inline-клавиатуру к сообщению")
        void shouldAttachKeyboard() throws TelegramApiException {
            setupMessenger();
            InlineKeyboardMarkup keyboard = mock(InlineKeyboardMarkup.class);

            botMessenger.sendWithKeyboard(12345L, "Text", keyboard);

            ArgumentCaptor<SendMessage> captor = ArgumentCaptor.forClass(SendMessage.class);
            verify(mockTelegramClient).execute(captor.capture());
            assertNotNull(captor.getValue().getReplyMarkup());
        }

        @Test
        @DisplayName("должен игнорировать null клавиатуру")
        void shouldHandleNullKeyboard() throws TelegramApiException {
            setupMessenger();

            assertDoesNotThrow(() -> botMessenger.sendWithKeyboard(12345L, "Text", null));
            verify(mockTelegramClient).execute(any(SendMessage.class));
        }
    }

    @Nested
    @DisplayName("sendWithKeyboardGetId()")
    class SendWithKeyboardGetIdTests {

        @Test
        @DisplayName("должен отправить сообщение и вернуть ID")
        void shouldReturnMessageId() throws TelegramApiException {
            setupMessenger();

            Message mockMessage = mock(Message.class);
            when(mockMessage.getMessageId()).thenReturn(12345);
            when(mockTelegramClient.execute(any(SendMessage.class)))
                    .thenReturn(mockMessage);

            int messageId = botMessenger.sendWithKeyboardGetId(12345L, "Text", null);

            assertEquals(12345, messageId);
            verify(mockTelegramClient).execute(any(SendMessage.class));
        }

        @Test
        @DisplayName("должен вернуть положительное ID")
        void shouldReturnPositiveId() throws TelegramApiException {
            setupMessenger();

            Message mockMessage = mock(Message.class);
            when(mockMessage.getMessageId()).thenReturn(999);
            when(mockTelegramClient.execute(any(SendMessage.class)))
                    .thenReturn(mockMessage);

            int messageId = botMessenger.sendWithKeyboardGetId(12345L, "Test", null);

            assertTrue(messageId > 0);
        }
    }

    @Nested
    @DisplayName("editMessage()")
    class EditMessageTests {

        @Test
        @DisplayName("должен отредактировать сообщение")
        void shouldEditMessage() throws TelegramApiException {
            setupMessenger();
            long chatId = 12345L;
            int messageId = 999;
            String newText = "Отредактированный текст";

            botMessenger.editMessage(chatId, messageId, newText, null);

            verify(mockTelegramClient).execute(any(EditMessageText.class));
        }

        @Test
        @DisplayName("должен использовать правильный chat ID и message ID")
        void shouldUseCorrectIds() throws TelegramApiException {
            setupMessenger();
            long chatId = 54321L;
            int messageId = 777;

            botMessenger.editMessage(chatId, messageId, "New text", null);

            ArgumentCaptor<EditMessageText> captor = ArgumentCaptor.forClass(EditMessageText.class);
            verify(mockTelegramClient).execute(captor.capture());
            assertEquals(String.valueOf(chatId), captor.getValue().getChatId());
            assertEquals(messageId, captor.getValue().getMessageId());
        }

        @Test
        @DisplayName("должен заменить текст полностью")
        void shouldReplaceText() throws TelegramApiException {
            setupMessenger();
            String newText = "Новый текст сообщения";

            botMessenger.editMessage(12345L, 999, newText, null);

            ArgumentCaptor<EditMessageText> captor = ArgumentCaptor.forClass(EditMessageText.class);
            verify(mockTelegramClient).execute(captor.capture());
            assertEquals(newText, captor.getValue().getText());
        }

        @Test
        @DisplayName("должен обновить клавиатуру")
        void shouldUpdateKeyboard() throws TelegramApiException {
            setupMessenger();
            InlineKeyboardMarkup newKeyboard = mock(InlineKeyboardMarkup.class);

            botMessenger.editMessage(12345L, 999, "Text", newKeyboard);

            ArgumentCaptor<EditMessageText> captor = ArgumentCaptor.forClass(EditMessageText.class);
            verify(mockTelegramClient).execute(captor.capture());
            assertNotNull(captor.getValue().getReplyMarkup());
        }

        @Test
        @DisplayName("окончательный отказ Telegram классифицируется отдельно")
        void shouldClassifyPermanentTelegramRejection() throws TelegramApiException {
            setupMessenger();
            TelegramApiRequestException failure = telegramRequestException(
                    400, "Bad Request: message to edit not found");
            when(mockTelegramClient.execute(any(EditMessageText.class)))
                    .thenThrow(failure);

            BotMessenger.EditOutcome result = botMessenger.tryEditMessageWithOutcome(
                    12345L, 999, "Экспорт отменён", null);

            assertEquals(BotMessenger.EditOutcome.PERMANENT_FAILURE, result);
        }

        @Test
        @DisplayName("429 остаётся повторяемой ошибкой, а не окончательным отказом")
        void shouldRetryTelegramRateLimit() throws TelegramApiException {
            setupMessenger();
            TelegramApiRequestException failure = telegramRequestException(429, "Too Many Requests");
            when(mockTelegramClient.execute(any(EditMessageText.class)))
                    .thenThrow(failure);

            BotMessenger.EditOutcome result = botMessenger.tryEditMessageWithOutcome(
                    12345L, 999, "Экспорт отменён", null);

            assertEquals(BotMessenger.EditOutcome.RETRYABLE_FAILURE, result);
        }

        @Test
        @DisplayName("сетевой сбой остаётся повторяемым")
        void shouldRetryUnknownTelegramFailure() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(EditMessageText.class)))
                    .thenThrow(new TelegramApiException("network down"));

            BotMessenger.EditOutcome result = botMessenger.tryEditMessageWithOutcome(
                    12345L, 999, "Экспорт отменён", null);

            assertEquals(BotMessenger.EditOutcome.RETRYABLE_FAILURE, result);
        }

        @Test
        @DisplayName("повторное редактирование уже установленного текста считается успехом")
        void shouldTreatUnchangedMessageAsSuccessfulRetry() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(EditMessageText.class)))
                    .thenThrow(new TelegramApiException("Bad Request: message is not modified"));

            BotMessenger.EditOutcome result = botMessenger.tryEditMessageWithOutcome(
                    12345L, 999, "Экспорт отменён", null);

            assertEquals(BotMessenger.EditOutcome.UPDATED, result);
        }
    }

    @Nested
    @DisplayName("answerCallback()")
    class AnswerCallbackTests {

        @Test
        @DisplayName("должен ответить на callback запрос")
        void shouldAnswerCallback() throws TelegramApiException {
            setupMessenger();
            String callbackId = "callback_query_123";

            botMessenger.answerCallback(callbackId);

            verify(mockTelegramClient).execute(any(AnswerCallbackQuery.class));
        }

        @Test
        @DisplayName("должен использовать правильный callback ID")
        void shouldUseCorrectCallbackId() throws TelegramApiException {
            setupMessenger();
            String callbackId = "unique_callback_456";

            botMessenger.answerCallback(callbackId);

            ArgumentCaptor<AnswerCallbackQuery> captor = ArgumentCaptor.forClass(AnswerCallbackQuery.class);
            verify(mockTelegramClient).execute(captor.capture());
            assertEquals(callbackId, captor.getValue().getCallbackQueryId());
        }

        @Test
        @DisplayName("должен обработать пустой callback ID")
        void shouldHandleEmptyCallbackId() throws TelegramApiException {
            setupMessenger();

            assertDoesNotThrow(() -> botMessenger.answerCallback(""));
            verify(mockTelegramClient).execute(any(AnswerCallbackQuery.class));
        }
    }

    @Nested
    @DisplayName("trySend()")
    class TrySendTests {

        @Test
        @DisplayName("успешная отправка → true")
        void shouldReturnTrueOnSuccess() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(SendMessage.class)))
                    .thenReturn(mock(Message.class));

            boolean ok = botMessenger.trySend(12345L, "hi");

            assertTrue(ok);
            verify(mockTelegramClient).execute(any(SendMessage.class));
        }

        @Test
        @DisplayName("TelegramApiException → false, не бросает")
        void shouldReturnFalseOnException() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(SendMessage.class)))
                    .thenThrow(new TelegramApiException("network down"));

            boolean ok = botMessenger.trySend(12345L, "hi");

            org.junit.jupiter.api.Assertions.assertFalse(ok);
        }

        @Test
        @DisplayName("chatId и text передаются корректно")
        void shouldUseCorrectChatIdAndText() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(SendMessage.class)))
                    .thenReturn(mock(Message.class));

            botMessenger.trySend(99L, "payload");

            ArgumentCaptor<SendMessage> captor = ArgumentCaptor.forClass(SendMessage.class);
            verify(mockTelegramClient).execute(captor.capture());
            assertEquals("99", captor.getValue().getChatId());
            assertEquals("payload", captor.getValue().getText());
        }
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

        @Test
        @DisplayName("TelegramApiException при getChat возвращает null")
        void shouldReturnNullOnException() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(GetChat.class)))
                    .thenThrow(new TelegramApiException("not found"));

            ChatFullInfo result = botMessenger.getChatInfo("@missing");

            assertEquals(null, result);
        }
    }

    @Nested
    @DisplayName("executeQuietly — error-paths не бросают наружу")
    class ExecuteQuietlyErrorPaths {

        @Test
        @DisplayName("send: TelegramApiException → swallow, не бросает")
        void sendSwallowsException() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(SendMessage.class)))
                    .thenThrow(new TelegramApiException("api down"));

            assertDoesNotThrow(() -> botMessenger.send(1L, "text"));
        }

        @Test
        @DisplayName("sendWithKeyboard: TelegramApiException → swallow")
        void sendWithKeyboardSwallowsException() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(SendMessage.class)))
                    .thenThrow(new TelegramApiException("api down"));

            assertDoesNotThrow(() -> botMessenger.sendWithKeyboard(1L, "t", mock(InlineKeyboardMarkup.class)));
        }

        @Test
        @DisplayName("sendWithKeyboardGetId: exception → возвращает 0 (sent=null fallback)")
        void sendWithKeyboardGetIdReturnsZeroOnException() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(SendMessage.class)))
                    .thenThrow(new TelegramApiException("api down"));

            int messageId = botMessenger.sendWithKeyboardGetId(1L, "t", null);

            assertEquals(0, messageId);
        }

        @Test
        @DisplayName("editMessage: TelegramApiException → swallow (\"message not modified\" debug-уровень)")
        void editMessageSwallowsException() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(EditMessageText.class)))
                    .thenThrow(new TelegramApiException("message is not modified"));

            assertDoesNotThrow(() -> botMessenger.editMessage(1L, 99, "t", null));
        }

        @Test
        @DisplayName("answerCallback: TelegramApiException → swallow (stale-callback debug)")
        void answerCallbackSwallowsException() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(AnswerCallbackQuery.class)))
                    .thenThrow(new TelegramApiException("query is too old"));

            assertDoesNotThrow(() -> botMessenger.answerCallback("stale"));
        }

        @Test
        @DisplayName("setMyCommands: TelegramApiException → swallow")
        void setMyCommandsSwallowsException() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(SetMyCommands.class)))
                    .thenThrow(new TelegramApiException("registration failed"));

            assertDoesNotThrow(() -> botMessenger.setMyCommands(List.of(new BotCommand("start", "Старт")), null));
        }

        @Test
        @DisplayName("setMyCommands: пустой languageCode → НЕ передан в SetMyCommands.languageCode")
        void setMyCommandsBlankLanguageCodeOmitted() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(SetMyCommands.class)))
                    .thenReturn(true);

            botMessenger.setMyCommands(List.of(new BotCommand("start", "Старт")), "  ");

            ArgumentCaptor<SetMyCommands> captor = ArgumentCaptor.forClass(SetMyCommands.class);
            verify(mockTelegramClient).execute(captor.capture());
            assertEquals(null, captor.getValue().getLanguageCode());
        }

        @Test
        @DisplayName("setMyCommands: languageCode=ru → передан в API")
        void setMyCommandsLanguageCodePassed() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(SetMyCommands.class)))
                    .thenReturn(true);

            botMessenger.setMyCommands(List.of(new BotCommand("start", "Старт")), "ru");

            ArgumentCaptor<SetMyCommands> captor = ArgumentCaptor.forClass(SetMyCommands.class);
            verify(mockTelegramClient).execute(captor.capture());
            assertEquals("ru", captor.getValue().getLanguageCode());
        }

        @Test
        void selectedLanguageUsesOnlyTheOwnersChatScope() throws TelegramApiException {
            setupMessenger();
            var cmd = new BotCommand("/start", "Auswahl");
            botMessenger.setChatCommands(42L, List.of(cmd));
            var captor = ArgumentCaptor.forClass(SetMyCommands.class);
            verify(mockTelegramClient).execute(captor.capture());
            assertEquals(null, captor.getValue().getLanguageCode());
            assertEquals(new org.telegram.telegrambots.meta.api.objects.commands.scope.BotCommandScopeChat("42"),
                    captor.getValue().getScope());
            assertEquals(List.of(cmd), captor.getValue().getCommands());
        }

        @Test
        @DisplayName("setChatMenuButton: TelegramApiException → swallow")
        void setChatMenuButtonSwallowsException() throws TelegramApiException {
            setupMessenger();
            when(mockTelegramClient.execute(any(SetChatMenuButton.class)))
                    .thenThrow(new TelegramApiException("invalid url"));

            assertDoesNotThrow(() -> botMessenger.setAdminChatMenuButton(42L, "https://x.invalid"));
        }
    }

    @Test
    void sensitiveDeliveryRequiresAnAcknowledgedTelegramMessage() throws TelegramApiException {
        setupMessenger();
        when(mockTelegramClient.execute(any(SendMessage.class)))
                .thenReturn(null, new org.telegram.telegrambots.meta.api.objects.message.Message());
        org.junit.jupiter.api.Assertions.assertFalse(botMessenger.sendSensitive(42L, "fixture", null));
        org.junit.jupiter.api.Assertions.assertTrue(botMessenger.sendSensitive(42L, "fixture", null));
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    void aiMessagingAndAdminMenuDoNotLeakTelegramExceptions(org.springframework.boot.test.system.CapturedOutput output)
            throws TelegramApiException {
        setupMessenger();
        String fake = "synthetic-credential-and-export-fixture";
        when(mockTelegramClient.execute(any(SendMessage.class))).thenThrow(new TelegramApiException(fake));
        when(mockTelegramClient.execute(any(org.telegram.telegrambots.meta.api.methods.updatingmessages.DeleteMessage.class)))
                .thenThrow(new TelegramApiException(fake));
        botMessenger.sendSensitive(42L, fake, null);
        botMessenger.deleteSensitiveMessage(42L, 10);
        org.assertj.core.api.Assertions.assertThat(output.getAll()).doesNotContain(fake);
        botMessenger.resetChatMenuButton();
        var menu = ArgumentCaptor.forClass(SetChatMenuButton.class);
        verify(mockTelegramClient).execute(menu.capture());
        assertEquals(null, menu.getValue().getChatId());
    }


    @Test
    void aiStatusCardReturnsIdWithoutResendingOnAnUnclearResponse() throws TelegramApiException {
        setupMessenger();
        var sent = new Message();
        sent.setMessageId(31);
        var keyboard = InlineKeyboardMarkup.builder().keyboard(List.of()).build();
        when(mockTelegramClient.execute(any(SendMessage.class))).thenReturn(sent, (Message) null)
                .thenThrow(new TelegramApiException("network down"));
        assertEquals(31, botMessenger.sendAiStatusGetId(42L, "Position: 2", keyboard));
        assertEquals(0, botMessenger.sendAiStatusGetId(42L, "Position: 2", keyboard));
        assertEquals(0, botMessenger.sendAiStatusGetId(42L, "Position: 2", keyboard));
        verify(mockTelegramClient, times(3)).execute(any(SendMessage.class));
    }

}
