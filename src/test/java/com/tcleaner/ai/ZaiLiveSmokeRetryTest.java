package com.tcleaner.ai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.opentest4j.TestAbortedException;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ZaiLiveSmokeRetryTest {
    @Test
    void requiresTheLiveSmokeSecret() {
        assertThatThrownBy(() -> ZaiLiveSmokeTest.requireConfiguredKey(null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ZAI_API_KEY");
        assertThatThrownBy(() -> ZaiLiveSmokeTest.requireConfiguredKey("  "))
                .isInstanceOf(IllegalStateException.class);
        assertThat(ZaiLiveSmokeTest.requireConfiguredKey("synthetic-key"))
                .containsExactly("synthetic-key".getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    void retriesFiveOverloadsAndCompletesOnSuccess() {
        var state = new ZaiLiveSmokeTest.RetryState();
        var failure = new AiProviders.Failure(AiProviders.Error.OVERLOAD, 429, "Z.ai", "1305");
        for (int i = 1; i <= 5; i++) {
            assertThat(state.failed(failure)).isEqualTo(10_000);
            assertThat(state.overloadRetries()).isEqualTo(i);
            assertThat(state.failures()).isEqualTo(i);
        }
        assertThat(state.succeeded("Verified fixture")).isEqualTo("Verified fixture");
        assertThatThrownBy(() -> state.failed(failure)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void permitsOneTimeoutAndCountsItAcrossOverload() {
        var state = new ZaiLiveSmokeTest.RetryState();
        var timeout = new AiProviders.Failure(AiProviders.Error.TIMEOUT);
        assertThat(state.failed(timeout)).isEqualTo(10_000);
        assertThat(state.timeoutRetried()).isTrue();
        assertThat(state.failed(new AiProviders.Failure(AiProviders.Error.OVERLOAD, 429, "Z.ai", "1305")))
                .isEqualTo(10_000);
        assertThatThrownBy(() -> state.failed(timeout)).isInstanceOf(TestAbortedException.class)
                .hasMessage("Z.ai timeout persisted after retry").hasCause(timeout);
        assertThat(state.failures()).isEqualTo(3);
        assertThat(state.overloadRetries()).isEqualTo(1);
        var recovered = new ZaiLiveSmokeTest.RetryState();
        assertThat(recovered.failed(timeout)).isEqualTo(10_000);
        assertThat(recovered.succeeded("Verified fixture")).isEqualTo("Verified fixture");
        assertThat(recovered.failures()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"429,1305,Z.ai overload (HTTP 429 code 1305) persisted after retries",
            "503,1234,Z.ai service overloaded after retries", "529,1234,Z.ai service overloaded after retries"})
    void persistentOverloadAbortsAfterFiveRetries(int status, String code, String expected) {
        var state = new ZaiLiveSmokeTest.RetryState();
        var failure = new AiProviders.Failure(AiProviders.Error.OVERLOAD, status, "Z.ai", code);
        for (int i = 0; i < 5; i++) assertThat(state.failed(failure)).isEqualTo(10_000);
        assertThatThrownBy(() -> state.failed(failure)).isInstanceOf(TestAbortedException.class)
                .hasMessage(expected.replace("429 code", "429, code")).hasCause(failure);
        assertThat(state.failures()).isEqualTo(6);
        assertThat(state.overloadRetries()).isEqualTo(6);
    }

    @ParameterizedTest
    @CsvSource({"429,1113", "429,1302", "429,1308", "401,1000", "400,1211", "500,1234"})
    void accountRequestAndUnclassifiedErrorsDoNotRetry(int status, String code) {
        var state = new ZaiLiveSmokeTest.RetryState();
        var failure = new AiProviders.Failure(status == 429 ? AiProviders.Error.OVERLOAD : AiProviders.Error.RESPONSE,
                status, "Z.ai", code);
        assertThatThrownBy(() -> state.failed(failure)).isSameAs(failure);
        assertThat(state.failures()).isEqualTo(1);
        assertThat(state.overloadRetries()).isZero();
        assertThat(state.timeoutRetried()).isFalse();
    }

    @Test
    void realInterruptedWaitDoesNotStartAnotherAttempt() {
        var state = new ZaiLiveSmokeTest.RetryState();
        long delay = state.failed(new AiProviders.Failure(AiProviders.Error.OVERLOAD, 429, "Z.ai", "1305"));
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> Thread.sleep(delay)).isInstanceOf(InterruptedException.class);
            assertThat(state.failures()).isEqualTo(1);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void realHttpClientReportsRefusedConnection() throws Exception {
        try (var reserved = java.nio.channels.SocketChannel.open()) {
            reserved.bind(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0));
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                    "http://127.0.0.1:" + ((java.net.InetSocketAddress) reserved.getLocalAddress()).getPort() + "/"))
                    .timeout(java.time.Duration.ofSeconds(2)).build();
            assertThatThrownBy(() -> AiProviders.network().send(request))
                    .isInstanceOf(java.net.ConnectException.class);
        }
    }
}
