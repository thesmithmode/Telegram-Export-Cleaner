package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiProviderStatusTest {
    private static final String FAKE = "fake_credential_123456789012345678";

    @ParameterizedTest
    @CsvSource({"101,RESPONSE", "401,AUTH", "403,CATALOG_FORBIDDEN", "429,OVERLOAD", "402,QUOTA", "404,MODEL", "503,OVERLOAD", "408,TIMEOUT", "504,TIMEOUT", "502,NETWORK", "400,RESPONSE", "200,RESPONSE"})
    void errorsNeverCarryResponseBodiesOrKeys(int status, AiProviders.Error expected) {
        var parser = new AiProviderResponse(new ObjectMapper(), "openai");
        assertThatThrownBy(() -> parser.read(status, false, bytes("{\"error\":\"" + FAKE + "\"}")))
                .isInstanceOfSatisfying(AiProviders.Failure.class, error -> {
                    assertThat(error.error()).isEqualTo(expected);
                    assertThat(error).hasNoCause();
                    assertThat(error.getMessage()).doesNotContain(FAKE);
                    assertThat(error.providerStatus()).isNull();
                    assertThat(error.providerCode()).isNull();
                });
    }

    @ParameterizedTest
    @CsvSource({"rate_limit_exceeded,OVERLOAD", "insufficient_quota,QUOTA", "billing_hard_limit_reached,QUOTA"})
    void distinguishesOpenAiRateLimitsFromExhaustedBilling(String reason, AiProviders.Error expected) {
        var parser = new AiProviderResponse(new ObjectMapper(), "openai");
        assertThatThrownBy(() -> parser.read(429, false, bytes("{\"error\":{\"type\":\"" + reason + "\"}}")))
                .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> assertThat(failure.error()).isEqualTo(expected));
    }

    @ParameterizedTest
    @CsvSource({"context_length_exceeded,CONTEXT", "model_not_found,MODEL",
            "model_not_supported,MODEL", "invalid_request,RESPONSE"})
    void recapReportsProviderErrorsWithoutLeakingContent(String code, AiProviders.Error expected) {
        var parser = new AiProviderResponse(new ObjectMapper(), "openai");
        assertThatThrownBy(() -> parser.read(400, true,
                bytes("{\"error\":{\"code\":\"" + code + "\",\"message\":\"private fixture\"}}")))
                .isInstanceOfSatisfying(AiProviders.Failure.class, error -> {
                    assertThat(error.error()).isEqualTo(expected);
                    assertThat(error.getMessage()).doesNotContain("private fixture");
                });
    }

    @ParameterizedTest
    @CsvSource({
            "anthropic,Prompt is too long: synthetic fixture",
            "openai,Maximum context length exceeded: synthetic fixture",
            "google,Input token count exceeds the limit: synthetic fixture",
            "google,The input token count (33000) exceeds the maximum number of tokens allowed (32768).",
            "google,Unable to submit request because the input token count is 33001 but model only supports up to 32768"
    })
    void recapRecognizesContextErrorsWithoutProviderSpecificCode(String provider, String detail) {
        var json = new ObjectMapper();
        var error = json.createObjectNode();
        error.putObject("error").put("message", detail);
        var parser = new AiProviderResponse(json, provider);
        assertThatThrownBy(() -> parser.read(400, true, bytes(error.toString())))
                .isInstanceOfSatisfying(AiProviders.Failure.class, failure -> {
                    assertThat(failure.error()).isEqualTo(AiProviders.Error.CONTEXT);
                    assertThat(failure.getMessage()).doesNotContain(detail);
                });
    }

    @Test
    void payloadTooLargeIsContextErrorOnlyForGeneration() {
        var parser = new AiProviderResponse(new ObjectMapper(), "openai");
        assertThatThrownBy(() -> parser.read(413, true, bytes("request too large")))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.CONTEXT));
        assertThatThrownBy(() -> parser.read(413, false, bytes("request too large")))
                .isInstanceOfSatisfying(AiProviders.Failure.class,
                        failure -> assertThat(failure.error()).isEqualTo(AiProviders.Error.RESPONSE));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
