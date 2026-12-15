package com.tcleaner.bot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.ai.AiProviders;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DailyRecapTest {
    @Test
    void multipleWorkersCannotExceedThreeAttemptsOrAccessPaidFallback(@TempDir Path temp) throws Exception {
        var db = RecapPassesTest.database(temp);
        var vault = RecapPassesTest.vault(db);
        var providers = mock(AiProviders.class);
        var free = mock(AiProviders.Adapter.class);
        var paid = mock(AiProviders.Adapter.class);
        when(providers.get("openrouter")).thenReturn(free);
        when(providers.get("openai")).thenReturn(paid);
        when(free.id()).thenReturn("openrouter");
        when(paid.id()).thenReturn("openai");
        when(free.generateRecap(any(), any(), anyString(), anyString()))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.OVERLOAD));
        String config = RecapPassesTest.CONFIG.replace("[{", """
                [{"provider":"openrouter","model":"openrouter/free","key":"sk-or-v1-synthetic_key_123456789"},{""");
        var first = new RecapPasses(db, vault, providers, new ObjectMapper(), config, "", "fixture terms", 999L);
        var second = new RecapPasses(db, vault, providers, new ObjectMapper(), config, "", "fixture terms", 999L);
        assertThat(first.access(42).orElseThrow().remaining()).isEqualTo(3);
        assertThat(first.disclosure("daily")).doesNotContain("openai");
        assertThat(first.disclosure("paid")).contains("openai");
        assertThatThrownBy(() -> first.generateFree(42,"Q","я".repeat(513), () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        var attempts = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(6)) {
            var runs = IntStream.range(0, 24).mapToObj(i -> pool.submit(() -> {
                try {
                    (i%2 == 0 ? first : second).generateFree(42, "Q", "T", () -> {});
                    fail("unexpected success");
                } catch (AiProviders.Failure expected) {
                    attempts.incrementAndGet();
                } catch (RecapPasses.Exhausted expected) { }
            })).toList();
            for (var run : runs) run.get();
        }
        assertThat(attempts.get()).isEqualTo(3);
        assertThat(second.access(42).orElseThrow().remaining()).isZero();
        assertThat(second.access(43).orElseThrow().remaining()).isEqualTo(3);
        db.update("UPDATE recap_free_day SET day=day-1");
        assertThat(first.access(42).orElseThrow().remaining()).isEqualTo(3);
        assertThatThrownBy(() -> first.generateFree(42, "Q", "T", () -> {})).isInstanceOf(AiProviders.Failure.class);
        assertThat(second.access(42).orElseThrow().remaining()).isEqualTo(2);
        verify(paid, never()).generateRecap(any(), any(), any(), any());
        String id = first.order(42);
        assertThat(first.approve(42, id, "q", "XTR", 25)).isTrue();
        assertThat(first.record(42, id, "XTR", 25, "charge", false)).isTrue();
        assertThat(second.access(42).orElseThrow().id()).isEqualTo(id);
        assertThatThrownBy(() -> first.generateFree(42,"Q","T", () -> {})).isInstanceOf(RecapPasses.Exhausted.class);
        assertThat(new RecapPasses(db, vault, providers, new ObjectMapper(), RecapPassesTest.CONFIG, "", "fixture terms", 999L).access(43)).isEmpty();
    }
}
