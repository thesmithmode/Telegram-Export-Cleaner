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
    void freeZaiModelRecapsSyntheticExportThroughTheBotAdapter() {
        String configuredKey = System.getenv("ZAI_API_KEY");
        if (configuredKey == null || configuredKey.isBlank()) {
            fail("GitHub Actions secret ZAI_API_KEY is required for the live smoke test");
        }
        byte[] key = configuredKey.getBytes(StandardCharsets.US_ASCII);
        try {
            var provider = new AiProviders(new ObjectMapper(), "", "").get("zai");
            var model = provider.listTextModels(key).getFirst();
            if (!BigDecimal.ZERO.equals(model.inputPrice()) || !BigDecimal.ZERO.equals(model.outputPrice())) {
                fail("The default Z.ai model must be free to run the live smoke test");
            }
            String fixture = "TEC_GLM_SMOKE_7392";
            String answer = provider.generateRecap(key, model, "Return the identifier from the export.",
                    "Synthetic note: the identifier is " + fixture + ".");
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
}
