package com.tcleaner.bot;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class ChatEligibilityServiceTest {

    private final ChatEligibilityService eligibility = new ChatEligibilityService();

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "  ")
    void missingRawTargetIsInvalidEvenIfACanonicalNameWasSupplied(String target) {
        var result = eligibility.check(target, "fixture", null);
        assertThat(result.eligible()).isFalse();
        assertThat(result.errorCode()).isEqualTo("invalid_format");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://t.me/c/12345/16", "tg://user?id=12345",
            "tg://resolve?domain=fixture", "TG://PRIVATEPOST?channel=1234", "https://t.me/joinchat/fixture"})
    void refusesPrivateUrlsBeforeTrustingCanonicalTarget(String target) {
        var result = eligibility.check(target, "fixture", 16);
        assertThat(result.eligible()).isFalse();
        assertThat(result.errorCode()).isEqualTo("private_chat_forbidden");
        assertThat(result.canonicalIdentifier()).isNull();
    }
}
