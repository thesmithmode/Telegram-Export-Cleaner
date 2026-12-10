package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ZaiLiveSmokeRetryTest {

    @Test
    void requiresTheLiveSmokeSecretAndDefersOnlyTransientInfrastructureFailures() {
        assertThatThrownBy(() -> ZaiLiveSmokeTest.requireConfiguredKey(null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ZAI_API_KEY");
        assertThatThrownBy(() -> ZaiLiveSmokeTest.requireConfiguredKey("  "))
                .isInstanceOf(IllegalStateException.class);
        assertThat(ZaiLiveSmokeTest.requireConfiguredKey("synthetic-key")).containsExactly(
                "synthetic-key".getBytes(StandardCharsets.US_ASCII));

        assertThat(ZaiLiveSmokeTest.isTransientInfrastructureFailure(AiProviders.Error.NETWORK)).isTrue();
        assertThat(ZaiLiveSmokeTest.isTransientInfrastructureFailure(AiProviders.Error.TIMEOUT)).isTrue();
        assertThat(ZaiLiveSmokeTest.isTransientInfrastructureFailure(AiProviders.Error.OVERLOAD)).isFalse();
        assertThat(ZaiLiveSmokeTest.isTransientInfrastructureFailure(AiProviders.Error.AUTH)).isFalse();
        assertThat(ZaiLiveSmokeTest.isTransientInfrastructureFailure(AiProviders.Error.QUOTA)).isFalse();
        assertThat(ZaiLiveSmokeTest.isTransientInfrastructureFailure(AiProviders.Error.MODEL)).isFalse();
        assertThat(ZaiLiveSmokeTest.isTransientInfrastructureFailure(AiProviders.Error.RESPONSE)).isFalse();
    }

    @Test
    void retriesOnlyTemporaryOverloadUntilRealOutputIsReturned() throws InterruptedException {
        var calls = new AtomicInteger();
        List<Long> pauses = new ArrayList<>();
        Supplier<String> recap = callWith(() -> calls.getAndIncrement() < 2
                ? reply(429, "1305")
                : new AiProviders.Reply(200, "{\"choices\":[{\"message\":{\"content\":\"Verified fixture\"}}]}"
                        .getBytes(StandardCharsets.UTF_8)));

        assertThat(ZaiLiveSmokeTest.retryOverload(recap, pauses::add)).isEqualTo("Verified fixture");
        assertThat(calls.get()).isEqualTo(3);
        assertThat(pauses).containsExactly(15_000L, 45_000L);
    }

    @Test
    void persistentOverloadFailsRatherThanReturningSuccess() {
        var calls = new AtomicInteger();
        List<Long> pauses = new ArrayList<>();
        Supplier<String> recap = callWith(() -> {
            calls.incrementAndGet();
            return reply(429, "1305");
        });

        assertThatThrownBy(() -> ZaiLiveSmokeTest.retryOverload(recap, pauses::add))
                .isInstanceOf(AiProviders.Failure.class).hasMessageContaining("1305");
        assertThat(calls.get()).isEqualTo(3);
        assertThat(pauses).containsExactly(15_000L, 45_000L);
    }

    @ParameterizedTest
    @CsvSource({"429,1113", "429,1302", "429,1308", "401,1000", "400,1211", "500,1234"})
    void doesNotRetryAccountRequestOrUnclassifiedNetworkErrors(int status, String code) {
        var calls = new AtomicInteger();
        List<Long> pauses = new ArrayList<>();
        Supplier<String> recap = callWith(() -> {
            calls.incrementAndGet();
            return reply(status, code);
        });

        assertThatThrownBy(() -> ZaiLiveSmokeTest.retryOverload(recap, pauses::add))
                .isInstanceOf(AiProviders.Failure.class);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(pauses).isEmpty();
    }

    @Test
    void interruptedWaitDoesNotStartAnotherRequest() {
        var calls = new AtomicInteger();
        Supplier<String> recap = callWith(() -> {
            calls.incrementAndGet();
            return reply(429, "1305");
        });
        assertThatThrownBy(() -> ZaiLiveSmokeTest.retryOverload(recap,
                millis -> { throw new InterruptedException("Cancelled"); }))
                .isInstanceOf(InterruptedException.class);
        assertThat(calls.get()).isEqualTo(1);
    }

    private static Supplier<String> callWith(Supplier<AiProviders.Reply> respond) {
        var provider = new AiProviders(new ObjectMapper(), request -> respond.get(), "", "").get("zai");
        byte[] key = "SyntheticGLM1234567890123456.suffix77".getBytes(StandardCharsets.US_ASCII);
        var model = provider.listTextModels(key).getFirst();
        return () -> provider.generateRecap(key, model, "Return the identifier.", "Verified fixture");
    }

    private static AiProviders.Reply reply(int status, String code) {
        return new AiProviders.Reply(status,
                ("{\"error\":{\"code\":\"" + code + "\"}}").getBytes(StandardCharsets.UTF_8));
    }
}
