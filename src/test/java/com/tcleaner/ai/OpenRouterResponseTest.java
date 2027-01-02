package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenRouterResponseTest {
    private static final String KEY = "sk-or-v1-synthetic_openrouter_key_0123456789";

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "openrouter_free_tier_per_day", "openrouter_in_flight_budget", "openrouter_key_limit"
    })
    void knownQuotaSourcesRetainOnlyTheStableIdentifier(String source) {
        var adapter = new OpenRouterAdapter(new ObjectMapper(), AiProviderTransport.network());
        byte[] response = """
                {"error":{"metadata":{"limit_source":"%s","raw":"PRIVATE_DETAIL"}}}
                """.formatted(source).getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> adapter.response(429, "/key", false, response))
                .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                    assertThat(failure.error()).isEqualTo(AiProviders.Error.QUOTA);
                    assertThat(failure.diagnosticCode()).isEqualTo(source);
                    assertThat(failure.getMessage()).doesNotContain("PRIVATE_DETAIL", KEY);
                });
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"401,AUTH", "403,POLICY", "408,TIMEOUT"})
    void generationPolicyDenialIsRecoverableButInvalidKeyStillMeansAuthenticationFailure(
            int status, AiProviders.Error expected) {
        var adapter = new OpenRouterAdapter(new ObjectMapper(), AiProviderTransport.network());
        byte[] response = "{\"error\":{\"message\":\"synthetic generation policy denial\"}}"
                .getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> adapter.response(status, "/chat/completions", true, response))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        ex -> assertThat(ex.error()).isEqualTo(expected));
    }

    @Test
    void preservesOpenRouterContextRejectionWithoutLeakingProviderText() {
        var adapter = new OpenRouterAdapter(new ObjectMapper(), AiProviderTransport.network());
        byte[] response = """
                {"error":{"code":400,"message":"This endpoint's maximum context length is 32768 tokens.",
                    "metadata":{"reason":"context_length_exceeded","raw":"PRIVATE_SENTINEL"}}}
                """.getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> adapter.response(400, "/chat/completions", true, response))
                .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                    assertThat(failure.error()).isEqualTo(AiProviders.Error.CONTEXT);
                    assertThat(failure.providerStatus()).isEqualTo(400);
                    assertThat(failure.providerCode()).isEqualTo("context_length_exceeded");
                    assertThat(failure.getMessage()).doesNotContain("PRIVATE_SENTINEL", "32768", KEY);
                });
    }

    @Test
    void classifiesContextAndMalformedProviderRepliesWithoutDisclosingRawData() {
        record Response(String body, AiProviders.Error expected) { }
        var responses = List.of(
                new Response("", AiProviders.Error.RESPONSE),
                new Response("upstream proxy rejected PRIVATE_DETAIL", AiProviders.Error.RESPONSE),
                new Response("{\"error\":{\"code\":\"context_length_exceeded\"}}", AiProviders.Error.CONTEXT),
                new Response("{\"error\":{\"message\":\"maximum context length: Private detail\"}}", AiProviders.Error.CONTEXT),
                new Response("{\"error\":{\"message\":\"Context length exceeded by private detail\"}}", AiProviders.Error.CONTEXT),
                new Response("{\"error\":{\"message\":\"The prompt is too long: private detail\"}}", AiProviders.Error.CONTEXT),
                new Response("{\"error\":{\"message\":\"Unrecognized option: PRIVATE_DETAIL\"}}", AiProviders.Error.RESPONSE));
        for (Response r : responses) {
            var adapter = new OpenRouterAdapter(new ObjectMapper(), AiProviderTransport.network());
            assertThatThrownBy(() -> adapter.response(400, "/chat/completions", true,
                    r.body().getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                        assertThat(failure.error()).as(r.body()).isEqualTo(r.expected());
                        assertThat(failure.providerStatus()).isEqualTo(400);
                        assertThat(failure.getMessage()).doesNotContainIgnoringCase("private detail");
                        assertThat(failure.getMessage()).doesNotContain("PRIVATE_DETAIL", KEY);
                    });
        }
    }

    @Test
    void handlesEmbeddedProviderErrorInHttp200AndDistinguishesCreditFromPoolRateLimit() {
        record Response(int http, String body, int expectedStatus, AiProviders.Error expected) { }
        var responses = List.of(
                new Response(200, "{\"error\":{\"code\":429,\"metadata\":{\"limit_source\":\"upstream_provider_shared_pool\"}}}", 429, AiProviders.Error.OVERLOAD),
                new Response(200, "{\"error\":{\"code\":700}}", 200, AiProviders.Error.RESPONSE),
                new Response(200, "{\"error\":{\"code\":399}}", 200, AiProviders.Error.RESPONSE),
                new Response(402, "{\"error\":{\"metadata\":{\"limit_source\":\"upstream_provider_shared_pool\"}}}", 402, AiProviders.Error.QUOTA),
                new Response(402, "{\"error\":{\"metadata\":{\"limit_source\":\"openrouter_credits\"}}}", 402, AiProviders.Error.QUOTA),
                new Response(429, "{\"error\":{\"metadata\":{\"limit_source\":\"openrouter_free_tier_per_minute\"}}}", 429, AiProviders.Error.QUOTA),
                new Response(429, "", 429, AiProviders.Error.QUOTA));
        for (Response r : responses) {
            AtomicInteger calls = new AtomicInteger();
            var adapter = new OpenRouterAdapter(new ObjectMapper(), request -> {
                calls.incrementAndGet();
                return reply(r.http(), r.body());
            });
            assertThatThrownBy(() -> adapter.generateRecap(KEY.getBytes(StandardCharsets.US_ASCII),
                    new AiProviders.Model("openrouter/free", 24576, null, null), "Summarize", "Synthetic export"))
                    .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                        assertThat(failure.error()).isEqualTo(r.expected());
                        assertThat(failure.providerStatus()).isEqualTo(r.expectedStatus());
                    });
            assertThat(calls.get()).isEqualTo(1);
        }
    }

    private static AiProviders.Reply reply(int status, String body) {
        return new AiProviders.Reply(status, body.getBytes(StandardCharsets.UTF_8));
    }
}
