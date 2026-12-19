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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** A durable fallback for receipts when the main database cannot accept writes. */
final class ReceiptFallback {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ReceiptFallback.class);
    private final Path database;
    // The vault is the sole writer. Null until the first successful directory scan.
    private Set<String> pending;

    ReceiptFallback(JdbcTemplate db) {
        // Resolve once while SQLite is available, before the first failed write.
        String file = db.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
        database = file.isBlank() ? null : Path.of(file).toAbsolutePath();
    }

    private Path path(String id) {
        // Receipt ids are generated UUIDs, never paths.
        if (!validId(id)) throw new DataAccessResourceFailureException("Invalid delivery receipt id");
        if (database == null) throw new DataAccessResourceFailureException("Delivery receipts require a database file");
        return database.resolveSibling(database.getFileName() + ".receipt-" + id);
    }

    private boolean validId(String id) {
        try {
            return id != null && UUID.fromString(id).toString().equals(id);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    synchronized void save(AiVault.Receipt receipt) {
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
            if (pending != null) pending.add(receipt.id());
            syncDirectory(target.getParent());
        } catch (IOException ex) {
            throw new DataAccessResourceFailureException("Cannot persist delivery receipt", ex);
        } finally {
            if (temp != null) {
                try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
            }
        }
    }

    synchronized List<AiVault.Receipt> all() {
        if (database == null) return List.of();
        if (pending == null) pending = discover();
        if (pending.isEmpty()) return List.of();
        var result = new ArrayList<AiVault.Receipt>();
        for (String id : pending) {
            try {
                var receipt = get(id);
                if (receipt != null) result.add(receipt);
            } catch (DataAccessResourceFailureException broken) {
                // Retry this file later. Direct lookups still fail closed.
                LOG.warn("Cannot recover delivery receipt {}", id, broken);
            }
        }
        return result;
    }

    private Set<String> discover() {
        String prefix = database.getFileName() + ".receipt-";
        var ids = new HashSet<String>();
        try (var files = Files.newDirectoryStream(database.getParent())) {
            for (Path entry : files) {
                String name = entry.getFileName().toString();
                if (!name.startsWith(prefix)) continue;
                String id = name.substring(prefix.length());
                if (validId(id)) ids.add(id);
            }
            return ids;
        } catch (IOException ex) {
            throw new DataAccessResourceFailureException("Cannot read delivery receipts", ex);
        }
    }

    AiVault.Receipt get(String id) {
        if (database == null || !validId(id)) return null;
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

    synchronized void clear(AiVault.Receipt receipt) {
        if (pending != null && !pending.contains(receipt.id())) return;
        if (!receipt.equals(get(receipt.id()))) return;
        Path file = path(receipt.id());
        try {
            Files.delete(file);
            if (pending != null) pending.remove(receipt.id());
            syncDirectory(file.getParent());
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
