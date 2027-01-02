package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecapRouterTest {
    private static final String ZAI = "0123456789ab0123456789ab01234567.syntheticValue42";
    private static final String ROUTER = "sk-or-v1-synthetic_key_123456789";
    private static final String PAID = "sk-proj-synthetic_key_123456789";
    private final ObjectMapper json = new ObjectMapper();
    private final ObjectNode zai = route("zai", "glm-4.5-flash", ZAI);
    private final ObjectNode free = route("openrouter", "openrouter/free", ROUTER);
    private final ObjectNode paid = route("openai", "gpt-6-luna", PAID);

    private ObjectNode route(String provider, String model, String key) {
        return json.createObjectNode().put("provider", provider).put("model", model).put("key", key);
    }

    private AiProviders providers() {
        return new AiProviders(json, "", "");
    }

    private RecapRouter router() {
        return new RecapRouter(providers(), json.createArrayNode().add(zai).add(free).add(paid));
    }

    @Test
    void fallbackMovesThroughConfiguredRoutesAndStopsOnSuccess() {
        var router = router();
        assertThat(router.providerNames(false)).isEqualTo("zai → openrouter → openai");
        assertThat(router.routeSignature()).isEqualTo("zai/glm-4.5-flash → openrouter/openrouter/free → openai/gpt-6-luna");
        var attempt = router.attempts(false);
        assertThat(attempt.next(() -> {})).isEqualTo("zai");
        attempt.failed(new AiProviders.Failure(AiProviders.Error.OVERLOAD, 429, "Z.ai", "1305"));
        assertThat(attempt.next(() -> {})).isEqualTo("openrouter");
        attempt.failed(new AiProviders.Failure(AiProviders.Error.OUTPUT_LIMIT));
        assertThat(attempt.next(() -> {})).isEqualTo("openai");
        assertThat(attempt.count()).isEqualTo(3);
        assertThat(attempt.invocations()).isEqualTo(3);
        assertThat(attempt.succeeded("Answer")).isEqualTo("Answer");
        assertThatThrownBy(() -> attempt.succeeded("Duplicate")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> attempt.failed(new AiProviders.Failure(AiProviders.Error.TIMEOUT)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(attempt::provider).isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @EnumSource(value = AiProviders.Error.class, names = {"NETWORK", "TIMEOUT", "OVERLOAD", "MODEL", "OUTPUT_LIMIT", "QUOTA", "CONTEXT"})
    void transientFailuresAdvanceOnlyToNextRoute(AiProviders.Error error) {
        var attempt = router().attempts(false);
        attempt.failed(new AiProviders.Failure(error));
        assertThat(attempt.provider()).isEqualTo("openrouter");
        assertThat(attempt.count()).isEqualTo(2);
    }

    @ParameterizedTest
    @EnumSource(value = AiProviders.Error.class, names = {"POLICY", "AUTH", "CATALOG_FORBIDDEN", "RESPONSE"})
    void nonRetryableFailureNeverReachesPaidRoute(AiProviders.Error error) {
        var attempt = router().attempts(false);
        var failure = new AiProviders.Failure(error);
        assertThatThrownBy(() -> attempt.failed(failure)).isSameAs(failure);
        assertThat(attempt.count()).isEqualTo(1);
        assertThatThrownBy(attempt::provider).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void realCompletionParserFeedsTruncationAndModerationTransitions() throws Exception {
        var truncated = json.readTree("{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"content\":\"partial\"}}]}");
        var refused = json.readTree("{\"choices\":[{\"finish_reason\":\"content_filter\",\"message\":{\"content\":\"partial\"}}]}");
        var attempt = router().attempts(false);
        try {
            AiProviders.chatText(truncated);
            throw new AssertionError("Truncated completion was accepted");
        } catch (AiProviders.Failure failure) {
            assertThat(failure.error()).isEqualTo(AiProviders.Error.OUTPUT_LIMIT);
            attempt.failed(failure);
        }
        assertThat(attempt.provider()).isEqualTo("openrouter");
        try {
            AiProviders.chatText(refused);
            throw new AssertionError("Moderation was accepted");
        } catch (AiProviders.Failure failure) {
            assertThat(failure.error()).isEqualTo(AiProviders.Error.RESPONSE);
            assertThatThrownBy(() -> attempt.failed(failure)).isSameAs(failure);
        }
        assertThat(attempt.count()).isEqualTo(2);
    }

    @Test
    void freeOnlyStopsAtLastFreeRoute() {
        var router = router();
        assertThat(router.hasFree()).isTrue();
        assertThat(router.providerNames(true)).isEqualTo("zai → openrouter");
        assertThatThrownBy(() -> router.generateFree("Q", "\001".repeat(30_000), () -> {}))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.CONTEXT));
        var attempt = router.attempts(true);
        attempt.failed(new AiProviders.Failure(AiProviders.Error.OVERLOAD, 503, "Z.ai", null));
        assertThat(attempt.provider()).isEqualTo("openrouter");
        var last = new AiProviders.Failure(AiProviders.Error.OUTPUT_LIMIT);
        assertThatThrownBy(() -> attempt.failed(last)).isSameAs(last);
        assertThat(attempt.count()).isEqualTo(2);
    }

    @Test
    void paidOnlyNeverRetriesAndCannotServeFreeRequests() {
        var router = new RecapRouter(providers(), json.createArrayNode().add(paid));
        assertThat(router.hasFree()).isFalse();
        assertThatThrownBy(() -> router.attempts(true))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.MODEL));
        assertThat(router.providerNames(true)).isEmpty();
        assertThatThrownBy(() -> router.generateFree("Q", "T", () -> {}))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.MODEL));
        var attempt = router.attempts(false);
        var timeout = new AiProviders.Failure(AiProviders.Error.TIMEOUT);
        assertThatThrownBy(() -> attempt.failed(timeout)).isSameAs(timeout);
        assertThat(attempt.count()).isEqualTo(1);
    }

    @Test
    void invalidAnswersAndAnyRouteSecretFailWithoutFallback() {
        var router = router();
        for (String answer : new String[] {null, "   ", "echo " + PAID, "echo " + ROUTER}) {
            var attempt = router.attempts(false);
            assertThatThrownBy(() -> attempt.succeeded(answer)).isInstanceOf(AiProviders.Failure.class)
                    .hasMessage("RESPONSE").hasMessageNotContaining(PAID).hasMessageNotContaining(ROUTER);
            assertThat(attempt.count()).isEqualTo(1);
            assertThatThrownBy(attempt::provider).isInstanceOf(IllegalStateException.class);
        }
        var named = new RecapRouter(providers(), json.createArrayNode()
                .add(free.put("model", "company/test-1.0:free")).add(paid)).attempts(false);
        assertThat(named.provider()).isEqualTo("openrouter");
        assertThat(named.succeeded("Answer")).isEqualTo("Answer");
        assertThat(named.count()).isEqualTo(1);
    }

    @Test
    void cancellationIsCheckedBeforeAnyNetworkCall() {
        assertThatThrownBy(() -> router().generate("Q", "T", () -> { throw new java.util.concurrent.CancellationException(); }))
                .isInstanceOf(java.util.concurrent.CancellationException.class);
        var attempt = new RecapRouter(providers(), json.createArrayNode().add(free).add(paid)).attempts(false);
        assertThat(attempt.next(() -> {})).isEqualTo("openrouter");
        attempt.failed(new AiProviders.Failure(AiProviders.Error.OVERLOAD, 503, "Z.ai", null));
        assertThatThrownBy(() -> attempt.next(() -> { throw new java.util.concurrent.CancellationException(); }))
                .isInstanceOf(java.util.concurrent.CancellationException.class);
        assertThat(attempt.count()).isEqualTo(2);
        assertThat(attempt.invocations()).isEqualTo(1);
        assertThatThrownBy(() -> new RecapRouter(null, json.createArrayNode().add(free).add(paid)))
                .isInstanceOf(IllegalArgumentException.class);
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
    }
}
