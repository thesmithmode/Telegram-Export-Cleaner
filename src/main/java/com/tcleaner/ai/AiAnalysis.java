package com.tcleaner.ai;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;

public final class AiAnalysis {
    public static final String SUMMARY = "Summarize briefly.";
    public static final int OUTPUT_TOKENS = 1_536;
    private static final int MAX_PARTS = 100;
    private static final int MAP_OUTPUT_BYTES = 5_000;
    private static final int FAN_IN = 4;
    private static final Pattern REFERENCE = Pattern.compile("\\[L([0-9]+)]");
    private static final Pattern LINE_TAG = Pattern.compile("^\\[L([0-9]+)] ", Pattern.MULTILINE | Pattern.UNIX_LINES);
    private static final Pattern TIMESTAMP = Pattern.compile(
            "^\\s*(\\d{4}-\\d{2}-\\d{2}(?:[ T]\\d{2}:\\d{2}(?::\\d{2})?)?|\\d{8})\\b");

    private AiAnalysis() { }

    private static final String BRIEF = "Summarize the main points briefly in natural ";
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\h+(?=\\S)");
    private static final Pattern EMPHASIS = Pattern.compile(
            "(?<![\\p{L}\\p{N}*])\\*\\*(?=\\S)([^*]+?)(?<!\\s)\\*\\*(?![\\p{L}\\p{N}*])");

    private static final int BRIEF_CHARACTERS = 630;
    private static final String BRIEF_GUIDANCE = "Write 1–2 short paragraphs, at most " + BRIEF_CHARACTERS
            + " characters in total. Finish the last sentence within this limit. "
            + "Lead with the main takeaway across the whole export. Group related messages into themes, "
            + "merging repetitions and updates. If useful, use the second paragraph for consequences, "
            + "decisions or unresolved questions supported by the text. If topics are unrelated, "
            + "describe the main themes without inventing a connection. Do not list posts or headlines. ";

    private static final String BRIEF_END =
            "Use plain text without Markdown, introductions or closing remarks. "
                + "Use only facts in the export. Keep uncertainty, names, figures and dates accurate. "
                + "Write month names and ordinary words in the requested language. "
                + "Preserve names, identifiers and URLs only when essential. Do not infer missing details.";

    public static String briefInstruction(String language) {
        return BRIEF + language + ". " + BRIEF_GUIDANCE + BRIEF_END;
    }

    public static boolean isBrief(String instruction) {
        // Older queued summaries have the same ending but a different length instruction.
        return instruction != null && instruction.startsWith(BRIEF) && instruction.endsWith(BRIEF_END);
    }

    /** Clean presentation only for the built-in summary. User requests may require literal Markdown. */
    public static String presentAnswer(String instruction, String answer) {
        if (!isBrief(instruction)) {
            return answer;
        }
        var result = new StringBuilder();
        boolean blank = false;
        String fence = null;
        for (String line : answer.lines().toList()) {
            String trimmed = line.stripLeading();
            if (fence != null) {
                if (trimmed.startsWith(fence)) {
                    fence = null;
                }
            } else if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                fence = trimmed.substring(0, 3);
            } else if (line.isBlank()) {
                blank = true;
                continue;
            } else if (!line.startsWith("    ") && !line.startsWith("\t") && !line.contains("`")) {
                line = HEADING.matcher(line).replaceFirst("");
                line = EMPHASIS.matcher(line).replaceAll("$1");
            }
            if (!result.isEmpty()) {
                result.append(blank ? "\n\n" : "\n");
            }
            result.append(line);
            blank = false;
        }
        String text = result.isEmpty() ? answer : result.toString();
        if (text.codePointCount(0, text.length()) <= BRIEF_CHARACTERS) return text;
        int end = text.offsetByCodePoints(0, BRIEF_CHARACTERS);
        int midpoint = text.offsetByCodePoints(0, BRIEF_CHARACTERS / 2);
        int word = -1;
        for (int i = end - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if ("。！？".indexOf(c) >= 0 || (".!?…؟۔".indexOf(c) >= 0 && Character.isWhitespace(text.charAt(i + 1)))) {
                // An early abbreviation or list number can look like the only sentence end.
                // Prefer a whole-word excerpt if that preserves most of the summary.
                if (i < midpoint && word >= midpoint) break;
                return text.substring(0, i + 1);
            }
            if (word < 0 && Character.isWhitespace(c)) word = i;
        }
        int cut = word > 0 ? word : text.offsetByCodePoints(end, -1);
        return text.substring(0, cut).stripTrailing() + "…";
    }

    public record Prepared(List<String> lines, List<String> chunks, int bytes, long inputUnits, int maxCalls) {
        public String price(AiProviders.Model model) {
            if (model.inputPrice() == null || model.outputPrice() == null) {
                return null;
            }
            return model.inputPrice().multiply(BigDecimal.valueOf(inputUnits))
                    .add(model.outputPrice().multiply(BigDecimal.valueOf((long) maxCalls * model.outputTokens())))
                    .movePointLeft(6).setScale(4, RoundingMode.CEILING).toPlainString();
        }
    }

    public static Prepared prepare(byte[] data, AiProviders.Model model, String instruction) {
        List<String> lines = new String(data, StandardCharsets.UTF_8).lines().toList();
        if (lines.isEmpty()) {
            throw new AiVault.Unavailable();
        }
        int overhead = 512 + size(instruction);
        int limit = model.inputBudget() - overhead;
        if (limit < FAN_IN * (MAP_OUTPUT_BYTES + 32)) {
            throw new AiVault.Unavailable();
        }
        List<String> parts = new ArrayList<>();
        StringBuilder part = new StringBuilder();
        int used = 0;
        for (int i = 0; i < lines.size(); i++) {
            String tag = "[L" + (i + 1) + "] ";
            String line = lines.get(i);
            if (size(line) + tag.length() + 1 <= limit) {
                int weight = size(line) + tag.length() + 1;
                if (used + weight > limit) {
                    parts.add(part.toString());
                    part.setLength(0);
                    used = 0;
                }
                part.append(tag).append(line).append('\n');
                used += weight;
            } else {
                if (!part.isEmpty()) {
                    parts.add(part.toString());
                    part.setLength(0);
                    used = 0;
                }
                appendOversized(parts, tag, line, limit);
            }
            if (parts.size() > MAX_PARTS) {
                throw new AiVault.Unavailable();
            }
        }
        if (!part.isEmpty()) {
            parts.add(part.toString());
        }
        if (parts.size() > MAX_PARTS) {
            throw new AiVault.Unavailable();
        }
        int calls = parts.size();
        int parents = parts.size();
        long input = parts.stream().mapToLong(chunk -> size(chunk) + overhead).sum();
        while (parents > 1) {
            input += (long) parents * (MAP_OUTPUT_BYTES + 32);
            parents = (parents + FAN_IN - 1) / FAN_IN;
            calls += parents;
            input += (long) parents * (overhead + 128);
        }
        return new Prepared(lines, List.copyOf(parts), data.length, input, calls);
    }

    private static void appendOversized(List<String> parts, String tag, String line, int limit) {
        StringBuilder segment = new StringBuilder(tag);
        int length = tag.length();
        for (int pos = 0; pos < line.length();) {
            int cp = line.codePointAt(pos);
            int bytes = utf8(cp);
            if (length + bytes + 1 > limit) {
                parts.add(segment.append('\n').toString());
                segment = new StringBuilder(tag);
                length = tag.length();
            }
            segment.appendCodePoint(cp);
            length += bytes;
            pos += Character.charCount(cp);
        }
        if (length > tag.length()) {
            parts.add(segment.append('\n').toString());
        }
    }

    public static String run(Prepared plan, Function<String, String> generate,
                             BooleanSupplier cancelled, String sourceLabel, String noSourcesLabel) {
        List<CitedAnswer> level = new ArrayList<>();
        for (String part : plan.chunks()) {
            check(cancelled);
            var allowed = references(part, LINE_TAG);
            allowed.removeIf(id -> id.length() > 9 || id.startsWith("0")
                    || Integer.parseInt(id) > plan.lines().size());
            level.add(filterReferences(generate.apply(part), allowed));
        }
        while (level.size() > 1) {
            List<CitedAnswer> next = new ArrayList<>();
            for (int i = 0; i < level.size(); i += FAN_IN) {
                check(cancelled);
                var group = level.subList(i, Math.min(i + FAN_IN, level.size()));
                StringBuilder combined = new StringBuilder("Merge the partial findings below.\n");
                Set<String> allowed = new HashSet<>();
                for (CitedAnswer partial : group) {
                    String excerpt = bounded(partial.text());
                    var visible = references(excerpt, REFERENCE);
                    visible.retainAll(partial.citations());
                    allowed.addAll(visible);
                    combined.append(excerpt).append("\n\n");
                }
                next.add(filterReferences(generate.apply(combined.toString()), allowed));
            }
            level = next;
        }
        check(cancelled);
        CitedAnswer result = level.getFirst();
        var refs = result.citations();
        StringBuilder answer = new StringBuilder(result.text().stripTrailing());
        if (refs.isEmpty()) {
            answer.append("\n\n").append(noSourcesLabel);
        } else {
            answer.append("\n\n").append(sourceLabel).append('\n');
            refs.stream().limit(12).forEach(n -> {
                var date = TIMESTAMP.matcher(plan.lines().get(Integer.parseInt(n) - 1));
                answer.append("[L").append(n).append(']');
                if (date.find()) {
                    answer.append(" · ").append(date.group(1));
                }
                answer.append('\n');
            });
        }
        return answer.toString().strip();
    }

    private static Set<String> references(String text, Pattern pattern) {
        var ids = new LinkedHashSet<String>();
        var matches = pattern.matcher(text);
        while (matches.find()) {
            ids.add(matches.group(1));
        }
        return ids;
    }

    private record CitedAnswer(String text, Set<String> citations) { }

    private static CitedAnswer filterReferences(String text, Set<String> allowed) {
        var citations = new LinkedHashSet<String>();
        String filtered = REFERENCE.matcher(text).replaceAll(match -> {
            String id = match.group(1);
            if (!allowed.contains(id)) {
                // A separator prevents the surrounding fragments from forming another citation.
                return " ";
            }
            citations.add(id);
            return match.group();
        });
        return new CitedAnswer(filtered, citations);
    }

    private static String bounded(String text) {
        int pos = 0;
        int available = MAP_OUTPUT_BYTES;
        while (pos < text.length()) {
            int cp = text.codePointAt(pos);
            if ((available -= utf8(cp)) < 0) {
                break;
            }
            pos += Character.charCount(cp);
        }
        return text.substring(0, pos);
    }

    private static void check(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new CancellationException();
        }
    }

    private static int utf8(int cp) {
        return cp < 128 ? 1 : cp < 2048 ? 2 : cp < 65536 ? 3 : 4;
    }

    private static int size(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }
}
