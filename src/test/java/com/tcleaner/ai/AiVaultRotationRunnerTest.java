package com.tcleaner.ai;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiVaultRotationRunnerTest {
    private static final byte[] PAYLOAD = {3, 1, 4, 1, 5};
    private final String master = key();
    private JdbcTemplate db;
    private AiVault original;
    private String exportId;

    @BeforeEach
    void init(@TempDir Path temp) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("vault.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql")).execute(source);
        db = new JdbcTemplate(source);
        original = new AiVault(db, master, "");
        original.save(1, "openai", PAYLOAD, true);
        exportId = original.register(1, PAYLOAD);
    }

    @Test
    void skipsRotationWhenPreviousKeyIsNotConfigured() {
        byte[] before = storedExport();
        new AiVaultRotationRunner(original).afterSingletonsInstantiated();
        assertThat(storedExport()).isEqualTo(before);
        assertThat(original.export(1, exportId)).isEqualTo(PAYLOAD);
    }

    @Test
    void refusesPreviousKeyThatCannotBeUsedForRotation() {
        byte[] before = storedExport();
        var runner = new AiVaultRotationRunner(new AiVault(db, master, master));
        assertThatThrownBy(runner::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("distinct valid current and previous keys");
        assertThat(storedExport()).isEqualTo(before);
    }

    @Test
    void rewrapsStoredDataWhenBothKeysAreReady() {
        String next = key();
        var credential = original.credentials(1).getFirst();
        var runner = new AiVaultRotationRunner(new AiVault(db, next, master));
        runner.afterSingletonsInstantiated();

        var reopened = new AiVault(db, next, "");
        assertThat(reopened.openKey(1, credential)).isEqualTo(PAYLOAD);
        assertThat(reopened.export(1, exportId)).isEqualTo(PAYLOAD);
        assertThatThrownBy(() -> original.openKey(1, credential)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> original.export(1, exportId)).isInstanceOf(AiVault.Unavailable.class);
    }

    private byte[] storedExport() {
        return db.queryForObject("SELECT content FROM ai_exports WHERE id = ?", byte[].class, exportId);
    }

    private static String key() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
