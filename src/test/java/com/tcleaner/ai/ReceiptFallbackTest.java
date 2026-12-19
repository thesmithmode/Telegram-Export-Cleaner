package com.tcleaner.ai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReceiptFallbackTest {
    @TempDir Path temp;

    @Test
    void inMemoryDatabaseHasNoFileFallback() {
        var fallback = new ReceiptFallback(new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite::memory:")));
        var receipt = new AiVault.Receipt(42, UUID.randomUUID().toString(), 12, 42, 0);
        assertThat(fallback.all()).isEmpty();
        assertThat(fallback.get(receipt.id())).isNull();
        assertThatThrownBy(() -> fallback.save(receipt)).isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void scansOnceAfterStartupAndTracksSubsequentWrites() throws Exception {
        Path dir = Files.createDirectory(temp.resolve("data"));
        var db = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + dir.resolve("ai.db")));
        var fallback = new ReceiptFallback(db);
        assertThat(fallback.all()).isEmpty();
        Path offline = Files.move(dir, temp.resolve("offline"));
        assertThat(fallback.all()).isEmpty();
        Files.move(offline, dir);
        var receipt = new AiVault.Receipt(42, UUID.randomUUID().toString(), 12, 42, 0);
        fallback.save(receipt);
        assertThat(fallback.all()).containsExactly(receipt);

        var restarted = new ReceiptFallback(db);
        Files.move(dir, offline);
        assertThatThrownBy(restarted::all).isInstanceOf(DataAccessResourceFailureException.class);
        Files.move(offline, dir);
        assertThat(restarted.all()).containsExactly(receipt);
        restarted.clear(receipt);
        Files.move(dir, offline);
        assertThat(restarted.all()).isEmpty();
    }

    @Test
    void firstReceiptSurvivesLossOfAllDatabaseConnections() {
        String url = "jdbc:sqlite:" + temp.resolve("db[1].sqlite");
        var source = new DriverManagerDataSource(url);
        var db = new JdbcTemplate(source);
        var vault = new AiVault(db, "", "");
        var receipt = new AiVault.Receipt(42, UUID.randomUUID().toString(), 12, 42, 0);
        source.setUrl("jdbc:sqlite:" + temp.resolve("missing/db"));
        vault.saveReceipt(receipt);
        source.setUrl(url);
        assertThat(new ReceiptFallback(db).all()).containsExactly(receipt);
    }

    @Test
    void unreadableReceiptDoesNotBlockOtherDeliveries() throws Exception {
        var db = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("ai.db")));
        var fallback = new ReceiptFallback(db);
        var good = new AiVault.Receipt(42, UUID.randomUUID().toString(), 13, 51, 0);
        fallback.save(good);
        String id = UUID.randomUUID().toString();
        Path broken = temp.resolve("ai.db.receipt-" + id);
        for (String data : List.of("damaged", "42\n" + id + "\n-1\n51\n0", "42\n" + id + "\n0\n0\n0",
                "42\n" + good.id() + "\n0\n51\n0", "42\n../other\n0\n51\n0")) {
            Files.writeString(broken, data);
            assertThatThrownBy(() -> fallback.get(id)).isInstanceOf(DataAccessResourceFailureException.class);
            assertThat(fallback.all()).containsExactly(good);
        }
    }

    @Test
    void keepsOwnerProtectionWhenNeitherStoreCanWrite() throws Exception {
        var db = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("ai.db")));
        var vault = new AiVault(db, "", "");
        String id = UUID.randomUUID().toString();
        Path blocked = Files.createDirectory(temp.resolve("ai.db.receipt-" + id));
        var receipt = new AiVault.Receipt(42, id, 0, 51, 0);
        vault.saveReceipt(receipt);
        assertThat(vault.hasReceipt(42, id)).isTrue();
        assertThat(vault.hasReceipt(43, id)).isFalse();
        Files.delete(blocked);
        db.execute("CREATE TABLE ai_delivery_receipts(id TEXT,owner INTEGER,remaining INTEGER,message_id INTEGER,obsolete INTEGER)");
        assertThat(vault.receipts()).containsExactly(receipt);
        vault.clearReceipt(receipt);
        assertThat(vault.hasReceipt(42, id)).isFalse();
    }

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
        assertThat(fallback.get(null)).isNull();
        assertThat(fallback.get("1-2-3-4-5")).isNull();
        Files.createFile(temp.resolve("ai.db.receipt-" + id + ".tmp"));
        Path file = temp.resolve("ai.db.receipt-" + id);
        String original = Files.readString(file);
        Files.writeString(file, "damaged");
        assertThatThrownBy(() -> fallback.get(id)).isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(fallback.all()).isEmpty();
        Files.writeString(file, original);
        assertThat(fallback.all()).containsExactly(newer);
        fallback.clear(newer);
        assertThat(fallback.all()).isEmpty();
        assertThat(fallback.get(id)).isNull();
    }
}
