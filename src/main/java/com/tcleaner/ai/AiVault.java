package com.tcleaner.ai;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

@Service
public class AiVault {
    /** Maximum stored export is strictly smaller than 1 MiB. */
    public static final int MAX_BYTES = 1_048_575;
    static final long OWNER_SNAPSHOT_LIMIT = 16L * 1024 * 1024;
    private static final long GLOBAL_SNAPSHOT_LIMIT = 256L * 1024 * 1024;
    private static final long RETENTION = Duration.ofHours(24).toSeconds();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(AiVault.class);
    private final JdbcTemplate db;
    private final ReceiptFallback receiptFallback;
    private final SecretKeySpec master;
    private final SecretKeySpec previous;

    public AiVault(JdbcTemplate db, String key, String previousKey) {
        this(db, key, previousKey, "true");
    }

    @Autowired
    public AiVault(JdbcTemplate db, @Value("${ai.master-key:}") String key,
                   @Value("${ai.previous-master-key:}") String previousKey,
                   @Value("${ai.analysis-enabled:false}") String flag) {
        this.db = db;
        this.receiptFallback = new ReceiptFallback(db);
        master = "true".equalsIgnoreCase(flag) ? parse(key) : null;
        previous = parsePrevious(previousKey);
    }

    private static SecretKeySpec parse(String setting) {
        try {
            byte[] raw = Base64.getDecoder().decode(setting);
            try {
                return raw.length == 32 ? new SecretKeySpec(raw, "AES") : null;
            } finally {
                Arrays.fill(raw, (byte) 0);
            }
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static SecretKeySpec parsePrevious(String setting) {
        if (setting == null || setting.isBlank()) {
            return null;
        }
        SecretKeySpec parsed = parse(setting);
        if (parsed == null) {
            throw new IllegalArgumentException("AI_PREVIOUS_MASTER_KEY must be 32 random bytes encoded as Base64");
        }
        return parsed;
    }

    public boolean enabled() {
        return master != null;
    }

    public boolean rotationConfigured() {
        if (master == null || previous == null) {
            return false;
        }
        byte[] currentBytes = master.getEncoded();
        byte[] previousBytes = previous.getEncoded();
        try {
            return !Arrays.equals(currentBytes, previousBytes);
        } finally {
            Arrays.fill(currentBytes, (byte) 0);
            Arrays.fill(previousBytes, (byte) 0);
        }
    }

    public boolean previousKeyConfigured() {
        return previous != null;
    }

    public record RotationResult(int credentialsRewrapped, int snapshotsRewrapped) {
        public int totalRewrapped() {
            return credentialsRewrapped + snapshotsRewrapped;
        }
    }

    /**
     * Re-encrypt all persisted vault data under the current key. This is safe to rerun:
     * rows already encrypted by the current key are skipped. The transaction ensures
     * any failure leaves every stored row at its pre-rotation ciphertext.
     */
    @Transactional
    public RotationResult rewrapStoredData() {
        reserveWriter();
        if (!rotationConfigured()) {
            throw new Unavailable();
        }
        int credentials = rewrapCredentials();
        int snapshots = rewrapSnapshots()
                + rewrapTransient("ai_schedules", "instruction", "schedule")
                + rewrapTransient("ai_export_sources", "metadata", "shorter-export")
                + rewrapTransient("ai_recap_recovery", "instruction", "recap")
                + rewrapTransient("ai_shorter_questions", "instruction", "recap")
                + rewrapTransient("ai_recap_recovery", "unsent", "delivery");
        return new RotationResult(credentials, snapshots);
    }

    private int rewrapCredentials() {
        List<StoredCipher> rows = db.query("SELECT owner, provider, revision, secret FROM ai_credentials ORDER BY owner, provider",
                (rs, row) -> new StoredCipher(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getBytes(4)));
        int changed = 0;
        for (StoredCipher row : rows) {
            try {
                String binding = credentialContext(row.owner(), row.provider(), row.revision());
                byte[] replacement = rewrap(row.sealed(), binding);
                if (replacement != null) {
                    try {
                        int updated = db.update("UPDATE ai_credentials SET secret = ? "
                                        + "WHERE owner = ? AND provider = ? AND revision = ? AND secret = ?",
                                replacement, row.owner(), row.provider(), row.revision(), row.sealed());
                        if (updated != 1) {
                            throw new Unavailable();
                        }
                        changed++;
                    } finally {
                        Arrays.fill(replacement, (byte) 0);
                    }
                }
            } finally {
                Arrays.fill(row.sealed(), (byte) 0);
            }
        }
        return changed;
    }

    private int rewrapSnapshots() {
        List<StoredCipher> rows = db.query("SELECT id, owner, content FROM ai_exports ORDER BY id",
                (rs, row) -> new StoredCipher(rs.getLong(2), rs.getString(1), null,
                        rs.getBytes(3)));
        int changed = 0;
        for (StoredCipher row : rows) {
            try {
                String binding = exportContext(row.owner(), row.provider());
                byte[] replacement = rewrap(row.sealed(), binding);
                if (replacement != null) {
                    try {
                        int updated = db.update("UPDATE ai_exports SET content = ? "
                                        + "WHERE id = ? AND owner = ? AND content = ?",
                                replacement, row.provider(), row.owner(), row.sealed());
                        if (updated != 1) {
                            throw new Unavailable();
                        }
                        changed++;
                    } finally {
                        Arrays.fill(replacement, (byte) 0);
                    }
                }
            } finally {
                Arrays.fill(row.sealed(), (byte) 0);
            }
        }
        return changed;
    }

    private int rewrapTransient(String table, String column, String purpose) {
        List<StoredCipher> rows = db.query("SELECT id, owner, " + column + " FROM " + table + " WHERE " + column + " IS NOT NULL ORDER BY id",
                (rs, row) -> new StoredCipher(rs.getLong(2), rs.getString(1), null, rs.getBytes(3)));
        int changed = 0;
        for (StoredCipher row : rows) {
            try {
                String binding = purpose + ":" + row.owner() + ":" + row.provider();
                byte[] replacement = rewrap(row.sealed(), binding);
                if (replacement != null) {
                    try {
                        int updated = db.update("UPDATE " + table + " SET " + column + " = ? "
                                        + "WHERE id = ? AND owner = ? AND " + column + " = ?",
                                replacement, row.provider(), row.owner(), row.sealed());
                        if (updated != 1) {
                            throw new Unavailable();
                        }
                        changed++;
                    } finally {
                        Arrays.fill(replacement, (byte) 0);
                    }
                }
            } finally {
                Arrays.fill(row.sealed(), (byte) 0);
            }
        }
        return changed;
    }

    private record StoredCipher(long owner, String provider, String revision, byte[] sealed) { }

    /** Return null for a row already encrypted by the current key. */
    private byte[] rewrap(byte[] sealed, String binding) {
        if (sealed == null || sealed.length < 29 || sealed[0] != 1) {
            throw new Unavailable();
        }
        byte[] nonce = Arrays.copyOfRange(sealed, 1, 13);
        byte[] body = Arrays.copyOfRange(sealed, 13, sealed.length);
        byte[] clear;
        try {
            clear = crypt(Cipher.DECRYPT_MODE, master, nonce, body, binding);
            Arrays.fill(clear, (byte) 0);
            return null;
        } catch (Unavailable notCurrentKey) {
            clear = crypt(Cipher.DECRYPT_MODE, previous, nonce, body, binding);
            try {
                return seal(clear, binding);
            } finally {
                Arrays.fill(clear, (byte) 0);
            }
        }
    }

    public record Credential(String provider, String revision, boolean verified) { }

    public List<Credential> credentials(long owner) {
        return db.query("SELECT provider, revision, verified FROM ai_credentials WHERE owner = ? ORDER BY provider",
                (rs, row) -> new Credential(rs.getString(1), rs.getString(2), rs.getBoolean(3)), owner);
    }

    public record Connection(String id, String label, Credential credential) { }

    public List<Connection> connections(long owner) {
        return db.query("""
                SELECT key_id,label,provider,revision,verified FROM ai_credentials WHERE owner=? ORDER BY provider,rowid
                """, (rs, i) -> new Connection(rs.getString(1), rs.getString(2),
                new Credential(rs.getString(3), rs.getString(4), rs.getBoolean(5))), owner);
    }

    public java.util.Optional<Profile> namedProfile(long owner, String id) {
        // A replacement preserves the stable key ID but changes the revision and model together.
        return db.query("""
                SELECT c.provider, c.revision, p.model_id, p.input_budget, p.output_tokens, p.effort
                FROM ai_credentials c JOIN ai_recap_connections p
                  ON p.owner=c.owner AND p.revision=c.revision AND p.provider=c.provider
                WHERE c.owner=? AND c.key_id=? AND c.verified=1
                """, AiVault::readProfile, owner, id).stream().findFirst();
    }

    public boolean rename(long owner, String revision, String label) {
        if (label == null || label.isBlank() || label.length() > 32 || AiProviders.recognizableKey(label)
                || label.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT)) {
            return false;
        }
        return db.update("UPDATE ai_credentials SET label=? WHERE owner=? AND revision=?", label.strip(), owner, revision) == 1;
    }

    @Transactional
    public void save(long owner, String provider, byte[] key, boolean verified) {
        reserveWriter();
        store(owner, provider, key, verified, firstRevision(owner, provider));
    }

    private String firstRevision(long owner, String provider) {
        return db.query("SELECT revision FROM ai_credentials WHERE owner=? AND provider=? ORDER BY rowid LIMIT 1",
                (rs, i) -> rs.getString(1), owner, provider).stream().findFirst().orElse(null);
    }

    private String store(long owner, String provider, byte[] key, boolean verified, String expected) {
        String revision = UUID.randomUUID().toString();
        byte[] sealed = seal(key, credentialContext(owner, provider, revision));
        try {
            if (expected == null) {
                db.update("""
                        INSERT INTO ai_credentials(owner,provider,revision,verified,secret,key_id)
                        VALUES (?,?,?,?,?,?)
                        """, owner, provider, revision, verified, sealed, revision);
            } else {
                if (db.update("""
                        UPDATE ai_credentials SET revision=?,verified=?,secret=?
                        WHERE owner=? AND provider=? AND revision=?
                        """, revision, verified, sealed, owner, provider, expected) != 1) return null;
                db.update("DELETE FROM ai_recap_connections WHERE owner=? AND revision=?", owner, expected);
            }
            return revision;
        } finally {
            Arrays.fill(sealed, (byte) 0);
        }
    }

    public record Profile(Credential credential, String modelId, int inputBudget, int outputTokens, String effort) {
        public String displayName() {
            return effort == null ? modelId : modelId + " · " + effort;
        }

        public Profile(Credential credential, String modelId, int inputBudget, int outputTokens) {
            this(credential, modelId, inputBudget, outputTokens, null);
        }
    }

    /** A revoked personal default must not silently authorize a paid service call. */
    public boolean hasPersonalDefault(long owner) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM ai_recap_profiles WHERE owner=?)",
                Boolean.class, owner));
    }

    public java.util.Optional<Profile> activeProfile(long owner) {
        return db.query("""
                SELECT c.provider, c.revision, p.model_id, p.input_budget, p.output_tokens, p.effort
                FROM ai_recap_profiles p JOIN ai_credentials c
                  ON c.owner = p.owner AND c.provider = p.provider AND c.revision = p.revision
                WHERE p.owner = ? AND c.verified = 1
                """, AiVault::readProfile, owner).stream().findFirst();
    }

    public List<Profile> profiles(long owner) {
        return db.query("""
                SELECT c.provider, c.revision, p.model_id, p.input_budget, p.output_tokens, p.effort
                FROM ai_recap_connections p JOIN ai_credentials c
                  ON c.owner = p.owner AND c.provider = p.provider AND c.revision = p.revision
                WHERE p.owner = ? AND c.verified = 1 ORDER BY p.provider
                """, AiVault::readProfile, owner);
    }

    private static Profile readProfile(java.sql.ResultSet result, int row) throws java.sql.SQLException {
        return new Profile(new Credential(result.getString(1), result.getString(2), true),
                result.getString(3), result.getInt(4), result.getInt(5), result.getString(6));
    }

    public boolean setDefault(long owner, String provider, String revision) {
        return db.update("""
                INSERT INTO ai_recap_profiles(owner, provider, revision, model_id, input_budget, output_tokens, effort)
                SELECT p.owner, p.provider, p.revision, p.model_id, p.input_budget, p.output_tokens, p.effort
                FROM ai_recap_connections p JOIN ai_credentials c
                  ON c.owner = p.owner AND c.provider = p.provider AND c.revision = p.revision
                WHERE p.owner = ? AND p.provider = ? AND p.revision = ? AND c.verified = 1
                ON CONFLICT(owner) DO UPDATE SET provider = excluded.provider, revision = excluded.revision,
                    model_id = excluded.model_id, input_budget = excluded.input_budget,
                    output_tokens = excluded.output_tokens, effort = excluded.effort
                """, owner, provider, revision) == 1;
    }

    /** Select the service recap route while retaining every saved BYOK connection. */
    public boolean useService(long owner, String revision) {
        if (owner <= 0 || revision == null || revision.isBlank()) {
            return false;
        }
        return db.update("DELETE FROM ai_recap_profiles WHERE owner = ? AND revision = ?", owner, revision) == 1;
    }

    /** Save only the revision selected before the asynchronous probe, without replacing an unrelated default. */
    @Transactional
    public boolean saveConnection(long owner, String provider, String expectedRevision, byte[] key,
                                  AiProviders.Model model) {
        reserveWriter();
        if (expectedRevision == null) {
            var existing = credentials(owner);
            if (existing.size() >= 19) return false; // Keep the entire keyboard within Telegram limits.
            for (var credential : existing) {
                if (!credential.provider().equals(provider)) continue;
                byte[] previousKey = openKey(owner, credential);
                try {
                    if (java.security.MessageDigest.isEqual(previousKey, key)) return false;
                } finally {
                    Arrays.fill(previousKey, (byte) 0);
                }
            }
        }
        return updateProfileReserved(owner, provider, expectedRevision, key, model);
    }

    @Transactional
    public void saveProfile(long owner, String provider, byte[] key, AiProviders.Model model) {
        reserveWriter();
        updateProfileReserved(owner, provider, firstRevision(owner, provider), key, model);
    }

    @Transactional
    public boolean updateProfile(long owner, String provider, String expectedRevision, byte[] key,
                                 AiProviders.Model model) {
        reserveWriter();
        return updateProfileReserved(owner, provider, expectedRevision, key, model);
    }

    private boolean updateProfileReserved(long owner, String provider, String expectedRevision, byte[] key,
                                          AiProviders.Model model) {
        // A legacy credential has no connection until its first model is configured.
        // Reconfiguring the sole existing connection must preserve an explicit service default.
        boolean firstConnection = Boolean.FALSE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM ai_recap_connections WHERE owner=?)", Boolean.class, owner));
        String revision = store(owner, provider, key, true, expectedRevision);
        if (revision == null) return false;
        db.update("""
                INSERT INTO ai_recap_connections(owner,provider,revision,model_id,input_budget,output_tokens,effort)
                VALUES (?,?,?,?,?,?,?)
                """, owner, provider, revision, model.id(), model.inputBudget(), model.outputTokens(), model.effort());
        db.update("""
                INSERT INTO ai_recap_profiles(owner,provider,revision,model_id,input_budget,output_tokens,effort)
                SELECT owner,provider,revision,model_id,input_budget,output_tokens,effort FROM ai_recap_connections
                WHERE owner=? AND revision=? AND (?
                    OR EXISTS(SELECT 1 FROM ai_recap_profiles WHERE owner=? AND revision=?))
                ON CONFLICT(owner) DO UPDATE SET provider=excluded.provider,revision=excluded.revision,
                    model_id=excluded.model_id,input_budget=excluded.input_budget,
                    output_tokens=excluded.output_tokens,effort=excluded.effort
                WHERE ai_recap_profiles.revision=?
                """, owner, revision, firstConnection, owner, expectedRevision, expectedRevision);
        return true;
    }

    public void revokeVerification(long owner, Credential key) {
        db.update("UPDATE ai_credentials SET verified = 0 WHERE owner = ? AND provider = ? AND revision = ?",
                owner, key.provider(), key.revision());
    }

    @Transactional
    public boolean delete(long owner, String provider, String revision) {
        boolean removed = db.update("DELETE FROM ai_credentials WHERE owner = ? AND provider = ? AND revision = ?",
                owner, provider, revision) == 1;
        if (removed) {
            db.update("DELETE FROM ai_recap_connections WHERE owner=? AND revision=?", owner, revision);
            useService(owner, revision);
        }
        return removed;
    }

    public void markVerified(long owner, Credential key) {
        db.update("UPDATE ai_credentials SET verified = 1 WHERE owner = ? AND provider = ? AND revision = ?",
                owner, key.provider(), key.revision());
    }

    // BEGIN DEFERRED snapshots cannot be upgraded after another WAL writer commits.
    private void reserveWriter() {
        db.update("UPDATE ai_credentials SET owner=owner WHERE 0");
    }

    public byte[] openKey(long owner, Credential key) {
        return openKey(owner, key.provider(), key.revision()).orElseThrow(Unavailable::new);
    }

    public java.util.Optional<byte[]> openKey(long owner, String provider, String revision) {
        return db.query("SELECT secret FROM ai_credentials WHERE owner = ? AND provider = ? AND revision = ?",
                (rs, row) -> open(rs.getBytes(1), credentialContext(owner, provider, revision)),
                owner, provider, revision).stream().findFirst();
    }

    private static String credentialContext(long owner, String provider, String revision) {
        return "credential:" + owner + ":" + provider + ":" + revision;
    }

    public static String offerId(long owner, int messageId) {
        return UUID.nameUUIDFromBytes(("tec-ai-offer:" + owner + ":" + messageId)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    public String offer(long owner, int messageId, int bytes) {
        if (owner <= 0 || messageId <= 0 || bytes <= 0 || bytes > MAX_BYTES) {
            throw new Unavailable();
        }
        // A private-chat Telegram message is immutable delivery identity. A
        // repeated internal POST must return the same offer after a lost reply.
        String id = offerId(owner, messageId);
        long now = Instant.now().getEpochSecond();
        db.update("INSERT INTO ai_export_offers(id, owner, message_id, byte_count, expires_at) VALUES (?, ?, ?, ?, ?) "
                        + "ON CONFLICT(id) DO UPDATE SET byte_count=excluded.byte_count, expires_at=excluded.expires_at "
                        + "WHERE ai_export_offers.expires_at <= ? AND ai_export_offers.owner=excluded.owner "
                        + "AND ai_export_offers.message_id=excluded.message_id",
                id, owner, messageId, bytes, now + RETENTION, now);
        if (offerSize(owner, id, messageId) != bytes) {
            throw new Unavailable();
        }
        return id;
    }

    /** Reserve an opaque callback before Telegram assigns the document message ID. */
    public String prepareOffer(long owner, int bytes) {
        if (owner <= 0 || bytes <= 0 || bytes > MAX_BYTES) throw new Unavailable();
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO ai_export_offers(id, owner, message_id, byte_count, expires_at) VALUES (?, ?, 0, ?, ?)",
                id, owner, bytes, Instant.now().getEpochSecond() + RETENTION);
        return id;
    }

    /** Bind only the confirmed private-chat message. Repeated binding is harmless. */
    public void bindOffer(long owner, String id, int messageId) {
        if (owner <= 0 || messageId <= 0) throw new Unavailable();
        int updated = db.update("UPDATE ai_export_offers SET message_id=? WHERE id=? AND owner=? "
                        + "AND (message_id=0 OR message_id=?) AND expires_at>?",
                messageId, id, owner, messageId, Instant.now().getEpochSecond());
        if (updated != 1) throw new Unavailable();
    }

    /** Identity may outlive the download permission, solely to finish a saved delivery. */
    public boolean matchesDocument(long owner, String id, int messageId) {
        return messageId > 0 && Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ai_export_offers WHERE id=? AND owner=? AND message_id=?)
                """, Boolean.class, id, owner, messageId));
    }

    public int offerSize(long owner, String id, int messageId) {
        return db.query("SELECT byte_count FROM ai_export_offers WHERE id = ? AND owner = ? "
                        + "AND message_id = ? AND expires_at > ?",
                (rs, row) -> rs.getInt(1), id, owner, messageId, Instant.now().getEpochSecond())
                .stream().findFirst().orElseThrow(Unavailable::new);
    }

    public boolean hasSnapshot(long owner, String id) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT 1 FROM ai_exports "
                + "WHERE owner = ? AND id = ? AND expires_at > ?)", Boolean.class,
                owner, id, Instant.now().getEpochSecond()));
    }

    public synchronized void materialize(long owner, String id, int messageId, byte[] content) {
        if (offerSize(owner, id, messageId) != content.length) {
            throw new Unavailable();
        }
        if (!hasSnapshot(owner, id)) {
            storeExport(owner, id, content);
        }
    }

    public String register(long owner, byte[] content) { // Writer already held. Never wait for materialize here.
        String id = UUID.randomUUID().toString();
        storeExport(owner, id, content);
        return id;
    }

    private void storeExport(long owner, String id, byte[] content) {
        if (owner <= 0 || content.length == 0 || content.length > MAX_BYTES) {
            throw new Unavailable();
        }
        long now = Instant.now().getEpochSecond();
        int inserted = db.update("""
                INSERT INTO ai_exports(id, owner, expires_at, byte_count, content)
                SELECT ?, ?, ?, ?, ?
                WHERE (
                    SELECT COALESCE(SUM(byte_count), 0) + ? <= ?
                       AND COALESCE(SUM(CASE WHEN owner = ? THEN byte_count ELSE 0 END), 0) + ? <= ?
                    FROM ai_exports WHERE expires_at > ?
                )
                """, id, owner, now + RETENTION, content.length, seal(content, exportContext(owner, id)),
                content.length, GLOBAL_SNAPSHOT_LIMIT, owner, content.length, OWNER_SNAPSHOT_LIMIT, now);
        if (inserted == 0) {
            throw new SnapshotQuotaExceeded();
        }
    }

    private static String exportContext(long owner, String id) {
        return "export:" + owner + ":" + id;
    }

    public byte[] export(long owner, String id) {
        return db.query("SELECT content FROM ai_exports WHERE id = ? AND owner = ? AND expires_at > ?",
                (rs, row) -> open(rs.getBytes(1), exportContext(owner, id)), id, owner,
                Instant.now().getEpochSecond()).stream().findFirst().orElseThrow(Unavailable::new);
    }

    public record Recovery(String id, String exportId, String provider, String revision,
                           String instruction, boolean retryable, AiProviders.Model model) { }

    public String rememberRecap(long owner, String exportId, Credential credential, String instruction,
                                boolean retryable, AiProviders.Model model) {
        return rememberRecap(owner, exportId, credential, instruction, retryable, model, null);
    }

    public String rememberRecap(long owner, String exportId, Credential credential, String instruction,
                                boolean retryable, AiProviders.Model model, String unsent) {
        String id = UUID.randomUUID().toString();
        byte[] plain = instruction.getBytes(StandardCharsets.UTF_8);
        byte[] answer = unsent == null ? null : unsent.getBytes(StandardCharsets.UTF_8);
        try {
            byte[] encrypted = seal(plain, "recap:" + owner + ":" + id);
            int changed = db.update("""
                    INSERT INTO ai_recap_recovery(id, owner, export_id, provider, revision, instruction,
                                                  retryable, expires_at, model_id, input_budget, output_tokens, disable_thinking, unsent, effort)
                    SELECT ?, owner, id, ?, ?, ?, ?, expires_at, ?, ?, ?, ?, ?, ? FROM ai_exports
                    WHERE owner = ? AND id = ? AND expires_at > ?
                    ON CONFLICT(owner, export_id, delivered) DO UPDATE SET id = excluded.id, provider = excluded.provider,
                        revision = excluded.revision, instruction = excluded.instruction,
                        retryable = excluded.retryable, expires_at = excluded.expires_at, model_id = excluded.model_id,
                        input_budget = excluded.input_budget, output_tokens = excluded.output_tokens, effort = excluded.effort,
                        disable_thinking = excluded.disable_thinking, unsent = excluded.unsent
                    WHERE ai_recap_recovery.unsent IS NULL OR excluded.unsent IS NOT NULL
                    """, id, credential.provider(), credential.revision(), encrypted,
                    retryable ? 1 : 0, model.id(), model.inputBudget(), model.outputTokens(),
                    model.disableThinking() ? 1 : 0, answer == null ? null : seal(answer, "delivery:" + owner + ":" + id), model.effort(),
                    owner, exportId, Instant.now().getEpochSecond());
            if (changed != 1) {
                throw new Unavailable();
            }
            return id;
        } finally {
            Arrays.fill(plain, (byte) 0);
            if (answer != null) {
                Arrays.fill(answer, (byte) 0);
            }
        }
    }

    // An enqueued shorter export must keep its original question even if another
    // analysis supersedes the parent's buttons. Preserve the existing ciphertext and AAD.
    public void pinQuestion(long owner, String id) {
        int changed = db.update("""
                INSERT INTO ai_shorter_questions(id, owner, export_id, instruction, expires_at)
                SELECT id, owner, export_id, instruction, expires_at FROM ai_recap_recovery
                WHERE owner = ? AND id = ? AND expires_at > ?
                ON CONFLICT(id) DO UPDATE SET expires_at = excluded.expires_at
                """, owner, id, Instant.now().getEpochSecond());
        if (changed != 1) {
            throw new Unavailable();
        }
    }

    public java.util.Optional<String> shorterQuestion(long owner, String id) {
        return db.query("""
                SELECT q.instruction FROM ai_shorter_questions q JOIN ai_exports e
                ON e.id = q.export_id AND e.owner = q.owner
                WHERE q.owner = ? AND q.id = ? AND q.expires_at > ?
                """, (rs, row) -> decryptText(rs.getBytes(1), "recap:" + owner + ":" + id),
                owner, id, Instant.now().getEpochSecond()).stream().findFirst()
                .or(() -> recovery(owner, id).map(Recovery::instruction));
    }

    public record Receipt(long owner, String id, int remaining, int messageId, int obsolete) { }

    // Keep confirmed offsets available even during a transient SQLite write outage.
    private final java.util.Map<String, Receipt> volatileReceipts = new java.util.concurrent.ConcurrentHashMap<>();

    public void saveReceipt(Receipt receipt) {
        try {
            db.update("INSERT OR REPLACE INTO ai_delivery_receipts VALUES(?,?,?,?,?)",
                    receipt.id(), receipt.owner(), receipt.remaining(), receipt.messageId(), receipt.obsolete());
        } catch (org.springframework.dao.DataAccessException unavailable) {
            try {
                receiptFallback.save(receipt);
            } catch (org.springframework.dao.DataAccessException fallbackUnavailable) {
                volatileReceipts.put(receipt.id(), receipt);
                LOG.error("Both delivery receipt stores are unavailable; restart may repeat an answer", fallbackUnavailable);
            }
        }
    }

    public java.util.List<Receipt> receipts() {
        var pending = db.query("SELECT owner,id,remaining,message_id,obsolete FROM ai_delivery_receipts",
                (r, i) -> new Receipt(r.getLong(1), r.getString(2), r.getInt(3), r.getInt(4), r.getInt(5)));
        var byId = new java.util.LinkedHashMap<String, Receipt>();
        pending.forEach(receipt -> byId.put(receipt.id(), receipt));
        receiptFallback.all().forEach(receipt -> byId.put(receipt.id(), receipt));
        volatileReceipts.values().forEach(receipt -> byId.put(receipt.id(), receipt));
        return new java.util.ArrayList<>(byId.values());
    }

    public void clearReceipt(Receipt receipt) {
        db.update("DELETE FROM ai_delivery_receipts WHERE id=? AND owner=? AND message_id=?",
                receipt.id(), receipt.owner(), receipt.messageId());
        receiptFallback.clear(receipt);
        volatileReceipts.remove(receipt.id(), receipt);
    }

    public void retryKeyboard(long owner, int messageId) {
        db.update("INSERT OR IGNORE INTO ai_keyboard_cleanup VALUES(?,?,unixepoch()+86400)", owner, messageId);
    }

    public record Keyboard(long owner, int messageId) { }

    public java.util.List<Keyboard> pendingKeyboards() {
        return db.query("SELECT owner,message_id FROM ai_keyboard_cleanup WHERE expires>unixepoch()",
                (r, i) -> new Keyboard(r.getLong(1), r.getInt(2)));
    }

    public void keyboardRemoved(long owner, int messageId) {
        db.update("DELETE FROM ai_keyboard_cleanup WHERE owner=? AND message_id=?", owner, messageId);
    }

    public int answerMessage(long owner, String exportId) {
        return db.query("""
                SELECT answer_message_id FROM ai_exports WHERE owner=? AND id=?
                """, (rs, row) -> rs.getInt(1), owner, exportId).stream().findFirst().orElse(0);
    }

    public void rememberAnswerMessage(long owner, String exportId, int messageId) {
        db.update("UPDATE ai_exports SET answer_message_id=? WHERE owner=? AND id=?", messageId, owner, exportId);
    }

    public java.util.Optional<String> pendingDelivery(long owner, String exportId) {
        return db.query("""
                SELECT id FROM ai_recap_recovery
                WHERE owner=? AND export_id=? AND expires_at>? AND unsent IS NOT NULL
                """, (rs, i) -> rs.getString(1), owner, exportId, Instant.now().getEpochSecond())
                .stream().findFirst();
    }

    public java.util.Optional<String> unsentAnswer(long owner, String id) {
        if (hasReceipt(owner, id)) return java.util.Optional.empty();
        return checkpointText(owner, id);
    }

    public boolean hasReceipt(long owner, String id) {
        var pending = volatileReceipts.get(id);
        if (pending != null) return pending.owner() == owner;
        pending = receiptFallback.get(id);
        if (pending != null) return pending.owner() == owner;
        return Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM ai_delivery_receipts WHERE owner=? AND id=?)", Boolean.class, owner, id));
    }

    public java.util.Optional<String> checkpointText(long owner, String id) {
        return db.query("""
                SELECT r.unsent FROM ai_recap_recovery r JOIN ai_exports e
                ON e.id = r.export_id AND e.owner = r.owner
                WHERE r.owner = ? AND r.id = ? AND r.expires_at > ? AND r.unsent IS NOT NULL
                """, (rs, row) -> decryptText(rs.getBytes(1), "delivery:" + owner + ":" + id),
                owner, id, Instant.now().getEpochSecond()).stream().findFirst();
    }

    /** A late acknowledgement must never overwrite a newer recovery for the same export. */
    public boolean advanceDelivery(long owner, String id, String remaining) {
        if (remaining == null) {
            // Keep the continuation button valid while clearing the delivered text.
            return db.update("""
                    UPDATE OR REPLACE ai_recap_recovery SET unsent = NULL, retryable = 0, delivered = 1
                    WHERE owner = ? AND id = ? AND unsent IS NOT NULL
                    """,
                    owner, id) == 1;
        }
        byte[] plain = remaining.getBytes(StandardCharsets.UTF_8);
        try {
            return db.update("""
                    UPDATE ai_recap_recovery SET unsent = ?
                    WHERE owner = ? AND id = ? AND unsent IS NOT NULL AND expires_at > ?
                    """, seal(plain, "delivery:" + owner + ":" + id), owner, id, Instant.now().getEpochSecond()) == 1;
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    private String decryptText(byte[] ciphertext, String binding) {
        byte[] plain = open(ciphertext, binding);
        try {
            return new String(plain, StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    public java.util.Optional<Recovery> recovery(long owner, String id) {
        return db.query("""
                SELECT r.export_id, r.provider, r.revision, r.instruction, r.retryable, r.model_id,
                       r.input_budget, r.output_tokens, r.disable_thinking, r.effort
                FROM ai_recap_recovery r JOIN ai_exports e ON e.owner = r.owner AND e.id = r.export_id
                WHERE r.owner = ? AND r.id = ? AND r.expires_at > ?
                """, (rs, row) -> {
            byte[] plain = open(rs.getBytes(4), "recap:" + owner + ":" + id);
            try {
                return new Recovery(id, rs.getString(1), rs.getString(2), rs.getString(3),
                        new String(plain, java.nio.charset.StandardCharsets.UTF_8), rs.getBoolean(5),
                        new AiProviders.Model(rs.getString(6), rs.getInt(7), null, null,
                                rs.getInt(8), rs.getBoolean(9)).withEffort(rs.getString(10)));
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        }, owner, id, Instant.now().getEpochSecond()).stream().findFirst();
    }

    public void preserveContinuation(long owner, String id) {
        // Buttons issued before the delivered flag was introduced still identify the original answer.
        db.update("""
                UPDATE OR IGNORE ai_recap_recovery SET delivered=1
                WHERE owner=? AND id=? AND retryable=0 AND unsent IS NULL AND delivered=0
                """, owner, id);
    }

    public void forgetRecap(long owner, String id) {
        db.update("DELETE FROM ai_recap_recovery WHERE owner = ? AND id = ? AND delivered=0", owner, id);
    }

    @Scheduled(fixedDelay = 600_000)
    public void purgeExpired() {
        long now = Instant.now().getEpochSecond();
        db.update("DELETE FROM ai_keyboard_cleanup WHERE expires <= ?", now);
        db.update("DELETE FROM ai_shorter_questions WHERE expires_at <= ?", now);
        db.update("DELETE FROM ai_recap_recovery WHERE expires_at <= ?", now);
        db.update("DELETE FROM ai_exports WHERE expires_at <= ?", now);
        db.update("""
                DELETE FROM ai_export_offers WHERE expires_at <= ?
                AND NOT EXISTS (SELECT 1 FROM ai_exports WHERE ai_exports.id = ai_export_offers.id)
                """, now);
    }

    public byte[] seal(byte[] clear, String binding) {
        if (master == null) {
            throw new Unavailable();
        }
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        byte[] encrypted = crypt(Cipher.ENCRYPT_MODE, master, nonce, clear, binding);
        return ByteBuffer.allocate(1 + nonce.length + encrypted.length).put((byte) 1).put(nonce)
                .put(encrypted).array();
    }

    public byte[] open(byte[] sealed, String binding) {
        if (master == null || sealed.length < 29 || sealed[0] != 1) {
            throw new Unavailable();
        }
        byte[] nonce = Arrays.copyOfRange(sealed, 1, 13);
        byte[] body = Arrays.copyOfRange(sealed, 13, sealed.length);
        try {
            return crypt(Cipher.DECRYPT_MODE, master, nonce, body, binding);
        } catch (Unavailable ex) {
            if (previous == null) {
                throw ex;
            }
            return crypt(Cipher.DECRYPT_MODE, previous, nonce, body, binding);
        }
    }

    private static byte[] crypt(int mode, SecretKeySpec key, byte[] nonce, byte[] input, String binding) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(binding.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(input);
        } catch (GeneralSecurityException ex) {
            throw new Unavailable();
        }
    }

    public static class Unavailable extends RuntimeException { }

    public static final class SnapshotQuotaExceeded extends Unavailable { }
}
