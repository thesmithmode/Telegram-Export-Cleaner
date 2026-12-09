package com.tcleaner.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;

/** Encrypted, short lived export parameters used to offer a smaller recap export. */
@Service
public class AiShorterExportService {
    private static final long RETENTION_SECONDS = Duration.ofHours(24).toSeconds();
    private static final int MAX_IDENTIFIER_LENGTH = 256;
    private static final int MAX_FILTER_LENGTH = 4096;
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final AiVault vault;

    public AiShorterExportService(JdbcTemplate db, ObjectMapper mapper, AiVault vault) {
        this.db = db;
        this.mapper = mapper;
        this.vault = vault;
    }

    /** Metadata deliberately excludes message contents and credentials. */
    public record Metadata(Object chatId, Integer topicId, Integer limit, Integer offsetId,
                           String periodPreset, String fromDate, String toDate,
                           String keywords, String excludeKeywords, Boolean preserveLinks,
                           String recoveryId) { }

    public boolean eligible(long owner, Metadata metadata) {
        if (owner <= 0 || metadata == null || metadata.chatId() == null
                || metadata.chatId() instanceof Number n && n.longValue() == 0) {
            return false;
        }
        String chat = String.valueOf(metadata.chatId()).trim();
        return !chat.isEmpty() && chat.length() <= MAX_IDENTIFIER_LENGTH
                && (metadata.topicId() == null || metadata.topicId() > 0)
                && (metadata.limit() == null || metadata.limit() >= 0)
                && (metadata.offsetId() == null || metadata.offsetId() >= 0)
                && inRange(metadata.keywords()) && inRange(metadata.excludeKeywords())
                && inRange(metadata.fromDate()) && inRange(metadata.toDate())
                && (metadata.periodPreset() == null || metadata.periodPreset().matches("24h|3d|7d|30d"))
                && (metadata.recoveryId() == null || metadata.recoveryId().matches("[A-Za-z0-9_-]{1,64}"));
    }

    private static boolean inRange(String value) {
        return value == null || value.length() <= MAX_FILTER_LENGTH;
    }

    public void record(long owner, String offerId, Metadata metadata) {
        if (offerId == null || !offerId.matches("[A-Fa-f0-9-]{36}") || !eligible(owner, metadata)) {
            throw new AiVault.Unavailable();
        }
        Metadata linked = metadata.recoveryId() == null
                ? new Metadata(metadata.chatId(), metadata.topicId(), metadata.limit(), metadata.offsetId(),
                metadata.periodPreset(), metadata.fromDate(), metadata.toDate(), metadata.keywords(),
                metadata.excludeKeywords(), metadata.preserveLinks(), offerId)
                : metadata;
        byte[] clear;
        try {
            clear = mapper.writeValueAsBytes(linked);
        } catch (JsonProcessingException e) {
            throw new AiVault.Unavailable();
        }
        byte[] sealed = vault.seal(clear, context(owner, offerId));
        Arrays.fill(clear, (byte) 0);
        db.update("INSERT INTO ai_export_sources(id, owner, expires_at, metadata) VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT(id) DO UPDATE SET owner=excluded.owner, expires_at=excluded.expires_at, metadata=excluded.metadata",
                offerId, owner, Instant.now().getEpochSecond() + RETENTION_SECONDS, sealed);
        Arrays.fill(sealed, (byte) 0);
    }

    public Optional<Metadata> lookup(long owner, String offerId) {
        if (owner <= 0 || offerId == null) {
            return Optional.empty();
        }
        return db.query("SELECT metadata FROM ai_export_sources WHERE id = ? AND owner = ? AND expires_at > ?",
                (rs, row) -> {
                    byte[] sealed = rs.getBytes(1);
                    byte[] clear = vault.open(sealed, context(owner, offerId));
                    Arrays.fill(sealed, (byte) 0);
                    try {
                        return mapper.readValue(clear, Metadata.class);
                    } catch (Exception ex) {
                        throw new AiVault.Unavailable();
                    } finally {
                        Arrays.fill(clear, (byte) 0);
                    }
                }, offerId, owner, Instant.now().getEpochSecond()).stream().findFirst();
    }

    private static String context(long owner, String offerId) {
        return "shorter-export:" + owner + ":" + offerId;
    }

    @Scheduled(fixedDelay = 600_000)
    public void purgeExpired() {
        db.update("DELETE FROM ai_export_sources WHERE expires_at <= ?", Instant.now().getEpochSecond());
    }
}
