package com.tcleaner.ai;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/** Explicit service-owned routes. Only the last route can be billable. */
public final class RecapRouter {
    // Standard Responses API, gpt-6-luna only. Count in tenths of a microdollar.
    // 1 USD = 10,000,000 units. 60% of the current $0.013 developer reward per Star.
    private static final long STAR_BUDGET = 78_000;
    private static final int INPUT_LIMIT = 160_000;
    private static final int MAX_CREDITS = 5;

    public static boolean withinBudget(int price, int attempts) {
        long worstCase = INPUT_LIMIT + 5L * AiAnalysis.OUTPUT_TOKENS;
        return (attempts + (long) MAX_CREDITS) * worstCase <= price * STAR_BUDGET;
    }

    // Count the JSON envelope including escaping, not Java characters. Leave 8K
    // extra for instructions and message framing. No tools, previous responses or files.
    public static void checkSize(String instruction, String export) {
        try {
            int length = JSON.writeValueAsBytes(java.util.Map.of("instruction", instruction, "export", export)).length;
            if (length > INPUT_LIMIT - 8192) throw new AiProviders.Failure(AiProviders.Error.CONTEXT);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new AiProviders.Failure(AiProviders.Error.RESPONSE);
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private static final class Route {
        final AiProviders.Adapter adapter;
        final AiProviders.Model model;
        final String key;

        Route(AiProviders.Adapter adapter, AiProviders.Model model, String key) {
            this.adapter = adapter;
            this.model = model;
            this.key = key;
        }

        String invoke(String instruction, String export) {
            byte[] secret = key.getBytes(StandardCharsets.US_ASCII);
            try {
                return adapter.generateRecap(secret, model, instruction, export);
            } finally {
                Arrays.fill(secret, (byte) 0);
            }
        }
    }

    private final List<Route> routes;

    public RecapRouter(AiProviders providers, JsonNode config) {
        if (providers == null || config == null || !config.isArray() || config.isEmpty() || config.size() > 5) {
            throw invalid();
        }
        var entries = new ArrayList<Route>();
        for (JsonNode node : config) {
            String provider = node.path("provider").textValue();
            String model = node.path("model").textValue();
            String key = node.path("key").textValue();
            boolean last = entries.size() == config.size() - 1;
            if (provider == null || model == null || model.length() > 200 || !validModel(provider, model, last)
                    || !AiProviders.accepts(provider, key)
                    || "zai".equals(provider) && key.startsWith("sk-")
                    || "openrouter".equals(provider) && !key.startsWith("sk-or-v1-")) {
                throw invalid();
            }
            AiProviders.Adapter adapter = providers.get(provider);
            AiProviders.Model selected = last
                    ? new AiProviders.Model(model, INPUT_LIMIT, null, null)
                    : adapter.models().stream().filter(m -> m.id().equals(model))
                    .findFirst().orElseGet(() -> new AiProviders.Model(model, 28_000, null, null));
            entries.add(new Route(adapter, selected, key));
        }
        routes = List.copyOf(entries);
        if (containsSecret(disclosure())) {
            throw invalid();
        }
    }

    private static boolean validModel(String provider, String model, boolean last) {
        if (last) {
            return "openai".equals(provider) && model.equals("gpt-6-luna");
        }
        return switch (provider) {
            case "zai" -> model.equals("glm-4.5-flash");
            case "openrouter" -> model.equals("openrouter/free")
                    || model.matches("[a-zA-Z0-9][a-zA-Z0-9._-]*/[a-zA-Z0-9][a-zA-Z0-9._-]*:free");
            default -> false;
        };
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid recap routes");
    }

    public String disclosure() {
        return disclosure(routes.size());
    }

    public boolean hasFree() {
        return routes.size() > 1;
    }

    public String freeDisclosure() {
        return disclosure(routes.size() - 1);
    }

    private String disclosure(int limit) {
        return routes.stream().limit(limit).map(route -> route.adapter.id() + "/" + route.model.id())
                .collect(Collectors.joining(" → "));
    }

    private boolean containsSecret(String text) {
        return routes.stream().anyMatch(route -> text.contains(route.key));
    }

    public String generate(String instruction, String export, Runnable checkActive) {
        checkSize(instruction, export);
        return generate(instruction, export, checkActive, routes.size());
    }

    public String generateFree(String instruction, String export, Runnable checkActive) {
        if (!hasFree()) {
            throw new AiProviders.Failure(AiProviders.Error.MODEL);
        }
        return generate(instruction, export, checkActive, routes.size() - 1);
    }

    private String generate(String instruction, String export, Runnable checkActive, int limit) {
        for (int i = 0; i < limit; i++) {
            checkActive.run();
            String answer;
            try {
                answer = routes.get(i).invoke(instruction, export);
            } catch (AiProviders.Failure failure) {
                if (i == limit - 1 || !canFallBack(failure.error())) {
                    throw failure;
                }
                continue;
            }
            if (answer == null || answer.isBlank() || containsSecret(answer)) {
                throw new AiProviders.Failure(AiProviders.Error.RESPONSE);
            }
            return answer;
        }
        throw new IllegalStateException("Missing terminal recap route");
    }

    private static boolean canFallBack(AiProviders.Error error) {
        // RESPONSE also covers unclassified content filters. Never route around a potential refusal.
        return switch (error) {
            case NETWORK, TIMEOUT, OVERLOAD, MODEL, OUTPUT_LIMIT, QUOTA, CONTEXT -> true;
            case POLICY, AUTH, CATALOG_FORBIDDEN, RESPONSE -> false;
        };
    }
}
