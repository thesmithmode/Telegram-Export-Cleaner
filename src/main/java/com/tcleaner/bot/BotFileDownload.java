package com.tcleaner.bot;

import com.tcleaner.ai.AiVault;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Request;
import okhttp3.Response;
import org.telegram.telegrambots.meta.api.objects.File;

import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

final class BotFileDownload {
    private BotFileDownload() {
    }

    static Request request(File file, String token) {
        return new Request.Builder().url(file.getFileUrl(token)).build();
    }

    static byte[] read(Call call, int byteCount) {
        var download = new CompletableFuture<byte[]>();
        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call failed, IOException error) {
                download.completeExceptionally(error);
            }

            @Override
            public void onResponse(Call received, Response response) {
                byte[] content;
                try (response) {
                    content = readResponse(received, response, byteCount);
                } catch (IOException | RuntimeException ex) {
                    download.completeExceptionally(ex);
                    return;
                }
                if (!download.complete(content)) {
                    Arrays.fill(content, (byte) 0);
                }
            }
        });

        try {
            return download.get();
        } catch (InterruptedException ex) {
            // Interrupting the waiter alone does not stop OkHttp's asynchronous read.
            call.cancel();
            download.cancel(false);
            Thread.currentThread().interrupt();
            throw new AiVault.Unavailable();
        } catch (ExecutionException ex) {
            throw new AiVault.Unavailable();
        }
    }

    static byte[] readResponse(Call call, Response response, int byteCount) throws IOException {
        var body = response.body();
        if (!response.isSuccessful() || body == null || body.contentLength() > byteCount) {
            call.cancel();
            throw new AiVault.Unavailable();
        }
        return readApprovedBody(call, body.byteStream(), byteCount);
    }

    static byte[] readApprovedBody(Call call, java.io.InputStream stream, int byteCount) throws IOException {
        byte[] content = new byte[byteCount];
        try {
            for (int offset = 0; offset < byteCount;) {
                int read = stream.read(content, offset, byteCount - offset);
                if (read < 0) {
                    throw new AiVault.Unavailable();
                }
                offset += read;
            }
            if (stream.read() != -1) {
                throw new AiVault.Unavailable();
            }
            return content;
        } catch (IOException | RuntimeException ex) {
            call.cancel();
            Arrays.fill(content, (byte) 0);
            throw ex;
        }
    }

}
