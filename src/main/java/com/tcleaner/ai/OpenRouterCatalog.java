package com.tcleaner.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;

/** Filters and prices the models returned by OpenRouter. */
final class OpenRouterCatalog {
    private static final String CHAT_ENDPOINT = "/api/v1/chat/completions";

    private OpenRouterCatalog() { }

    static JsonNode keyData(JsonNode response) {
        JsonNode data = response.path("data");
        if (!data.isObject()) {
            throw new AiProviders.Failure(AiProviders.Error.RESPONSE);
        }
        return data;
    }

    static void addCatalogModels(JsonNode entries, boolean freeTier, java.util.Map<String, AiProviders.Model> models) {
        for (JsonNode entry : entries) {
            AiProviders.Model model = eligibleTextModel(entry);
            if (model != null && (!freeTier || freeTierCandidate(model))) {
                models.putIfAbsent(model.id(), model);
            }
        }
    }

    static java.util.List<AiProviders.Model> sorted(java.util.Map<String, AiProviders.Model> models) {
        var result = new java.util.ArrayList<AiProviders.Model>(models.values());
        result.sort(java.util.Comparator.comparingInt(OpenRouterCatalog::priceCategory)
                .thenComparing(AiProviders.Model::id));
        return result;
    }

    private static AiProviders.Model eligibleTextModel(JsonNode entry) {
        String id = entry.path("id").asText("");
        JsonNode architecture = entry.path("architecture");
        if (!id.matches("[A-Za-z0-9._:/-]{1,200}") || expired(entry)
                || !hasTextWhenPresent(architecture.path("output_modalities"))
                || !hasTextWhenPresent(architecture.path("input_modalities"))
                || !hasChatEndpointWhenPresent(entry.path("endpoints"))) {
            return null;
        }
        int context = positiveInt(entry.path("context_length").asLong());
        if (context <= AiAnalysis.OUTPUT_TOKENS) {
            return null;
        }
        int maxOutput = positiveInt(entry.path("top_provider").path("max_completion_tokens").asLong());
        int output = maxOutput > 0 ? Math.min(AiAnalysis.OUTPUT_TOKENS, maxOutput) : AiAnalysis.OUTPUT_TOKENS;
        int inputBudget = Math.max(1, context - output);
        JsonNode pricing = entry.path("pricing");
        // The two token rates cannot express additional charges. Do not promise a free
        // request or show an incomplete estimate when either component is billable.
        boolean extra = hasExtraCharge(pricing.path("request")) || hasExtraCharge(pricing.path("internal_reasoning"));
        return new AiProviders.Model(id, inputBudget, extra ? null : perMillion(pricing.path("prompt")),
                extra ? null : perMillion(pricing.path("completion")), output, false);
    }

    private static boolean hasExtraCharge(JsonNode rate) {
        if (rate.isMissingNode()) {
            return false;
        }
        BigDecimal value = perMillion(rate);
        return value == null || value.signum() != 0;
    }

    private static boolean freeTierCandidate(AiProviders.Model model) {
        // OpenRouter documents that other zero-price model IDs can still require funds.
        return model.id().endsWith(":free") && priceCategory(model) == 0;
    }

    static int priceCategory(AiProviders.Model model) {
        if (model.inputPrice() == null || model.outputPrice() == null) {
            return 2;
        }
        return model.inputPrice().signum() == 0 && model.outputPrice().signum() == 0 ? 0 : 1;
    }

    private static boolean expired(JsonNode entry) {
        JsonNode expiration = entry.path("expiration_date");
        if (expiration.isMissingNode() || expiration.isNull() || expiration.asText().isBlank()) {
            return false;
        }
        try {
            return !java.time.Instant.parse(expiration.asText()).isAfter(java.time.Instant.now());
        } catch (java.time.format.DateTimeParseException ex) {
            return true;
        }
    }

    private static boolean hasTextWhenPresent(JsonNode values) {
        if (values.isMissingNode() || values.isNull()) {
            return true;
        }
        if (!values.isArray()) {
            return false;
        }
        for (JsonNode value : values) {
            if ("text".equals(value.asText())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasChatEndpointWhenPresent(JsonNode endpoints) {
        if (endpoints.isMissingNode() || endpoints.isNull()) {
            return true;
        }
        if (!endpoints.isArray()) {
            return false;
        }
        for (JsonNode endpoint : endpoints) {
            if (CHAT_ENDPOINT.equals(endpoint.asText())) {
                return true;
            }
        }
        return false;
    }

    private static int positiveInt(long value) {
        return value > 0 ? (int) Math.min(Integer.MAX_VALUE, value) : 0;
    }

    private static BigDecimal perMillion(JsonNode price) {
        if (price.isMissingNode() || price.isNull() || price.asText().isBlank()) {
            return null;
        }
        try {
            BigDecimal value = new BigDecimal(price.asText());
            if (value.signum() < 0) {
                return null;
            }
            return value.movePointRight(6).stripTrailingZeros();
        } catch (NumberFormatException ex) {
            return null;
        }
    }

}
