package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.SimpleFileServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class AiProviderResponseLimitTest {
    private static final String CATALOG = "https://openrouter.ai/api/v1/models/user";
    @TempDir Path files;
    private com.sun.net.httpserver.HttpServer server;
    private String base;

    @BeforeEach
    void startFileServer() throws Exception {
        server = SimpleFileServer.createFileServer(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0),
                files, SimpleFileServer.OutputLevel.NONE);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopFileServer() {
        server.stop(0);
    }

    @Test
    void acceptsAValidLargeOpenRouterCatalogAndStillFiltersForFreeKeys() throws Exception {
        byte[] catalog = ("{\"data\":[{\"id\":\"fixture/paid\",\"context_length\":24000,"
                + "\"description\":\"" + "x".repeat(300_000) + "\","
                + "\"pricing\":{\"prompt\":\"1\",\"completion\":\"1\"}}]}")
                .getBytes(StandardCharsets.UTF_8);
        Files.write(files.resolve("catalog"), catalog);
        var body = AiProviderTransport.send(get(base + "/catalog"), 2_097_152).body();
        var adapter = new OpenRouterAdapter(new ObjectMapper(), AiProviders.network());
        var models = new TreeMap<String, AiProviders.Model>();
        models.put(adapter.models().getFirst().id(), adapter.models().getFirst());
        OpenRouterCatalog.addCatalogModels(adapter.response(200, "/models/user?offset=0", false, body).path("data"), true, models);
        assertThat(models.values()).extracting(AiProviders.Model::id).containsExactly("openrouter/free");
    }

    @Test
    void openRouterEndpointsRemainFixed() {
        assertThat(OpenRouterAdapter.endpoint("/key").toString()).isEqualTo("https://openrouter.ai/api/v1/key");
        assertThat(OpenRouterAdapter.endpoint("/models/user?limit=200&offset=0&output_modalities=text").toString())
                .isEqualTo(CATALOG + "?limit=200&offset=0&output_modalities=text");
        assertThat(OpenRouterAdapter.endpoint("/chat/completions").toString())
                .isEqualTo("https://openrouter.ai/api/v1/chat/completions");
    }

    @Test
    void increasedCatalogLimitAppliesOnlyToTheExactReadOnlyOpenRouterRoute() throws Exception {
        Files.write(files.resolve("medium"), new byte[300_000]);
        Files.write(files.resolve("normal-limit"), new byte[262_144]);
        Files.write(files.resolve("catalog-limit"), new byte[2_097_152]);
        assertThat(AiProviderTransport.responseLimit(get(CATALOG + "?offset=0"))).isEqualTo(2_097_152);
        assertThat(AiProviderTransport.send(get(base + "/medium"), 2_097_152).body()).hasSize(300_000);
        assertThat(AiProviderTransport.send(get(base + "/normal-limit"), 262_144).body()).hasSize(262_144);
        assertThat(AiProviderTransport.send(get(base + "/catalog-limit"), 2_097_152).body()).hasSize(2_097_152);
        for (HttpRequest request : List.of(
                get("http://openrouter.ai/api/v1/models/user"),
                get("https://openrouter.ai.invalid/api/v1/models/user"),
                get("https://openrouter.ai/api/v1/key"),
                HttpRequest.newBuilder(URI.create(CATALOG)).POST(HttpRequest.BodyPublishers.noBody()).build())) {
            assertThat(AiProviderTransport.responseLimit(request)).isEqualTo(262_144);
        }
        assertThatThrownBy(() -> AiProviderTransport.send(get(base + "/medium"), 262_144))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        f -> assertThat(f.error()).isEqualTo(AiProviders.Error.RESPONSE));
    }

    @Test
    void keepsOversizedCatalogAndAsyncTimeoutErrorsDistinctAndRedacted() throws Exception {
        Files.write(files.resolve("huge"), new byte[2_097_153]);
        assertThatThrownBy(() -> AiProviderTransport.send(get(base + "/huge"), 2_097_152))
                .isInstanceOfSatisfying(AiProviders.Failure.class, f -> {
                    assertThat(f.error()).isEqualTo(AiProviders.Error.RESPONSE);
                    assertThat(f.providerCode()).isEqualTo("response_too_large");
                    assertThat(f.providerStatus()).isNull();
                });
        var failure = OpenRouterAdapter.requestFailure("/models/user?offset=0",
                new HttpTimeoutException("PRIVATE_FIXTURE"));
        assertThat(failure.error()).isEqualTo(AiProviders.Error.TIMEOUT);
        assertThat(failure.providerCode()).isEqualTo("catalog_timeout");
        assertThat(failure).hasMessageNotContaining("PRIVATE_FIXTURE").hasNoCause();
    }

    @Test
    void stalledKeyAndCatalogBodiesRespectTheirRequestTimeoutAndCancelTheExchange() throws Exception {
        for (String endpoint : List.of("/api/v1/key", "/api/v1/models/user?offset=200",
                "/v1/models?after_id=fixture")) {
            try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                var closed = CompletableFuture.supplyAsync(() -> {
                    try (var socket = listener.accept()) {
                        socket.setSoTimeout(5_000);
                        socket.getInputStream().readAllBytes();
                        return true;
                    } catch (Exception ex) {
                        throw new java.util.concurrent.CompletionException(ex);
                    }
                });
                var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + listener.getLocalPort() + endpoint))
                        .timeout(Duration.ofMillis(750)).build();
                var timeout = catchThrowableOfType(() -> AiProviderTransport.send(request, 262_144), HttpTimeoutException.class);
                assertThat(timeout).isNotNull();
                if (endpoint.startsWith("/api/v1/")) {
                    var failure = OpenRouterAdapter.requestFailure(
                            endpoint.endsWith("/key") ? "/key" : "/models/user?offset=200", timeout);
                    assertThat(failure.error()).isEqualTo(AiProviders.Error.TIMEOUT);
                    assertThat(failure.providerCode()).isEqualTo(endpoint.endsWith("/key") ? "key_timeout" : "catalog_timeout");
                }
                assertThat(closed.get(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    void diagnosesKeyTransportFailureWithoutExposingTheMessage() {
        var failure = OpenRouterAdapter.requestFailure("/key", new java.net.UnknownHostException("PRIVATE_FIXTURE"));
        assertThat(failure.error()).isEqualTo(AiProviders.Error.NETWORK);
        assertThat(failure.providerCode()).isEqualTo("key_unknownhostexception");
        assertThat(failure).hasMessageNotContaining("PRIVATE_FIXTURE").hasNoCause();
    }

    @Test
    void classifiesBrokenJsonAsAResponseProblemRatherThanNetwork() {
        var adapter = new OpenRouterAdapter(new ObjectMapper(), AiProviders.network());
        assertThatThrownBy(() -> adapter.response(200, "/models/user?offset=0", false, "{invalid".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOfSatisfying(AiProviders.Failure.class, f -> {
                    assertThat(f.error()).isEqualTo(AiProviders.Error.RESPONSE);
                    assertThat(f.providerCode()).isEqualTo("catalog_invalid_json");
                });
    }

    private static HttpRequest get(String uri) { return HttpRequest.newBuilder(URI.create(uri)).GET().build(); }
}
