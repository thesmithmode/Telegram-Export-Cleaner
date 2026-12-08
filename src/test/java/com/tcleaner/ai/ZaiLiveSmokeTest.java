package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.fail;

@EnabledIfEnvironmentVariable(named = "ZAI_LIVE_SMOKE", matches = "true")
class ZaiLiveSmokeTest {

    @Test
    void realKeyReceivesUsableTextFromAFreeModelThroughTheProductionAdapter() {
        String configuredKey = System.getenv("ZAI_API_KEY");
        if (configuredKey == null || configuredKey.isBlank()) {
            fail("GitHub Actions secret ZAI_API_KEY is required for the live smoke test");
        }
        byte[] key = configuredKey.getBytes(StandardCharsets.US_ASCII);
        try {
            var provider = new AiProviders(new ObjectMapper(), "", "").get("zai");
            var failures = new ArrayList<String>();
            // These model IDs have zero-priced input and output in the Z.ai catalog.
            for (String id : List.of("glm-4.7-flash", "glm-4.5-flash", "glm-4.6v-flash")) {
                var model = new AiProviders.Model(id, 28_000, BigDecimal.ZERO, BigDecimal.ZERO, 128, true);
                try {
                    String answer = provider.generate(key, model, "Reply with the word PING.",
                            "[L1] Synthetic connectivity fixture");
                    if (answer.contains(configuredKey)) {
                        fail("Provider response contained credential material");
                    }
                    if (answer.toUpperCase(java.util.Locale.ROOT).contains("PING")) {
                        System.out.println("Z.ai live smoke passed for " + id);
                        return;
                    }
                    failures.add(id + "=UNEXPECTED_RESPONSE");
                } catch (AiProviders.Failure error) {
                    failures.add(id + "=" + error.error());
                    if (error.error() == AiProviders.Error.AUTH) {
                        break;
                    }
                }
            }
            fail("Z.ai live smoke failed: " + String.join(", ", failures));
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }
}
