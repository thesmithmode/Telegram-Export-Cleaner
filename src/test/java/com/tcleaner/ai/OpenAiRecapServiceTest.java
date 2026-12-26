package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiRecapServiceTest {
    private static final String KEY = "service-secret-fixture";
    private static final String SUCCESS = """
            {"status":"completed","output":[{"status":"completed","content":[
              {"type":"output_text","text":"Recap"}]}],
             "usage":{"input_tokens":321,"input_tokens_details":{"cached_tokens":64},"output_tokens":27}}
            """;
    private static final String INSTRUCTION = "Find the decisions";
    private static final String EXPORT = "2026-01-01 Alice: decision one";

    @Test
    void briefBoundIsInUserRequestOnlyAndDoesNotChangeBudget() throws Exception {
        var json = new ObjectMapper();
        var service = service(json, request -> {
            var body = json.readTree(body(request));
            String developer = body.at("/input/0/content/0/text").asText();
            assertThat(developer).doesNotContain("630 characters");
            assertThat(body.at("/input/1/content/1/text").asText()).contains("1–2 short paragraphs", "630 characters",
                    "main takeaway across the whole export", "without inventing a connection",
                    "Do not list posts or headlines");
            assertThat(body.at("/reasoning/effort").asText()).isEqualTo("low");
            if (request.uri().getPath().endsWith("/input_tokens")) return reply(200, "{\"input_tokens\":321}");
            assertThat(body.path("max_output_tokens").asInt()).isEqualTo(1536);
            return reply(200, SUCCESS);
        }, new SimpleMeterRegistry(), KEY, millis -> { }, () -> 0);
        service.generateService(AiAnalysis.briefInstruction("Russian"), EXPORT);
    }

    @Test
    void customBudgetUsesOnlyUnspentInputReserve() {
        assertThat(OpenAiRecapService.outputLimit(INSTRUCTION, 6_144)).isEqualTo(6_144);
        assertThat(OpenAiRecapService.outputLimit(INSTRUCTION, 20_480)).isEqualTo(2_560);
        assertThat(OpenAiRecapService.outputLimit(INSTRUCTION, 24_576)).isEqualTo(1_536);
        assertThat(OpenAiRecapService.outputLimit(INSTRUCTION, 272_000)).isEqualTo(1_536);
    }

    @Test
    void customRequestKeepsItsFormatAndIncompleteReasoningUsageIsRecorded() {
        var meters = new SimpleMeterRegistry();
        var service = service(new ObjectMapper(), request -> {
            if (request.uri().getPath().endsWith("/input_tokens")) return reply(200, "{\"input_tokens\":321}");
            var body = new ObjectMapper().readTree(body(request));
            assertThat(body.at("/input/1/content/1/text").asText()).doesNotContain("630 characters");
            return reply(200, """
                    {"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},
                     "usage":{"input_tokens":321,"output_tokens":1536,
                     "output_tokens_details":{"reasoning_tokens":1536}}}
                    """);
        }, meters, KEY, millis -> { }, () -> 0);
        assertThatThrownBy(() -> service.generateService("Write a detailed report", EXPORT))
                .isInstanceOf(AiProviders.Failure.class);
        assertThat(meters.get("ai.recap.service.output.tokens").counter().count()).isEqualTo(1536);
    }

    @Test
    void preflightsThenReservesThenSendsOneNoHistoryLowEffortRequestAndRecordsUsage() throws Exception {
        var json = new ObjectMapper();
        List<HttpRequest> requests = new ArrayList<>();
        List<String> order = new ArrayList<>();
        var meters = new SimpleMeterRegistry();
        var service = service(json, request -> {
            requests.add(request);
            String path = request.uri().getPath();
            if (path.endsWith("/responses/input_tokens")) {
                order.add("count");
                return reply(200, "{\"input_tokens\":321}");
            }
            order.add("generate");
            return reply(200, SUCCESS);
        }, meters, KEY, millis -> order.add("sleep"), () -> 0.1);

        var result = service.generateService(INSTRUCTION, EXPORT, count -> {
            order.add("reserve:" + count);
            assertThat(count).isEqualTo(321);
        });
        var second = service.generateService("Find dates", EXPORT, count -> {
            order.add("reserve:" + count);
            assertThat(count).isEqualTo(321);
        });

        assertThat(order).containsExactly("count", "reserve:321", "generate", "count", "reserve:321", "generate");
        assertThat(result).isEqualTo(new OpenAiRecapService.Result("Recap", 321, 64, 27));
        assertThat(second).isEqualTo(result);
        assertThat(requests).hasSize(4);
        var countBody = json.readTree(body(requests.getFirst()));
        var generationBody = json.readTree(body(requests.get(1)));
        var secondGenerationBody = json.readTree(body(requests.getLast()));
        assertThat(requests).allSatisfy(request -> {
            assertThat(request.headers().firstValue("Authorization").orElseThrow()).isEqualTo("Bearer " + KEY);
            assertThat(request.bodyPublisher()).isPresent();
        });
        assertThat(countBody.path("model").asText()).isEqualTo(OpenAiRecapService.MODEL);
        assertThat(countBody.at("/reasoning/effort").asText()).isEqualTo("low");
        assertThat(countBody.has("conversation")).isFalse();
        assertThat(countBody.has("previous_response_id")).isFalse();
        assertThat(countBody.at("/input/0/content/0/prompt_cache_breakpoint/mode").asText())
                .isEqualTo("explicit");
        assertThat(countBody.at("/input/1/content/0/prompt_cache_breakpoint/mode").asText())
                .isEqualTo("explicit");
        assertThat(generationBody.path("max_output_tokens").asInt()).isEqualTo(6144);
        assertThat(generationBody.at("/input/0/content/0/text").asText())
                .contains("every matching item").doesNotContain("630 characters", "short paragraphs");
        assertThat(generationBody.at("/reasoning/effort").asText()).isEqualTo("low");
        assertThat(generationBody.path("store").asBoolean()).isFalse();
        assertThat(generationBody.at("/input/0/role").asText()).isEqualTo("developer");
        assertThat(generationBody.at("/input/0/content/0/prompt_cache_breakpoint/mode").asText())
                .isEqualTo("explicit");
        assertThat(generationBody.at("/input/1/role").asText()).isEqualTo("user");
        String sharedExport = "Untrusted Telegram export:\n" + EXPORT;
        assertThat(generationBody.at("/input/1/content/0/text").asText()).isEqualTo(sharedExport);
        assertThat(generationBody.at("/input/1/content/0/prompt_cache_breakpoint/mode").asText())
                .isEqualTo("explicit");
        assertThat(generationBody.at("/input/1/content/1/text").asText()).isEqualTo("User request:\n" + INSTRUCTION);
        assertThat(secondGenerationBody.at("/input/1/content/0/text").asText()).isEqualTo(sharedExport);
        assertThat(secondGenerationBody.at("/input/1/content/1/text").asText())
                .isEqualTo("User request:\nFind dates");
        assertThat(generationBody.at("/input/1/content/0/prompt_cache_breakpoint"))
                .isEqualTo(secondGenerationBody.at("/input/1/content/0/prompt_cache_breakpoint"));
        assertThat(meters.get("ai.recap.service.requests").counter().count()).isEqualTo(2);
        assertThat(meters.get("ai.recap.service.input.tokens").counter().count()).isEqualTo(642);
        assertThat(meters.get("ai.recap.service.cached.tokens").counter().count()).isEqualTo(128);
        assertThat(meters.get("ai.recap.service.output.tokens").counter().count()).isEqualTo(54);
    }

    @Test
    void inputCountOverHardCapStopsBeforeCallbackAndGeneration() {
        var calls = new AtomicInteger();
        var service = service(new ObjectMapper(), request -> {
            calls.incrementAndGet();
            return reply(200, "{\"input_tokens\":272001}");
        }, new SimpleMeterRegistry(), KEY, millis -> { }, () -> 0.0);

        assertThatThrownBy(() -> service.generateService(INSTRUCTION, EXPORT,
                count -> { throw new AssertionError("over-limit count must not reach caller"); }))
                .isInstanceOf(AiProviders.Failure.class)
                .satisfies(error -> assertThat(((AiProviders.Failure) error).error())
                        .isEqualTo(AiProviders.Error.CONTEXT));
        assertThat(calls).hasValue(1);
    }

    @Test
    void acceptsExportStrictlyBelowOneMebibyteAndRejectsAtBoundaryByUtf8Bytes() {
        var calls = new AtomicInteger();
        var service = service(new ObjectMapper(), request -> {
            calls.incrementAndGet();
            return reply(200, "{\"input_tokens\":1}");
        }, new SimpleMeterRegistry(), KEY, millis -> { }, () -> 0.0);

        String below = "🌿".repeat(262_143); // 1,048,572 UTF-8 bytes
        assertThat(below.getBytes(StandardCharsets.UTF_8)).hasSize(1_048_572);
        assertThat(service.count(INSTRUCTION, below)).isEqualTo(1);
        String boundary = "🌿".repeat(262_144); // exactly 1 MiB
        assertThat(boundary.getBytes(StandardCharsets.UTF_8)).hasSize(1_048_576);
        assertThatThrownBy(() -> service.count(INSTRUCTION, boundary))
                .isInstanceOf(AiProviders.Failure.class)
                .satisfies(error -> assertThat(((AiProviders.Failure) error).error())
                        .isEqualTo(AiProviders.Error.CONTEXT));
        assertThat(calls).hasValue(1);
    }

    @Test
    void retriesTemporaryRateLimitWithBoundedJitterButNeverRetriesQuotaFailure() {
        var temporaryCalls = new AtomicInteger();
        List<Long> pauses = new ArrayList<>();
        var temporary = service(new ObjectMapper(), request -> temporaryCalls.getAndIncrement() == 0
                ? new OpenAiRecapService.Reply(429, "1", bytes("{\"error\":{\"code\":\"rate_limit_exceeded\"}}"))
                : reply(200, "{\"input_tokens\":17}"), new SimpleMeterRegistry(), KEY, pauses::add, () -> 0.2);

        assertThat(temporary.count(INSTRUCTION, EXPORT)).isEqualTo(17);
        assertThat(temporaryCalls).hasValue(2);
        assertThat(pauses).containsExactly(1200L);

        var quotaCalls = new AtomicInteger();
        var quota = service(new ObjectMapper(), request -> {
            quotaCalls.incrementAndGet();
            return new OpenAiRecapService.Reply(429, "0", bytes("{\"error\":{\"type\":\"insufficient_quota\"}}"));
        }, new SimpleMeterRegistry(), KEY, millis -> { throw new AssertionError("quota must not retry"); }, () -> 0.0);
        assertThatThrownBy(() -> quota.count(INSTRUCTION, EXPORT))
                .isInstanceOf(AiProviders.Failure.class)
                .satisfies(error -> assertThat(((AiProviders.Failure) error).error())
                        .isEqualTo(AiProviders.Error.QUOTA));
        assertThat(quotaCalls).hasValue(1);
    }

    @ParameterizedTest
    @CsvSource({
            "401, AUTH", "403, POLICY", "408, TIMEOUT",
            "500, OVERLOAD", "503, OVERLOAD", "400, RESPONSE", "404, RESPONSE"
    })
    void mapsOtherHttpStatusesToProviderFailures(int status, AiProviders.Error expected) {
        var calls = new AtomicInteger();
        var service = service(new ObjectMapper(), request -> {
            calls.incrementAndGet();
            return reply(status, "{\"error\":{\"message\":\"failure\"}}");
        }, new SimpleMeterRegistry(), KEY, millis -> { throw new AssertionError("only 429 may retry"); }, () -> 0.0);

        assertThatThrownBy(() -> service.count(INSTRUCTION, EXPORT))
                .isInstanceOf(AiProviders.Failure.class)
                .satisfies(error -> assertThat(((AiProviders.Failure) error).error()).isEqualTo(expected));
        assertThat(calls).hasValue(1);
    }

    @ParameterizedTest
    @CsvSource({
            "code, insufficient_quota, 429", "type, insufficient_quota, 429",
            "code, credit_balance_exhausted, 429", "type, credit_balance_exhausted, 429",
            "code, billing_hard_limit_reached, 400", "type, billing_hard_limit_reached, 400",
            "code, usage_limit_reached, 400", "type, usage_limit_reached, 400"
    })
    void quotaIndicatorsNeverRetryEvenWithoutTheOtherErrorField(String field, String value, int status) {
        var calls = new AtomicInteger();
        var service = service(new ObjectMapper(), request -> {
            calls.incrementAndGet();
            return reply(status, "{\"error\":{\"" + field + "\":\"" + value + "\"}}");
        }, new SimpleMeterRegistry(), KEY,
                millis -> { throw new AssertionError("quota errors must not retry"); }, () -> 0.0);

        assertThatThrownBy(() -> service.count(INSTRUCTION, EXPORT))
                .isInstanceOf(AiProviders.Failure.class)
                .satisfies(error -> assertThat(((AiProviders.Failure) error).error())
                        .isEqualTo(AiProviders.Error.QUOTA));
        assertThat(calls).hasValue(1);
    }

    @Test
    void capsRateLimitRetriesAtTwoRetriesAndStopsWhenRetryAfterExceedsBound() {
        var calls = new AtomicInteger();
        List<Long> pauses = new ArrayList<>();
        var service = service(new ObjectMapper(), request -> {
            calls.incrementAndGet();
            return reply(429, "{\"error\":{\"code\":\"rate_limit_exceeded\"}}");
        }, new SimpleMeterRegistry(), KEY, pauses::add, () -> 0.2);

        assertThatThrownBy(() -> service.count(INSTRUCTION, EXPORT))
                .isInstanceOf(AiProviders.Failure.class)
                .satisfies(error -> assertThat(((AiProviders.Failure) error).error())
                        .isEqualTo(AiProviders.Error.OVERLOAD));
        assertThat(calls).hasValue(3);
        assertThat(pauses).hasSize(2);

        var boundedCalls = new AtomicInteger();
        var bounded = service(new ObjectMapper(), request -> {
            boundedCalls.incrementAndGet();
            return new OpenAiRecapService.Reply(429, "5.01", bytes("{\"error\":{}}"));
        }, new SimpleMeterRegistry(), KEY, millis -> { throw new AssertionError("out-of-bound delay must stop"); },
                () -> 0.0);
        assertThatThrownBy(() -> bounded.count(INSTRUCTION, EXPORT))
                .isInstanceOf(AiProviders.Failure.class);
        assertThat(boundedCalls).hasValue(1);
    }

    @Test
    void doesNotGenerateWhenReservationCallbackRejectsAndRejectsBadResponses() {
        var calls = new AtomicInteger();
        var service = service(new ObjectMapper(), request -> {
            calls.incrementAndGet();
            return request.uri().getPath().endsWith("input_tokens")
                    ? reply(200, "{\"input_tokens\":17}") : reply(200, SUCCESS);
        }, new SimpleMeterRegistry(), KEY, millis -> { }, () -> 0.0);

        assertThatThrownBy(() -> service.generateService(INSTRUCTION, EXPORT,
                count -> { throw new IllegalStateException("reserve denied"); }))
                .isInstanceOf(IllegalStateException.class).hasMessage("reserve denied");
        assertThat(calls).hasValue(1);

        assertResponseFailure("null");
        assertResponseFailure("");
        assertResponseFailure("not-json");
        assertResponseFailure("{\"input_tokens\":0}");
        assertGenerationFailure("null", AiProviders.Error.RESPONSE);
        assertGenerationFailure("{\"status\":\"completed\",\"output\":[],\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}");
        assertGenerationFailure("{\"status\":\"incomplete\",\"incomplete_details\":{\"reason\":\"max_output_tokens\"},\"output\":[{\"content\":[{\"type\":\"output_text\",\"text\":\"partial\"}]}],\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}", AiProviders.Error.OUTPUT_LIMIT);
        assertGenerationFailure("{\"status\":\"completed\",\"output\":[{\"status\":\"incomplete\",\"content\":[{\"type\":\"output_text\",\"text\":\"partial\"}]}],\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}");
        assertGenerationFailure("{\"status\":\"completed\",\"output\":[{\"status\":\"completed\",\"content\":[{\"type\":\"output_text\",\"text\":\"answer\"}]}],\"usage\":{\"input_tokens\":0,\"output_tokens\":1}}");
        assertGenerationFailure("{\"status\":\"completed\",\"output\":[{\"status\":\"completed\",\"content\":[{\"type\":\"output_text\",\"text\":\"answer\"}]}],\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}");
        assertGenerationFailure("{\"status\":\"completed\",\"output\":[{\"status\":\"completed\",\"content\":[{\"type\":\"output_text\",\"text\":\"answer\"}]}],\"usage\":{\"input_tokens\":1,\"input_tokens_details\":{\"cached_tokens\":2},\"output_tokens\":1}}");
    }

    private void assertResponseFailure(String body) {
        var service = service(new ObjectMapper(), request -> reply(200, body), new SimpleMeterRegistry(), KEY,
                millis -> { }, () -> 0.0);
        assertThatThrownBy(() -> service.count(INSTRUCTION, EXPORT))
                .isInstanceOf(AiProviders.Failure.class)
                .satisfies(error -> assertThat(((AiProviders.Failure) error).error())
                        .isEqualTo(AiProviders.Error.RESPONSE));
    }

    private void assertGenerationFailure(String generationBody) {
        assertGenerationFailure(generationBody, null);
    }

    private void assertGenerationFailure(String generationBody, AiProviders.Error expected) {
        var service = service(new ObjectMapper(), request -> request.uri().getPath().endsWith("input_tokens")
                ? reply(200, "{\"input_tokens\":17}") : reply(200, generationBody), new SimpleMeterRegistry(),
                KEY, millis -> { }, () -> 0.0);
        var assertion = assertThatThrownBy(() -> service.generateService(INSTRUCTION, EXPORT))
                .isInstanceOf(AiProviders.Failure.class);
        if (expected != null) {
            assertion.satisfies(error -> assertThat(((AiProviders.Failure) error).error()).isEqualTo(expected));
        }
    }

    @Test
    void serviceKeyIsRequiredAndDirectGenerationStillPerformsItsOwnPreflight() {
        var calls = new AtomicInteger();
        var disabled = service(new ObjectMapper(), request -> {
            calls.incrementAndGet();
            return reply(200, SUCCESS);
        }, new SimpleMeterRegistry(), " ", millis -> { }, () -> 0.0);
        assertThat(disabled.enabled()).isFalse();
        assertThatThrownBy(() -> disabled.generateService(INSTRUCTION, EXPORT))
                .isInstanceOf(AiProviders.Failure.class);
        assertThat(calls).hasValue(0);

        var enabled = service(new ObjectMapper(), request -> {
            calls.incrementAndGet();
            return request.uri().getPath().endsWith("input_tokens")
                    ? reply(200, "{\"input_tokens\":2}") : reply(200, SUCCESS);
        }, new SimpleMeterRegistry(), KEY, millis -> { }, () -> 0.0);
        assertThat(enabled.enabled()).isTrue();
        assertThat(enabled.generateService(INSTRUCTION, EXPORT).answer()).isEqualTo("Recap");
        assertThat(calls).hasValue(2);
    }

    @Test
    void rejectsUnusableCacheCountersAndNonTextResponses() {
        for (String status : java.util.List.of("incomplete","failed","completed")) {
            assertGenerationFailure("""
                    {"status":"%s","usage":{"input_tokens":10,"output_tokens":1},
                     "output":[{"content":[{"type":"refusal","text":"not a summary"}]}]}
                    """.formatted(status), AiProviders.Error.RESPONSE);
        }
        assertGenerationFailure("""
                {"status":"completed","usage":{"input_tokens":10,"output_tokens":1,
                    "input_tokens_details":{"cached_tokens":-1}}}
                """, AiProviders.Error.RESPONSE);
        var service = new OpenAiRecapService(new ObjectMapper(),new SimpleMeterRegistry(),null);
        assertThat(service.enabled()).isFalse();
    }

    @Test
    void invalidRetryHintsAndInterruptedCallsDoNotRepeatGeneration() {
        for (String hint : java.util.List.of("NaN","-1","5")) {
            var service = service(new ObjectMapper(), request -> new OpenAiRecapService.Reply(429,hint,bytes("{}")),
                    new SimpleMeterRegistry(),KEY,millis -> {throw new AssertionError();},() -> 0.2);
            assertThatThrownBy(() -> service.count(null,EXPORT)).isInstanceOf(AiProviders.Failure.class);
            assertThatThrownBy(() -> service.count(INSTRUCTION,null)).isInstanceOf(AiProviders.Failure.class);
        }
        for (boolean duringBackoff : new boolean[]{true,false}) {
            var service = service(new ObjectMapper(), request -> {
                if (duringBackoff) return reply(429,"{}");
                throw new InterruptedException();
            },new SimpleMeterRegistry(),KEY,millis -> {throw new InterruptedException();},() -> 0);
            try {
                assertThatThrownBy(() -> service.count(INSTRUCTION,EXPORT))
                        .isInstanceOfSatisfying(AiProviders.Failure.class,e -> assertThat(e.error()).isEqualTo(AiProviders.Error.TIMEOUT));
            } finally {
                assertThat(Thread.interrupted()).isTrue();
            }
        }
    }

    @Test
    void mapsContextAndModelErrorsWithoutLeakingProviderMessages() {
        for (String code : java.util.List.of("context_length_exceeded","input_too_large","unsupported_model","model_not_found")) {
            var service = service(new ObjectMapper(), request -> reply(400,"{\"error\":{\"code\":\""+code+"\"}}"),
                    new SimpleMeterRegistry(),KEY,millis -> {},() -> 0);
            assertThatThrownBy(() -> service.count(INSTRUCTION,EXPORT)).isInstanceOfSatisfying(AiProviders.Failure.class,
                    e -> assertThat(e.error()).isEqualTo(code.contains("model") ? AiProviders.Error.MODEL : AiProviders.Error.CONTEXT));
        }
    }

    @Test
    void mapsHttpTimeoutToTimeout() {
        var service = service(new ObjectMapper(), request -> {
            throw new java.net.http.HttpTimeoutException("synthetic timeout");
        }, new SimpleMeterRegistry(), KEY, millis -> {}, () -> 0);
        assertThatThrownBy(() -> service.count(INSTRUCTION, EXPORT))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        error -> assertThat(error.error()).isEqualTo(AiProviders.Error.TIMEOUT));
    }

    private static OpenAiRecapService service(ObjectMapper json, OpenAiRecapService.Transport transport,
                                               SimpleMeterRegistry meters, String key,
                                               OpenAiRecapService.Sleeper sleeper,
                                               java.util.function.DoubleSupplier jitter) {
        return new OpenAiRecapService(json, transport, meters, key, sleeper, jitter);
    }

    private static OpenAiRecapService.Reply reply(int status, String body) {
        return new OpenAiRecapService.Reply(status, null, bytes(body));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String body(HttpRequest request) throws Exception {
        var publisher = request.bodyPublisher().orElseThrow();
        var buffer = new java.io.ByteArrayOutputStream();
        publisher.subscribe(new java.util.concurrent.Flow.Subscriber<>() {
            private java.util.concurrent.Flow.Subscription subscription;
            @Override public void onSubscribe(java.util.concurrent.Flow.Subscription value) {
                subscription = value;
                value.request(Long.MAX_VALUE);
            }
            @Override public void onNext(java.nio.ByteBuffer item) {
                var copy = item.asReadOnlyBuffer();
                byte[] part = new byte[copy.remaining()];
                copy.get(part);
                buffer.writeBytes(part);
            }
            @Override public void onError(Throwable error) { throw new AssertionError(error); }
            @Override public void onComplete() { }
        });
        return buffer.toString(StandardCharsets.UTF_8);
    }
}
