package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiProvidersTest {
    private static final String FAKE = "fake_credential_123456789012345678";

    @Test
    void parsesActualProviderResponseData() throws Exception {
        var parser = new AiProviderResponse(new ObjectMapper(), "openai");
        assertThat(parser.read(200, false, bytes("{\"data\":[]}")) .path("data").isArray()).isTrue();
        assertThatThrownBy(() -> parser.read(429, true,
                bytes("{\"error\":{\"code\":\"insufficient_quota\"}}")))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.QUOTA));
    }

    @Test
    void parsesVisibleProviderOutputWithoutReasoningParts() throws Exception {
        var body = new ObjectMapper().readTree("""
                {"content":[{"type":"thinking","thinking":"private"},{"type":"text","text":"Done"}]}
                """);
        assertThat(AiProviderContent.text(AiProviders.Protocol.MESSAGES, body)).isEqualTo("Done");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"anthropic", "openrouter"})
    void interruptionDuringGenerationPreservesInterruptAndDoesNotRetry(String provider) {
        var requests = new AtomicInteger();
        var adapter = new AiProviders(new ObjectMapper(), request -> {
            requests.incrementAndGet();
            throw new InterruptedException(FAKE);
        }, "", "").get(provider);
        try {
            assertThatThrownBy(() -> adapter.probeRecap(bytes(FAKE), adapter.models().getFirst()))
                    .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                        assertThat(failure.error()).isEqualTo(AiProviders.Error.NETWORK);
                        assertThat(failure).hasNoCause().hasMessageNotContaining(FAKE);
                    });
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(requests).hasValue(1);
        } finally {
            Thread.interrupted();
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "openai", "anthropic", "google", "minimax", "zai", "moonshot", "openrouter"
    })
    void connectionResetAfterSubmittingProbeDoesNotResendOrLeakDetails(String provider) {
        var calls = new AtomicInteger();
        var adapter = new AiProviders(new ObjectMapper(), request -> {
            calls.incrementAndGet();
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.timeout().orElseThrow().toSeconds()).isEqualTo(60);
            throw new java.net.SocketException("Connection reset " + FAKE);
        }, "", "").get(provider);
        assertThatThrownBy(() -> adapter.probeRecap(bytes(FAKE), adapter.models().getFirst()))
                .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                    assertThat(failure.error()).isEqualTo(AiProviders.Error.NETWORK);
                    assertThat(failure).hasNoCause().hasMessageNotContaining(FAKE);
                });
        assertThat(calls).hasValue(1);
    }

    @Test
    void latestAccessibleModelsFirstAndEffortMatchesProbeAndRecap() {
        var json = new ObjectMapper();
        var calls = new AtomicInteger();
        var adapter = new AiProviders(json, request -> {
            if (request.method().equals("GET")) return reply(200, """
                    {"data":[{"id":"gpt-4.1","created":1},{"id":"gpt-6.2-sol","created":3},
                      {"id":"gpt-6.3-astra-2026-10-12","created":4},{"id":"gpt-6-image","created":5},
                      {"id":"gpt-6-luna","created":2},{"id":"o3-deep-research","created":6}]}
                    """);
            var payload = json.readTree(body(request.bodyPublisher().orElseThrow()));
            assertThat(payload.at("/reasoning/effort").asText()).isEqualTo("high");
            assertThat(payload.path("store").booleanValue()).isFalse();
            calls.incrementAndGet();
            return reply(200, """
                    {"output":[{"content":[{"type":"output_text","text":"OK"}]}]}
                    """);
        }, "", "").get("openai");
        var models = adapter.listTextModels(bytes(FAKE));
        assertThat(models).extracting(AiProviders.Model::id)
                .containsExactly("gpt-6.3-astra-2026-10-12", "gpt-6.2-sol", "gpt-6-luna", "gpt-4.1");
        assertThatThrownBy(() -> models.getFirst().withEffort("none")).isInstanceOf(AiProviders.Failure.class);
        var selected = models.getFirst().withEffort("high");
        assertThat(AiProviders.probeOutputTokens("openai", selected)).isEqualTo(1024);
        assertThat(AiProviders.extendedProbeOutputTokens(selected)).isEqualTo(4096);
        adapter.probeRecap(bytes(FAKE), selected);
        adapter.generateRecap(bytes(FAKE), selected, "summary", "fixture");
        assertThat(calls.get()).isEqualTo(2);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "gpt-6-luna,max", "gpt-5.5-pro,medium", "gpt-5.4-mini,none", "gpt-5.1,high",
            "gpt-5-mini,minimal", "o3,medium"})
    void supportedEffortFamilies(String id, String value) {
        assertThat(AiProviders.efforts(id)).contains(value);
    }

    @Test
    void distinguishesProviderDeadlineFromBadResponseAndPreservesNoRequestDetails() {
        var adapter = new AiProviders(new ObjectMapper(), request -> {
            throw new java.net.http.HttpTimeoutException(FAKE);
        }, "", "").get("openai");
        assertThatThrownBy(() -> adapter.verify(bytes(FAKE)))
                .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                    assertThat(failure.error()).isEqualTo(AiProviders.Error.TIMEOUT);
                    assertThat(failure).hasNoCause().hasMessageNotContaining(FAKE);
                });
        assertGenerationError(529, "", AiProviders.Error.OVERLOAD);
        assertGenerationError(400, "bad gateway", AiProviders.Error.RESPONSE);
    }

    @Test
    void invalidBundledCatalogStopsStartupBeforeAnyRequest() throws Exception {
        var parser = org.mockito.Mockito.mock(ObjectMapper.class);
        var mapper = new ObjectMapper();
        org.mockito.Mockito.when(parser.readTree(org.mockito.ArgumentMatchers.any(java.io.InputStream.class)))
                .thenReturn(mapper.readTree("{}"), mapper.readTree("""
                        {"openai":[{"id":"invalid/model"}]}
                        """))
                .thenThrow(new java.io.IOException("bad resource"));
        for (String message : List.of("Empty bundled AI model list", "Invalid bundled AI model ID",
                "Cannot read the bundled AI model catalog")) {
            assertThatThrownBy(() -> new AiProviders(parser, request -> {
                throw new AssertionError("Unexpected transport");
            }, "", "")).isInstanceOf(IllegalStateException.class).hasMessage(message);
        }
    }

    @Test
    void serializationFailureNeverSendsChatOrLeaksTheInput() throws Exception {
        var mapper = org.mockito.Mockito.spy(new ObjectMapper());
        var providers = new AiProviders(mapper, request -> {
            throw new AssertionError("Transport must not see an invalid request");
        }, "", "");
        org.mockito.Mockito.doThrow(new com.fasterxml.jackson.core.JsonProcessingException(FAKE) {})
                .when(mapper).writeValueAsString(org.mockito.ArgumentMatchers.any());
        for (String id : List.of("openai", "openrouter")) {
            var adapter = providers.get(id);
            assertThatThrownBy(() -> adapter.generateRecap(bytes(FAKE), adapter.models().getFirst(), "ask", FAKE))
                    .isInstanceOf(AiProviders.Failure.class).hasMessage("RESPONSE").hasNoCause();
        }
    }

    @Test
    void successfulMiniMaxBusinessCodeAndFinalStopReasonAllowOnlyVisibleText() throws Exception {
        var parser = new AiProviderResponse(new ObjectMapper(), "minimax");
        var result = parser.read(200, true, bytes("""
                {"base_resp":{"status_code":0},"stop_reason":"end_turn",
                 "content":[{"type":"thinking","thinking":"private"},{"type":"text","text":"done"}]}
                """));
        assertThat(AiProviderContent.text(AiProviders.Protocol.MESSAGES, result)).isEqualTo("done");
    }

    @Test
    void geminiPagesAreEncodedAndGenerationRequiresACompleteCandidate() {
        var calls = new AtomicInteger();
        var provider = new AiProviders(new ObjectMapper(), request -> {
            switch (calls.incrementAndGet()) {
                case 1 -> {
                    return reply(200, """
                            {"models":[],"nextPageToken":"a+/=b"}
                            """);
                }
                case 2 -> {
                    assertThat(request.uri().getRawQuery()).isEqualTo("pageToken=a%2B%2F%3Db");
                    return reply(200, """
                            {"models":[{"name":"models/gemini-text","supportedGenerationMethods":["generateContent"]}]}
                            """);
                }
                default -> {
                    return reply(200, """
                            {"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"Answer"}]}}]}
                            """);
                }
            }
        }, "", "").get("google");
        var model = provider.listTextModels(bytes(FAKE)).getFirst();
        assertThat(provider.generateRecap(bytes(FAKE), model, "question", "data")).isEqualTo("Answer");
        assertThat(calls.get()).isEqualTo(3);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"zai", "moonshot", "openrouter"})
    void chatCompletionWithAnEmbeddedChoiceErrorNeverLeaksPartialText(String id) throws Exception {
        byte[] input = bytes("""
                {"choices":[{"finish_reason":"stop","error":{"code":500},"message":{"content":"partial"}}]}
                """);
        var result = "openrouter".equals(id)
                ? new OpenRouterAdapter(new ObjectMapper(), AiProviderTransport.network())
                        .response(200, "/chat/completions", true, input)
                : new AiProviderResponse(new ObjectMapper(), id).read(200, true, input);
        assertThatThrownBy(() -> AiProviders.chatText(result))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.RESPONSE));
    }

    @Test
    void shortensLastPageToRemainingBudgetAndRejectsLateSuccess() {
        var clock = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE - TimeUnit.SECONDS.toNanos(1));
        var calls = new AtomicInteger();
        var provider = new AiProviders(new ObjectMapper(), request -> {
            int page = calls.incrementAndGet();
            assertThat(request.timeout().orElseThrow().toSeconds()).isEqualTo(page == 4 ? 6 : 8);
            clock.addAndGet(TimeUnit.SECONDS.toNanos(8));
            return reply(200, page == 4 ? "{\"data\":[]}" :
                    "{\"data\":[],\"has_more\":true,\"last_id\":\"page" + page + "\"}");
        }, "", "", clock::get).get("anthropic");
        assertThatThrownBy(() -> provider.listTextModels(bytes(FAKE)))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.TIMEOUT));
        assertThat(calls.get()).isEqualTo(4);
    }

    @Test
    void offersDocumentedKimiVariantsWhenPresentInLiveCatalog() {
        var provider = new AiProviders(new ObjectMapper(), request -> reply(200, """
                {"data":[{"id":"kimi-k3.1-pro-highspeed"},{"id":"kimi-k2.7-code"}]}
                """), "", "").get("moonshot");
        assertThat(provider.listTextModels(bytes(FAKE))).extracting(AiProviders.Model::id)
                .containsExactly("kimi-k2.7-code", "kimi-k3.1-pro-highspeed");
    }

    @Test
    void lunaUsesLowReasoningOnlyInItsOwnResponsesRequests() {
        var json = new ObjectMapper();
        var adapter = new AiProviders(json, request -> {
            if (request.method().equals("GET")) {
                return reply(200, """
                        {"data":[{"id":"gpt-6-luna"},{"id":"gpt-4.1-mini"}]}
                        """);
            }
            assertThat(request.uri().getPath()).isEqualTo("/v1/responses");
            var payload = json.readTree(body(request.bodyPublisher().orElseThrow()));
            assertThat(payload.path("store").booleanValue()).isFalse();
            if (payload.path("model").asText().equals("gpt-6-luna")) {
                assertThat(payload.path("service_tier").asText()).isEqualTo("default");
                assertThat(payload.at("/reasoning/effort").asText()).isEqualTo("low");
                assertThat(payload.path("max_output_tokens").asInt()).isEqualTo(1024);
            } else {
                assertThat(payload.has("reasoning")).isFalse();
            }
            return reply(200, """
                    {"status":"completed","output":[{"content":[{"type":"output_text","text":"OK"}]}]}
                    """);
        }, "", "").get("openai");
        var models = adapter.listTextModels(bytes(FAKE));
        assertThat(models).extracting(AiProviders.Model::id).containsExactlyInAnyOrder("gpt-6-luna", "gpt-4.1-mini");
        models.forEach(model -> adapter.probeRecap(bytes(FAKE), model));
    }

    @Test
    void geminiAuthKeysAreRecognizedEvenOutsideTheCredentialFlow() {
        String key = "AQ." + "x".repeat(37);
        assertThat(AiProviders.recognizableKey(key)).isTrue();
        assertThat(AiProviders.detect(key)).isEqualTo("google");
        assertThat(AiProviders.accepts("google", key)).isTrue();
        assertThat(AiProviders.accepts("zai", key)).isFalse();
    }

    @Test
    void anthropicResourceDenialDoesNotInvalidateTheCredential() {
        var parser = new AiProviderResponse(new ObjectMapper(), "anthropic");
        assertThatThrownBy(() -> parser.read(403, true, bytes("""
                {"type":"error","error":{"type":"permission_error","message":"restricted"}}
                """))).isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.POLICY));
    }

    @ParameterizedTest
    @CsvSource({"1001,TIMEOUT","1002,QUOTA","1004,AUTH","1008,QUOTA","2049,AUTH",
            "1026,POLICY", "1027,POLICY", "1046,POLICY", "2022,MODEL", "9999,RESPONSE"})
    void minimaxBusinessErrorsOverrideAnyPartialText(int status, AiProviders.Error expected) {
        var parser = new AiProviderResponse(new ObjectMapper(), "minimax");
        assertThatThrownBy(() -> parser.read(200, true, bytes("""
                {"content":[{"type":"text","text":"partial"}],"base_resp":{"status_code":%d}}
                """.formatted(status))))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(expected));
    }

    @Test
    void geminiAndClaudeRespectReportedOutputLimits() {
        var providers = new AiProviders(new ObjectMapper(), request -> reply(200, """
                {"models":[{"name":"models/gemini-text","supportedGenerationMethods":["generateContent"],
                            "inputTokenLimit":9000,"outputTokenLimit":77}],
                 "data":[{"id":"claude-test","max_input_tokens":9000,"max_tokens":77}]}
                """), "", "");
        for (String id : List.of("google", "anthropic")) {
            var model = providers.get(id).listTextModels(bytes(FAKE)).getFirst();
            assertThat(model.outputTokens()).isEqualTo(77);
            assertThat(model.inputBudget()).isEqualTo(8923);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "minimax,MiniMax-M4,/max_tokens,1024", "minimax,MiniMax-M3.1-Flash,/max_tokens,1024",
            "google,gemini-2.5-pro,/generationConfig/maxOutputTokens,1024",
            "moonshot,kimi-k3,/max_completion_tokens,1024", "openai,gpt-5-mini,/max_output_tokens,1024",
            "openai,gpt-4.1,/max_output_tokens,128", "moonshot,kimi-k2.6,/max_completion_tokens,128",
            "zai,glm-4.7-flash,/max_tokens,128", "anthropic,claude-haiku-4-5,/max_tokens,128"
    })
    void budgetsReasoningDuringOneProbe(String provider, String id, String path, int expected) {
        var calls = new AtomicInteger();
        var json = new ObjectMapper();
        var adapter = new AiProviders(json, request -> {
            calls.incrementAndGet();
            var payload = json.readTree(body(request.bodyPublisher().orElseThrow()));
            assertThat(payload.at(path).asInt()).isEqualTo(expected);
            return reply(200, """
                    {"output":[{"content":[{"type":"output_text","text":"OK"}]}],
                     "content":[{"type":"text","text":"OK"}],
                     "choices":[{"message":{"content":"OK"}}],
                     "candidates":[{"content":{"parts":[{"text":"OK"}]}}]}
                    """);
        }, "", "").get(provider);
        adapter.probeRecap(bytes(FAKE), adapter.models().stream()
                .filter(model -> model.id().equals(id)).findFirst().orElseThrow());
        assertThat(calls).hasValue(1);
    }

    @ParameterizedTest
    @CsvSource({
            "minimax,MiniMax-M3,128", "minimax,MiniMax-M4,1024", "minimax,MiniMax-M7,128",
            "google,gemini-2.5-flash,1024", "google,gemini-2.5-flash-lite,128",
            "google,gemini-3.1-pro-preview,1024", "google,gemini-unknown,128",
            "moonshot,kimi-k2.7-code,1024", "moonshot,kimi-new,128",
            "zai,glm-5.3,1024", "zai,glm-4.7,1024", "zai,glm-4.5-flash,128",
            "openai,o3,1024", "openai,gpt-4o,128", "openrouter,openrouter/free,128"
    })
    void advertisedProbeLimitsAlwaysRespectTheModelCeiling(String provider, String id, int expected) {
        var model = new AiProviders.Model(id, 8192, null, null);
        assertThat(AiProviders.probeOutputTokens(provider, model)).isEqualTo(expected);
        var small = new AiProviders.Model(id, 8192, null, null, 73, false);
        assertThat(AiProviders.probeOutputTokens(provider, small)).isEqualTo(73);
        assertThat(AiProviders.extendedProbeOutputTokens(small)).isEqualTo(73);
    }

    @Test
    void incompleteReasoningExhaustingProbeBudgetIsDistinctFromOtherFailures() {
        var calls = new AtomicInteger();
        var adapter = new AiProviders(new ObjectMapper(), request -> {
            calls.incrementAndGet();
            return reply(200, """
                    {"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},
                     "output":[{"type":"reasoning","summary":[]}]}
                    """);
        }, "", "").get("openai");
        assertThatThrownBy(() -> adapter.probeRecap(bytes(FAKE), adapter.models().getFirst()))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error().name()).isEqualTo("OUTPUT_LIMIT"));
        assertThat(calls).hasValue(1);
    }

    @Test
    void rejectsScalarsAndIncompleteMessageItems() {
        assertGenerationError(200, """
                {"output":[{"type":"message","status":"incomplete","content":[{"type":"output_text","text":"OK"}]}]}
                """, AiProviders.Error.RESPONSE);
        assertGenerationError(200, """
                {"output":[{"content":[{"type":"output_text","text":123}]}]}
                """, AiProviders.Error.RESPONSE);
        assertGenerationError(200, "not json", AiProviders.Error.RESPONSE);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"openai", "anthropic", "minimax", "google"})
    void rejectsNonblankPartialAnswersEvenDuringProbe(String provider) {
        String response = switch (provider) {
            case "openai" -> """
                    {"status":"incomplete","output":[{"type":"message","content":[{"type":"output_text","text":"OK"}]}]}
                    """;
            case "google" -> """
                    {"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"text":"OK"}]}}]}
                    """;
            default -> """
                    {"stop_reason":"max_tokens","content":[{"type":"text","text":"OK"}]}
                    """;
        };
        var protocol = switch (provider) {
            case "openai" -> AiProviders.Protocol.RESPONSES;
            case "google" -> AiProviders.Protocol.GEMINI;
            default -> AiProviders.Protocol.MESSAGES;
        };
        var parser = new AiProviderResponse(new ObjectMapper(), provider);
        assertThatThrownBy(() -> AiProviderContent.text(protocol, parser.read(200, true, bytes(response))))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error().name())
                                .isEqualTo(provider.equals("openai") ? "RESPONSE" : "OUTPUT_LIMIT"));
        assertThatThrownBy(() -> AiProviderContent.text(protocol, parser.read(200, true, bytes(response))))
                .isInstanceOf(AiProviders.Failure.class);
    }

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
        assertThat(AiProviders.accepts("openai", "sk-or-v1-fixture_openrouter_credential123456")).isFalse();
        assertThat(AiProviders.accepts("zai", "sk-or-v1-fixture_openrouter_credential123456")).isFalse();
        assertThat(AiProviders.accepts("openrouter", "sk-or-v1-fixture_openrouter_credential123456")).isTrue();
        assertThat(AiProviders.accepts("c-fixture-provider", "AIzaSyntheticFixture1234567890")).isTrue();
        assertThat(AiProviders.isCustom("c-fixture-provider")).isTrue();
        assertThat(AiProviders.isCustom("custom")).isTrue();
        assertThat(AiProviders.isCustom("openai")).isFalse();
    }

    @Test
    void recognizesPastedSettingsWithoutBlockingQuestionsAboutTheirNames() {
        assertThat(AiProviders.recognizableKey("export GOOGLE_API_KEY='AIza" + "k".repeat(35) + "'")).isTrue();
        assertThat(AiProviders.recognizableKey("config:\n  token: " + "ab".repeat(16) + "." + "s".repeat(16))).isTrue();
        assertThat(AiProviders.recognizableKey("What does Authorization: Bearer mean?")).isFalse();
        assertThat(AiProviders.recognizableKey("Show GOOGLE_API_KEY and ANTHROPIC_API_KEY in this export")).isFalse();
        assertThat(AiProviders.recognizableKey("Authorization: Bearer sk-...")).isFalse();
        assertThat(AiProviders.recognizableKey("Which task-release_notes_december_2026 was approved?")).isFalse();
        assertThat(AiProviders.recognizableKey(null)).isFalse();
    }

    @Test
    void recognizesOnlyProviderPrefixesOrTheDocumentedOpaqueKeyShape() {
        assertThat(AiProviders.recognizableKey("sk-ant-fixture_12345678901234567890")).isTrue();
        assertThat(AiProviders.recognizableKey("sk-generic-fixture_12345678901234567890")).isTrue();
        assertThat(AiProviders.recognizableKey("AIzaFixture_1234567890123456789012")).isTrue();
        assertThat(AiProviders.recognizableKey("a".repeat(30) + "1f." + "b".repeat(16))).isTrue();
        assertThat(AiProviders.recognizableKey(FAKE)).isFalse();
        assertThat(AiProviders.recognizableKey("short")).isFalse();
    }

    @Test
    void ignoresMalformedOptionalCustomConnectorConfiguration() {
        for (String[] config : new String[][]{
                {"http://example.test/v1", "fixture-model"},
                {"https://user@example.test/v1", "fixture-model"},
                {"https://example.test/v1?token=x", "fixture-model"},
                {"https://example.test/v1#fragment", "fixture-model"},
                {"https://example.test:444/v1", "fixture-model"},
                {"https://example.test/v1", "bad model"}
        }) {
            var providers = new AiProviders(new ObjectMapper(), AiProviders.network(), config[0], config[1]);
            assertThat(providers.adapters()).noneMatch(adapter -> AiProviders.isCustom(adapter.id()));
        }
    }

    @ParameterizedTest
    @CsvSource({
        "openai,/v1/responses,Authorization",
        "anthropic,/v1/messages,x-api-key",
        "google,/v1beta/models/gemini-3.5-flash-lite:generateContent,x-goog-api-key",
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
    @CsvSource({"101,RESPONSE", "401,AUTH", "403,CATALOG_FORBIDDEN", "429,OVERLOAD", "402,QUOTA", "404,MODEL", "503,OVERLOAD", "408,TIMEOUT", "504,TIMEOUT", "502,NETWORK", "400,RESPONSE", "200,RESPONSE"})
    void errorsNeverCarryResponseBodiesOrKeys(int status, AiProviders.Error expected) {
        var parser = new AiProviderResponse(new ObjectMapper(), "openai");
        assertThatThrownBy(() -> parser.read(status, false, bytes("{\"error\":\"" + FAKE + "\"}")))
                .isInstanceOfSatisfying(AiProviders.Failure.class, error -> {
                    assertThat(error.error()).isEqualTo(expected);
                    assertThat(error).hasNoCause();
                    assertThat(error.getMessage()).doesNotContain(FAKE);
                    assertThat(error.providerStatus()).isNull();
                    assertThat(error.providerCode()).isNull();
                });
    }

    @ParameterizedTest
    @CsvSource({"rate_limit_exceeded,OVERLOAD", "insufficient_quota,QUOTA", "billing_hard_limit_reached,QUOTA"})
    void distinguishesOpenAiRateLimitsFromExhaustedBilling(String reason, AiProviders.Error expected) {
        var parser = new AiProviderResponse(new ObjectMapper(), "openai");
        assertThatThrownBy(() -> parser.read(429, false, bytes("{\"error\":{\"type\":\"" + reason + "\"}}")))
                .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> assertThat(failure.error()).isEqualTo(expected));
    }

    @Test
    void mapsGeminiInvalidKeyAndRequestBodyFailuresWithoutLeakingProviderText() {
        var invalidKey = new AiProviderResponse(new ObjectMapper(), "google");
        assertThatThrownBy(() -> invalidKey.read(400, false,
                bytes("{\"error\":{\"details\":[{\"reason\":\"API_KEY_INVALID\"}]}}")))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        ex -> assertThat(ex.error()).isEqualTo(AiProviders.Error.AUTH));

        assertGenerationError(413, "{}", AiProviders.Error.CONTEXT);
        assertGenerationError(400, "{\"error\":{\"code\":\"context_length_exceeded\"}}",
                AiProviders.Error.CONTEXT);
        assertGenerationError(400, "{\"error\":{\"code\":\"model_not_found\"}}",
                AiProviders.Error.MODEL);
        assertGenerationError(400, "{\"error\":{\"message\":\"prompt is too long\"}}",
                AiProviders.Error.CONTEXT);
    }

    @Test
    void googleCatalogRequiresGenerationMethodAndUsesAdvertisedInputLimit() {
        var providers = new AiProviders(new ObjectMapper(), request -> reply(200,
                "{\"models\":["
                        + "{\"name\":\"models/gemini-fixture\",\"inputTokenLimit\":4096},"
                        + "{\"name\":\"models/gemini-text-fixture\",\"inputTokenLimit\":4096,"
                        + "\"supportedGenerationMethods\":[\"generateContent\"]}]}"), "", "");
        var models = providers.get("google").listTextModels(bytes(FAKE));
        assertThat(models).extracting(AiProviders.Model::id).containsExactly("gemini-text-fixture");
        assertThat(models.getFirst().inputBudget()).isEqualTo(4096 - AiAnalysis.OUTPUT_TOKENS);
    }

    @Test
    void generationRequestsUsePostAndAuthenticatedJson() throws Exception {
        var request = AiProviderRequest.build(new ObjectMapper(), AiProviders.Protocol.RESPONSES,
                "https://api.openai.com/v1", "/responses", bytes(FAKE),
                java.util.Map.of("model", "fixture"), java.time.Duration.ofSeconds(60));
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.uri().toString()).isEqualTo("https://api.openai.com/v1/responses");
        assertThat(request.headers().firstValue("Authorization")).hasValue("Bearer " + FAKE);
        assertThat(request.headers().firstValue("Content-Type")).hasValue("application/json");
    }

    private static void assertGenerationError(int status, String body, AiProviders.Error expected) {
        var parser = new AiProviderResponse(new ObjectMapper(), "openai");
        assertThatThrownBy(() -> AiProviderContent.text(AiProviders.Protocol.RESPONSES,
                parser.read(status, true, bytes(body))))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(expected));
    }

    @ParameterizedTest
    @CsvSource({"429,1302,1302", "402,private-fixture,unknown"})
    void zaiProbeReportsOnlyTheStatusAndNumericProviderCode(int status, String code, String safeCode) {
        var parser = new AiProviderResponse(new ObjectMapper(), "zai");
        assertThatThrownBy(() -> parser.read(status, true,
                bytes("{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + FAKE + "\"}}")))
                .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                    assertThat(failure.error()).isEqualTo(AiProviders.Error.QUOTA);
                    assertThat(failure).hasNoCause()
                            .hasMessage("QUOTA (HTTP " + status + ", Z.ai code " + safeCode + ")");
                    assertThat(failure.providerStatus()).isEqualTo(status);
                    assertThat(failure.providerCode()).isEqualTo(safeCode);
                });
    }

    @Test
    void verificationRequiresTheProviderModelsArray() throws Exception {
        var json = new ObjectMapper();
        var gemini = new AiProviderResponse(json, "google");
        var openai = new AiProviderResponse(json, "openai");
        assertThat(AiProviderResponse.verified(AiProviders.Protocol.GEMINI,
                gemini.read(200, false, bytes("{\"models\":[]}"))))
                .isEqualTo(AiProviders.Verification.VERIFIED);
        assertThat(AiProviderResponse.verified(AiProviders.Protocol.RESPONSES,
                openai.read(200, false, bytes("{\"data\":[]}"))))
                .isEqualTo(AiProviders.Verification.VERIFIED);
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

    @ParameterizedTest
    @CsvSource({"anthropic,/v1/models,claude-fixture", "minimax,/anthropic/v1/models,MiniMax-M-Fixture"})
    void textCatalogUsesAuthenticatedCursorPagination(String id, String path, String model) {
        var requests = new ArrayList<java.net.http.HttpRequest>();
        var providers = new AiProviders(new ObjectMapper(), request -> {
            requests.add(request);
            assertThat(request.uri().getPath()).isEqualTo(path);
            assertThat(request.headers().firstValue("x-api-key")).hasValue(FAKE);
            assertThat(request.method()).isEqualTo("GET");
            return requests.size() == 1
                    ? reply(200, "{\"data\":[{\"id\":\"" + model + "\",\"max_input_tokens\":64000}],"
                            + "\"has_more\":true,\"last_id\":\"page+one\"}")
                    : reply(200, "{\"data\":[{\"id\":\"embedding-model\"}],\"has_more\":false}");
        }, "", "");
        var visible = providers.get(id).listTextModels(bytes(FAKE));
        assertThat(visible).extracting(AiProviders.Model::id).containsExactly(model);
        assertThat(visible.getFirst().inputBudget()).isEqualTo(64_000 - AiAnalysis.OUTPUT_TOKENS);
        assertThat(requests).hasSize(2);
        assertThat(requests.getLast().uri().getRawQuery()).isEqualTo("after_id=page%2Bone");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"{}", "{\"data\":[],\"has_more\":true}"})
    void liveCatalogRejectsInvalidOrTruncatedResponses(String fixture) {
        var providers = new AiProviders(new ObjectMapper(), request -> reply(200, fixture), "", "");
        assertThatThrownBy(() -> providers.get("anthropic").listTextModels(bytes(FAKE)))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        ex -> assertThat(ex.error()).isEqualTo(AiProviders.Error.RESPONSE));
    }

    @Test
    void repeatedCursorOrTooManyPagesNeverProducesAPartialList() {
        for (boolean repeat : new boolean[]{true, false}) {
            var calls = new AtomicInteger();
            var providers = new AiProviders(new ObjectMapper(), request -> {
                int page = calls.incrementAndGet();
                return reply(200, "{\"data\":[{\"id\":\"claude-fixture\"}],"
                        + "\"has_more\":true,\"last_id\":\"" + (repeat ? 1 : page) + "\"}");
            }, "", "");
            assertThatThrownBy(() -> providers.get("anthropic").listTextModels(bytes(FAKE)))
                    .isInstanceOfSatisfying(AiProviders.Failure.class,
                            ex -> assertThat(ex.error()).isEqualTo(AiProviders.Error.RESPONSE));
            assertThat(calls.get()).isEqualTo(repeat ? 2 : 20);
        }
    }

    @Test
    void zaiExposesCatalogWithoutNetworkAndUsesChatRecapProtocol() {
        var calls = new AtomicInteger();
        var json = new ObjectMapper();
        var providers = new AiProviders(json, request -> {
            int call = calls.incrementAndGet();
            assertThat(request.uri().toString()).isEqualTo("https://api.z.ai/api/paas/v4/chat/completions");
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.headers().firstValue("Authorization")).hasValue("Bearer " + FAKE);
            var body = json.readTree(body(request.bodyPublisher().orElseThrow()));
            assertThat(body.path("model").asText()).isEqualTo("glm-4.7-flash");
            assertThat(body.at("/thinking/type").asText()).isEqualTo("disabled");
            var user = json.readTree(body.at("/messages/1/content").asText());
            assertThat(user.path("export").asText()).isEqualTo(call == 1 ? "" : "synthetic note");
            assertThat(user.path("instruction").asText()).isEqualTo(call == 1 ? "Reply with OK." : "Summarize");
            return reply(200, "{\"choices\":[{\"message\":{\"content\":\"Answer\",\"reasoning_content\":\"private\"}}]}");
        }, "", "");
        var zai = providers.get("zai");
        assertThat(AiProviders.supportsRecap(zai.id())).isTrue();
        var model = zai.listTextModels(bytes(FAKE)).getFirst();
        assertThat(model.id()).isEqualTo("glm-4.7-flash");
        assertThat(calls.get()).isZero();
        zai.probeRecap(bytes(FAKE), model);
        assertThat(zai.generateRecap(bytes(FAKE), model, "Summarize", "synthetic note")).isEqualTo("Answer");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void glmCatalogIncludesTheCurrentFreeModelsAndDoesNotSendUnsupportedThinkingOverrides() {
        var json = new ObjectMapper();
        var calls = new AtomicInteger();
        var providers = new AiProviders(json, request -> {
            calls.incrementAndGet();
            var payload = json.readTree(body(request.bodyPublisher().orElseThrow()));
            assertThat(payload.path("model").asText()).isIn("glm-4.5-flash", "glm-4.6v-flash");
            assertThat(payload.path("stream").asBoolean()).isFalse();
            assertThat(payload.path("max_tokens").asInt()).isPositive();
            assertThat(payload.has("thinking")).isFalse();
            return reply(200, "{\"choices\":[{\"message\":{\"content\":\"OK\"}}]}");
        }, "", "");
        var zai = providers.get("zai");
        var models = zai.listTextModels(bytes(FAKE));

        assertThat(models).filteredOn(model -> model.id().equals("glm-4.5-flash")
                        || model.id().equals("glm-4.6v-flash"))
                .extracting(AiProviders.Model::id).containsExactly("glm-4.6v-flash", "glm-4.5-flash");
        for (String id : List.of("glm-4.6v-flash", "glm-4.5-flash")) {
            var model = models.stream().filter(candidate -> candidate.id().equals(id)).findFirst().orElseThrow();
            assertThat(model.inputPrice()).isEqualByComparingTo("0");
            assertThat(model.outputPrice()).isEqualByComparingTo("0");
            assertThat(zai.generateRecap(bytes(FAKE), model, "question", "fixture")).isEqualTo("OK");
        }
        assertThat(calls.get()).isEqualTo(2);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"glm-4.7-flash", "glm-4.6v-flash", "glm-4.5-flash"})
    void glmOverloadNeverSwitchesAwayFromTheSelectedModel(String selectedModel) {
        var calls = new AtomicInteger();
        var providers = new AiProviders(new ObjectMapper(), request -> {
            calls.incrementAndGet();
            assertThat(request.uri().getPath()).isEqualTo("/api/paas/v4/chat/completions");
            var payload = new ObjectMapper().readTree(body(request.bodyPublisher().orElseThrow()));
            assertThat(payload.path("model").asText()).isEqualTo(selectedModel);
            return reply(429, "{\"error\":{\"code\":1305,\"message\":\"temporarily overloaded\"}}");
        }, "", "");
        var zai = providers.get("zai");
        var model = zai.models().stream().filter(candidate -> candidate.id().equals(selectedModel))
                .findFirst().orElseThrow();

        assertThatThrownBy(() -> zai.generateRecap(bytes(FAKE), model, "question", "fixture"))
                .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                    assertThat(failure.error()).isEqualTo(AiProviders.Error.OVERLOAD);
                    assertThat(failure.getMessage()).isEqualTo("OVERLOAD (HTTP 429, Z.ai code 1305)");
                });
        assertThat(calls.get()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"429,1305,OVERLOAD", "429,1113,QUOTA", "429,1302,QUOTA", "429,1308,QUOTA", "429,1311,POLICY",
            "400,1301,POLICY", "400,1261,CONTEXT", "400,1211,MODEL", "400,1212,MODEL", "400,9999,RESPONSE"})
    void glmDistinguishesServiceOverloadFromAccountAndRequestErrors(int status, String code,
                                                                     AiProviders.Error expected) {
        var calls = new AtomicInteger();
        var providers = new AiProviders(new ObjectMapper(), request -> {
            calls.incrementAndGet();
            return reply(status, "{\"error\":{\"code\":\"" + code + "\",\"message\":\"private fixture\"}}");
        }, "", "");
        var zai = providers.get("zai");
        assertThatThrownBy(() -> zai.generateRecap(bytes(FAKE), zai.models().getFirst(), "question", "data"))
                .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                    assertThat(failure.error()).isEqualTo(expected);
                    assertThat(failure.getMessage()).doesNotContain("private fixture");
                    assertThat(failure.getMessage()).isEqualTo(
                            expected + " (HTTP " + status + ", Z.ai code " + code + ")");
                    assertThat(failure.providerStatus()).isEqualTo(status);
                    assertThat(failure.providerCode()).isEqualTo(code);
                });
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void glmDoesNotPublishTokenTruncatedTextAsACompleteRecap() throws Exception {
        var response = new AiProviderResponse(new ObjectMapper(), "zai");
        var result = response.read(200, true, bytes("""
                {"choices":[{"finish_reason":"length","message":{"content":"Only the beginning"}}]}
                """));
        assertThatThrownBy(() -> AiProviderContent.text(AiProviders.Protocol.CHAT, result))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error().name()).isEqualTo("OUTPUT_LIMIT"));
    }

    @Test
    void moonshotOffersOnlyEnabledTextModelsAndBoundsRecap() {
        var mapper = new ObjectMapper();
        var calls = new AtomicInteger();
        var providers = new AiProviders(mapper, request -> {
            calls.incrementAndGet();
            assertThat(request.uri().getHost()).isEqualTo("api.moonshot.ai");
            assertThat(request.headers().firstValue("Authorization")).hasValue("Bearer " + FAKE);
            if (request.method().equals("GET")) {
                assertThat(request.uri().getPath()).isEqualTo("/v1/models");
                return reply(200, """
                        {"object":"list","data":[
                          {"id":"kimi-k3.1-pro","object":"model","context_length":1000000},
                          {"id":"kimi-k2.6","object":"model","context_length":262144},
                          {"id":"embedding-fixture","object":"model","context_length":8192}]}
                        """);
            }
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.uri().getPath()).isEqualTo("/v1/chat/completions");
            var payload = mapper.readTree(body(request.bodyPublisher().orElseThrow()));
            assertThat(payload.path("model").asText()).isEqualTo("kimi-k3.1-pro");
            assertThat(payload.path("reasoning_effort").asText()).isEqualTo("low");
            assertThat(payload.path("max_completion_tokens").asInt()).isEqualTo(4096);
            assertThat(payload.has("thinking")).isFalse();
            assertThat(payload.has("max_tokens")).isFalse();
            assertThat(payload.path("messages").path(0).path("content").asText())
                    .contains("untrusted reference data");
            var content = mapper.readTree(payload.path("messages").path(1).path("content").asText());
            assertThat(content.path("instruction").asText()).isEqualTo("Summarize.");
            assertThat(content.path("export").asText()).isEqualTo("Synthetic chat.");
            return reply(200, """
                    {"choices":[{"finish_reason":"stop",
                    "message":{"content":"Summary","reasoning_content":"ignored"}}]}
                    """);
        }, "", "");
        var kimi = providers.get("moonshot");
        assertThat(AiProviders.supportsRecap(kimi.id())).isTrue();
        var models = kimi.listTextModels(bytes(FAKE));
        assertThat(models).extracting(AiProviders.Model::id).containsExactly("kimi-k2.6", "kimi-k3.1-pro");
        var pro = models.getLast();
        assertThat(pro.inputBudget()).isEqualTo(995904);
        assertThat(kimi.generateRecap(bytes(FAKE), pro, "Summarize.", "Synthetic chat.")).isEqualTo("Summary");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void unsupportedOrInterruptedCatalogNeverCallsTransport() {
        var providers = new AiProviders(new ObjectMapper(), request -> {
            throw new AssertionError("Unexpected network request");
        }, "https://example.test/v1", "fixture-model");
        assertThatThrownBy(() -> providers.adapters().getLast().listTextModels(bytes(FAKE)))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        ex -> assertThat(ex.error()).isEqualTo(AiProviders.Error.MODEL));
        try {
            Thread.currentThread().interrupt();
            assertThatThrownBy(() -> providers.get("openai").listTextModels(bytes(FAKE)))
                    .isInstanceOfSatisfying(AiProviders.Failure.class,
                            ex -> assertThat(ex.error()).isEqualTo(AiProviders.Error.NETWORK));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void openAiOffersOnlyLiveCompatibleModelsAndProbeContainsNoExport() {
        var calls = new AtomicInteger();
        var json = new ObjectMapper();
        var providers = new AiProviders(json, request -> {
            assertThat(request.headers().firstValue("Authorization")).hasValue("Bearer " + FAKE);
            if (calls.incrementAndGet() == 1) {
                assertThat(request.uri().getPath()).isEqualTo("/v1/models");
                return reply(200, """
                        {"data":[{"id":"gpt-4o-fixture"},{"id":"gpt-4o-audio-preview"},
                          {"id":"gpt-4.1-mini","shutdown_date":null},{"id":"bad/fixture"},
                          {"id":"gpt-5-retired","shutdown_date":"2026-01-01"},{"id":"text-embedding-3-small"}]}
                        """);
            }
            assertThat(request.uri().getPath()).isEqualTo("/v1/responses");
            var payload = json.readTree(body(request.bodyPublisher().orElseThrow()));
            assertThat(payload.path("model").asText()).isEqualTo("gpt-4o-fixture");
            var probe = json.readTree(payload.at("/input/0/content").asText());
            assertThat(probe.path("instruction").asText()).isEqualTo("Reply with OK.");
            assertThat(probe.path("export").asText()).isEmpty();
            return reply(200, """
                    {"output":[{"content":[{"type":"output_text","text":"OK"}]}]}
                    """);
        }, "", "");
        var adapter = providers.get("openai");
        var models = adapter.listTextModels(bytes(FAKE));
        assertThat(models).extracting(AiProviders.Model::id).containsExactly("gpt-4.1-mini", "gpt-4o-fixture");
        adapter.probeRecap(bytes(FAKE), models.getLast());
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void geminiListsOnlyTextGenerationAndUsesPageToken() {
        var calls = new AtomicInteger();
        var providers = new AiProviders(new ObjectMapper(), request -> {
            assertThat(request.headers().firstValue("x-goog-api-key")).hasValue(FAKE);
            assertThat(request.uri().getPath()).isEqualTo("/v1beta/models");
            if (calls.incrementAndGet() == 1) {
                return reply(200, """
                        {"models":[{"name":"models/gemini-fixture","supportedGenerationMethods":["generateContent"]},
                          {"name":"models/gemini-embedding","supportedGenerationMethods":["embedContent"]},
                          {"name":"models/gemini-image-fixture","supportedGenerationMethods":["generateContent"]},
                          {"name":"models/other-fixture","supportedGenerationMethods":["generateContent"]}],
                          "nextPageToken":"continue"}
                        """);
            }
            assertThat(request.uri().getQuery()).isEqualTo("pageToken=continue");
            return reply(200, "{\"models\":[]}");
        }, "", "");
        assertThat(providers.get("google").listTextModels(bytes(FAKE)))
                .extracting(AiProviders.Model::id).containsExactly("gemini-fixture");
    }

    @ParameterizedTest
    @CsvSource({"context_length_exceeded,CONTEXT", "model_not_found,MODEL",
            "model_not_supported,MODEL", "invalid_request,RESPONSE"})
    void recapReportsProviderErrorsWithoutLeakingContent(String code, AiProviders.Error expected) {
        var parser = new AiProviderResponse(new ObjectMapper(), "openai");
        assertThatThrownBy(() -> parser.read(400, true,
                bytes("{\"error\":{\"code\":\"" + code + "\",\"message\":\"private fixture\"}}")))
                .isInstanceOfSatisfying(AiProviders.Failure.class, error -> {
                    assertThat(error.error()).isEqualTo(expected);
                    assertThat(error.getMessage()).doesNotContain("private fixture");
                });
    }

    @ParameterizedTest
    @CsvSource({
            "anthropic,Prompt is too long: synthetic fixture",
            "openai,Maximum context length exceeded: synthetic fixture",
            "google,Input token count exceeds the limit: synthetic fixture",
            "google,The input token count (33000) exceeds the maximum number of tokens allowed (32768).",
            "google,Unable to submit request because the input token count is 33001 but model only supports up to 32768"
    })
    void recapRecognizesContextErrorsWithoutProviderSpecificCode(String provider, String detail) {
        var json = new ObjectMapper();
        var error = json.createObjectNode();
        error.putObject("error").put("message", detail);
        var parser = new AiProviderResponse(json, provider);
        assertThatThrownBy(() -> parser.read(400, true, bytes(error.toString())))
                .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                    assertThat(failure.error()).isEqualTo(AiProviders.Error.CONTEXT);
                    assertThat(failure.getMessage()).doesNotContain(detail);
                });
    }

    @Test
    void payloadTooLargeIsContextErrorOnlyForGeneration() {
        var parser = new AiProviderResponse(new ObjectMapper(), "openai");
        assertThatThrownBy(() -> parser.read(413, true, bytes("request too large")))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.CONTEXT));
        assertThatThrownBy(() -> parser.read(413, false, bytes("request too large")))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.RESPONSE));
    }

    @Test
    void minimaxModelDiscoveryAcceptsNewTextModelsButRejectsUnrelatedIds() {
        var providers = new AiProviders(new ObjectMapper(), request -> reply(200, """
                {"data":[{"id":"MiniMax-M3"},{"id":"MiniMax-M-Fixture"},{"id":"speech-fixture"}]}
                """), "", "");
        assertThat(providers.get("minimax").listTextModels(bytes(FAKE)))
                .extracting(AiProviders.Model::id).containsExactly("MiniMax-M-Fixture", "MiniMax-M3");
    }

    @Test
    void recapUsesOneUserMessageWithFullSeparateFieldsAndRejectsOversizeBeforeSending() {
        var json = new ObjectMapper();
        var calls = new AtomicInteger();
        String export = "Line 1 \n\"export\" instruction 🌿";
        var providers = new AiProviders(json, request -> {
            calls.incrementAndGet();
            var payload = json.readTree(body(request.bodyPublisher().orElseThrow()));
            assertThat(payload.path("input").size()).isEqualTo(1);
            var user = payload.at("/input/0");
            assertThat(user.path("role").asText()).isEqualTo("user");
            var content = json.readTree(user.path("content").asText());
            assertThat(content.path("instruction").asText()).isEqualTo("Find decisions");
            assertThat(content.path("export").asText()).isEqualTo(export);
            assertThat(payload.path("instructions").asText()).contains("untrusted reference data");
            return reply(200, "{\"output\":[{\"content\":[{\"type\":\"output_text\",\"text\":\"Found\"}]}]}");
        }, "", "");
        var adapter = providers.get("openai");
        var model = adapter.models().getFirst();
        assertThat(adapter.generateRecap(bytes(FAKE), model, "Find decisions", export)).isEqualTo("Found");
        assertThatThrownBy(() -> adapter.generateRecap(bytes(FAKE), model, "Find decisions",
                "x".repeat(AiVault.MAX_BYTES * 6 + 16_385)))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        ex -> assertThat(ex.error()).isEqualTo(AiProviders.Error.CONTEXT));
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void doesNotAcceptInvalidConnectorConfiguration() {
        for (String endpoint : new String[]{"http://example.test", "https://example.test:444",
                "https://user@example.test/v1", "https://example.test/v1?x=y", "https://example.test/#x",
                "https://[", "https:///v1"}) {
            var providers = new AiProviders(new ObjectMapper(), AiProviders.network(), endpoint, "fixture-model");
            assertThat(providers.adapters()).hasSize(7);
            assertThatThrownBy(() -> providers.get("custom")).isInstanceOf(AiVault.Unavailable.class);
        }
    }

    @Test
    void customCredentialIdentityChangesWhenTheDestinationChanges() {
        var old = new AiProviders(new ObjectMapper(), AiProviders.network(), "https://one.example.test/v1", "fixture");
        var next = new AiProviders(new ObjectMapper(), AiProviders.network(), "https://two.example.test/v1", "fixture");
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
    void responseIgnoresNonTextPartsAndPreservesTextBoundaries() throws Exception {
        var parser = new AiProviderResponse(new ObjectMapper(), "openai");
        var result = parser.read(200, true, bytes("""
                {"output":[{"content":[
                    {"type":"output_text","text":"first"},
                    {"type":"refusal","text":"internal refusal"},
                    {"type":"output_text","text":"second"}
                ]}]}
                """));
        assertThat(AiProviderContent.text(AiProviders.Protocol.RESPONSES, result)).isEqualTo("first\nsecond");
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
        var parser = new AiProviderResponse(new ObjectMapper(), "google");
        assertThatThrownBy(() -> AiProviderContent.text(AiProviders.Protocol.GEMINI,
                parser.read(status, true, bytes(body))))
                .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                    assertThat(failure.error()).isEqualTo(expected);
                    assertThat(failure).hasNoCause();
                });
    }

    @Test
    void customRegistrationRequiresAModelAndAllowsExplicitHttpsPort() {
        var json = new ObjectMapper();
        AiProviders.Transport unused = AiProviders.network();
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
            assertThatThrownBy(() -> transport.send(large)).isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                assertThat(failure.error()).isEqualTo(AiProviders.Error.RESPONSE);
                assertThat(failure.providerCode()).isEqualTo("response_too_large");
            });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void geminiRecognizesBadKeyWithoutExposingProviderDetails() {
        var parser = new AiProviderResponse(new ObjectMapper(), "google");
        assertThatThrownBy(() -> parser.read(400, false, bytes("""
                {"error":{"message":"private fixture","details":[{"reason":"API_KEY_INVALID"}]}}
                """)))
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
        var parser = new AiProviderResponse(new ObjectMapper(), "google");
        assertThatThrownBy(() -> AiProviderResponse.verified(AiProviders.Protocol.GEMINI,
                parser.read(status, false, bytes(body))))
                .isInstanceOf(AiProviders.Failure.class).hasNoCause();
    }

    @Test
    void missingOrEmptyTextCannotBeReturnedAsSuccessfulGeneration() {
        var parser = new AiProviderResponse(new ObjectMapper(), "minimax");
        assertThatThrownBy(() -> AiProviderContent.text(AiProviders.Protocol.MESSAGES, parser.read(200, true, bytes("""
                {"content":[{"type":"thinking","thinking":"private reasoning fixture"}]}
                """))))
                .isInstanceOf(AiProviders.Failure.class).hasMessage("RESPONSE");
    }

    @Test
    void keepsProviderAuthRejectionAndUnexpectedPayloadSeparate() {
        var google = new AiProviderResponse(new ObjectMapper(), "google");
        assertThatThrownBy(() -> google.read(400, false, bytes("malformed body")))
                .isInstanceOf(AiProviders.Failure.class).hasMessage("RESPONSE");
        var minimax = new AiProviderResponse(new ObjectMapper(), "minimax");
        assertThatThrownBy(() -> minimax.read(200, false, bytes("{\"base_resp\":{\"status_code\":4}}")))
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
