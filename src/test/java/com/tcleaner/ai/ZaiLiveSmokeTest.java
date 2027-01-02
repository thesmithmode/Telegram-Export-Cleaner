package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.opentest4j.TestAbortedException;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.fail;

@EnabledIfEnvironmentVariable(named = "ZAI_LIVE_SMOKE", matches = "true")
class ZaiLiveSmokeTest {
    private static final int MAX_OVERLOAD_RETRIES = 5;
    private static final long RETRY_DELAY_MS = 10_000;

    @Test
    void freeZaiModelRecapsSyntheticExportThroughTheBotAdapter() throws InterruptedException {
        byte[] key = requireConfiguredKey(System.getenv("ZAI_API_KEY"));
        try {
            var provider = new AiProviders(new ObjectMapper(), "", "").get("zai");
            var model = provider.listTextModels(key).stream()
                    .filter(candidate -> candidate.id().equals("glm-4.5-flash"))
                    .findFirst().orElseThrow(() -> new AssertionError("glm-4.5-flash is not in the model catalog"));
            String fixture = "TEC_GLM_SMOKE_7392";
            String answer = retrySyntheticRecap(() -> provider.generateRecap(key, model,
                    "Return the identifier from the export.", "Synthetic note: the identifier is " + fixture + "."),
                    Thread::sleep);
            if (!answer.contains(fixture)) {
                fail("Z.ai did not return the identifier from the synthetic export");
            }
            System.out.println("Z.ai synthetic recap passed for " + model.id());
        } catch (AiProviders.Failure ex) {
            fail("Z.ai synthetic recap failed with " + ex.getMessage());
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    static byte[] requireConfiguredKey(String configuredKey) {
        if (configuredKey == null || configuredKey.isBlank()) {
            throw new IllegalStateException("ZAI_API_KEY is required for the Z.ai live smoke test");
        }
        return configuredKey.getBytes(StandardCharsets.US_ASCII);
    }

    @FunctionalInterface
    interface Sleeper {
        void pause(long millis) throws InterruptedException;
    }

    private static String overloadReason(AiProviders.Failure ex) {
        if (ex.error() != AiProviders.Error.OVERLOAD || ex.providerStatus() == null) throw ex;
        return switch (ex.providerStatus()) {
            case 429 -> {
                if (!"1305".equals(ex.diagnosticCode())) throw ex;
                yield "Z.ai overload (HTTP 429, code 1305) persisted after retries";
            }
            case 503, 529 -> "Z.ai service overloaded after retries";
            default -> throw ex;
        };
    }

    static final class RetryState {
        private int overloadRetries;
        private boolean timeoutRetried;
        private int failures;
        private boolean completed;

        int overloadRetries() { return overloadRetries; }
        boolean timeoutRetried() { return timeoutRetried; }
        int failures() { return failures; }
        String succeeded(String answer) {
            if (completed) throw new IllegalStateException("Retry completed");
            completed = true;
            return answer;
        }

        long failed(AiProviders.Failure ex) {
            if (completed) throw new IllegalStateException("Retry completed");
            failures++;
            if (ex.error() == AiProviders.Error.TIMEOUT && timeoutRetried) {
                throw new TestAbortedException("Z.ai timeout persisted after retry", ex);
            }
            if (ex.error() == AiProviders.Error.TIMEOUT) {
                timeoutRetried = true;
                return RETRY_DELAY_MS;
            }
            String reason = overloadReason(ex);
            if (overloadRetries++ == MAX_OVERLOAD_RETRIES) {
                throw new TestAbortedException(reason, ex);
            }
            return RETRY_DELAY_MS;
        }
    }

    static String retrySyntheticRecap(Supplier<String> generate, Sleeper sleeper) throws InterruptedException {
        // Only this synthetic CI request may retry, never a user's paid/private export.
        var retry = new RetryState();
        while (true) {
            try {
                return retry.succeeded(generate.get());
            } catch (AiProviders.Failure ex) {
                long delay = retry.failed(ex);
                if (ex.error() == AiProviders.Error.TIMEOUT) {
                    System.out.println("Z.ai timed out, retrying synthetic request once");
                } else {
                    System.out.printf("Z.ai temporarily overloaded (HTTP %d); retrying synthetic request in %ds%n",
                            ex.providerStatus(), RETRY_DELAY_MS / 1_000);
                }
                sleeper.pause(delay);
            }
        }
    }
}
