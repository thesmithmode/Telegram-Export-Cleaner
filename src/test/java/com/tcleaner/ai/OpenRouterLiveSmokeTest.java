package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.fail;

@EnabledIfEnvironmentVariable(named = "OPENROUTER_LIVE_SMOKE", matches = "true")
class OpenRouterLiveSmokeTest {

    @Test
    void freeRouterRecapsOneSyntheticExport() {
        String configuredKey = System.getenv("OPENROUTER_API_KEY");
        if (configuredKey == null || configuredKey.isBlank()) {
            System.out.println("WARNING: OPENROUTER_API_KEY is not configured; skipping the live smoke request");
            return;
        }

        byte[] key = configuredKey.getBytes(StandardCharsets.US_ASCII);
        try {
            var provider = new AiProviders(new ObjectMapper(), "", "").get("openrouter");
            var freeRouter = provider.models().stream()
                    .filter(model -> "openrouter/free".equals(model.id()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("openrouter/free is absent from the model catalog"));
            String fixture = "TEC_OPENROUTER_SMOKE_4821";
            // Directly use the fixed free router to make one provider request without catalog or retry calls.
            String answer = provider.generateRecap(key, freeRouter,
                    "Return the identifier from the synthetic export exactly.",
                    "Synthetic note: the identifier is " + fixture + ".");
            if (!answer.contains(fixture)) {
                fail("OpenRouter did not return the identifier from the synthetic export");
            }
            System.out.println("OpenRouter synthetic recap passed for " + freeRouter.id());
        } catch (AiProviders.Failure ex) {
            if (ex.error() == AiProviders.Error.AUTH || ex.error() == AiProviders.Error.QUOTA
                    || ex.error() == AiProviders.Error.NETWORK || ex.error() == AiProviders.Error.MODEL) {
                System.out.println("WARNING: OpenRouter live smoke deferred after provider failure " + ex.getMessage());
            } else {
                fail("OpenRouter synthetic recap failed with " + ex.getMessage());
            }
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }
}
