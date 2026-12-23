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
        assertThat(eligibility.check(target).errorCode()).isEqualTo("invalid_format");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "!!!", "https://t.me/+12345?secret=123"})
    void unusableLegacyNamesNeverExposeRawNotesOrAnOrphanTopic(String raw) {
        assertThat(ChatEligibilityService.storedDisplayName("   ", raw, 371)).isEqualTo("—");
        assertThat(ChatEligibilityService.storedDisplayName(null, raw, null)).isEqualTo("—");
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

    @ParameterizedTest
    @ValueSource(strings = {"https://t.me/channel_new/371/", "HTTPS://T.ME/channel_new/371?single",
            "Please export (https://t.me/channel_new/371/998).", "https://t.me/channel_new/371#post",
            "https://t.me/channel_new/998?thread=371", "t.me/channel_new/998?single&thread=371&t=12",
            "Please export (https://t.me/channel_new/998?thread=371).", "t.me/channel_new/371/998?thread=371",
            "t.me/channel_new/371?single#thread=998", "t.me/channel_new/371?label=thread=998"})
    void pastedTopicOrPostWithinTopicKeepsItsCompleteIdentity(String input) {
        var target = eligibility.check(input);
        assertThat(target.eligible()).isTrue();
        assertThat(target.displayName()).isEqualTo("@channel_new");
        assertThat(target.topicId()).isEqualTo(371);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://t.me/channel_new/371/0", "https://t.me/channel_new/371/title",
            "https://t.me/channel_new//123", "https://t.me/channel_new/371/12/45",
            "note https://t.me/joinchat/invite", "https://t.me/channel_new/+123",
            "t.me/channel_new/998?thread=0", "t.me/channel_new/998?thread", "t.me/channel_new/998?thread=",
            "t.me/channel_new/998?thread=oops", "t.me/channel_new/998?thread=2147483648",
            "t.me/channel_new/998?thread=371&thread=999", "t.me/channel_new/371/998?thread=999",
            "t.me/channel_new?thread=371", "t.me/channel_new/title?thread=371"})
    void invalidSuffixDoesNotFallBackToAValidPrefix(String input) {
        assertThat(eligibility.check(input).eligible()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"note-A https://t.me/channel_new/371?single", "channel_new", "@channel_new"})
    void legacyDisplayUsesOnlyTheHandleAndTheStoredTopic(String raw) {
        assertThat(ChatEligibilityService.storedDisplayName(null, raw, 371)).isEqualTo("@channel_new/371");
    }
}
