package com.tcleaner;

import com.tcleaner.core.MessageFilter;
import com.tcleaner.core.TelegramExporter;
import com.tcleaner.core.TelegramExporterException;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tcleaner.core.MessageProcessor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("TelegramExporter - Streaming API")
class TelegramExporterStreamingTest {

    @TempDir
    Path tempDir;

    private TelegramExporter exporter;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        exporter = new TelegramExporter(mapper, new MessageProcessor());
    }

    @Test
    void strictStreamRejectsNonObjectsAndDuplicateMessageArrays() {
        for (String input : List.of("""
                {"messages":[42]}
                """, """
                {"messages":[],"metadata":{},"messages":[]}
                """)) {
            var stream = new java.io.ByteArrayInputStream(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var output = new StringWriter();
            assertThatThrownBy(() -> exporter.processStream(stream, null, output, false))
                    .isInstanceOfSatisfying(TelegramExporterException.class,
                            ex -> assertThat(ex.getErrorCode()).isEqualTo("INVALID_JSON"));
            assertThat(output.toString()).isEmpty();
        }
    }

    @Test
    void workerLinkModeRendersAfterFilteringVisibleText() throws IOException {
        Path input = Files.writeString(tempDir.resolve("links.json"), """
                {"messages":[{"date":"2026-04-04T10:00:00","text":"read the guide",
                  "rendered_text":"read the [guide](https://example.com/hidden)"}]}
                """);
        var linked = new StringWriter();
        var plain = new StringWriter();
        var hiddenMatch = new StringWriter();

        exporter.processFileStreaming(input, MessageFilter.fromParameters((LocalDate) null, null, "guide", "hidden"),
                linked, true);
        exporter.processFileStreaming(input, plain);
        exporter.processFileStreaming(input, MessageFilter.fromParameters((LocalDate) null, null, "hidden", null),
                hiddenMatch, true);

        assertThat(linked.toString()).isEqualTo("20260404 read the [guide](https://example.com/hidden)\n");
        assertThat(plain.toString()).isEqualTo("20260404 read the guide\n");
        assertThat(hiddenMatch.toString()).isEmpty();
    }

    // ─── Корректность результата ──────────────────────────────────────────────

    @Nested
    @DisplayName("Результат совместим с прежним форматом")
    class Correctness {

        @Test
        @DisplayName("Одно сообщение — List и Writer API дают одинаковый результат")
        void singleMessage_preservesFormattedOutput() throws IOException {
            String json = """
                    {"messages": [
                        {"id": 1, "type": "message", "date": "2025-06-24T10:00:00", "text": "Hello"}
                    ]}
                    """;
            Path file = write(json);

            List<String> listResult = exporter.processFile(file);
            StringWriter sw = new StringWriter();
            exporter.processFileStreaming(file, sw);

            assertThat(sw.toString()).isEqualTo(String.join("\n", listResult) + "\n");
        }

        @Test
        @DisplayName("Compatibility API не строит дерево всего JSON")
        void compatibilityApiUsesStreamingParser() throws IOException {
            ObjectMapper mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
            TelegramExporter compatibilityExporter = new TelegramExporter(mapper, new MessageProcessor());
            Path file = write("""
                    {"metadata": {"extra": 1, "extra": 2}, "messages": [
                        {"date": "2025-06-24T10:00:00", "text": "Hello"},
                        {"date": "2025-06-25T10:00:00", "text": "World"}
                    ]}
                    """);

            List<String> result = compatibilityExporter.processFile(file);

            assertThat(result).containsExactly("20250624 Hello", "20250625 World");
            // A whole-document read rejects duplicate metadata. Streaming skips it.
            assertThatThrownBy(() -> mapper.readTree(file.toFile()))
                    .isInstanceOf(MismatchedInputException.class)
                    .hasMessageContaining("extra");
        }

        @Test
        @DisplayName("Несколько сообщений — List и Writer API дают одинаковый результат")
        void multipleMessages_preserveFormattedOutput() throws IOException {
            StringBuilder sb = new StringBuilder("{\"messages\": [");
            for (int i = 0; i < 50; i++) {
                if (i > 0) sb.append(",");
                sb.append(String.format(
                        "{\"id\": %d, \"type\": \"message\", \"date\": \"2025-06-%02dT10:00:00\", \"text\": \"Msg %d\"}",
                        i, (i % 28) + 1, i));
            }
            sb.append("]}");
            Path file = write(sb.toString());

            List<String> listResult = exporter.processFile(file);
            StringWriter sw = new StringWriter();
            int count = exporter.processFileStreaming(file, sw);

            assertThat(count).isEqualTo(listResult.size());
            assertThat(sw.toString()).isEqualTo(String.join("\n", listResult) + "\n");
        }

        @Test
        @DisplayName("Сервисные сообщения пропускаются")
        void serviceMessagesSkipped() throws IOException {
            String json = """
                    {"messages": [
                        {"id": 1, "type": "message", "date": "2025-06-24T10:00:00", "text": "Keep"},
                        {"id": 2, "type": "service", "date": "2025-06-24T11:00:00", "action": "join"},
                        {"id": 3, "type": "message", "date": "2025-06-24T12:00:00", "text": "Also keep"}
                    ]}
                    """;
            Path file = write(json);

            StringWriter sw = new StringWriter();
            int count = exporter.processFileStreaming(file, sw);

            assertThat(count).isEqualTo(2);
            assertThat(sw.toString()).contains("Keep");
            assertThat(sw.toString()).contains("Also keep");
            assertThat(sw.toString()).doesNotContain("join");
        }

        @Test
        @DisplayName("Русский текст и emoji обрабатываются корректно")
        void russianTextAndEmoji() throws IOException {
            String json = """
                    {"messages": [
                        {"id": 1, "type": "message", "date": "2025-06-24T10:00:00", "text": "Привет мир! 🎉"}
                    ]}
                    """;
            Path file = write(json);

            StringWriter sw = new StringWriter();
            exporter.processFileStreaming(file, sw);

            assertThat(sw.toString()).isEqualTo("20250624 Привет мир! 🎉\n");
        }
    }

    // ─── Граничные условия ────────────────────────────────────────────────────

    @Nested
    @DisplayName("Граничные условия")
    class EdgeCases {

        @Test
        @DisplayName("Файл не найден → TelegramExporterException(FILE_NOT_FOUND)")
        void fileNotFound_throwsException() {
            Path missing = tempDir.resolve("missing.json");
            StringWriter sw = new StringWriter();

            assertThatThrownBy(() -> exporter.processFileStreaming(missing, sw))
                    .isInstanceOf(TelegramExporterException.class)
                    .hasFieldOrPropertyWithValue("errorCode", "FILE_NOT_FOUND");
        }

        @Test
        @DisplayName("Невалидный JSON → TelegramExporterException(INVALID_JSON)")
        void invalidJson_throwsException() throws IOException {
            Path file = write("{ not valid json }");
            StringWriter sw = new StringWriter();

            assertThatThrownBy(() -> exporter.processFileStreaming(file, sw))
                    .isInstanceOf(TelegramExporterException.class)
                    .hasFieldOrPropertyWithValue("errorCode", "INVALID_JSON");
        }

        @Test
        @DisplayName("Нет поля messages → возвращает 0, Writer пуст")
        void noMessagesField_returnsZero() throws IOException {
            Path file = write("{\"name\": \"Test\", \"type\": \"private\"}");
            StringWriter sw = new StringWriter();

            int count = exporter.processFileStreaming(file, sw);

            assertThat(count).isEqualTo(0);
            assertThat(sw.toString()).isEmpty();
        }

        @Test
        @DisplayName("Вложенное поле messages не считается корневым")
        void nestedMessagesField_isIgnored() throws IOException {
            Path file = write("""
                    {"metadata": {"messages": [
                        {"date": "2025-06-24T10:00:00", "text": "Nested"}
                    ]}}
                    """);
            StringWriter sw = new StringWriter();

            int count = exporter.processFileStreaming(file, sw);

            assertThat(count).isZero();
            assertThat(sw.toString()).isEmpty();
            assertThat(exporter.processFile(file)).isEmpty();

            Path arrayRoot = write("""
                    [{"messages": [
                        {"date": "2025-06-24T10:00:00", "text": "Nested"}
                    ]}]
                    """);
            assertThat(exporter.processFileStreaming(arrayRoot, new StringWriter())).isZero();
        }

        @Test
        @DisplayName("Корневые поля после messages обрабатываются до конца объекта")
        void validFieldsAfterMessages_preserveOutput() throws IOException {
            Path file = write("""
                    {"messages": [
                        {"date": "2025-06-24T10:00:00", "text": "Complete"}
                    ], "metadata": {"source": "test"}}
                    """);
            StringWriter sw = new StringWriter();

            int count = exporter.processFileStreaming(file, sw);

            assertThat(count).isEqualTo(1);
            assertThat(sw.toString()).isEqualTo("20250624 Complete\n");
        }

        @Test
        @DisplayName("Ошибка после messages не принимается за успешный экспорт")
        void malformedJsonAfterMessages_throwsException() throws IOException {
            Path file = write("""
                    {"messages": [
                        {"date": "2025-06-24T10:00:00", "text": "Partial"}
                    ], "trailing": }
                    """);

            assertThatThrownBy(() -> exporter.processFileStreaming(file, new StringWriter()))
                    .isInstanceOf(TelegramExporterException.class)
                    .hasFieldOrPropertyWithValue("errorCode", "INVALID_JSON");
            assertThatThrownBy(() -> exporter.processFile(file))
                    .isInstanceOf(TelegramExporterException.class)
                    .hasFieldOrPropertyWithValue("errorCode", "INVALID_JSON");
        }

        @Test
        @DisplayName("Пустой массив messages → возвращает 0")
        void emptyMessagesArray_returnsZero() throws IOException {
            Path file = write("{\"messages\": []}");
            StringWriter sw = new StringWriter();

            int count = exporter.processFileStreaming(file, sw);

            assertThat(count).isEqualTo(0);
        }
    }

    // ─── Фильтрация ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Фильтрация")
    class Filtering {

        @Test
        @DisplayName("Фильтр по дате сохраняет прежний результат")
        void dateFilter_preservesFilterResult() throws IOException {
            String json = """
                    {"messages": [
                        {"id": 1, "type": "message", "date": "2025-01-10T10:00:00", "text": "January"},
                        {"id": 2, "type": "message", "date": "2025-06-24T10:00:00", "text": "June"},
                        {"id": 3, "type": "message", "date": "2025-12-31T10:00:00", "text": "December"}
                    ]}
                    """;
            Path file = write(json);
            MessageFilter filter = new MessageFilter()
                    .withStartDate(LocalDate.of(2025, 6, 1))
                    .withEndDate(LocalDate.of(2025, 6, 30));

            List<String> listResult = exporter.processFile(file, filter);
            StringWriter sw = new StringWriter();
            int count = exporter.processFileStreaming(file, filter, sw);

            assertThat(count).isEqualTo(listResult.size()).isEqualTo(1);
            assertThat(sw.toString()).contains("June");
            assertThat(sw.toString()).doesNotContain("January");
            assertThat(sw.toString()).doesNotContain("December");
        }

        @Test
        @DisplayName("null фильтр эквивалентен отсутствию фильтра")
        void nullFilter_processesAll() throws IOException {
            String json = """
                    {"messages": [
                        {"id": 1, "type": "message", "date": "2025-06-24T10:00:00", "text": "A"},
                        {"id": 2, "type": "message", "date": "2025-06-25T10:00:00", "text": "B"}
                    ]}
                    """;
            Path file = write(json);

            StringWriter sw = new StringWriter();
            int count = exporter.processFileStreaming(file, null, sw);

            assertThat(count).isEqualTo(2);
        }
    }

    // ─── Конкурентность ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("Конкурентность")
    class Concurrency {

        @Test
        @DisplayName("10 потоков читают один файл одновременно — результаты идентичны")
        void concurrentRead_sameResult() throws Exception {
            StringBuilder sb = new StringBuilder("{\"messages\": [");
            for (int i = 0; i < 30; i++) {
                if (i > 0) sb.append(",");
                sb.append(String.format(
                        "{\"id\": %d, \"type\": \"message\", \"date\": \"2025-06-24T10:00:%02d\", \"text\": \"Msg %d\"}",
                        i, i % 60, i));
            }
            sb.append("]}");
            Path file = write(sb.toString());

            StringWriter ref = new StringWriter();
            exporter.processFileStreaming(file, ref);
            String expected = ref.toString();

            int threadCount = 10;
            ExecutorService executor = Executors.newFixedThreadPool(threadCount);
            CountDownLatch latch = new CountDownLatch(1);
            List<Future<String>> futures = new ArrayList<>();

            for (int i = 0; i < threadCount; i++) {
                futures.add(executor.submit(() -> {
                    latch.await();
                    StringWriter sw = new StringWriter();
                    exporter.processFileStreaming(file, sw);
                    return sw.toString();
                }));
            }

            latch.countDown();
            executor.shutdown();

            List<String> results = new ArrayList<>();
            for (Future<String> f : futures) {
                results.add(f.get());
            }

            for (String result : results) {
                assertThat(result).isEqualTo(expected);
            }
        }
    }

    // ─── Вспомогательные методы ───────────────────────────────────────────────

    private Path write(String content) throws IOException {
        Path file = tempDir.resolve("result_" + System.nanoTime() + ".json");
        Files.writeString(file, content);
        return file;
    }
}
