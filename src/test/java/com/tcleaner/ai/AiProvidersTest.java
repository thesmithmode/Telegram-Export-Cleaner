package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiProvidersTest {
    private static final String FAKE = "fake_credential_123456789012345678";

    @ParameterizedTest
    @CsvSource({
        "openai,sk-proj-synthetic_not_a_real_key1234,openai",
        "anthropic,sk-ant-synthetic_not_a_real_key1234,anthropic",
        "google,AIzaSynthetic_not_a_real_key123456,google",
        "zai,SyntheticGLM1234567890123456.suffix77,",
        "minimax,synthetic_MiniMax1234567890,",
        "moonshot,sk-syntheticMoonshot1234567890,",
        "custom,synthetic_Custom1234567890,"
    })
    void acceptsSyntheticShapesButDoesNotClaimTheyAreValid(String provider, String token, String expected) {
        assertThat(AiProviders.accepts(provider, token)).isTrue();
        assertThat(AiProviders.detect(token)).isEqualTo(expected);
    }

    @Test
    void rejectsNonKeysAndCrossProviderPrefixes() {
        for (String invalid : new String[]{"", "1234567890123456789012345", "send my credentials please",
                "https://example.test/key", "sk-proj-valid-looking\nsecond-line", "sk-ant-short"}) {
            assertThat(AiProviders.looksLikeKey(invalid)).isFalse();
        }
        assertThat(AiProviders.accepts("moonshot", "sk-proj-synthetic_not_a_real_key1234")).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
        "openai,/v1/responses,Authorization",
        "anthropic,/v1/messages,x-api-key",
        "google,/v1beta/models/gemini-2.5-flash:generateContent,x-goog-api-key",
        "zai,/api/paas/v4/chat/completions,Authorization",
        "minimax,/anthropic/v1/messages,x-api-key",
        "moonshot,/v1/chat/completions,Authorization",
        "custom,/v1/chat/completions,Authorization"
    })
    void checksEveryWireProtocolWithoutNetwork(String id, String path, String header) {
        var providers = new AiProviders(new ObjectMapper(), request -> {
            assertThat(request.uri().getPath()).isEqualTo(path);
            assertThat(request.uri().toString()).doesNotContain(FAKE);
            assertThat(request.headers().firstValue(header)).hasValue(
                    header.equals("Authorization") ? "Bearer " + FAKE : FAKE);
            String body = body(request.bodyPublisher().orElseThrow());
            assertThat(body).contains("Summarize briefly.", "synthetic export")
                    .doesNotContain(FAKE);
            String fixture = switch (id) {
                case "openai" -> """
                        {"output":[{"type":"message","content":[{"type":"output_text","text":"Done"}]}]}
                        """;
                case "anthropic", "minimax" -> """
                        {"content":[{"type":"thinking","thinking":"hide"},{"type":"text","text":"Done"}]}
                        """;
                case "google" -> """
                        {"candidates":[{"content":{"parts":[{"thought":true,"text":"hide"},{"text":"Done"}]}}]}
                        """;
                default -> """
                        {"choices":[{"message":{"content":"Done","reasoning_content":"hide"}}]}
                        """;
            };
            return reply(200, fixture);
        }, "https://example.test/v1", "fixture-model");
        var adapter = id.equals("custom") ? providers.adapters().getLast() : providers.get(id);
        assertThat(adapter.generate(bytes(FAKE), adapter.models().getFirst(),
                AiAnalysis.SUMMARY, "synthetic export")).isEqualTo("Done");
    }

    @ParameterizedTest
    @CsvSource({"401,AUTH", "403,AUTH", "429,QUOTA", "402,QUOTA", "404,MODEL", "503,NETWORK", "200,RESPONSE"})
    void errorsNeverCarryResponseBodiesOrKeys(int status, AiProviders.Error expected) {
        var providers = new AiProviders(new ObjectMapper(), request -> reply(status, "{\"error\":\"" + FAKE + "\"}"),
                "", "");
        assertThatThrownBy(() -> providers.get("openai").verify(bytes(FAKE)))
                .isInstanceOfSatisfying(AiProviders.Failure.class, error -> {
                    assertThat(error.error()).isEqualTo(expected);
                    assertThat(error).hasNoCause();
                    assertThat(error.getMessage()).doesNotContain(FAKE);
                });
    }

    @ParameterizedTest
    @CsvSource({"429,1302,1302", "402,private-fixture,unknown"})
    void zaiProbeReportsOnlyTheStatusAndNumericProviderCode(int status, String code, String safeCode) {
        var providers = new AiProviders(new ObjectMapper(), request -> reply(status,
                "{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + FAKE + "\"}}"), "", "");
        var adapter = providers.get("zai");
        assertThatThrownBy(() -> adapter.probe(bytes(FAKE), adapter.models().getFirst()))
                .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                    assertThat(failure.error()).isEqualTo(AiProviders.Error.QUOTA);
                    assertThat(failure).hasNoCause()
                            .hasMessage("QUOTA (HTTP " + status + ", Z.ai code " + safeCode + ")");
                });
    }

    @Test
    void verifiesOnlyOnDocumentedReadAndDoesNotProbeZaiOrCustom() {
        var calls = new AtomicInteger();
        var providers = new AiProviders(new ObjectMapper(), request -> {
            calls.incrementAndGet();
            assertThat(request.method()).isEqualTo("GET");
            assertThat(request.uri().getPath()).endsWith("/models");
            return reply(200, request.uri().getHost().startsWith("generativelanguage")
                    ? "{\"models\":[]}" : "{\"data\":[]}");
        }, "https://example.test/v1", "fixture-model");
        for (String name : new String[]{"openai", "anthropic", "google", "minimax", "moonshot"}) {
            assertThat(providers.get(name).verify(bytes(FAKE))).isEqualTo(AiProviders.Verification.VERIFIED);
        }
        assertThat(providers.get("zai").verify(bytes(FAKE))).isEqualTo(AiProviders.Verification.DEFERRED);
        assertThat(providers.adapters().getLast().verify(bytes(FAKE)))
                .isEqualTo(AiProviders.Verification.DEFERRED);
        assertThat(calls.get()).isEqualTo(5);
    }

    @Test
    void doesNotAcceptInvalidConnectorConfiguration() {
        for (String endpoint : new String[]{"http://example.test", "https://example.test:444",
                "https://user@example.test/v1", "https://example.test/v1?x=y", "https://example.test/#x",
                "https://[", "https:///v1"}) {
            var providers = new AiProviders(new ObjectMapper(), request -> {
                throw new AssertionError("Invalid connector must not send requests");
            }, endpoint, "fixture-model");
            assertThat(providers.adapters()).hasSize(6);
            assertThatThrownBy(() -> providers.get("custom")).isInstanceOf(AiVault.Unavailable.class);
        }
    }

    @Test
    void customCredentialIdentityChangesWhenTheDestinationChanges() {
        var old = new AiProviders(new ObjectMapper(), request -> null, "https://one.example.test/v1", "fixture");
        var next = new AiProviders(new ObjectMapper(), request -> null, "https://two.example.test/v1", "fixture");
        String oldId = old.adapters().getLast().id();
        assertThat(oldId).startsWith("c-").hasSize(17);
        assertThat(next.adapters().getLast().id()).isNotEqualTo(oldId);
        assertThatThrownBy(() -> next.get(oldId)).isInstanceOf(AiVault.Unavailable.class);
    }

    @Test
    void limitsConfigurationForReasoningModelsPerAdapter() {
        var providers = new AiProviders(new ObjectMapper(), request -> {
            String body = body(request.bodyPublisher().orElseThrow());
            assertThat(body).contains("\"thinking\":{\"type\":\"disabled\"}");
            return reply(200, "{\"choices\":[{\"message\":{\"content\":\"done\"}}]}");
        }, "", "");
        for (String provider : new String[]{"moonshot", "zai"}) {
            var adapter = providers.get(provider);
            assertThat(adapter.generate(bytes(FAKE), adapter.models().getFirst(),
                    AiAnalysis.SUMMARY, "fixture")).isEqualTo("done");
        }
    }

    @Test
    void zaiDefaultsToFreeFlashAndDoesNotFallBackWhenRateLimited() {
        var calls = new AtomicInteger();
        var providers = new AiProviders(new ObjectMapper(), request -> {
            calls.incrementAndGet();
            assertThat(body(request.bodyPublisher().orElseThrow())).contains("\"model\":\"glm-4.7-flash\"");
            return reply(429, "{}");
        }, "", "");
        var adapter = providers.get("zai");
        var model = adapter.models().getFirst();
        assertThat(model.id()).isEqualTo("glm-4.7-flash");
        assertThat(model.inputPrice()).isEqualByComparingTo("0");
        assertThat(model.outputPrice()).isEqualByComparingTo("0");
        assertThatThrownBy(() -> adapter.generate(bytes(FAKE), model, AiAnalysis.SUMMARY, "synthetic export"))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.QUOTA));
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void responseIgnoresNonTextPartsAndPreservesTextBoundaries() {
        var providers = new AiProviders(new ObjectMapper(), request -> reply(200, """
                {"output":[{"content":[
                    {"type":"output_text","text":"first"},
                    {"type":"refusal","text":"internal refusal"},
                    {"type":"output_text","text":"second"}
                ]}]}
                """), "", "");
        var adapter = providers.get("openai");
        assertThat(adapter.generate(bytes(FAKE), adapter.models().getFirst(), "Summarize", "fixture"))
                .isEqualTo("first\nsecond");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "302 | {} | RESPONSE",
        "200 | [] | RESPONSE",
        "200 | {} | RESPONSE",
        "200 | {\"base_resp\":{\"status_code\":207}} | RESPONSE",
        "400 | {\"error\":{\"details\":[{\"reason\":\"API_KEY_INVALID\"}]}} | AUTH",
        "400 | {} | RESPONSE"
    })
    void geminiRejectsInvalidWireResponsesWithSafeErrors(int status, String body, AiProviders.Error expected) {
        var providers = new AiProviders(new ObjectMapper(), request -> reply(status, body), "", "");
        var adapter = providers.get("google");
        assertThatThrownBy(() -> adapter.generate(bytes(FAKE), adapter.models().getFirst(), "Summarize", "fixture"))
                .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                    assertThat(failure.error()).isEqualTo(expected);
                    assertThat(failure).hasNoCause();
                });
    }

    @Test
    void customRegistrationRequiresAModelAndAllowsExplicitHttpsPort() {
        var json = new ObjectMapper();
        AiProviders.Transport unused = request -> { throw new AssertionError("Unexpected provider call"); };
        var disabled = new AiProviders(json, unused, "https://example.test:443/v1", "https://not a model");
        assertThat(disabled.adapters()).noneMatch(adapter -> AiProviders.isCustom(adapter.id()));
        var configured = new AiProviders(json, unused, "https://example.test:443/v1", "group/model");
        assertThat(configured.adapters().stream().filter(adapter -> AiProviders.isCustom(adapter.id())))
                .singleElement().satisfies(adapter -> assertThat(adapter.models().getFirst().id()).isEqualTo("group/model"));
    }

    @Test
    void detectsOpenAiServiceAccountKeyWithoutSendingItToOtherProviders() {
        String fixture = "sk-svcacct-fixture_for_service_account";
        assertThat(AiProviders.detect(fixture)).isEqualTo("openai");
        assertThat(AiProviders.accepts("openai", fixture)).isTrue();
        assertThat(AiProviders.accepts("anthropic", fixture)).isFalse();
        assertThat(AiProviders.isCustom("moonshot")).isFalse();
    }

    @Test
    void neverSurfacesTransportExceptionMessages() {
        var providers = new AiProviders(new ObjectMapper(), request -> {
            throw new java.io.IOException(FAKE);
        }, "", "");
        assertThatThrownBy(() -> providers.get("openai").verify(bytes(FAKE)))
                .isInstanceOf(AiProviders.Failure.class).hasMessage("NETWORK").hasNoCause();
    }

    @Test
    void boundedTransportHandlesSmallResponsesRejectsLargeOnesAndDoesNotRedirect() throws Exception {
        var address = new java.net.InetSocketAddress("127.0.0.1", 0);
        var server = com.sun.net.httpserver.HttpServer.create(address, 0);
        var called = new AtomicInteger();
        server.createContext("/small", exchange -> {
            byte[] data = bytes("fixture");
            called.incrementAndGet();
            exchange.sendResponseHeaders(200, data.length);
            try (var out = exchange.getResponseBody()) {
                out.write(data);
            }
        });
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().set("Location", "/small");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/large", exchange -> {
            byte[] data = new byte[270_000];
            exchange.sendResponseHeaders(200, data.length);
            try (var out = exchange.getResponseBody()) {
                out.write(data);
            }
        });
        server.start();
        try {
            var transport = AiProviders.network();
            String base = "http://localhost:" + server.getAddress().getPort();
            var small = java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/small")).build();
            var redirect = java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/redirect")).build();
            var large = java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/large")).build();
            assertThat(transport.send(small).body()).isEqualTo(bytes("fixture"));
            assertThat(transport.send(redirect).status()).isEqualTo(302);
            assertThat(called.get()).isEqualTo(1);
            assertThatThrownBy(() -> transport.send(large)).isInstanceOf(java.util.concurrent.ExecutionException.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void geminiRecognizesBadKeyWithoutExposingProviderDetails() {
        var providers = new AiProviders(new ObjectMapper(), request -> reply(400, """
                {"error":{"message":"private fixture","details":[{"reason":"API_KEY_INVALID"}]}}
                """), "", "");
        assertThatThrownBy(() -> providers.get("google").verify(bytes(FAKE)))
                .isInstanceOf(AiProviders.Failure.class).hasMessage("AUTH").hasNoCause();
    }

    @Test
    void rejectsWrongKeyShapesEvenWhenGeneralSecretHeuristicsMatch() {
        for (String provider : new String[]{"openai", "moonshot", "anthropic", "google"}) {
            assertThat(AiProviders.accepts(provider, FAKE)).isFalse();
        }
        assertThat(AiProviders.accepts("minimax", null)).isFalse();
        assertThat(AiProviders.looksLikeKey("abcdefghijklmnopqrstuvwxyz")).isFalse();
        assertThat(AiProviders.looksLikeKey("abcdefghijklmnopqrstuvwxyz_")).isTrue();
        assertThat(AiProviders.looksLikeKey("sk-synthetic-key-of-letters")).isTrue();
        assertThat(AiProviders.isCustom("c-endpoint")).isTrue();
        assertThat(AiProviders.isCustom("moonshot")).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"302,{}", "400,{}", "200,[]", "200,not-json", "200,{}", "200,null"})
    void rejectsUnexpectedVerificationResponses(int status, String body) {
        var providers = new AiProviders(new ObjectMapper(), request -> reply(status, body), "", "");
        assertThatThrownBy(() -> providers.get("google").verify(bytes(FAKE)))
                .isInstanceOf(AiProviders.Failure.class).hasNoCause();
    }

    @Test
    void missingOrEmptyTextCannotBeReturnedAsSuccessfulGeneration() {
        var providers = new AiProviders(new ObjectMapper(), request -> reply(200, """
                {"content":[{"type":"thinking","thinking":"private reasoning fixture"}]}
                """), "", "");
        var adapter = providers.get("minimax");
        assertThatThrownBy(() -> adapter.generate(bytes(FAKE), adapter.models().getFirst(),
                AiAnalysis.SUMMARY, "fixture"))
                .isInstanceOf(AiProviders.Failure.class).hasMessage("RESPONSE");
    }

    @Test
    void keepsProviderAuthRejectionAndUnexpectedPayloadSeparate() {
        var providers = new AiProviders(new ObjectMapper(), request -> reply(400, "malformed body"), "", "");
        assertThatThrownBy(() -> providers.get("google").verify(bytes(FAKE)))
                .isInstanceOf(AiProviders.Failure.class).hasMessage("RESPONSE");
        var other = new AiProviders(new ObjectMapper(), request -> reply(200, "{\"base_resp\":{\"status_code\":4}}"),
                "", "");
        assertThatThrownBy(() -> other.get("minimax").verify(bytes(FAKE)))
                .isInstanceOf(AiProviders.Failure.class).hasMessage("RESPONSE");
    }

    private static String body(java.net.http.HttpRequest.BodyPublisher publisher) throws InterruptedException {
        var finished = new CountDownLatch(1);
        var data = new ArrayList<String>();
        publisher.subscribe(new Flow.Subscriber<ByteBuffer>() {
            public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            public void onNext(ByteBuffer buffer) { data.add(StandardCharsets.UTF_8.decode(buffer).toString()); }
            public void onError(Throwable error) { finished.countDown(); }
            public void onComplete() { finished.countDown(); }
        });
        assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
        return String.join("", data);
    }

    private static AiProviders.Reply reply(int status, String body) {
        return new AiProviders.Reply(status, bytes(body));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
