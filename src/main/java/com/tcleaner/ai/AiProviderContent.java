package com.tcleaner.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcleaner.ai.AiProviders.Error;
import com.tcleaner.ai.AiProviders.Failure;

/** Reads visible text from completed provider generation payloads. */
final class AiProviderContent {
    private AiProviderContent() { }

    static String text(AiProviders.Protocol protocol, JsonNode result) {
        StringBuilder output = new StringBuilder();
        switch (protocol) {
            case RESPONSES -> {
                if ("incomplete".equals(result.path("status").textValue())
                        && "max_output_tokens".equals(result.at("/incomplete_details/reason").textValue())) {
                    throw new Failure(Error.OUTPUT_LIMIT);
                }
                requireComplete(result.path("status"), "completed");
                for (JsonNode item : result.path("output")) {
                    requireComplete(item.path("status"), "completed");
                    for (JsonNode part : item.path("content")) {
                        if ("output_text".equals(part.path("type").asText())) {
                            appendText(output, part);
                        }
                    }
                }
            }
            case MESSAGES -> {
                requireComplete(result.path("stop_reason"), "end_turn", "max_tokens");
                for (JsonNode part : result.path("content")) {
                    if ("text".equals(part.path("type").asText())) {
                        appendText(output, part);
                    }
                }
            }
            case GEMINI -> {
                JsonNode candidate = result.at("/candidates/0");
                requireComplete(candidate.path("finishReason"), "STOP", "MAX_TOKENS");
                for (JsonNode part : candidate.at("/content/parts")) {
                    if (!part.path("thought").asBoolean()) {
                        appendText(output, part);
                    }
                }
            }
            case CHAT -> { return AiProviders.chatText(result); }
        }
        if (output.toString().isBlank()) {
            throw new Failure(Error.RESPONSE);
        }
        return output.toString().strip();
    }

    static void requireComplete(JsonNode status, String expected, String limit) {
        if (limit.equals(status.textValue())) {
            throw new Failure(Error.OUTPUT_LIMIT);
        }
        requireComplete(status, expected);
    }

    static void requireComplete(JsonNode status, String expected) {
        // Some compatible endpoints omit this field. Never accept explicit partial or failed states.
        if (!status.isMissingNode() && !expected.equals(status.textValue())) {
            throw new Failure(Error.RESPONSE);
        }
    }

    private static void appendText(StringBuilder output, JsonNode part) {
        if (!output.isEmpty()) {
            output.append('\n');
        }
        String text = part.path("text").textValue();
        if (text == null) {
            throw new Failure(Error.RESPONSE);
        }
        output.append(text);
    }

}
