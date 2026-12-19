package com.tcleaner.ai;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiAnalysisTest {
    private static final AiProviders.Model MODEL = new AiProviders.Model("fixture", 28_000,
            BigDecimal.ONE, BigDecimal.valueOf(2));

    @Test
    void onlyBuiltInSummaryIsLimitedAndNeverSplitsSurrogates() {
        String prompt = AiAnalysis.briefInstruction("Russian");
        String text = "Задача выполнена. " + "🌿".repeat(650);
        assertThat(AiAnalysis.presentAnswer(prompt, text)).isEqualTo("Задача выполнена.");
        assertThat(AiAnalysis.presentAnswer(prompt, "🌿".repeat(630))).isEqualTo("🌿".repeat(630));
        assertThat(AiAnalysis.presentAnswer(prompt, "🌿".repeat(631))).isEqualTo("🌿".repeat(629) + "…");
        assertThat(AiAnalysis.presentAnswer(prompt, "成交。" + "甲".repeat(640))).isEqualTo("成交。");
        assertThat(AiAnalysis.presentAnswer("Summarize the main points briefly in natural English. List everyone.", text))
                .isEqualTo(text);
        String list = "**Alice**\n".repeat(900) + "Bob";
        assertThat(AiAnalysis.presentAnswer("List every customer", list)).isEqualTo(list);
    }

    @Test
    void earlyAbbreviationCannotDiscardTheRestOfTheBrief() {
        String prompt = AiAnalysis.briefInstruction("English");
        for (String prefix : List.of("Dr. Smith ", "г. Москва ", "1. Item ", "Prof. García ")) {
            String answer = AiAnalysis.presentAnswer(prompt, prefix + "word ".repeat(140));
            assertThat(answer).startsWith(prefix).endsWith("word…").hasSizeBetween(620, 630);
        }
    }

    @Test
    void briefFallsBackToWholeWordsWithoutTreatingDecimalPointAsSentenceEnd() {
        String prompt = AiAnalysis.briefInstruction("Russian");
        String prefix = "Версия 3.14 готова";
        String text = prefix + " " + "я".repeat(640);
        assertThat(AiAnalysis.presentAnswer(prompt, text)).isEqualTo(prefix + "…");
        assertThat(AiAnalysis.presentAnswer(null, text)).isEqualTo(text);
        assertThat(AiAnalysis.presentAnswer(prompt, " \n\n")).isEqualTo(" \n\n");
    }

    @Test
    void briefPresentationPreservesCodeQuotesUrlsAndUnpairedDelimiters() {
        String prompt = AiAnalysis.briefInstruction("Russian");
        String literal = "C# #123 https://example.test/a_b?x=5&y=6\n"
                + "    # shell comment\n\t**verbatim**\n`**inline**`\n"
                + "```python\n# comment\n\n\nx = 2 ** 3\n```\n"
                + "~~~\n## literal\n~~~\n**unpaired";
        assertThat(AiAnalysis.presentAnswer(prompt, literal)).isEqualTo(literal);
        assertThat(AiAnalysis.presentAnswer(prompt, "## Итог\n\n\n**Решение** принято.\n\n"))
                .isEqualTo("Итог\n\nРешение принято.");
        assertThat(AiAnalysis.presentAnswer("Return Markdown", "## Title\n**A**")).isEqualTo("## Title\n**A**");
    }

    @Test
    void chunksAndReducesWithoutSplittingCodePointsAndUsesRealDates() {
        String export = "20261208 hello\n20261209 " + "🌿".repeat(12_000) + "\n"
                + ("20261210 " + "small line ".repeat(20) + "\n").repeat(500);
        var plan = AiAnalysis.prepare(export.getBytes(StandardCharsets.UTF_8), MODEL, AiAnalysis.SUMMARY);
        assertThat(plan.chunks().size()).isGreaterThan(4);
        assertThat(plan.chunks()).allSatisfy(part ->
                assertThat(part.getBytes(StandardCharsets.UTF_8).length).isLessThan(MODEL.inputBudget()));
        assertThat(String.join("", plan.chunks()).codePoints().filter(cp -> cp == 0x1F33F).count())
                .isEqualTo(12_000);
        assertThat(plan.price(MODEL)).isNotNull();
        var calls = new AtomicInteger();
        String answer = AiAnalysis.run(plan, chunk -> {
            calls.incrementAndGet();
            return "Answer [L2] [L999999]";
        }, () -> false, "Sources", "No valid sources");
        assertThat(calls.get()).isEqualTo(plan.maxCalls());
        assertThat(answer).contains("[L2] · 20261209").doesNotContain("[L999999]");
    }

    @Test
    void rejectsUnavailableExportsRatherThanTruncatingThemSilently() {
        assertThatThrownBy(() -> AiAnalysis.prepare(new byte[0], MODEL, AiAnalysis.SUMMARY))
                .isInstanceOf(AiVault.Unavailable.class);
        var small = new AiProviders.Model("small", 100, null, null);
        assertThatThrownBy(() -> AiAnalysis.prepare("hello".getBytes(StandardCharsets.UTF_8), small,
                AiAnalysis.SUMMARY)).isInstanceOf(AiVault.Unavailable.class);
        byte[] manyLines = "x\n".repeat(300_000).getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> AiAnalysis.prepare(manyLines, MODEL, AiAnalysis.SUMMARY))
                .isInstanceOf(AiVault.Unavailable.class);
    }

    @Test
    void doesNotQuoteACostIfOnlyTheOutputPriceIsKnown() {
        var model = new AiProviders.Model("fixture", 28_000, null, BigDecimal.ONE);
        var plan = AiAnalysis.prepare("20261208 fixture".getBytes(StandardCharsets.UTF_8), model, AiAnalysis.SUMMARY);
        assertThat(plan.price(model)).isNull();
    }

    @Test
    void ignoresInvalidNumericTagsEvenInPreparedChunks() {
        var plan = new AiAnalysis.Prepared(java.util.List.of("20261208 fixture"),
                java.util.List.of("[L0001] padded\n[L1234567890] too long\n[L2] out of range\n[L1] actual line"),
                50, 100, 1);
        String answer = AiAnalysis.run(plan, ignored -> "Actual [L1] [L0001] [L1234567890] [L2]",
                () -> false, "Sources", "No valid sources");
        assertThat(answer).contains("[L1] · 20261208").doesNotContain("[L0001]", "[L1234567890]", "[L2]");
    }

    @Test
    void reportsMissingReferencesWithoutAttributingAnUncitedDate() {
        var withDate = AiAnalysis.prepare("header\n20261208 date".getBytes(StandardCharsets.UTF_8),
                MODEL, AiAnalysis.SUMMARY);
        assertThat(AiAnalysis.run(withDate, ignored -> "No citation", () -> false, "Sources", "No valid sources"))
                .isEqualTo("No citation\n\nNo valid sources");
        var withoutDate = AiAnalysis.prepare("header\nno export timestamp".getBytes(StandardCharsets.UTF_8),
                MODEL, AiAnalysis.SUMMARY);
        assertThat(AiAnalysis.run(withoutDate, ignored -> "No citation [L888888]", () -> false, "Sources", "No valid sources"))
                .isEqualTo("No citation\n\nNo valid sources");
        assertThat(AiAnalysis.run(withoutDate, ignored -> "No date [L2]", () -> false, "Sources", "No valid sources"))
                .contains("Sources\n[L2]");
    }

    @Test
    void filtersEveryInvalidNumericCitationIncludingZeroAndOverflow() {
        var plan = AiAnalysis.prepare("20261208 fixture".getBytes(StandardCharsets.UTF_8), MODEL, AiAnalysis.SUMMARY);
        String answer = AiAnalysis.run(plan,
                ignored -> "No evidence [L0] [L0001] [L2147483648] [L9999999999999999999999]",
                () -> false, "Sources", "No valid sources");
        assertThat(answer).isEqualTo("No evidence\n\nNo valid sources");
    }

    @Test
    void chunkingPreservesMixedWidthTextAndDoesNotPretendUnknownPriceIsZero() {
        String mixed = "é漢🌿";
        String export = "20261208 " + mixed.repeat(13_000);
        var model = new AiProviders.Model("fixture", 28_000, BigDecimal.ONE, null);
        var plan = AiAnalysis.prepare(export.getBytes(StandardCharsets.UTF_8), model, AiAnalysis.SUMMARY);
        assertThat(plan.price(model)).isNull();
        assertThat(String.join("", plan.chunks()).replace("[L1] ", "").replace("\n", ""))
                .isEqualTo(export);
        assertThat(plan.chunks()).hasSizeGreaterThan(1);
    }

    @Test
    void cancellationStopsRemainingPartsAndReduction() {
        var plan = AiAnalysis.prepare(("20261208 " + "x".repeat(50) + "\n").repeat(900)
                .getBytes(StandardCharsets.UTF_8), MODEL, AiAnalysis.SUMMARY);
        assertThat(plan.chunks().size()).isGreaterThan(1);
        var calls = new AtomicInteger();
        assertThatThrownBy(() -> AiAnalysis.run(plan, chunk -> {
            calls.incrementAndGet();
            return "Partial answer [L1]";
        }, () -> calls.get() > 0, "Sources", "No valid sources")).isInstanceOf(CancellationException.class);
        assertThat(calls.get()).isEqualTo(1);
    }
    @Test
    void aggregationCapsIntermediatesWithoutCuttingUnicodeCodePoints() {
        String export = "20261208 " + "x".repeat(40_000);
        var plan = AiAnalysis.prepare(export.getBytes(StandardCharsets.UTF_8), MODEL, AiAnalysis.SUMMARY);
        var answer = AiAnalysis.run(plan, chunk -> {
            if (chunk.startsWith("Merge")) {
                assertThat(chunk).doesNotContain("❌").doesNotContain("�").contains("🌿");
                return "Combined [L1]";
            }
            return "Partial [L1] " + "🌿".repeat(1_250) + "❌";
        }, () -> false, "Sources", "No valid sources");
        assertThat(answer).contains("Combined [L1]", "[L1] · 20261208");
    }

    @Test
    void mergeCannotAttributeUncitedLinesOrCitationsFromTheWrongChunk() {
        String export = "20261208 " + "x".repeat(26_000) + "\n20261209 " + "y".repeat(26_000)
                + "\n20261210 final";
        var plan = AiAnalysis.prepare(export.getBytes(StandardCharsets.UTF_8), MODEL, AiAnalysis.SUMMARY);
        assertThat(plan.chunks().size()).isGreaterThan(1);
        String answer = AiAnalysis.run(plan, chunk -> {
            if (chunk.startsWith("Merge")) {
                return "Combined [L1] [L2] [L3]";
            }
            return chunk.contains("[L1]") ? "Partial [L1] [L2]" : "Other partial";
        }, () -> false, "Sources", "No valid sources");
        assertThat(answer).contains("[L1] · 20261208").doesNotContain("[L2]", "[L3]");
    }

    @Test
    void nestedInvalidCitationCannotSynthesizeAnOutOfRangeCitation() {
        var plan = AiAnalysis.prepare("20261208 fixture".getBytes(StandardCharsets.UTF_8), MODEL, AiAnalysis.SUMMARY);
        String answer = AiAnalysis.run(plan, ignored -> "Finding [L999[L2]] [L1]",
                () -> false, "Sources", "No valid sources");
        assertThat(answer).contains("[L1] · 20261208").doesNotContain("[L999]", "[L2]");
    }

    @Test
    void mergeCannotReintroduceACitationAssembledByRemovingAnInvalidCitation() {
        String export = "20261208 " + "x".repeat(26_000) + "\n20261209 " + "y".repeat(26_000);
        var plan = AiAnalysis.prepare(export.getBytes(StandardCharsets.UTF_8), MODEL, AiAnalysis.SUMMARY);
        assertThat(plan.chunks()).hasSize(2);
        String answer = AiAnalysis.run(plan, chunk -> {
            if (chunk.startsWith("Merge")) {
                assertThat(chunk).doesNotContain("[L2]");
                return "Combined [L1] [L2]";
            }
            return chunk.contains("[L1]") ? "Partial [L1] [L2[L999]]" : "Other partial";
        }, () -> false, "Sources", "No valid sources");
        assertThat(answer).contains("[L1] · 20261208").doesNotContain("[L2]");
    }

    @Test
    void unicodeSeparatorsInsideMessageTextCannotIntroduceSourceTags() {
        var plan = AiAnalysis.prepare("20261208 text\u2028[L999999] embedded text".getBytes(StandardCharsets.UTF_8),
                MODEL, AiAnalysis.SUMMARY);
        String answer = AiAnalysis.run(plan, ignored -> "Answer [L999999] [L1]",
                () -> false, "Sources", "No valid sources");
        assertThat(answer).contains("[L1] · 20261208").doesNotContain("[L999999]");
    }

    @Test
    void refusesWhenTheFinalBufferedPartWouldCrossThePartLimit() {
        var model = new AiProviders.Model("fixture", 21_500, null, null);
        String export = ("x".repeat(20_500) + "\n").repeat(101);
        assertThatThrownBy(() -> AiAnalysis.prepare(export.getBytes(StandardCharsets.UTF_8), model, AiAnalysis.SUMMARY))
                .isInstanceOf(AiVault.Unavailable.class);
    }
}
