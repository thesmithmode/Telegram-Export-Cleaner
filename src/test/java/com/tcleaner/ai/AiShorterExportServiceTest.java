package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiShorterExportServiceTest {
    @TempDir Path temp;
    private JdbcTemplate db;
    private AiVault vault;
    private AiShorterExportService sources;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("sources.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql")).execute(dataSource);
        db = new JdbcTemplate(dataSource);
        byte[] key = new byte[32];
        java.util.Arrays.fill(key, (byte) 7);
        vault = new AiVault(db, Base64.getEncoder().encodeToString(key), "");
        sources = new AiShorterExportService(db, new ObjectMapper(), vault);
    }

    @Test
    void validatesCustomPeriodsIdentifiersAndFilterBounds() {
        var good = metadata("@fixture", null, null, null, null, "2026-02-01", "2026-02-28",
                "private search terms", "exclude these", false, null);
        assertThat(sources.eligible(23, good)).isTrue();
        assertThat(sources.eligible(0, good)).isFalse();
        assertThat(sources.eligible(23, null)).isFalse();
        assertThat(sources.eligible(23, metadata(0, null, null, null, null, null, null, null, null, null, null))).isFalse();
        assertThat(sources.eligible(23, metadata(" ", null, null, null, null, null, null, null, null, null, null))).isFalse();
        assertThat(sources.eligible(23, metadata("x".repeat(257), null, null, null, null, null, null, null, null, null, null))).isFalse();
        assertThat(sources.eligible(23, metadata("@fixture", 0, null, null, null, null, null, null, null, null, null))).isFalse();
        assertThat(sources.eligible(23, metadata("@fixture", null, -1, null, null, null, null, null, null, null, null))).isFalse();
        assertThat(sources.eligible(23, metadata("@fixture", null, null, -1, null, null, null, null, null, null, null))).isFalse();
        assertThat(sources.eligible(23, metadata("@fixture", null, null, null, "bad", null, null, null, null, null, null))).isFalse();
        assertThat(sources.eligible(23, metadata("@fixture", null, null, null, null, null, null, "x".repeat(4097), null, null, null))).isFalse();
        assertThat(sources.eligible(23, metadata("@fixture", null, null, null, null, null, null, null, null, null, "invalid id!"))).isFalse();
    }

    @Test
    void rejectsOversizeMetadataBeforeItIsStored() {
        String oversize = "x".repeat(4097);
        String id = "12345678-1234-1234-1234-123456789abc";
        for (var invalid : java.util.List.of(
                metadata("@fixture", null, null, null, null, oversize, null, null, null, null, null),
                metadata("@fixture", null, null, null, null, null, oversize, null, null, null, null),
                metadata("@fixture", null, null, null, null, null, null, null, oversize, null, null))) {
            assertThat(sources.eligible(23, invalid)).isFalse();
            assertThatThrownBy(() -> sources.record(23, id, invalid)).isInstanceOf(AiVault.Unavailable.class);
        }
        assertThat(sources.lookup(23, id)).isEmpty();
    }

    @Test
    void acceptsValidNumericChatAndInclusiveMetadataLimits() {
        var boundary = metadata(123456789L, 1, 0, 0, "30d", "f".repeat(4096), "t".repeat(4096),
                "k".repeat(4096), "e".repeat(4096), true, "R".repeat(64));

        assertThat(sources.eligible(23, boundary)).isTrue();
        assertThat(sources.eligible(23, metadata("x".repeat(256), null, null, null, null,
                null, null, null, null, null, null))).isTrue();
    }

    @Test
    void storesMetadataEncryptedOwnerScopedAndExpiresIt() {
        String id = "12345678-1234-1234-1234-123456789abc";
        var metadata = metadata("@private_channel", 5, 800, 91, null, "from-custom", "to-custom",
                "secret keywords", "secret exclusions", true, "recovery-1");
        sources.record(42, id, metadata);

        byte[] ciphertext = db.queryForObject("SELECT metadata FROM ai_export_sources WHERE id = ?", byte[].class, id);
        assertThat(new String(ciphertext, StandardCharsets.ISO_8859_1)).doesNotContain("private_channel", "secret keywords", "from-custom");
        assertThat(sources.lookup(41, id)).isEmpty();
        var restored = sources.lookup(42, id).orElseThrow();
        assertThat(restored).isEqualTo(metadata);

        db.update("UPDATE ai_export_sources SET expires_at = 0 WHERE id = ?", id);
        assertThat(sources.lookup(42, id)).isEmpty();
        sources.purgeExpired();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_export_sources WHERE id = ?", Integer.class, id)).isZero();
    }

    @Test
    void rejectsMalformedOfferIdsAndKeepsGeneratedRecoveryBinding() {
        assertThatThrownBy(() -> sources.record(42, "short", metadata("@fixture", null, null, null,
                "7d", null, null, null, null, null, null))).isInstanceOf(AiVault.Unavailable.class);
        String id = "12345678-1234-1234-1234-123456789abc";
        sources.record(42, id, metadata("@fixture", null, null, null, "7d", null, null, null, null, null, null));
        assertThat(sources.lookup(42, id).orElseThrow().recoveryId()).isEqualTo(id);
    }

    @Test
    void lookupRejectsMissingArgumentsAndUnreadableStoredMetadata() {
        String id = "12345678-1234-1234-1234-123456789abc";
        assertThat(sources.lookup(0, id)).isEmpty();
        assertThat(sources.lookup(42, null)).isEmpty();

        byte[] invalidJson = vault.seal("not-json".getBytes(StandardCharsets.UTF_8),
                "shorter-export:42:" + id);
        db.update("INSERT INTO ai_export_sources(id, owner, expires_at, metadata) VALUES (?, ?, ?, ?)",
                id, 42, java.time.Instant.now().getEpochSecond() + 60, invalidJson);
        assertThatThrownBy(() -> sources.lookup(42, id))
                .isInstanceOf(AiVault.Unavailable.class);
    }

    @Test
    void rejectsNullChatAndInvalidRecoveryIdentifierAndInvalidRecordMetadata() {
        assertThat(sources.eligible(23, metadata(null, null, null, null,
                null, null, null, null, null, null, null))).isFalse();
        assertThat(sources.eligible(23, metadata("@fixture", null, null, null,
                null, null, null, null, null, null, "bad id"))).isFalse();
        String id = "12345678-1234-1234-1234-123456789abc";
        assertThatThrownBy(() -> sources.record(42, id,
                metadata("@fixture", null, -1, null, null, null, null, null, null, null, null)))
                .isInstanceOf(AiVault.Unavailable.class);
    }

    private static AiShorterExportService.Metadata metadata(Object chat, Integer topic, Integer limit,
            Integer offset, String preset, String from, String to, String keywords, String excluded,
            Boolean preserve, String recovery) {
        return new AiShorterExportService.Metadata(chat, topic, limit, offset, preset, from, to,
                keywords, excluded, preserve, recovery);
    }
}
