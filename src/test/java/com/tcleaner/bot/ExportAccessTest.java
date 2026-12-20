package com.tcleaner.bot;

import com.tcleaner.ai.AiShorterExportService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExportAccessTest {
    @Test
    void calendarBoundaryAndAllQueueRoutesUseTheCurrentRight(@TempDir Path temp) {
        var db = RecapPassesTest.database(temp);
        var access = new ExportAccess(db);
        var queue = new ExportJobProducer(null, null, "test", null, null, access);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        String old = today.minusDays(7) + "T23:59:59";
        String start = today.minusDays(6) + "T00:00:00";
        assertThat(queue.historyLocked(42)).isTrue();
        assertThat(queue.requiresPremium(42, start)).isFalse();
        assertThat(queue.requiresPremium(42, old)).isTrue();
        assertThatThrownBy(() -> queue.enqueue(42, 42, "@channel_a")).isInstanceOf(ExportAccess.PremiumRequired.class);
        assertThatThrownBy(() -> queue.enqueue(42, 42, "@channel_a", old, start))
                .isInstanceOf(ExportAccess.PremiumRequired.class);
        var shorter = new AiShorterExportService.Metadata("@channel_a", null, null, null,
                "24h", old, start, null, null, false, "test");
        assertThatThrownBy(() -> queue.enqueueShorter(42, 42, shorter)).isInstanceOf(ExportAccess.PremiumRequired.class);
        db.update("INSERT INTO export_premium(owner,actor) VALUES(42,'fixture')");
        assertThat(queue.requiresPremium(42, null)).isFalse();
        assertThat(queue.requiresPremium(42, old)).isFalse();
        assertThat(queue.requiresPremium(43, old)).isTrue();
        db.update("INSERT INTO export_premium(owner,actor,god_mode,history_access) VALUES(43,'fixture',1,0)");
        assertThat(queue.requiresPremium(43, old)).isFalse();
        db.update("UPDATE export_premium SET god_mode=0 WHERE owner=43");
        assertThat(queue.requiresPremium(43, old)).isTrue();
    }
}
