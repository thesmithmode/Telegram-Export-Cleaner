package com.tcleaner.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.ai.AiProviders.Error;
import com.tcleaner.ai.AiProviders.Failure;

/** Interprets provider HTTP responses without retaining provider messages. */
final class AiProviderResponse {
    private final ObjectMapper json;
    private final String id;

    AiProviderResponse(ObjectMapper json, String id) {
        this.json = json;
        this.id = id;
    }

    JsonNode read(int status, boolean generation, byte[] body) throws java.io.IOException {
        checkStatus(status, generation, body);
        int code = status;
        JsonNode result;
        try {
            result = json.readTree(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new Failure(Error.RESPONSE);
        }
        if (result == null || !result.isObject()) {
            throw zaiFailure(Error.RESPONSE, code, body);
        }
        JsonNode businessCode = result.at("/base_resp/status_code");
        if (!businessCode.isMissingNode() && businessCode.asInt(-1) != 0) {
            throw new Failure("minimax".equals(id) ? switch (businessCode.asInt()) {
                case 1001 -> Error.TIMEOUT;
                case 1002, 1008 -> Error.QUOTA;
                case 1004, 2049 -> Error.AUTH;
                case 1026, 1027, 1046 -> Error.POLICY;
                case 2022 -> Error.MODEL;
                default -> Error.RESPONSE;
            } : Error.RESPONSE);
        }
        if (result.hasNonNull("error")) {
            throw zaiFailure(Error.RESPONSE, code, body);
        }
        return result;
    }

    static AiProviders.Verification verified(AiProviders.Protocol protocol, JsonNode models) {
        if (!(protocol == AiProviders.Protocol.GEMINI ? models.path("models") : models.path("data")).isArray()) {
            throw new Failure(Error.RESPONSE);
        }
        return AiProviders.Verification.VERIFIED;
    }

    private void checkStatus(int code, boolean generation, byte[] body) {
        if (code == 403) {
            throw zaiFailure(!generation ? Error.CATALOG_FORBIDDEN : Error.POLICY, code, body);
        }
        if (code == 401 || invalidGoogleKey(code, body)) {
            throw zaiFailure(Error.AUTH, code, body);
        }
        if (code == 402 || code == 429) {
            throw quotaFailure(code, body);
        }
        if (code == 404) {
            throw zaiFailure(Error.MODEL, code, body);
        }
        if (code == 413 && generation) {
            throw zaiFailure(Error.CONTEXT, code, body);
        }
        if (code == 400 && generation) {
            checkBadRequest(code, body);
        }
        if (code < 200 || code >= 300) {
            throw zaiFailure(otherError(code), code, body);
        }
    }

    private boolean invalidGoogleKey(int code, byte[] body) {
        return "google".equals(id) && code == 400 && geminiInvalidKey(body);
    }

    private Error otherError(int code) {
        return code == 503 || code == 529 ? Error.OVERLOAD
                : code == 408 || code == 504 ? Error.TIMEOUT
                : code >= 500 ? Error.NETWORK : Error.RESPONSE;
    }

    private Failure quotaFailure(int code, byte[] body) {
        if ("zai".equals(id)) {
            String reason = zaiErrorCode(body);
            Error error = code == 429 ? switch (reason) {
                case "1305" -> Error.OVERLOAD;
                case "1311", "1315" -> Error.POLICY;
                default -> Error.QUOTA;
            } : Error.QUOTA;
            return new Failure(error, code, reason);
        }
        if (code == 429 && "openai".equals(id)
                && !AiProviders.openAiQuotaError(AiProviders.providerError(json, body))) {
            return new Failure(Error.OVERLOAD);
        }
        return new Failure(Error.QUOTA);
    }

    private void checkBadRequest(int code, byte[] body) {
        String reason = providerErrorCode(body);
        if ("zai".equals(id)) {
            switch (reason) {
                case "1301" -> throw zaiFailure(Error.POLICY, code, body);
                case "1261" -> throw zaiFailure(Error.CONTEXT, code, body);
                case "1211", "1212" -> throw zaiFailure(Error.MODEL, code, body);
                default -> { /* Other 400 errors use common parsing below. */ }
            }
        }
        if (contextError(body)) {
            throw zaiFailure(Error.CONTEXT, code, body);
        }
        if ("model_not_found".equals(reason) || "model_not_supported".equals(reason)) {
            throw zaiFailure(Error.MODEL, code, body);
        }
    }

    private Failure zaiFailure(Error error, int status, byte[] response) {
        return "zai".equals(id) ? new Failure(error, status, zaiErrorCode(response)) : new Failure(error);
    }

    private boolean contextError(byte[] response) {
        try {
            var body = json.readTree(response);
            if (body == null) {
                return false;
            }
            String code = body.at("/error/code").asText("");
            String message = body.at("/error/message").asText("").toLowerCase(java.util.Locale.ROOT);
            return "context_length_exceeded".equals(code) || message.contains("prompt is too long")
                    || message.contains("maximum context length")
                    || (message.contains("input token count")
                        && (message.contains("exceeds") || message.contains("model only supports up to")));
        } catch (java.io.IOException ex) {
            return false;
        }
    }

    private String providerErrorCode(byte[] response) {
        return AiProviders.providerError(json, response).path("code").asText("");
    }

    private String zaiErrorCode(byte[] response) {
        String code = providerErrorCode(response);
        return code.matches("[0-9]{4}") ? code : "unknown";
    }

    private boolean geminiInvalidKey(byte[] response) {
        try {
            var body = json.readTree(response);
            return body != null && java.util.stream.StreamSupport.stream(
                            body.path("error").path("details").spliterator(), false)
                    .anyMatch(detail -> "API_KEY_INVALID".equals(detail.path("reason").asText()));
        } catch (java.io.IOException ex) {
            return false;
        }
    }

}
