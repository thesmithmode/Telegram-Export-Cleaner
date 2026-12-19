package com.tcleaner.ai;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A durable fallback for receipts when the main database cannot accept writes. */
final class ReceiptFallback {
    private final JdbcTemplate db;
    private volatile Path database;

    ReceiptFallback(JdbcTemplate db) {
        this.db = db;
    }

    private Path database() {
        Path result = database;
        if (result == null) {
            String file = db.query("PRAGMA database_list", rs -> {
                while (rs.next()) {
                    if ("main".equals(rs.getString("name"))) return rs.getString("file");
                }
                return null;
            });
            if (file == null || file.isBlank()) {
                throw new DataAccessResourceFailureException("A file-backed database is required for delivery receipts");
            }
            result = Path.of(file).toAbsolutePath();
            database = result;
        }
        return result;
    }

    private Path path(String id) {
        // Receipt ids are generated UUIDs, never paths.
        if (!validId(id)) throw new DataAccessResourceFailureException("Invalid delivery receipt id");
        Path file = database();
        return file.resolveSibling(file.getFileName() + ".receipt-" + id);
    }

    private boolean validId(String id) {
        try {
            return id != null && UUID.fromString(id).toString().equals(id);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    void save(AiVault.Receipt receipt) {
        Path target = path(receipt.id());
        Path temp = null;
        try {
            temp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");
            String data = receipt.owner() + "\n" + receipt.id() + "\n" + receipt.remaining() + "\n"
                    + receipt.messageId() + "\n" + receipt.obsolete() + "\n";
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                var bytes = StandardCharsets.UTF_8.encode(data);
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            syncDirectory(target.getParent());
        } catch (IOException ex) {
            throw new DataAccessResourceFailureException("Cannot persist delivery receipt", ex);
        } finally {
            if (temp != null) {
                try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
            }
        }
    }

    List<AiVault.Receipt> all() {
        Path file = database();
        var result = new ArrayList<AiVault.Receipt>();
        try (var files = Files.newDirectoryStream(file.getParent(), file.getFileName() + ".receipt-????????-????-????-????-????????????")) {
            for (Path entry : files) result.add(read(entry));
            return result;
        } catch (IOException ex) {
            throw new DataAccessResourceFailureException("Cannot read delivery receipts", ex);
        }
    }

    AiVault.Receipt get(String id) {
        if (!validId(id)) return null;
        try {
            return read(path(id));
        } catch (NoSuchFileException ex) {
            return null;
        } catch (IOException ex) {
            throw new DataAccessResourceFailureException("Cannot read delivery receipt", ex);
        }
    }

    private AiVault.Receipt read(Path file) throws IOException {
        try {
            var lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            if (lines.size() != 5) throw new IllegalArgumentException();
            var receipt = new AiVault.Receipt(Long.parseLong(lines.get(0)), lines.get(1),
                    Integer.parseInt(lines.get(2)), Integer.parseInt(lines.get(3)), Integer.parseInt(lines.get(4)));
            if (!file.equals(path(receipt.id())) || receipt.remaining() < 0 || receipt.messageId() <= 0) {
                throw new IllegalArgumentException();
            }
            return receipt;
        } catch (IllegalArgumentException | IndexOutOfBoundsException ex) {
            throw new DataAccessResourceFailureException("Invalid delivery receipt", ex);
        }
    }

    void clear(AiVault.Receipt receipt) {
        Path file = path(receipt.id());
        try {
            AiVault.Receipt existing;
            try { existing = read(file); } catch (NoSuchFileException ex) { return; }
            if (existing.equals(receipt)) {
                Files.delete(file);
                syncDirectory(file.getParent());
            }
        } catch (IOException ex) {
            throw new DataAccessResourceFailureException("Cannot remove delivery receipt", ex);
        }
    }

    private void syncDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
