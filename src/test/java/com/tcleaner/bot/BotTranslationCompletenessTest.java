package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

class BotTranslationCompletenessTest {
    private static final Pattern SLOT = Pattern.compile("\\{(\\d+)(?:[,}])");

    @Test
    void allLiteralBotKeysArePresentInTheBaseCatalog() throws Exception {
        Properties english = read("");
        assertThat(english.stringPropertyNames()).contains("bot.subui.archive_button", "bot.subui.archive",
                "bot.subui.archive_empty", "bot.subui.archived", "bot.subui.resume");
        var key = Pattern.compile("\"(bot\\.[a-z][a-z0-9_]*(?:\\.[a-z0-9_]+)+)\"");
        // These two bot.* strings are metric names, not user-facing copy.
        var metrics = Set.of("bot.consume.errors", "bot.consume.overload.dropped");
        Set<String> missing = new TreeSet<>();
        try (var files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                key.matcher(Files.readString(file)).results().map(m -> m.group(1))
                        .filter(value -> !metrics.contains(value) && !english.containsKey(value))
                        .forEach(missing::add);
            }
        }
        assertThat(missing).as("Bot strings missing from all catalogs").isEmpty();
    }

    @ParameterizedTest
    @EnumSource(BotLanguage.class)
    void archiveNoticesPointToTheLocalizedRestoreAction(BotLanguage language) throws Exception {
        Properties catalog = read(language == BotLanguage.EN ? "" : "_" + language.getLocale());
        for (String key : Set.of("bot.sub.archived", "bot.sub.archived.batch")) {
            assertThat(catalog.getProperty(key)).as("%s: %s", language, key)
                    .containsSubsequence("/subscriptions", catalog.getProperty("bot.subui.archive_button"),
                            catalog.getProperty("bot.subui.resume"))
                    .doesNotContain("/subscribe");
        }
    }

    @ParameterizedTest
    @EnumSource(BotLanguage.class)
    void everySupportedLanguageHasEveryMessageAndButtonWithoutFallback(BotLanguage language) throws Exception {
        Properties english = read("");
        Properties localized = language == BotLanguage.EN ? english : read("_" + language.getLocale());
        assertSoftly(soft -> {
            soft.assertThat(new TreeSet<>(localized.stringPropertyNames())).as("keys in " + language)
                    .isEqualTo(new TreeSet<>(english.stringPropertyNames()));
            for (String key : english.stringPropertyNames()) {
                String actual = localized.getProperty(key);
                soft.assertThat(actual).as("%s: %s", language, key).isNotBlank();
                if (actual == null) {
                    continue;
                }
                String expected = english.getProperty(key);
                if (language != BotLanguage.EN && !Set.of("bot.date.prefix", "bot.prompt.from_range_header",
                        "bot.prompt.to_date_inline").contains(key)) {
                    soft.assertThat(actual).as("%s: %s must not copy the default English text", language, key)
                            .isNotEqualTo(expected);
                }
                var indexes = SLOT.matcher(expected).results().map(m -> m.group(1)).distinct().sorted().toList();
                soft.assertThat(SLOT.matcher(actual).results().map(m -> m.group(1)).distinct().sorted().toList())
                        .as("%s: %s placeholder indices", language, key).isEqualTo(indexes);
                if (!indexes.isEmpty()) {
                    Object[] args = new Object[10];
                    for (int i = 0; i < args.length; i++) {
                        args[i] = "TOKEN" + i + "END";
                    }
                    String rendered = new MessageFormat(actual, language.getLocale()).format(args);
                    for (String index : indexes) {
                        soft.assertThat(rendered).as("%s: %s renders placeholder %s", language, key, index)
                                .contains("TOKEN" + index + "END");
                    }
                }
            }
        });
    }

    @ParameterizedTest
    @EnumSource(BotLanguage.class)
    void dashboardCatalogHasEveryTranslationAndArgument(BotLanguage language) throws Exception {
        Properties base = read("messages", "");
        Properties localized = read("messages", language == BotLanguage.EN ? "" : "_" + language.getLocale());
        assertThat(localized.stringPropertyNames()).isEqualTo(base.stringPropertyNames());
        for (String key : base.stringPropertyNames()) {
            String actual = localized.getProperty(key);
            assertThat(actual).as("%s: %s", language, key).isNotBlank();
            assertThat(SLOT.matcher(actual).results().map(m -> m.group(1)).sorted().toList())
                    .as("%s: %s", language, key)
                    .isEqualTo(SLOT.matcher(base.getProperty(key)).results().map(m -> m.group(1)).sorted().toList());
        }
    }

    private static Properties read(String suffix) throws Exception {
        return read("bot_messages", suffix);
    }

    private static Properties read(String catalog, String suffix) throws Exception {
        Properties properties = new Properties();
        try (var stream = BotTranslationCompletenessTest.class.getResourceAsStream("/" + catalog + suffix + ".properties");
             var reader = new InputStreamReader(Objects.requireNonNull(stream, suffix), StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        assertThat(properties).isNotEmpty();
        return properties;
    }
}
