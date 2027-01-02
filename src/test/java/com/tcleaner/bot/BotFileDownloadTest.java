package com.tcleaner.bot;

import com.sun.net.httpserver.SimpleFileServer;
import com.tcleaner.ai.AiVault;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.telegram.telegrambots.meta.api.objects.File;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BotFileDownloadTest {
    @TempDir Path directory;

    @Test
    void downloadsAnActualFileAndRejectsWrongSizesAndMissingFile() throws Exception {
        Files.write(directory.resolve("export.bin"), new byte[] {1, 2, 3, 4});
        var server = SimpleFileServer.createFileServer(new InetSocketAddress("127.0.0.1", 0),
                directory, SimpleFileServer.OutputLevel.NONE);
        server.start();
        var http = new OkHttpClient();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            assertThat(BotFileDownload.read(call(http, url + "/export.bin"), 4))
                    .containsExactly((byte) 1, (byte) 2, (byte) 3, (byte) 4);
            assertThatThrownBy(() -> BotFileDownload.read(call(http, url + "/export.bin"), 5))
                    .isInstanceOf(AiVault.Unavailable.class);
            assertThatThrownBy(() -> BotFileDownload.read(call(http, url + "/export.bin"), 2))
                    .isInstanceOf(AiVault.Unavailable.class);
            assertThatThrownBy(() -> BotFileDownload.read(call(http, url + "/missing"), 10))
                    .isInstanceOf(AiVault.Unavailable.class);
        } finally {
            server.stop(0);
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void interruptionCancelsTheActualFileRequest() throws Exception {
        var closed = new java.util.concurrent.CountDownLatch(1);
        var http = new OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
            @Override public void callFailed(okhttp3.Call call, java.io.IOException error) { closed.countDown(); }
        }).build();
        try (var listener = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
             var threads = Executors.newSingleThreadExecutor()) {
            listener.setSoTimeout(3000);
            var call = call(http, "http://127.0.0.1:" + listener.getLocalPort() + "/export.bin");
            var reading = threads.submit(() -> BotFileDownload.read(call, 10));
            try (var connection = listener.accept()) {
                connection.setSoTimeout(3000);
                assertThat(connection.getInputStream().read()).isNotNegative();
                assertThat(reading.cancel(true)).isTrue();
                assertThat(closed.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(call.isCanceled()).isTrue();
            } finally {
                reading.cancel(true);
            }
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void telegramFilePathBuildsTheActualSdkDownloadUrl() {
        var file = new File("synthetic", "file", null, "file.txt");
        assertThat(BotFileDownload.request(file, "synthetic").url().toString())
                .isEqualTo("https://api.telegram.org/file/botsynthetic/file.txt");
    }

    @Test
    void rejectsAnOversizedStreamWithoutWaitingForItToFinish() throws Exception {
        var http = new OkHttpClient();
        var call = call(http, "http://127.0.0.1/export.bin");
        try (var input = new java.io.PipedInputStream();
             var output = new java.io.PipedOutputStream(input);
             var threads = Executors.newSingleThreadExecutor()) {
            output.write(new byte[] {1, 2, 3});
            output.flush();
            var reading = threads.submit(() -> BotFileDownload.readApprovedBody(call, input, 2));
            try {
                assertThatThrownBy(() -> reading.get(3, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(AiVault.Unavailable.class);
                assertThat(call.isCanceled()).isTrue();
            } finally {
                reading.cancel(true);
            }
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"503, 4", "200, 5"})
    void rejectsBadStatusOrDeclaredExcessSizeBeforeReadingBody(int status, long length) throws Exception {
        var http = new OkHttpClient();
        var call = call(http, "http://127.0.0.1/export.bin");
        try (var input = new java.io.PipedInputStream();
             var output = new java.io.PipedOutputStream(input);
             var threads = Executors.newSingleThreadExecutor()) {
            var body = okhttp3.ResponseBody.create(null, length, okio.Okio.buffer(okio.Okio.source(input)));
            try (var response = new okhttp3.Response.Builder().request(call.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1).code(status).message("response").body(body).build()) {
                var reading = threads.submit(() -> BotFileDownload.readResponse(call, response, 4));
                try {
                    assertThatThrownBy(() -> reading.get(3, TimeUnit.SECONDS))
                            .hasCauseInstanceOf(AiVault.Unavailable.class);
                    assertThat(call.isCanceled()).isTrue();
                } finally {
                    reading.cancel(true);
                }
            }
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    private static okhttp3.Call call(OkHttpClient http, String url) {
        return http.newCall(new Request.Builder().url(url).build());
    }
}
