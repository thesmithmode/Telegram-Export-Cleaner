package com.tcleaner;
import com.tcleaner.core.TelegramExporter;
import com.tcleaner.core.MessageProcessor;
import com.tcleaner.core.MessageFilter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("TelegramExporter - Filter Integration")
class TelegramExporterFilterTest {

    @TempDir
    Path tempDir;

    private TelegramExporter exporter;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        exporter = new TelegramExporter(mapper, new MessageProcessor());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void streamedRichExportFiltersVisibleWordsNotFormattingOrHiddenDestinations(boolean preserveLinks) throws IOException {
        String json = """
                {"messages":[
                  {"date":"2026-12-22T09:00:00","text":["рас",{"type":"bold","text":"писание"}," ",
                    {"type":"text_link","text":"встреч","href":"https://example.test/hidden-token"}]},
                  {"date":"2026-12-22T09:01:00","text":["Адрес: ",{"type":"link","text":"https://example.test/visible-token"}]},
                  {"date":"2026-12-22T09:02:00","text":[{"type":"bank_card","text":"synthetic-redacted-number"}]}
                ]}
                """;
        // The word crosses a formatting boundary and the displayed link owns no hidden keyword.
        assertThat(stream(json, preserveLinks, new MessageFilter().withKeyword("РАСПИСАНИЕ ВСТРЕЧ").withExcludeKeyword("hidden-token")))
                .isEqualTo("20261222 рас**писание** [встреч](https://example.test/hidden-token)\n");
        assertThat(stream(json, preserveLinks, new MessageFilter().withKeyword("hidden-token"))).isEmpty();
        assertThat(stream(json, preserveLinks, new MessageFilter().withKeyword("visible-token"))).contains("Адрес: https://example.test/visible-token");
        assertThat(stream(json, preserveLinks, new MessageFilter().withKeyword("synthetic-redacted-number"))).isEmpty();
    }

    private String stream(String json, boolean preserveLinks, MessageFilter filter) throws IOException {
        var out = new StringWriter();
        try (var source = new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8))) {
            exporter.processStream(source, filter, out, preserveLinks);
        }
        return out.toString();
    }

    @Test
    @DisplayName("processFile с MessageFilter фильтрует по ключевым словам")
    void processFileWithKeywordFilter() throws IOException {
        String json = """
            {
                "name": "Test Chat",
                "messages": [
                    {"id": 1, "type": "message", "date": "2025-06-24T10:00:00", "text": "Hello world"},
                    {"id": 2, "type": "message", "date": "2025-06-24T11:00:00", "text": "Goodbye world"},
                    {"id": 3, "type": "message", "date": "2025-06-24T12:00:00", "text": "Another message"}
                ]
            }
            """;

        Path inputFile = tempDir.resolve("result.json");
        Files.writeString(inputFile, json);

        MessageFilter filter = new MessageFilter().withKeyword("hello");

        List<String> result = exporter.processFile(inputFile, filter);

        assertThat(result).hasSize(1);
        assertThat(result.get(0)).contains("Hello world");
    }

    @Test
    @DisplayName("processFile с MessageFilter фильтрует по диапазону дат")
    void processFileWithDateRangeFilter() throws IOException {
        String json = """
            {
                "name": "Test Chat",
                "messages": [
                    {"id": 1, "type": "message", "date": "2025-06-20T10:00:00", "text": "June 20"},
                    {"id": 2, "type": "message", "date": "2025-06-24T11:00:00", "text": "June 24"},
                    {"id": 3, "type": "message", "date": "2025-06-28T12:00:00", "text": "June 28"}
                ]
            }
            """;

        Path inputFile = tempDir.resolve("result.json");
        Files.writeString(inputFile, json);

        MessageFilter filter = new MessageFilter()
                .withStartDate(LocalDate.of(2025, 6, 22))
                .withEndDate(LocalDate.of(2025, 6, 26));

        List<String> result = exporter.processFile(inputFile, filter);

        assertThat(result).hasSize(1);
        assertThat(result.get(0)).contains("June 24");
    }

    @Test
    @DisplayName("processFile без MessageFilter возвращает все сообщения")
    void processFileWithoutFilterReturnsAll() throws IOException {
        String json = """
            {
                "name": "Test Chat",
                "messages": [
                    {"id": 1, "type": "message", "date": "2025-06-24T10:00:00", "text": "First"},
                    {"id": 2, "type": "message", "date": "2025-06-24T11:00:00", "text": "Second"}
                ]
            }
            """;

        Path inputFile = tempDir.resolve("result.json");
        Files.writeString(inputFile, json);

        List<String> result = exporter.processFile(inputFile, null);

        assertThat(result).hasSize(2);
    }

    @Test
    @DisplayName("processFile с null MessageFilter эквивалентен отсутствию фильтра")
    void processFileWithNullFilterIsSameAsNoFilter() throws IOException {
        String json = """
            {
                "name": "Test Chat",
                "messages": [
                    {"id": 1, "type": "message", "date": "2025-06-24T10:00:00", "text": "Test"}
                ]
            }
            """;

        Path inputFile = tempDir.resolve("result.json");
        Files.writeString(inputFile, json);

        List<String> resultNoFilter = exporter.processFile(inputFile);
        List<String> resultNullFilter = exporter.processFile(inputFile, null);

        assertThat(resultNullFilter).isEqualTo(resultNoFilter);
    }

    @Test
    @DisplayName("processFile с MessageFilter фильтрует по типу сообщения")
    void processFileWithTypeFilter() throws IOException {
        String json = """
            {
                "name": "Test Chat",
                "messages": [
                    {"id": 1, "type": "message", "date": "2025-06-24T10:00:00", "text": "Regular message"},
                    {"id": 2, "type": "service", "date": "2025-06-24T11:00:00", "actor": "User joined"},
                    {"id": 3, "type": "message", "date": "2025-06-24T12:00:00", "text": "Another message"}
                ]
            }
            """;

        Path inputFile = tempDir.resolve("result.json");
        Files.writeString(inputFile, json);

        MessageFilter filter = new MessageFilter().withIncludeType("message");

        List<String> result = exporter.processFile(inputFile, filter);

        assertThat(result).hasSize(2);
        assertThat(result).allMatch(line -> line.contains("Regular") || line.contains("Another"));
    }

    @Test
    @DisplayName("processFile с MessageFilter исключает типы сообщений")
    void processFileExcludesTypes() throws IOException {
        String json = """
            {
                "name": "Test Chat",
                "messages": [
                    {"id": 1, "type": "message", "date": "2025-06-24T10:00:00", "text": "Regular"},
                    {"id": 2, "type": "service", "date": "2025-06-24T11:00:00", "actor": "Joined"},
                    {"id": 3, "type": "message", "date": "2025-06-24T12:00:00", "text": "Another"}
                ]
            }
            """;

        Path inputFile = tempDir.resolve("result.json");
        Files.writeString(inputFile, json);

        MessageFilter filter = new MessageFilter().withExcludeType("service");

        List<String> result = exporter.processFile(inputFile, filter);

        assertThat(result).hasSize(2);
    }

    @Test
    @DisplayName("processFile с MessageFilter работает с DI-конструктором")
    void processFileWithFilterUsesDiConstructor() throws IOException {
        String json = """
            {
                "name": "Test",
                "messages": [
                    {"id": 1, "type": "message", "date": "2025-06-24T10:00:00", "text": "Test"}
                ]
            }
            """;

        Path inputFile = tempDir.resolve("result.json");
        Files.writeString(inputFile, json);

        ObjectMapper mapper = new ObjectMapper();
        MessageProcessor processor = new MessageProcessor();
        TelegramExporter exporter = new TelegramExporter(mapper, processor);

        MessageFilter filter = new MessageFilter();
        List<String> result = exporter.processFile(inputFile, filter);

        assertThat(result).hasSize(1);
    }
}
