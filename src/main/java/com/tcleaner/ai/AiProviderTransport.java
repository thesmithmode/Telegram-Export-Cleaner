package com.tcleaner.ai;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/** Bounded HTTP transport shared by provider adapters. */
final class AiProviderTransport {
    private AiProviderTransport() { }

    private static boolean openRouterGet(HttpRequest request, String path) {
        URI uri = request.uri();
        return "GET".equals(request.method()) && "https".equals(uri.getScheme())
                && "openrouter.ai".equalsIgnoreCase(uri.getRawAuthority())
                && path.equals(uri.getRawPath());
    }

    static int responseLimit(HttpRequest request) {
        return openRouterGet(request, "/api/v1/models/user") ? 2_097_152 : 262_144;
    }

    static AiProviders.Transport network() {
        HttpClient client = httpClient();
        return request -> send(client, request, responseLimit(request));
    }

    private static HttpClient httpClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    static AiProviders.Reply send(HttpRequest request, int limit) throws Exception {
        return send(httpClient(), request, limit);
    }

    private static AiProviders.Reply send(HttpClient client, HttpRequest request, int limit) throws Exception {
        // Bound the entire response, including a stalled body after successful headers.
        Duration wait = request.timeout().orElse(Duration.ofSeconds(60));
        var response = client.sendAsync(request, ignored -> new BoundedResponse(limit));
        try {
            var result = response.get(wait.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
            return new AiProviders.Reply(result.statusCode(), result.body());
        } catch (java.util.concurrent.TimeoutException ex) {
            throw new java.net.http.HttpTimeoutException("Response deadline exceeded");
        } catch (java.util.concurrent.ExecutionException ex) {
            // Preserve the typed error from the body subscriber or HttpClient.
            if (ex.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw ex;
        } finally {
            if (!response.isDone()) {
                response.cancel(true);
            }
        }
    }

    private static final class BoundedResponse implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final int limit;
        private Flow.Subscription subscription;

        BoundedResponse(int limit) {
            this.limit = limit;
        }

        public CompletionStage<byte[]> getBody() {
            return result;
        }

        public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            value.request(1);
        }

        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer data : buffers) {
                if (data.remaining() > limit - buffer.size()) {
                    result.completeExceptionally(new AiProviders.Failure(AiProviders.Error.RESPONSE, "response_too_large"));
                    subscription.cancel();
                    return;
                }
                byte[] chunk = new byte[data.remaining()];
                data.get(chunk);
                buffer.writeBytes(chunk);
            }
            subscription.request(1);
        }

        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        public void onComplete() {
            result.complete(buffer.toByteArray());
        }
    }
}
