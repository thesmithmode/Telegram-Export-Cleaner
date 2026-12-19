package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecapRouterTest {
    private static final String ZAI = "0123456789ab0123456789ab01234567.syntheticValue42";
    private static final String ROUTER = "sk-or-v1-synthetic_key_123456789";
    private static final String PAID = "sk-proj-synthetic_key_123456789";
    private final ObjectMapper json = new ObjectMapper();
    private final List<String> calls = new ArrayList<>();
    private final ObjectNode zai = route("zai", "glm-4.5-flash", ZAI);
    private final ObjectNode free = route("openrouter", "openrouter/free", ROUTER);
    private final ObjectNode paid = route("openai", "gpt-6-luna", PAID);

    private ObjectNode route(String provider, String model, String key) {
        return json.createObjectNode().put("provider", provider).put("model", model).put("key", key);
    }

    private AiProviders providers(AiProviders.Reply... replies) {
        return new AiProviders(json, request -> {
            int index = calls.size();
            calls.add(request.uri().getHost());
            assertThat(request.method()).isEqualTo("POST");
            String expected = switch (request.uri().getHost()) {
                case "api.z.ai" -> ZAI;
                case "openrouter.ai" -> ROUTER;
                default -> PAID;
            };
            assertThat(request.headers().firstValue("Authorization")).contains("Bearer " + expected);
            return replies[index];
        }, "", "");
    }

    private static AiProviders.Reply reply(int status, String body) {
        return new AiProviders.Reply(status, body.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void invalidRoutesAndUnusableRepliesNeverReachPaidFallback() {
        var config = json.createArrayNode().add(free).add(paid);
        assertThatThrownBy(() -> new RecapRouter(null, config)).isInstanceOf(IllegalArgumentException.class);
        var providers = org.mockito.Mockito.mock(AiProviders.class);
        var adapter = org.mockito.Mockito.mock(AiProviders.Adapter.class);
        org.mockito.Mockito.when(providers.get("openrouter")).thenReturn(adapter);
        org.mockito.Mockito.when(providers.get("openai")).thenReturn(adapter);
        org.mockito.Mockito.when(adapter.id()).thenReturn("openrouter");
        var router = new RecapRouter(providers, config);
        org.mockito.Mockito.when(adapter.generateRecap(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString())).thenReturn(null, "   ");
        for (int i=0; i<2; i++) {
            assertThatThrownBy(() -> router.generate("Question", "Export", () -> {}))
                    .isInstanceOf(AiProviders.Failure.class).hasMessage("RESPONSE");
        }
        org.mockito.Mockito.verify(adapter, org.mockito.Mockito.times(2)).generateRecap(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void truncationAndFreeTierOverloadReachTheConfiguredPaidModelOnce() {
        var providers = providers(reply(429, "{}"), reply(200, """
                {"choices":[{"finish_reason":"length","message":{"content":"partial"}}]}
                """), reply(200, """
                {"status":"completed","output":[{"content":[{"type":"output_text","text":"Answer"}]}]}
                """));
        var router = new RecapRouter(providers, json.createArrayNode().add(zai).add(free).add(paid));
        assertThat(router.providerNames(false)).isEqualTo("zai → openrouter → openai");
        assertThat(router.routeSignature()).isEqualTo(
                "zai/glm-4.5-flash → openrouter/openrouter/free → openai/gpt-6-luna");
        var checks = new AtomicInteger();
        assertThat(router.generate("Question", "Export", checks::incrementAndGet)).isEqualTo("Answer");
        assertThat(calls).containsExactly("api.z.ai", "openrouter.ai", "api.openai.com");
        assertThat(checks.get()).isEqualTo(3);
    }

    @Test
    void freeOnlyStopsAtTheLastFreeRouteEvenWhenItExhaustsOutputTokens() {
        var router = new RecapRouter(providers(reply(503, "{}"), reply(200, """
                {"choices":[{"finish_reason":"length","message":{"content":"partial"}}]}
                """)), json.createArrayNode().add(zai).add(free).add(paid));
        assertThat(router.hasFree()).isTrue();
        assertThatThrownBy(() -> router.generateFree("Q", "\001".repeat(30_000), () -> {}))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.CONTEXT));
        assertThat(calls).isEmpty();
        assertThat(router.providerNames(true)).isEqualTo("zai → openrouter");
        var checks = new AtomicInteger();
        assertThatThrownBy(() -> router.generateFree("Q", "T", checks::incrementAndGet))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.OUTPUT_LIMIT));
        assertThat(checks.get()).isEqualTo(2);
        assertThat(calls).containsExactly("api.z.ai", "openrouter.ai");
    }

    @Test
    void paidOnlyCannotServeAnyFreeRequests() {
        var router = new RecapRouter(providers(), json.createArrayNode().add(paid));
        assertThat(router.hasFree()).isFalse();
        assertThat(router.providerNames(true)).isEmpty();
        assertThatThrownBy(() -> router.generateFree("Q", "T", () -> {}))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.MODEL));
        assertThat(calls).isEmpty();
    }

    @Test
    void freeOnlyUsesSecondFreeRouteOnTransientFailure() {
        var router = new RecapRouter(providers(reply(429, "{}"), reply(200, """
                {"choices":[{"finish_reason":"stop","message":{"content":"Answer"}}]}
                """)), json.createArrayNode().add(zai).add(free).add(paid));
        assertThat(router.generateFree("Q", "T", () -> {})).isEqualTo("Answer");
        assertThat(calls).containsExactly("api.z.ai", "openrouter.ai");
    }

    @Test
    void successfulNamedFreeModelPreventsBilling() {
        var router = new RecapRouter(providers(reply(200, """
                {"choices":[{"finish_reason":"stop","message":{"content":"Answer"}}]}
                """)), json.createArrayNode().add(free.put("model", "company/test-1.0:free")).add(paid));
        assertThat(router.generate("Question", "Export", () -> {})).isEqualTo("Answer");
        assertThat(calls).containsExactly("openrouter.ai");
    }

    @Test
    void cancellationStopsBeforeThePaidRequest() {
        var router = new RecapRouter(providers(reply(503, "{}")), json.createArrayNode().add(free).add(paid));
        assertThatThrownBy(() -> router.generate("Question", "Export", () -> {
            if (!calls.isEmpty()) {
                throw new CancellationException();
            }
        })).isInstanceOf(CancellationException.class);
        assertThat(calls).containsExactly("openrouter.ai");
    }

    @Test
    void paidOnlyTimeoutIsNeverRetried() {
        var router = new RecapRouter(providers(reply(504, "{}")), json.createArrayNode().add(paid));
        assertThatThrownBy(() -> router.generate("Question", "Export", () -> {}))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.TIMEOUT));
        assertThat(calls).containsExactly("api.openai.com");
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 200})
    void noFallbackForModerationEvenIfEncodedAsACompletion(int status) {
        var router = new RecapRouter(providers(reply(status, """
                {"choices":[{"finish_reason":"content_filter","message":{"content":"partial"}}]}
                """)), json.createArrayNode().add(free).add(paid));
        assertThatThrownBy(() -> router.generate("Question", "Export", () -> {}))
                .isInstanceOf(AiProviders.Failure.class);
        assertThat(calls).containsExactly("openrouter.ai");
    }

    @ParameterizedTest
    @ValueSource(strings = {PAID, ROUTER})
    void blocksEchoOfAnyRouteSecret(String secret) {
        var router = new RecapRouter(providers(reply(200, """
                {"choices":[{"finish_reason":"stop","message":{"content":"echo %s"}}]}
                """.formatted(secret))), json.createArrayNode().add(free).add(paid));
        assertThatThrownBy(() -> router.generate("Question", "Export", () -> {}))
                .isInstanceOf(AiProviders.Failure.class).hasMessageNotContaining(secret);
        assertThat(calls).containsExactly("openrouter.ai");
    }

    @Test
    void invalidConfigurationFailsClosedWithoutSecretsOrNetworkCalls() {
        var providers = providers();
        var invalid = List.of(json.createObjectNode(), json.createArrayNode(),
                json.createArrayNode().add(zai), json.createArrayNode().add(paid).add(paid),
                json.createArrayNode().add(paid.deepCopy().putNull("provider")),
                json.createArrayNode().add(paid.deepCopy().putNull("model")),
                json.createArrayNode().add(paid.deepCopy().put("model", "a".repeat(201))),
                json.createArrayNode().add(route("openrouter", "openrouter/free", "unknown_1234567890123456789")).add(paid),
                json.createArrayNode().add(route("zai", "glm-4.5-flash", "sk-generic_1234567890123456789")).add(paid),
                json.createArrayNode().add(route("openrouter", "company/" + ROUTER + ":free", ROUTER)).add(paid),
                json.createArrayNode().add(free).add(zai).add(free).add(zai).add(free).add(paid),
                json.createArrayNode().add(route("zai", "glm-5", ZAI)).add(paid),
                json.createArrayNode().add(route("openrouter", "company/paid", ROUTER)).add(paid),
                json.createArrayNode().add(route("openrouter", "company/test:online:free", ROUTER)).add(paid),
                json.createArrayNode().add(route("openrouter", "openrouter/free", PAID)).add(paid),
                json.createArrayNode().add(route("zai", "glm-4.5-flash", PAID)).add(paid),
                json.createArrayNode().add(route("openai", "model", "invalid")),
                json.createArrayNode().add(route("openai", "model path", PAID)),
                json.createArrayNode().add(route("openai", PAID, PAID)),
                json.createArrayNode().add(paid.deepCopy().putNull("key")));
        for (var config : invalid) {
            assertThatThrownBy(() -> new RecapRouter(providers, config))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining(PAID)
                    .hasMessageNotContaining(ZAI).hasMessageNotContaining(ROUTER);
        }
        assertThatThrownBy(() -> new RecapRouter(providers, null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(calls).isEmpty();
    }
}
