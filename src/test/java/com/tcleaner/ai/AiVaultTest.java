package com.tcleaner.ai;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiVaultTest {
    @TempDir Path temp;
    private JdbcTemplate db;
    private String master;
    private AiVault vault;
    private static final byte[] FIXTURE = "synthetic bytes".getBytes(StandardCharsets.UTF_8);

    @BeforeEach
    void init() {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("vault.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql")).execute(ds);
        db = new JdbcTemplate(ds);
        master = key();
        vault = new AiVault(db, master, "");
    }

    @Test
    void supportsControlledRotationAndUsesFreshNonces() {
        byte[] first = vault.seal(FIXTURE, "owner:1");
        byte[] second = vault.seal(FIXTURE, "owner:1");
        assertThat(first).hasSize(second.length).isNotEqualTo(second);
        String next = key();
        var rotated = new AiVault(db, next, master);
        assertThat(rotated.open(first, "owner:1")).isEqualTo(FIXTURE);
        assertThatThrownBy(() -> rotated.open(first, "owner:2")).isInstanceOf(AiVault.Unavailable.class);
        byte[] fresh = rotated.seal(FIXTURE, "owner:1");
        assertThat(new AiVault(db, next, "").open(fresh, "owner:1")).isEqualTo(FIXTURE);
        assertThatThrownBy(() -> vault.open(fresh, "owner:1")).isInstanceOf(AiVault.Unavailable.class);
    }

    @Test
    void rejectsTamperingInvalidFormatAndQuota() {
        assertThatThrownBy(() -> vault.open(new byte[5], "binding")).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> vault.open(new byte[32], "binding")).isInstanceOf(AiVault.Unavailable.class);
        byte[] modified = vault.seal(FIXTURE, "binding");
        modified[modified.length - 1] ^= 1;
        assertThatThrownBy(() -> vault.open(modified, "binding")).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> vault.register(1, new byte[AiVault.MAX_BYTES + 1]))
                .isInstanceOf(AiVault.Unavailable.class);
        db.update("INSERT INTO ai_exports(id,owner,expires_at,byte_count,content) VALUES (?,?,?,?,?)",
                "capacity fixture", 1, Instant.now().plusSeconds(120).getEpochSecond(),
                128L * AiVault.MAX_BYTES, modified);
        assertThatThrownBy(() -> vault.register(2, FIXTURE)).isInstanceOf(AiVault.Unavailable.class);
    }

    @Test
    void keyDeletionAndVerificationOnlyApplyToTheExpectedRevision() {
        vault.save(1, "zai", FIXTURE, false);
        var old = vault.credentials(1).getFirst();
        vault.save(1, "zai", FIXTURE, false);
        var fresh = vault.credentials(1).getFirst();
        assertThat(vault.delete(1, "zai", old.revision())).isFalse();
        vault.markVerified(1, old);
        assertThat(vault.credentials(1).getFirst().verified()).isFalse();
        vault.markVerified(1, fresh);
        assertThat(vault.credentials(1).getFirst().verified()).isTrue();
        assertThat(vault.delete(1, "zai", fresh.revision())).isTrue();
    }

    @Test
    void ownerQuotaIsIsolatedAndExpiredEntriesFreeCapacity() {
        db.update("INSERT INTO ai_exports(id,owner,expires_at,byte_count,content) VALUES (?,?,?,?,?)",
                "owner quota fixture", 1, Instant.now().plusSeconds(120).getEpochSecond(),
                AiVault.OWNER_SNAPSHOT_LIMIT, FIXTURE);

        assertThatThrownBy(() -> vault.register(1, FIXTURE)).isInstanceOf(AiVault.SnapshotQuotaExceeded.class);
        assertThat(vault.export(2, vault.register(2, FIXTURE))).isEqualTo(FIXTURE);
        db.update("UPDATE ai_exports SET expires_at = 0 WHERE id = ?", "owner quota fixture");
        assertThat(vault.export(1, vault.register(1, FIXTURE))).isEqualTo(FIXTURE);
    }

    @Test
    void offerMetadataRejectsInvalidValuesAndMaterializesOnlyTheBoundDocumentOnce() {
        assertThatThrownBy(() -> vault.offer(0, 10, FIXTURE.length)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> vault.offer(1, 0, FIXTURE.length)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> vault.offer(1, 10, 0)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> vault.offer(1, 10, AiVault.MAX_BYTES + 1)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> vault.register(0, FIXTURE)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> vault.register(1, new byte[0])).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> new AiVault(db, master, "", "false").register(1, FIXTURE))
                .isInstanceOf(AiVault.Unavailable.class);

        String id = vault.offer(1, 10, FIXTURE.length);
        assertThat(vault.hasSnapshot(1, id)).isFalse();
        assertThatThrownBy(() -> vault.materialize(2, id, 10, FIXTURE)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> vault.materialize(1, id, 11, FIXTURE)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> vault.materialize(1, id, 10, new byte[FIXTURE.length + 1]))
                .isInstanceOf(AiVault.Unavailable.class);

        vault.materialize(1, id, 10, FIXTURE);
        vault.materialize(1, id, 10, new byte[FIXTURE.length]);
        assertThat(vault.export(1, id)).isEqualTo(FIXTURE);
        db.update("UPDATE ai_export_offers SET expires_at = 0 WHERE id = ?", id);
        vault.purgeExpired();
        assertThatThrownBy(() -> vault.offerSize(1, id, 10)).isInstanceOf(AiVault.Unavailable.class);
    }

    private static String key() {
        byte[] data = new byte[32];
        new SecureRandom().nextBytes(data);
        return Base64.getEncoder().encodeToString(data);
    }
}
