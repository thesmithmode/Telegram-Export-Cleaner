package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.opentest4j.TestAbortedException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ZaiLiveSmokeRetryTest {

    @Test
    void requiresTheLiveSmokeSecret() {
        assertThatThrownBy(() -> ZaiLiveSmokeTest.requireConfiguredKey(null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ZAI_API_KEY");
        assertThatThrownBy(() -> ZaiLiveSmokeTest.requireConfiguredKey("  "))
                .isInstanceOf(IllegalStateException.class);
        assertThat(ZaiLiveSmokeTest.requireConfiguredKey("synthetic-key")).containsExactly(
                "synthetic-key".getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    void retriesOnlyTemporaryOverloadUntilRealOutputIsReturned() throws InterruptedException {
        var calls = new AtomicInteger();
        List<Long> pauses = new ArrayList<>();
        Supplier<String> recap = callWith(() -> calls.getAndIncrement() < 5
                ? reply(429, "1305")
                : new AiProviders.Reply(200, "{\"choices\":[{\"message\":{\"content\":\"Verified fixture\"}}]}"
                        .getBytes(StandardCharsets.UTF_8)));

        assertThat(ZaiLiveSmokeTest.retrySyntheticRecap(recap, pauses::add)).isEqualTo("Verified fixture");
        assertThat(calls.get()).isEqualTo(6);
        assertThat(pauses).containsExactly(10_000L, 10_000L, 10_000L, 10_000L, 10_000L);
    }

    @Test
    void retriesOneTimeoutAndRequiresAnActualAnswer() throws InterruptedException {
        var calls = new AtomicInteger();
        List<Long> pauses = new ArrayList<>();
        String result = ZaiLiveSmokeTest.retrySyntheticRecap(() -> {
            if (calls.getAndIncrement() == 0) throw new AiProviders.Failure(AiProviders.Error.TIMEOUT);
            return "Verified fixture";
        }, pauses::add);
        assertThat(result).isEqualTo("Verified fixture");
        assertThat(calls.get()).isEqualTo(2);
        assertThat(pauses).containsExactly(10_000L);
    }

    @Test
    void secondTimeoutAbortsEvenWithAnInterveningOverload() {
        var calls = new AtomicInteger();
        List<Long> pauses = new ArrayList<>();
        var timeout = new AiProviders.Failure(AiProviders.Error.TIMEOUT);
        Supplier<String> recap = callWith(() -> {
            if (calls.getAndIncrement() == 1) return reply(429, "1305");
            throw timeout;
        });
        assertThatThrownBy(() -> ZaiLiveSmokeTest.retrySyntheticRecap(recap, pauses::add))
                .isInstanceOf(TestAbortedException.class).hasMessage("Z.ai timeout persisted after retry")
                .hasCause(timeout);
        assertThat(calls.get()).isEqualTo(3);
        assertThat(pauses).containsExactly(10_000L, 10_000L);
    }

    @Test
    void persistentOverloadAbortsRatherThanReturningSuccess() {
        var calls = new AtomicInteger();
        List<Long> pauses = new ArrayList<>();
        Supplier<String> recap = callWith(() -> {
            calls.incrementAndGet();
            return reply(429, "1305");
        });

        assertThatThrownBy(() -> ZaiLiveSmokeTest.retrySyntheticRecap(recap, pauses::add))
                .isInstanceOf(TestAbortedException.class).hasMessageContaining("1305")
                .hasCauseInstanceOf(AiProviders.Failure.class);
        assertThat(calls.get()).isEqualTo(6);
        assertThat(pauses).containsExactly(10_000L, 10_000L, 10_000L, 10_000L, 10_000L);
    }

    @ParameterizedTest
    @CsvSource({"503", "529"})
    void repeatedServiceOverloadAbortsAfterRetries(int status) {
        var calls = new AtomicInteger();
        Supplier<String> recap = callWith(() -> {
            calls.incrementAndGet();
            return reply(status, "1234");
        });
        assertThatThrownBy(() -> ZaiLiveSmokeTest.retrySyntheticRecap(recap, millis -> {}))
                .isInstanceOf(TestAbortedException.class).hasMessage("Z.ai service overloaded after retries");
        assertThat(calls.get()).isEqualTo(6);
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

        assertThatThrownBy(() -> ZaiLiveSmokeTest.retrySyntheticRecap(recap, pauses::add))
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
        assertThatThrownBy(() -> ZaiLiveSmokeTest.retrySyntheticRecap(recap,
                millis -> { throw new InterruptedException("Cancelled"); }))
                .isInstanceOf(InterruptedException.class);
        assertThat(calls.get()).isEqualTo(1);
    }

    private static Supplier<String> callWith(Supplier<AiProviders.Reply> respond) {
        var provider = new AiProviders(new ObjectMapper(), request -> respond.get(), "", "").get("zai");
        byte[] key = ("a1".repeat(16) + "." + "b2".repeat(8)).getBytes(StandardCharsets.US_ASCII);
        var model = provider.listTextModels(key).getFirst();
        return () -> provider.generateRecap(key, model, "Return the identifier.", "Verified fixture");
    }

    private static AiProviders.Reply reply(int status, String code) {
        return new AiProviders.Reply(status,
                ("{\"error\":{\"code\":\"" + code + "\"}}").getBytes(StandardCharsets.UTF_8));
    }
}
