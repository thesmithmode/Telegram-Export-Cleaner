package com.tcleaner.bot;

import org.springframework.stereotype.Service;

import java.util.regex.Pattern;

/**
 * Lightweight Java-side preflight for Telegram targets before the export wizard
 * enters date-range selection. It rejects target formats that are known to
 * represent private chats, private invite links, internal chat ids, or personal
 * user deep links without creating an export job.
 */
@Service
public class ChatEligibilityService {

    private static final Pattern NUMERIC_CHAT_ID = Pattern.compile("^-?\\d+$");
    // A copied private link can include a topic, a post, a query string or a
    // surrounding caption. Never resolve any of these paths as public handles.
    private static final Pattern PRIVATE_LINK = Pattern.compile(
            "(?<![a-z0-9_./-])(?:(?:https?://)?(?:t[.]me|telegram[.]me)/(?:c/|joinchat/|[+]|%2b)"
                    + "|tg://(?:user|resolve|join|privatepost)(?:[?/#]|$))", Pattern.CASE_INSENSITIVE);

    public ChatEligibility check(String rawInput) {
        String input = rawInput == null ? "" : rawInput.strip();
        var target = BotInputParser.parseTarget(input);
        return check(input, target.valid() ? target.username() : null, target.topicId());
    }

    ChatEligibility check(String rawInput, String canonicalIdentifier, Integer topicId) {
        if (rawInput == null || rawInput.isBlank()) {
            return ChatEligibility.invalid();
        }

        String input = rawInput.trim();
        if (isKnownPrivateOrPersonalTarget(input)) {
            return ChatEligibility.ineligible("private_chat_forbidden");
        }
        if (canonicalIdentifier == null) {
            return ChatEligibility.invalid();
        }
        return ChatEligibility.eligible(canonicalIdentifier, "@" + canonicalIdentifier, topicId);
    }

    private boolean isKnownPrivateOrPersonalTarget(String input) {
        return NUMERIC_CHAT_ID.matcher(input).matches() || PRIVATE_LINK.matcher(input).find();
    }

    /** Never echo raw pasted notes or query strings from a shared legacy chat row. */
    public static String storedDisplayName(String canonical, String raw, Integer topicId) {
        String name = canonical == null || canonical.isBlank() ? raw : canonical;
        if (name == null || name.isBlank()) {
            return "—";
        }
        if (NUMERIC_CHAT_ID.matcher(name).matches()) {
            return withTopic(name, topicId);
        }
        String username = name.matches("[a-zA-Z][a-zA-Z0-9_]{3,}") ? name : BotInputParser.extractUsername(name);
        return username == null ? "—" : withTopic("@" + username, topicId);
    }

    static String withTopic(String name, Integer topicId) {
        return topicId == null ? name : name + "/" + topicId;
    }

    public record ChatEligibility(
            boolean eligible,
            String errorCode,
            String canonicalIdentifier,
            String displayName,
            Integer topicId
    ) {
        static ChatEligibility eligible(String canonicalIdentifier, String displayName, Integer topicId) {
            return new ChatEligibility(true, null, canonicalIdentifier, displayName, topicId);
        }

        static ChatEligibility ineligible(String errorCode) {
            return new ChatEligibility(false, errorCode, null, null, null);
        }

        static ChatEligibility invalid() {
            return ineligible("invalid_format");
        }
    }
}
