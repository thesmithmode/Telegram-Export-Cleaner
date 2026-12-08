package com.tcleaner.bot;

import com.sun.net.httpserver.HttpServer;
import com.tcleaner.ai.AiVault;
import okhttp3.Call;
import okhttp3.EventListener;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BotFileDownloadTest {
    @Test
    void interruptionClosesTheActualFileRequestWhileTheServerStillHoldsItsBody() throws Exception {
        try (var fixture = new HeldDownload()) {
            var reading = fixture.threads.submit(() -> fixture.messenger.readExportDocument("synthetic", 10));
            assertThat(fixture.bodyStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(reading.cancel(true)).isTrue();
            assertThat(fixture.httpClosed.await(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void rejectsAnOversizedChunkedBodyBeforeTheServerSendsTheRest() throws Exception {
        try (var fixture = new HeldDownload()) {
            var reading = fixture.threads.submit(() -> fixture.messenger.readExportDocument("synthetic", 2));
            assertThat(fixture.bodyStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> reading.get(3, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(AiVault.Unavailable.class);
        }
    }

    @Test
    void readsAnExportOfTheApprovedSize() throws Exception {
        try (var fixture = new HeldDownload()) {
            var reading = fixture.threads.submit(() -> fixture.messenger.readExportDocument("synthetic", 4));
            assertThat(fixture.bodyStarted.await(5, TimeUnit.SECONDS)).isTrue();
            fixture.releaseBody.countDown();
            assertThat(reading.get(3, TimeUnit.SECONDS)).containsExactly((byte) 1, (byte) 2, (byte) 3, (byte) 4);
        }
    }

    @Test
    void rejectsTruncatedExports() throws Exception {
        try (var fixture = new HeldDownload()) {
            fixture.releaseBody.countDown();
            assertThatThrownBy(() -> fixture.messenger.readExportDocument("synthetic", 5))
                    .isInstanceOf(AiVault.Unavailable.class);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"503,0", "200,20"})
    void rejectsBadStatusOrExcessiveContentLengthWithoutWaitingForTheBody(int status, int contentLength)
            throws Exception {
        try (var fixture = new HeldDownload(status, contentLength)) {
            var reading = fixture.threads.submit(() -> fixture.messenger.readExportDocument("synthetic", 10));
            assertThat(fixture.bodyStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> reading.get(3, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(AiVault.Unavailable.class);
        }
    }

    private static final class HeldDownload implements AutoCloseable {
        final CountDownLatch bodyStarted = new CountDownLatch(1);
        final CountDownLatch httpClosed = new CountDownLatch(1);
        final CountDownLatch releaseBody = new CountDownLatch(1);
        final java.util.concurrent.ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final BotMessenger messenger;
        final OkHttpClient http;

        HeldDownload() throws IOException {
            this(200, 0);
        }

        HeldDownload(int status, int contentLength) throws IOException {
            server.setExecutor(threads);
            server.createContext("/bot", exchange -> {
                byte[] result = """
                        {"ok":true,"result":{"file_id":"synthetic","file_unique_id":"file","file_path":"file.txt"}}
                        """.getBytes(StandardCharsets.UTF_8);
                try (exchange) {
                    exchange.sendResponseHeaders(200, result.length);
                    exchange.getResponseBody().write(result);
                }
            });
            server.createContext("/file", exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(status, contentLength);
                    bodyStarted.countDown();
                    exchange.getResponseBody().write(new byte[]{1, 2, 3});
                    exchange.getResponseBody().flush();
                    if (releaseBody.await(10, TimeUnit.SECONDS)) {
                        exchange.getResponseBody().write(4);
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            server.start();
            http = new OkHttpClient.Builder()
                    .addInterceptor(chain -> {
                        var request = chain.request();
                        String path = request.url().encodedPath();
                        return chain.proceed(request.newBuilder().url("http://127.0.0.1:"
                                + server.getAddress().getPort() + path).build());
                    })
                    .eventListener(new EventListener() {
                        @Override
                        public void callFailed(Call call, IOException exception) {
                            if (call.request().url().encodedPath().startsWith("/file/")) {
                                httpClosed.countDown();
                            }
                        }
                    })
                    .build();
            String token = "synthetic";
            messenger = new BotMessenger(new OkHttpTelegramClient(http, token), http, token);
        }

        @Override
        public void close() {
            releaseBody.countDown();
            server.stop(0);
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
            threads.close();
        }
    }
}
