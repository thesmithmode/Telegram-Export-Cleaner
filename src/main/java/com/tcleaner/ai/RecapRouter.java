package com.tcleaner.ai;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/** Explicit service-owned routes. Only the last route can be billable. */
public final class RecapRouter {
    // 1 USD = 1,000,000,000 nanodollars. Budget 60% of the developer reward
    // after reserving the optional Telegram private-topic fee (rounded up).
    private static final long STAR_REWARD = 13_000_000;
    private static final long CACHE_WRITE_PER_TOKEN = 125;
    private static final long OUTPUT_PER_TOKEN = 500;
    private static final int INPUT_LIMIT = 160_000;
    private static final int MAX_CREDITS = 5;

    public static boolean withinBudget(int price, int attempts) {
        // Standard tier only. Reserve the higher cache-write rate on every
        // input token, plus 10% regional processing on both input and output.
        long base = INPUT_LIMIT * CACHE_WRITE_PER_TOKEN + AiAnalysis.OUTPUT_TOKENS * OUTPUT_PER_TOKEN;
        long perAttempt = (base * 110 + 99) / 100;
        long netStars = price * 85L / 100;
        return (attempts + (long) MAX_CREDITS) * perAttempt <= netStars * (STAR_REWARD * 60 / 100);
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
        if (containsSecret(routeSignature())) {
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

    /** Kept in the checkout fingerprint so changing models invalidates stale offers. */
    public String routeSignature() {
        return routes.stream().map(route -> route.adapter.id() + "/" + route.model.id())
                .collect(Collectors.joining(" → "));
    }

    public boolean hasFree() {
        return routes.size() > 1;
    }

    public String providerNames(boolean freeOnly) {
        return routes.stream().limit(freeOnly ? routes.size() - 1 : routes.size())
                .map(route -> route.adapter.id()).distinct().collect(Collectors.joining(" → "));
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
        checkSize(instruction, export);
        return generate(instruction, export, checkActive, routes.size() - 1);
    }

    final class Attempts {
        private final int limit;
        private int index;
        private boolean completed;
        private int invocations;

        private Attempts(int limit) {
            this.limit = limit;
        }

        String provider() {
            if (completed || index >= limit) throw new IllegalStateException("Recap attempts completed");
            return routes.get(index).adapter.id();
        }

        String next(Runnable checkActive) {
            checkActive.run();
            String selected = provider();
            invocations++;
            return selected;
        }

        int invocations() { return invocations; }

        int count() {
            return index + 1;
        }

        void failed(AiProviders.Failure failure) {
            if (completed || index >= limit) throw new IllegalStateException("Recap attempts completed");
            if (index == limit - 1 || !canFallBack(failure.error())) {
                completed = true;
                throw failure;
            }
            index++;
        }

        String succeeded(String answer) {
            if (completed || index >= limit) throw new IllegalStateException("Recap attempts completed");
            completed = true;
            if (answer == null || answer.isBlank() || containsSecret(answer)) {
                throw new AiProviders.Failure(AiProviders.Error.RESPONSE);
            }
            return answer;
        }
    }

    Attempts attempts(boolean freeOnly) {
        if (freeOnly && !hasFree()) throw new AiProviders.Failure(AiProviders.Error.MODEL);
        return new Attempts(freeOnly ? routes.size() - 1 : routes.size());
    }

    private String generate(String instruction, String export, Runnable checkActive, int limit) {
        var attempts = new Attempts(limit);
        while (true) {
            attempts.next(checkActive);
            String answer;
            try {
                answer = routes.get(attempts.index).invoke(instruction, export);
            } catch (AiProviders.Failure failure) {
                attempts.failed(failure);
                continue;
            }
            return attempts.succeeded(answer);
        }
    }

    private static boolean canFallBack(AiProviders.Error error) {
        // RESPONSE also covers unclassified content filters. Never route around a potential refusal.
        return switch (error) {
            case NETWORK, TIMEOUT, OVERLOAD, MODEL, OUTPUT_LIMIT, QUOTA, CONTEXT -> true;
            case POLICY, AUTH, CATALOG_FORBIDDEN, RESPONSE -> false;
        };
    }
}
