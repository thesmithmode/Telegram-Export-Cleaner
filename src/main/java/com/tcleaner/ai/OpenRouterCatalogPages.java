package com.tcleaner.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.TreeMap;

/** Accumulates and validates the pages of one authenticated model catalog. */
final class OpenRouterCatalogPages {
    private final boolean freeTier;
    private final int pageSize;
    private final TreeMap<String, AiProviders.Model> models = new TreeMap<>();
    private final HashSet<List<String>> seenPages = new HashSet<>();

    OpenRouterCatalogPages(boolean freeTier, AiProviders.Model defaultModel, int pageSize) {
        this.freeTier = freeTier;
        this.pageSize = pageSize;
        models.put(defaultModel.id(), defaultModel);
    }

    boolean accept(JsonNode catalog) {
        JsonNode entries = catalog.path("data");
        if (!entries.isArray()) {
            throw new AiProviders.Failure(AiProviders.Error.RESPONSE);
        }
        if (entries.size() >= pageSize) {
            var ids = new ArrayList<String>();
            entries.forEach(entry -> ids.add(entry.path("id").asText("")));
            ids.sort(String::compareTo);
            if (!seenPages.add(List.copyOf(ids))) {
                throw new AiProviders.Failure(AiProviders.Error.RESPONSE, "catalog_repeated_page");
            }
        }
        OpenRouterCatalog.addCatalogModels(entries, freeTier, models);
        return entries.size() < pageSize;
    }

    List<AiProviders.Model> result() {
        return OpenRouterCatalog.sorted(models);
    }
}
