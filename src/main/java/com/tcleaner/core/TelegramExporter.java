package com.tcleaner.core;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@Service
public class TelegramExporter {

    private static final Logger log = LoggerFactory.getLogger(TelegramExporter.class);

    private final ObjectMapper objectMapper;
    private final MessageProcessor messageProcessor;

    public TelegramExporter(ObjectMapper objectMapper, MessageProcessor messageProcessor) {
        this.objectMapper = objectMapper;
        this.messageProcessor = messageProcessor;
    }

    public List<String> processFile(Path inputPath) throws IOException {
        return processFile(inputPath, null);
    }

    /**
     * Compatibility API for callers that need the complete result as a list.
     * JSON is still parsed one message at a time; callers handling large exports
     * should use {@link #processFileStreaming(Path, MessageFilter, Writer)} to
     * avoid retaining the complete cleaned output in memory as well.
     */
    public List<String> processFile(Path inputPath, MessageFilter filter) throws IOException {
        List<String> result = new ArrayList<>();
        processFileStreaming(inputPath, filter, new LineCollector(result));
        return result;
    }

    public int processFileStreaming(Path inputPath, Writer out) throws IOException {
        return processFileStreaming(inputPath, null, out);
    }

    public int processFileStreaming(Path inputPath, MessageFilter filter, Writer out)
            throws IOException {
        return processFileStreaming(inputPath, filter, out, false);
    }

    public int processFileStreaming(Path inputPath, MessageFilter filter, Writer out, boolean preserveLinks)
            throws IOException {
        log.debug("Streaming-обработка файла: {}", inputPath);
        validateInputFile(inputPath);
        try (InputStream input = Files.newInputStream(inputPath)) {
            return processStream(input, filter, out, preserveLinks);
        }
    }

    public int processStream(InputStream input, MessageFilter filter, Writer out, boolean preserveLinks)
            throws IOException {
        int written = 0;
        try (JsonParser parser = objectMapper.getFactory().createParser(input)) {
            // Ищем поле "messages" на верхнем уровне
            if (!advanceToMessagesArray(parser)) {
                log.warn("В экспорте отсутствует массив messages");
                return 0;
            }

            // Итерируем элементы массива по одному
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                JsonNode message = objectMapper.readTree(parser);
                if (filter != null && !filter.matches(message)) {
                    continue;
                }
                String line = messageProcessor.processMessage(message, preserveLinks);
                if (line != null) {
                    out.write(line);
                    out.write('\n');
                    written++;
                }
            }

            // Полный tree-парсер раньше отклонял malformed JSON после messages.
            // Разбираем оставшиеся поля корневого объекта до его конца, чтобы
            // streaming путь не принял усечённый файл за успешный экспорт.
            consumeRemainderOfRootObject(parser);
        } catch (TelegramExporterException ex) {
            throw ex;
        } catch (Exception ex) {
            log.error("Ошибка парсинга экспорта (streaming): {}", ex.getClass().getSimpleName());
            throw new TelegramExporterException("INVALID_JSON", "Невалидный JSON", ex);
        }

        log.info("Streaming: записано {} строк", written);
        return written;
    }

    private boolean advanceToMessagesArray(JsonParser parser) throws IOException {
        JsonToken token = parser.nextToken();
        if (!JsonToken.START_OBJECT.equals(token)) {
            // root.get("messages") на non-object root всегда возвращает null.
            parser.skipChildren();
            return false;
        }

        String fieldName;
        while ((fieldName = parser.nextFieldName()) != null) {
            JsonToken valueToken = parser.nextToken();
            if ("messages".equals(fieldName)) {
                if (JsonToken.START_ARRAY.equals(valueToken)) {
                    return true;
                }
                log.warn("Поле messages не является массивом в экспорте");
            }

            // Пропуск nested objects/arrays не ищет в них случайное поле
            // messages, которого root.get("messages") никогда бы не увидел.
            parser.skipChildren();
        }
        return false;
    }

    private void consumeRemainderOfRootObject(JsonParser parser) throws IOException {
        while (parser.nextFieldName() != null) {
            parser.nextToken();
            parser.skipChildren();
        }
    }

    private static final class LineCollector extends Writer {

        private final List<String> lines;
        private final StringBuilder currentLine = new StringBuilder();

        private LineCollector(List<String> lines) {
            this.lines = lines;
        }

        @Override
        public void write(String text) {
            char[] characters = text.toCharArray();
            write(characters, 0, characters.length);
        }

        @Override
        public void write(char[] buffer, int offset, int length) {
            for (int i = offset; i < offset + length; i++) {
                appendCharacter(buffer[i]);
            }
        }

        @Override
        public void write(int character) {
            appendCharacter((char) character);
        }

        private void appendCharacter(char character) {
            if (character == '\n') {
                lines.add(currentLine.toString());
                currentLine.setLength(0);
            } else {
                currentLine.append(character);
            }
        }

        @Override
        public void flush() {
            // No buffering beyond the current message line.
        }

        @Override
        public void close() {
            // The exporter owns neither this writer nor the returned list.
        }
    }

    private void validateInputFile(Path inputPath) {
        if (!Files.exists(inputPath)) {
            log.error("Файл не найден: {}", inputPath);
            throw new TelegramExporterException("FILE_NOT_FOUND", "Файл не найден: " + inputPath);
        }
    }

}
