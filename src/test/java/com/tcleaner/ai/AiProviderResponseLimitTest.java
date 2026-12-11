package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class AiProviderResponseLimitTest {
    private static final String CATALOG = "https://openrouter.ai/api/v1/models/user";
    private static final byte[] FIXTURE_KEY = "sk-or-v1-synthetic-fixture".getBytes(StandardCharsets.US_ASCII);

    @Test
    void acceptsAValidLargeOpenRouterCatalogAndStillFiltersForFreeKeys() throws Exception {
        byte[] catalog = ("{\"data\":[{\"id\":\"fixture/paid\",\"context_length\":24000,"
                + "\"description\":\"" + "x".repeat(300_000) + "\","
                + "\"pricing\":{\"prompt\":\"1\",\"completion\":\"1\"}}]}").getBytes(StandardCharsets.UTF_8);
        var adapter = new OpenRouterAdapter(new ObjectMapper(), syntheticTransport(catalog, false));
        assertThat(adapter.listTextCatalog(FIXTURE_KEY).models()).extracting(AiProviders.Model::id)
                .containsExactly("openrouter/free");
    }

    @Test
    void increasedCatalogLimitAppliesOnlyToTheExactReadOnlyOpenRouterRoute() throws Exception {
        byte[] payload = new byte[300_000];
        var transport = syntheticTransport(payload, false);
        assertThat(transport.send(get(CATALOG + "?offset=0")).body()).hasSize(payload.length);
        assertThat(syntheticTransport(new byte[262_144], false)
                .send(get("https://openrouter.ai/api/v1/key")).body()).hasSize(262_144);
        assertThat(syntheticTransport(new byte[2_097_152], false)
                .send(get(CATALOG)).body()).hasSize(2_097_152);
        for (HttpRequest request : List.of(
                get("http://openrouter.ai/api/v1/models/user"),
                get("https://openrouter.ai.invalid/api/v1/models/user"),
                get("https://openrouter.ai/api/v1/key"),
                HttpRequest.newBuilder(URI.create(CATALOG)).POST(HttpRequest.BodyPublishers.noBody()).build())) {
            assertThatThrownBy(() -> transport.send(request)).isInstanceOfSatisfying(AiProviders.Failure.class,
                    f -> assertThat(f.error()).isEqualTo(AiProviders.Error.RESPONSE));
        }
    }

    @Test
    void keepsOversizedCatalogAndAsyncTimeoutErrorsDistinctAndRedacted() throws Exception {
        var huge = new OpenRouterAdapter(new ObjectMapper(), syntheticTransport(new byte[2_097_153], false));
        assertThatThrownBy(() -> huge.listTextCatalog(FIXTURE_KEY)).isInstanceOfSatisfying(AiProviders.Failure.class,
                f -> {
                    assertThat(f.error()).isEqualTo(AiProviders.Error.RESPONSE);
                    assertThat(f.providerCode()).isEqualTo("response_too_large");
                    assertThat(f.providerStatus()).isNull();
                });
        var timeout = new OpenRouterAdapter(new ObjectMapper(), syntheticTransport(new byte[0], true));
        assertThatThrownBy(() -> timeout.listTextCatalog(FIXTURE_KEY)).isInstanceOfSatisfying(AiProviders.Failure.class,
                f -> {
                    assertThat(f.error()).isEqualTo(AiProviders.Error.TIMEOUT);
                    assertThat(f.providerCode()).isEqualTo("catalog_timeout");
                    assertThat(f).hasMessageNotContaining("PRIVATE_FIXTURE").hasNoCause();
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void stalledKeyAndCatalogBodiesRespectTheirRequestTimeoutAndCancelTheExchange() {
        for (String endpoint : List.of("https://openrouter.ai/api/v1/key", CATALOG + "?offset=200",
                "https://api.anthropic.com/v1/models?after_id=fixture")) {
            HttpClient client = mock(HttpClient.class);
            var pending = new CompletableFuture<HttpResponse<byte[]>>() {
                @Override public HttpResponse<byte[]> get(long timeout, TimeUnit unit) throws TimeoutException {
                    assertThat(unit.toMillis(timeout)).isEqualTo(750L);
                    throw new TimeoutException();
                }
            };
            when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(pending);
            var transport = transportFor(client);
            var request = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofMillis(750)).build();
            assertThatThrownBy(() -> transport.send(request)).isInstanceOf(HttpTimeoutException.class);
            assertThat(pending.isCancelled()).isTrue();
        }
    }

    @Test
    void diagnosesKeyTransportFailureWithoutExposingTheMessage() {
        var adapter = new OpenRouterAdapter(new ObjectMapper(), request -> {
            throw new java.net.UnknownHostException("PRIVATE_FIXTURE");
        });
        assertThatThrownBy(() -> adapter.listTextCatalog(FIXTURE_KEY)).isInstanceOfSatisfying(AiProviders.Failure.class,
                f -> {
                    assertThat(f.error()).isEqualTo(AiProviders.Error.NETWORK);
                    assertThat(f.providerCode()).isEqualTo("key_unknownhostexception");
                    assertThat(f).hasMessageNotContaining("PRIVATE_FIXTURE").hasNoCause();
                });
    }

    @Test
    void classifiesBrokenJsonAsAResponseProblemRatherThanNetwork() {
        var adapter = new OpenRouterAdapter(new ObjectMapper(), syntheticTransport("{invalid".getBytes(StandardCharsets.UTF_8), false));
        assertThatThrownBy(() -> adapter.listTextCatalog(FIXTURE_KEY)).isInstanceOfSatisfying(AiProviders.Failure.class,
                f -> {
                    assertThat(f.error()).isEqualTo(AiProviders.Error.RESPONSE);
                    assertThat(f.providerCode()).isEqualTo("catalog_invalid_json");
                });
    }

    private static HttpRequest get(String uri) { return HttpRequest.newBuilder(URI.create(uri)).GET().build(); }

    @SuppressWarnings("unchecked")
    private static AiProviders.Transport syntheticTransport(byte[] catalogBody, boolean timeout) {
        HttpClient client = mock(HttpClient.class);
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(call -> {
            HttpRequest request = call.getArgument(0);
            boolean metadata = request.headers().firstValue("Authorization").isPresent()
                    && request.uri().getPath().equals("/api/v1/key");
            if (timeout && !metadata) {
                return CompletableFuture.failedFuture(new HttpTimeoutException("PRIVATE_FIXTURE"));
            }
            byte[] data = metadata
                    ? "{\"data\":{\"is_free_tier\":true}}".getBytes(StandardCharsets.UTF_8) : catalogBody;
            HttpResponse.BodyHandler<byte[]> handler = call.getArgument(1);
            var subscriber = handler.apply(mock(HttpResponse.ResponseInfo.class));
            var cancelled = new AtomicBoolean();
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override public void request(long n) {}
                @Override public void cancel() { cancelled.set(true); }
            });
            subscriber.onNext(List.of(ByteBuffer.wrap(data)));
            if (!cancelled.get()) subscriber.onComplete();
            return subscriber.getBody().thenApply(body -> {
                HttpResponse<byte[]> response = mock(HttpResponse.class);
                when(response.statusCode()).thenReturn(200);
                when(response.body()).thenReturn(body);
                return response;
            }).toCompletableFuture();
        });
        return transportFor(client);
    }

    private static AiProviders.Transport transportFor(HttpClient client) {
        HttpClient.Builder builder = mock(HttpClient.Builder.class);
        when(builder.connectTimeout(any(Duration.class))).thenReturn(builder);
        when(builder.followRedirects(HttpClient.Redirect.NEVER)).thenReturn(builder);
        when(builder.build()).thenReturn(client);
        try (var factories = mockStatic(HttpClient.class)) {
            factories.when(HttpClient::newBuilder).thenReturn(builder);
            return AiProviders.network();
        }
    }
}
