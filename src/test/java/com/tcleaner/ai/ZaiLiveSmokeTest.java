package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.fail;

@EnabledIfEnvironmentVariable(named = "ZAI_LIVE_SMOKE", matches = "true")
class ZaiLiveSmokeTest {

    @Test
    void productionDefaultModelAcceptsTheSameKeyProbeAsTheBot() {
        String configuredKey = System.getenv("ZAI_API_KEY");
        if (configuredKey == null || configuredKey.isBlank()) {
            fail("GitHub Actions secret ZAI_API_KEY is required for the live smoke test");
        }
        byte[] key = configuredKey.getBytes(StandardCharsets.US_ASCII);
        try {
            var provider = new AiProviders(new ObjectMapper(), "", "").get("zai");
            var model = provider.models().getFirst();
            if (!BigDecimal.ZERO.equals(model.inputPrice()) || !BigDecimal.ZERO.equals(model.outputPrice())) {
                fail("The default Z.ai model must be free to run the live smoke test");
            }
            provider.probe(key, model);
            System.out.println("Z.ai default key probe passed for " + model.id());
        } catch (AiProviders.Failure ex) {
            fail("Z.ai default key probe failed with " + ex.getMessage());
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }
}
