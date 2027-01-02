package com.tcleaner.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Constructs requests for OpenRouter's fixed endpoints. */
final class OpenRouterRequest {
    private OpenRouterRequest() { }

    static Map<String, Object> chatBody(AiProviders.Model model, String instruction, String prompt) {
        var messages = List.of(Map.of("role", "system", "content", instruction),
                Map.of("role", "user", "content", prompt));
        return Map.of("model", model.id(), "messages", messages, "max_tokens", model.outputTokens(), "stream", false);
    }

    static HttpRequest build(ObjectMapper json, byte[] secret, String route, Object body, Duration timeout)
            throws JsonProcessingException {
        var request = HttpRequest.newBuilder(OpenRouterAdapter.endpoint(route))
                .timeout(timeout).header("Accept", "application/json")
                .header("Authorization", "Bearer " + new String(secret, StandardCharsets.US_ASCII));
        if (body != null) {
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        }
        return request.build();
    }
}
