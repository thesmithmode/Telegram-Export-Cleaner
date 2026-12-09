package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.fail;

@EnabledIfEnvironmentVariable(named = "ZAI_LIVE_SMOKE", matches = "true")
class ZaiLiveSmokeTest {

    @Test
    void freeZaiModelRecapsSyntheticExportThroughTheBotAdapter() throws InterruptedException {
        byte[] key = requireConfiguredKey(System.getenv("ZAI_API_KEY"));
        try {
            var provider = new AiProviders(new ObjectMapper(), "", "").get("zai");
            var model = provider.listTextModels(key).stream()
                    .filter(candidate -> candidate.id().equals("glm-4.5-flash"))
                    .findFirst().orElseThrow(() -> new AssertionError("glm-4.5-flash is not in the model catalog"));
            String fixture = "TEC_GLM_SMOKE_7392";
            String answer = retryOverload(() -> provider.generateRecap(key, model,
                    "Return the identifier from the export.", "Synthetic note: the identifier is " + fixture + "."),
                    Thread::sleep);
            if (!answer.contains(fixture)) {
                fail("Z.ai did not return the identifier from the synthetic export");
            }
            System.out.println("Z.ai synthetic recap passed for " + model.id());
        } catch (AiProviders.Failure ex) {
            if (isTransientInfrastructureFailure(ex.error())) {
                System.out.println("WARNING: Z.ai live smoke deferred after provider failure " + ex.getMessage());
            } else {
                fail("Z.ai synthetic recap failed with " + ex.getMessage());
            }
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

    static boolean isTransientInfrastructureFailure(AiProviders.Error error) {
        return error == AiProviders.Error.NETWORK || error == AiProviders.Error.TIMEOUT;
    }

    @FunctionalInterface
    interface Sleeper {
        void pause(long millis) throws InterruptedException;
    }

    static String retryOverload(Supplier<String> generate, Sleeper sleeper) throws InterruptedException {
        // Only this synthetic CI request may retry, never a user's paid/private export.
        for (long delay : new long[]{15_000, 45_000}) {
            try {
                return generate.get();
            } catch (AiProviders.Failure ex) {
                if (ex.error() != AiProviders.Error.OVERLOAD
                        || !"OVERLOAD (HTTP 429, Z.ai code 1305)".equals(ex.getMessage())) {
                    throw ex;
                }
                System.out.printf("Z.ai temporarily overloaded (1305); retrying synthetic request in %ds%n",
                        delay / 1_000);
                sleeper.pause(delay);
            }
        }
        // The smoke test logs a warning if the final attempt is still overloaded.
        return generate.get();
    }
}
