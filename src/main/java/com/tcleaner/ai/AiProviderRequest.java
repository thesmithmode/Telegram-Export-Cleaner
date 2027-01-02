package com.tcleaner.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** Builds the authenticated request sent by a fixed provider adapter. */
final class AiProviderRequest {
    private AiProviderRequest() { }

    static HttpRequest build(ObjectMapper json, AiProviders.Protocol protocol, String base, String route,
            byte[] secret, Object body, Duration timeout) throws JsonProcessingException {
        var request = HttpRequest.newBuilder(URI.create(base + route))
                .timeout(timeout).header("Accept", "application/json");
        String auth = new String(secret, StandardCharsets.US_ASCII);
        switch (protocol) {
            case GEMINI -> request.header("x-goog-api-key", auth);
            case MESSAGES -> request.header("x-api-key", auth).header("anthropic-version", "2023-06-01");
            default -> request.header("Authorization", "Bearer " + auth);
        }
        if (body != null) {
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        }
        return request.build();
    }
}
