package com.tcleaner.ai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReceiptFallbackTest {
    @TempDir Path temp;

    @Test
    void staleCleanupCannotRemoveANewerReceiptAndCorruptionFailsClosed() throws Exception {
        Path database = temp.resolve("ai.db");
        var fallback = new ReceiptFallback(new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + database)));
        String id = UUID.randomUUID().toString();
        var older = new AiVault.Receipt(42, id, 100, 1, 0);
        var newer = new AiVault.Receipt(42, id, 0, 2, 1);
        fallback.save(older);
        fallback.save(newer);
        fallback.clear(older);
        assertThat(fallback.all()).containsExactly(newer);
        assertThat(fallback.get(id)).isEqualTo(newer);
        assertThat(fallback.get("not-a-uuid")).isNull();
        Path file = temp.resolve("ai.db.receipt-" + id);
        Files.writeString(file, "damaged");
        assertThatThrownBy(() -> fallback.get(id)).isInstanceOf(DataAccessResourceFailureException.class);
        assertThatThrownBy(fallback::all).isInstanceOf(DataAccessResourceFailureException.class);
        fallback.save(newer);
        fallback.clear(newer);
        assertThat(fallback.all()).isEmpty();
        assertThat(fallback.get(id)).isNull();
    }
}
