package com.tcleaner.bot;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Чистые pure-функции для парсинга пользовательского ввода.
 * t.me-ссылки, @username, topic_id, dd.MM.yyyy даты.
 */
public final class BotInputParser {

    private static final Pattern TME_LINK_PATTERN =
            Pattern.compile("(?:https?://|^)t\\.me/([^\\s?#<>]+)(?:\\?([^\\s#<>]*))?", Pattern.CASE_INSENSITIVE);
    private static final Pattern THREAD_PARAMETER =
            Pattern.compile("(?:^|&)thread(?:=([^&]*))?(?=&|$)");
    private static final Pattern PUBLIC_PATH =
            Pattern.compile("([a-zA-Z][a-zA-Z0-9_]{3,})(?:/([^/]+)(?:/([^/]+))?)?/?");
    private static final Pattern TRAILING_PUNCTUATION = Pattern.compile("[.,!;:…)\\]}>]+$");

    private static final Pattern USERNAME_PATTERN =
            Pattern.compile("^@([a-zA-Z][a-zA-Z0-9_]{3,})$");

    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("dd.MM.uuuu")
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);

    private BotInputParser() {
        // utility
    }

    /**
     * Извлекает username из t.me-ссылки или @username.
     */
    public static String extractUsername(String input) {
        if (input == null) {
            return null;
        }
        return parseTarget(input).username();
    }

    /**
     * Извлекает topic_id из t.me/.../id.
     */
    public static Integer extractTopicId(String input) {
        if (input == null) {
            return null;
        }
        return parseTarget(input).topicId();
    }

    /**
     * Парсит дату из формата dd.MM.yyyy.
     */
    public static LocalDate parseDate(String text) {
        if (text == null) {
            return null;
        }
        try {
            LocalDate date = LocalDate.parse(text.trim(), DATE_FORMAT);
            return date.getYear() > 0 && date.getYear() <= 9999 ? date : null;
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    /** Форматтер для отображения дат пользователю. */
    public static DateTimeFormatter dateFormat() {
        return DATE_FORMAT;
    }

    private static Integer parseTopicId(String raw) {
        if (raw == null || raw.length() > 10 || !raw.matches("[0-9]+")) {
            return null;
        }
        try {
            int topicId = Integer.parseInt(raw);
            return topicId > 0 ? topicId : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    record Target(String username, Integer topicId, boolean valid) {}

    // A standalone wizard answer, never a note containing an embedded link.
    static boolean standaloneTarget(String input) {
        return input.length() <= 256 && (USERNAME_PATTERN.matcher(input).matches()
                || input.matches("(?i)(?:https?://)?t\\.me/[^\\s<>]+"));
    }

    /** A malformed topic is not a request for the entire channel. */
    static Target parseTarget(String input) {
        Matcher link = TME_LINK_PATTERN.matcher(input);
        if (link.find()) {
            String path = TRAILING_PUNCTUATION.matcher(link.group(1)).replaceFirst("");
            Matcher parts = PUBLIC_PATH.matcher(path);
            if (!parts.matches() || "joinchat".equalsIgnoreCase(parts.group(1))) {
                return new Target(null, null, false);
            }
            Integer topic = parseTopicId(parts.group(2));
            boolean valid = (parts.group(2) == null || topic != null)
                    && (parts.group(3) == null || parseTopicId(parts.group(3)) != null);
            // Telegram also encodes the same public message as /message?thread=topic.
            // A malformed or contradictory thread must not broaden the export or select the post ID.
            String query = link.group(2);
            if (query != null) {
                Matcher thread = THREAD_PARAMETER.matcher(TRAILING_PUNCTUATION.matcher(query).replaceFirst(""));
                if (thread.find()) {
                    Integer explicit = parseTopicId(thread.group(1));
                    valid = valid && topic != null && explicit != null && !thread.find()
                            && (parts.group(3) == null || topic.equals(explicit));
                    topic = explicit;
                }
            }
            return new Target(parts.group(1), topic, valid);
        }
        Matcher handle = USERNAME_PATTERN.matcher(input);
        return handle.matches() ? new Target(handle.group(1), null, true) : new Target(null, null, false);
    }
}
