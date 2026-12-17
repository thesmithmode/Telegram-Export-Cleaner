package com.tcleaner.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiVaultTest {
    @TempDir Path temp;
    private JdbcTemplate db;
    private DriverManagerDataSource dataSource;
    private String master;
    private AiVault vault;
    private static final byte[] FIXTURE = "synthetic bytes".getBytes(StandardCharsets.UTF_8);

    @BeforeEach
    void init() {
        dataSource = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("vault.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql")).execute(dataSource);
        db = new JdbcTemplate(dataSource);
        master = key();
        vault = new AiVault(db, master, "");
    }

    @Test
    void reasoningSurvivesDefaultChangesAndRecoveryWithoutChangingTheKey() {
        var model = new AiProviders.Model("gpt-6-luna", 1024, null, null).withEffort("high");
        vault.saveProfile(42, "openai", FIXTURE, model);
        var profile = vault.profiles(42).getFirst();
        assertThat(profile.effort()).isEqualTo("high");
        var key = profile.credential();
        assertThat(vault.useService(42, key.revision())).isTrue();
        assertThat(vault.setDefault(42, "openai", key.revision())).isTrue();
        var providers = new AiProviders(new ObjectMapper(), "", "");
        assertThat(providers.recapModel(vault.activeProfile(42).orElseThrow()).effort()).isEqualTo("high");
        String id = vault.rememberRecap(42, vault.register(42, FIXTURE), key, "question", true, model);
        assertThat(vault.recovery(42, id).orElseThrow().model()).isEqualTo(model);
        assertThat(vault.openKey(42, key)).isEqualTo(FIXTURE);
    }

    @Test
    void preparedOfferBindsOnceToTheOwnersDocumentEvenIfTheCallbackWinsTheRace() {
        assertThatThrownBy(() -> vault.prepareOffer(0, 100)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> vault.prepareOffer(42, 0)).isInstanceOf(AiVault.Unavailable.class);
        String id = vault.prepareOffer(42, 100);
        assertThatThrownBy(() -> vault.bindOffer(0, id, 11)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> vault.bindOffer(43, id, 11)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> vault.bindOffer(42, id, 0)).isInstanceOf(AiVault.Unavailable.class);
        assertThat(vault.matchesDocument(42, id, 0)).isFalse();
        vault.bindOffer(42, id, 17);
        vault.bindOffer(42, id, 17);
        assertThat(vault.matchesDocument(42, id, 17)).isTrue();
        assertThat(vault.matchesDocument(43, id, 17)).isFalse();
        assertThat(vault.matchesDocument(42, id, 18)).isFalse();
        assertThat(vault.offerSize(42, id, 17)).isEqualTo(100);
        assertThatThrownBy(() -> vault.bindOffer(42, id, 18)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> vault.offerSize(43, id, 17)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> vault.prepareOffer(42, 1_048_576)).isInstanceOf(AiVault.Unavailable.class);
    }

    @Test
    void repeatedOfferForSameDeliveredMessageReturnsTheOriginalCallbackId() {
        String first = vault.offer(42, 17, 100);
        assertThat(vault.offer(42, 17, 100)).isEqualTo(first);
        assertThat(vault.offer(43, 17, 100)).isNotEqualTo(first);
        assertThatThrownBy(() -> vault.offer(42, 17, 101)).isInstanceOf(AiVault.Unavailable.class);
        assertThat(vault.offerSize(42, first, 17)).isEqualTo(100);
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
    void rotationRequiresAnEnabledVaultAndDistinctValidPreviousKey() {
        assertThat(vault.enabled()).isTrue();
        assertThat(vault.previousKeyConfigured()).isFalse();
        assertThat(vault.rotationConfigured()).isFalse();
        assertThatThrownBy(vault::rewrapStoredData).isInstanceOf(AiVault.Unavailable.class);

        var sameKey = new AiVault(db, master, master);
        assertThat(sameKey.previousKeyConfigured()).isTrue();
        assertThat(sameKey.rotationConfigured()).isFalse();
        assertThatThrownBy(sameKey::rewrapStoredData).isInstanceOf(AiVault.Unavailable.class);

        var disabled = new AiVault(db, master, master, "false");
        assertThat(disabled.enabled()).isFalse();
        assertThat(disabled.previousKeyConfigured()).isTrue();
        assertThat(disabled.rotationConfigured()).isFalse();
        assertThatThrownBy(() -> new AiVault(db, master, "not-base64!")).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("AI_PREVIOUS_MASTER_KEY must be 32 random bytes encoded as Base64");
    }

    @Test
    void treatsNullPreviousKeyAsUnconfiguredAndHasNoProfileWithoutCredentials() {
        var noPrevious = new AiVault(db, master, null);
        assertThat(noPrevious.previousKeyConfigured()).isFalse();
        assertThat(noPrevious.rotationConfigured()).isFalse();
        assertThat(noPrevious.activeProfile(404)).isEmpty();
        assertThat(new AiVault(db, "invalid-base64!", "", "true").enabled()).isFalse();
        assertThatThrownBy(() -> new AiVault(db, master, "", "false").open(new byte[0], "binding"))
                .isInstanceOf(AiVault.Unavailable.class);
    }

    @Test
    void persistsSelectedOutputLimitAndUsesItForOpenRouterRecap() throws Exception {
        int outputLimit = 777;
        var requests = new java.util.ArrayList<HttpRequest>();
        var providers = new AiProviders(new ObjectMapper(), request -> {
            if (request.uri().getPath().endsWith("/key")) {
                return new AiProviders.Reply(200, "{\"data\":{}}".getBytes(StandardCharsets.UTF_8));
            }
            if (request.uri().getPath().endsWith("/models/user")) {
                return new AiProviders.Reply(200, ("{\"data\":[{\"id\":\"vendor/dynamic:free\","
                        + "\"context_length\":12345,\"architecture\":{\"input_modalities\":[\"text\"],"
                        + "\"output_modalities\":[\"text\"]},\"endpoints\":[\"/api/v1/chat/completions\"],"
                        + "\"top_provider\":{\"max_completion_tokens\":" + outputLimit + "}}]}")
                        .getBytes(StandardCharsets.UTF_8));
            }
            requests.add(request);
            return new AiProviders.Reply(200, "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"ok\"}}]}"
                    .getBytes(StandardCharsets.UTF_8));
        }, "", "");

        var selected = providers.get("openrouter").listTextModels(FIXTURE).stream()
                .filter(model -> model.id().equals("vendor/dynamic:free")).findFirst().orElseThrow();
        assertThat(selected.outputTokens()).isEqualTo(outputLimit);
        vault.saveProfile(42, "openrouter", FIXTURE, selected);
        var profile = vault.activeProfile(42).orElseThrow();
        var recapModel = providers.recapModel(profile);

        assertThat(recapModel.outputTokens()).isEqualTo(outputLimit);
        assertThat(providers.get("openrouter").generateRecap(FIXTURE, recapModel, "Summarize", "synthetic export"))
                .isEqualTo("ok");
        assertThat(requests).hasSize(1);
        assertThat(new ObjectMapper().readTree(body(requests.getFirst())).path("max_tokens").asInt())
                .isEqualTo(outputLimit);
    }

    @Test
    void keepsIndependentConnectionsAndExplicitDefault() {
        var model = new AiProviders.Model("fixture", 1024, null, null);
        assertThat(vault.saveConnection(42, "openai", null, FIXTURE, model)).isTrue();
        assertThat(vault.saveConnection(42, "openai", null, FIXTURE, model)).isFalse();
        assertThat(vault.saveConnection(42, "openrouter", null, FIXTURE, model)).isTrue();
        assertThat(vault.activeProfile(42).orElseThrow().credential().provider()).isEqualTo("openai");
        assertThat(vault.profiles(42)).hasSize(2);
        var other = vault.profiles(42).getLast().credential();
        assertThat(vault.setDefault(44, other.provider(), other.revision())).isFalse();
        assertThat(vault.setDefault(42, other.provider(), other.revision())).isTrue();
        assertThat(vault.activeProfile(42).orElseThrow().credential()).isEqualTo(other);
        assertThat(vault.delete(42, other.provider(), other.revision())).isTrue();
        assertThat(vault.activeProfile(42)).isEmpty();
        assertThat(vault.saveConnection(42, other.provider(), other.revision(), FIXTURE, model)).isFalse();
    }

    @Test
    void selectingServiceRouteDeletesOnlyTheMatchingDefaultProfile() {
        var model = new AiProviders.Model("fixture", 1024, null, null);
        assertThat(vault.saveConnection(42, "openai", null, FIXTURE, model)).isTrue();
        assertThat(vault.saveConnection(42, "openrouter", null, FIXTURE, model)).isTrue();
        var selected = vault.activeProfile(42).orElseThrow().credential();
        var connectionsBefore = vault.profiles(42);

        assertThat(vault.useService(0, selected.revision())).isFalse();
        assertThat(vault.useService(42, null)).isFalse();
        assertThat(vault.useService(44, selected.revision())).isFalse();
        assertThat(vault.useService(42, " ")).isFalse();
        assertThat(vault.useService(42, selected.revision())).isTrue();

        assertThat(vault.activeProfile(42)).isEmpty();
        assertThat(vault.profiles(42)).containsExactlyElementsOf(connectionsBefore);
        assertThat(vault.useService(42, selected.revision())).isFalse();
    }

    @Test
    void recapRecoveryIsEncryptedScopedAndSupersedesOldButtons() {
        var export = vault.register(42, FIXTURE);
        var credential = new AiVault.Credential("openai", "revision", true);
        var model = new AiProviders.Model("fixture", 1024, null, null);
        String old = vault.rememberRecap(42, export, credential, "first fixture question", true, model);
        String id = vault.rememberRecap(42, export, credential, "latest fixture question", false, model);
        assertThat(vault.recovery(41, id)).isEmpty();
        assertThat(vault.recovery(42, old)).isEmpty();
        assertThat(vault.recovery(42, id).orElseThrow().instruction()).isEqualTo("latest fixture question");
        byte[] ciphertext = db.queryForObject("SELECT instruction FROM ai_recap_recovery WHERE id = ?",
                byte[].class, id);
        assertThat(new String(ciphertext, StandardCharsets.ISO_8859_1)).doesNotContain("latest fixture question");
    }

    @Test
    void delayedTimeoutCannotReplaceAnUndeliveredAnswer() {
        String export = vault.register(42, FIXTURE);
        var credential = new AiVault.Credential("openai", "revision", true);
        var model = new AiProviders.Model("fixture", 1024, null, null);
        String id = vault.rememberRecap(42, export, credential, "new question", false, model, "paid answer");
        assertThatThrownBy(() -> vault.rememberRecap(42, export, credential, "old timeout", true, model))
                .isInstanceOf(AiVault.Unavailable.class);
        assertThat(vault.pendingDelivery(42, export)).contains(id);
        assertThat(vault.unsentAnswer(42, id)).contains("paid answer");
        assertThat(vault.recovery(42, id).orElseThrow().instruction()).isEqualTo("new question");
    }

    @Test
    void deliveryCheckpointsAreEncryptedAndCannotOverwriteNewerAnswers() {
        var export = vault.register(42, FIXTURE);
        var credential = new AiVault.Credential("openai", "revision", true);
        var model = new AiProviders.Model("fixture", 1024, null, null);
        String old = vault.rememberRecap(42, export, credential, "question", true, model, "first private tail");
        assertThat(vault.advanceDelivery(41, old, "foreign")).isFalse();
        assertThat(vault.advanceDelivery(42, old, "private tail")).isTrue();
        assertThat(vault.unsentAnswer(42, old)).contains("private tail");
        byte[] ciphertext = db.queryForObject("SELECT unsent FROM ai_recap_recovery WHERE id = ?", byte[].class, old);
        assertThat(new String(ciphertext, StandardCharsets.ISO_8859_1)).doesNotContain("private tail");
        String next = vault.rememberRecap(42, export, credential, "next", true, model, "new answer");
        assertThat(vault.advanceDelivery(42, old, "late")).isFalse();
        assertThat(vault.advanceDelivery(42, old, null)).isFalse();
        assertThat(vault.unsentAnswer(42, next)).contains("new answer");
        assertThat(vault.advanceDelivery(42, next, null)).isTrue();
        assertThat(vault.unsentAnswer(42, next)).isEmpty();
        assertThat(vault.recovery(42, next).orElseThrow().retryable()).isFalse();
        assertThat(vault.advanceDelivery(42, next, null)).isFalse();
    }

    @Test
    void pendingAnswerAndShorterQuestionAreScopedEncryptedRotatableAndExpiring() {
        var export = vault.register(42, FIXTURE);
        var credential = new AiVault.Credential("openai", "revision", true);
        var model = new AiProviders.Model("fixture", 1024, null, null);
        String id = vault.rememberRecap(42, export, credential, "first question", true, model, "private tail");
        vault.pinQuestion(42, id);
        vault.pinQuestion(42, id);
        assertThatThrownBy(() -> vault.pinQuestion(41, id)).isInstanceOf(AiVault.Unavailable.class);
        assertThat(vault.shorterQuestion(41, id)).isEmpty();
        assertThat(vault.unsentAnswer(41, id)).isEmpty();
        byte[] ciphertext = db.queryForObject("SELECT unsent FROM ai_recap_recovery WHERE id = ?", byte[].class, id);
        assertThat(new String(ciphertext, StandardCharsets.ISO_8859_1)).doesNotContain("private tail");
        var next = key();
        assertThat(new AiVault(db, next, master).rewrapStoredData().snapshotsRewrapped()).isEqualTo(4);
        var after = new AiVault(db, next, "");
        assertThat(after.unsentAnswer(42, id)).contains("private tail");
        after.forgetRecap(42, id);
        assertThat(after.unsentAnswer(42, id)).isEmpty();
        assertThat(after.shorterQuestion(42, id)).contains("first question");
        db.update("UPDATE ai_shorter_questions SET expires_at = 0");
        assertThat(after.shorterQuestion(42, id)).isEmpty();
        after.purgeExpired();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_shorter_questions", Integer.class)).isZero();
    }

    @Test
    void shorterExportSourceIsOwnerScopedAndSurvivesRotation() {
        var sources = new AiShorterExportService(db, new ObjectMapper(), vault);
        var id = vault.offer(42, 17, 100);
        var source = new AiShorterExportService.Metadata("@fixture_channel", 5, 0, 0, "7d",
                "2026-01-01T00:00:00Z", "2026-01-08T00:00:00Z", "fixture", "exclude", true, null);
        sources.record(42, id, source);
        assertThat(sources.lookup(41, id)).isEmpty();
        assertThat(sources.lookup(42, id).orElseThrow().topicId()).isEqualTo(5);
        var next = key();
        var rotated = new AiVault(db, next, master);
        assertThat(rotated.rewrapStoredData().snapshotsRewrapped()).isEqualTo(1);
        var after = new AiShorterExportService(db, new ObjectMapper(), new AiVault(db, next, ""));
        assertThat(after.lookup(42, id).orElseThrow().keywords()).isEqualTo("fixture");
        assertThat(after.lookup(42, id).orElseThrow().preserveLinks()).isTrue();
    }

    @Test
    void expiredSnapshotsCannotCreateRecapRecovery() {
        var id = vault.register(42, FIXTURE);
        db.update("UPDATE ai_exports SET expires_at = 0 WHERE id = ?", id);
        var credential = new AiVault.Credential("zai", "revision", true);
        var model = new AiProviders.Model("fixture", 1024, null, null, 64, true);
        assertThatThrownBy(() -> vault.rememberRecap(42, id, credential, "fixture", true, model))
                .isInstanceOf(AiVault.Unavailable.class);
    }

    @Test
    void rotationAbortsIfAnyPendingRecapOrCredentialCannotBeUpdated() {
        vault.save(42, "openai", FIXTURE, true);
        String export = vault.register(42, FIXTURE);
        var credential = vault.credentials(42).getFirst();
        var id = vault.rememberRecap(42, export, credential, "fixture question", true,
                new AiProviders.Model("fixture", 4096, null, null, 64, true));
        var rotated = new AiVault(db,key(),master);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        for (String table : java.util.List.of("ai_credentials","ai_exports","ai_recap_recovery")) {
            db.execute("CREATE TRIGGER skip_write BEFORE UPDATE ON " + table + " BEGIN SELECT RAISE(IGNORE); END");
            try {
                assertThatThrownBy(() -> tx.execute(status -> rotated.rewrapStoredData()))
                        .isInstanceOf(AiVault.Unavailable.class);
            } finally {
                db.execute("DROP TRIGGER skip_write");
            }
            assertThat(vault.openKey(42,credential)).isEqualTo(FIXTURE);
            assertThat(vault.export(42,export)).isEqualTo(FIXTURE);
            assertThat(vault.recovery(42,id).orElseThrow().instruction()).isEqualTo("fixture question");
        }
    }

    @Test
    void rotationPreservesRecoveryAndDoesNotRewrapItTwice() {
        var export = vault.register(42, FIXTURE);
        var model = new AiProviders.Model("flash-fixture", 4096, null, null, 64, true);
        var id = vault.rememberRecap(42, export, new AiVault.Credential("zai", "revision", true),
                "fixture question", true, model);
        var next = key();
        var rotated = new AiVault(db, next, master);
        assertThat(rotated.rewrapStoredData().snapshotsRewrapped()).isEqualTo(2);
        assertThat(rotated.rewrapStoredData().totalRewrapped()).isZero();
        var after = new AiVault(db, next, "");
        assertThat(after.recovery(42, id).orElseThrow().model()).isEqualTo(model);
        assertThat(after.recovery(42, id).orElseThrow().instruction()).isEqualTo("fixture question");
    }

    @Test
    void legacyProfilesRetainCatalogOutputLimit() {
        vault.save(43, "openai", FIXTURE, true);
        db.update("""
                INSERT INTO ai_recap_profiles(owner, provider, revision, model_id, input_budget)
                SELECT owner, provider, revision, 'gpt-5', 64_000 FROM ai_credentials
                WHERE owner = ? AND provider = 'openai'
                """, 43);

        var profile = vault.activeProfile(43).orElseThrow();
        var providers = new AiProviders(new ObjectMapper(), request -> {
            throw new AssertionError("legacy profile reconstruction should not send a request");
        }, "", "");

        assertThat(providers.recapModel(profile).outputTokens()).isEqualTo(8_192);
    }

    @Test
    void rotationRewrapsCredentialsAndSnapshotsAndCanBeRerun() {
        vault.save(1, "openai", FIXTURE, true);
        var credential = vault.credentials(1).getFirst();
        String exportId = vault.register(1, FIXTURE);
        byte[] oldCredential = db.queryForObject("SELECT secret FROM ai_credentials WHERE owner = 1", byte[].class);
        byte[] oldSnapshot = db.queryForObject("SELECT content FROM ai_exports WHERE id = ?", byte[].class, exportId);

        String nextKey = key();
        AiVault rotating = new AiVault(db, nextKey, master);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        AiVault.RotationResult result = tx.execute(status -> rotating.rewrapStoredData());

        assertThat(result).isEqualTo(new AiVault.RotationResult(1, 1));
        byte[] newCredential = db.queryForObject("SELECT secret FROM ai_credentials WHERE owner = 1", byte[].class);
        byte[] newSnapshot = db.queryForObject("SELECT content FROM ai_exports WHERE id = ?", byte[].class, exportId);
        assertThat(newCredential).isNotEqualTo(oldCredential);
        assertThat(newSnapshot).isNotEqualTo(oldSnapshot);
        assertThat(rotating.openKey(1, credential)).isEqualTo(FIXTURE);
        assertThat(rotating.export(1, exportId)).isEqualTo(FIXTURE);
        AiVault newOnly = new AiVault(db, nextKey, "");
        assertThat(newOnly.openKey(1, credential)).isEqualTo(FIXTURE);
        assertThat(newOnly.export(1, exportId)).isEqualTo(FIXTURE);
        AiVault oldOnly = new AiVault(db, master, "");
        assertThatThrownBy(() -> oldOnly.openKey(1, credential))
                .isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> oldOnly.export(1, exportId))
                .isInstanceOf(AiVault.Unavailable.class);

        AiVault.RotationResult repeated = tx.execute(status -> rotating.rewrapStoredData());
        assertThat(repeated).isEqualTo(new AiVault.RotationResult(0, 0));
    }

    @Test
    void badSnapshotRollsBackEveryEarlierCredentialAndSnapshotRewrite() {
        vault.save(1, "openai", FIXTURE, true);
        String exportId = vault.register(1, FIXTURE);
        byte[] oldCredential = db.queryForObject("SELECT secret FROM ai_credentials WHERE owner = 1", byte[].class);
        byte[] oldSnapshot = db.queryForObject("SELECT content FROM ai_exports WHERE id = ?", byte[].class, exportId);
        byte[] invalid = new byte[32];
        db.update("INSERT INTO ai_exports(id, owner, expires_at, byte_count, content) VALUES (?, ?, ?, ?, ?)",
                "invalid", 1, Instant.now().plusSeconds(120).getEpochSecond(), FIXTURE.length, invalid);

        AiVault rotating = new AiVault(db, key(), master);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        assertThatThrownBy(() -> tx.execute(status -> rotating.rewrapStoredData()))
                .isInstanceOf(AiVault.Unavailable.class);

        assertThat(db.queryForObject("SELECT secret FROM ai_credentials WHERE owner = 1", byte[].class))
                .isEqualTo(oldCredential);
        assertThat(db.queryForObject("SELECT content FROM ai_exports WHERE id = ?", byte[].class, exportId))
                .isEqualTo(oldSnapshot);
        assertThat(vault.openKey(1, vault.credentials(1).getFirst())).isEqualTo(FIXTURE);
        assertThat(vault.export(1, exportId)).isEqualTo(FIXTURE);
    }

    @Test
    void rotationRejectsShortAndUnknownVersionCiphertexts() {
        for (byte[] malformed : new byte[][]{new byte[4], new byte[32]}) {
            vault.save(1, "openai", FIXTURE, true);
            if (malformed != null && malformed.length == 32) {
                malformed[0] = 2;
            }
            db.update("UPDATE ai_credentials SET secret = ? WHERE owner = 1", malformed);

            var rotating = new AiVault(db, key(), master);
            assertThatThrownBy(rotating::rewrapStoredData).isInstanceOf(AiVault.Unavailable.class);
            db.update("DELETE FROM ai_credentials WHERE owner = 1");
        }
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
                256L * 1024 * 1024, modified);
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

    private static byte[] body(HttpRequest request) throws Exception {
        var publisher = request.bodyPublisher().orElseThrow();
        var bytes = new java.io.ByteArrayOutputStream();
        var done = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        publisher.subscribe(new Flow.Subscriber<ByteBuffer>() {
            private Flow.Subscription subscription;
            @Override public void onSubscribe(Flow.Subscription value) {
                subscription = value;
                value.request(Long.MAX_VALUE);
            }
            @Override public void onNext(ByteBuffer item) {
                byte[] chunk = new byte[item.remaining()];
                item.get(chunk);
                bytes.writeBytes(chunk);
            }
            @Override public void onError(Throwable error) {
                failure.set(error);
                done.countDown();
            }
            @Override public void onComplete() { done.countDown(); }
        });
        if (!done.await(5, TimeUnit.SECONDS)) throw new AssertionError("request body timed out");
        if (failure.get() != null) throw new AssertionError("request body failed", failure.get());
        return bytes.toByteArray();
    }

    @Test
    void siblingKeysKeepNamesAndDefaultAcrossReplacementAndRotation() {
        var model = new AiProviders.Model("fixture", 1024, null, null);
        assertThat(vault.saveConnection(42, "openai", null, FIXTURE, model)).isTrue();
        assertThat(vault.saveConnection(42, "openai", null, new byte[]{2}, model)).isTrue();
        var first = vault.connections(42).getFirst();
        var second = vault.connections(42).getLast();
        assertThat(vault.rename(43, second.credential().revision(), "work")).isFalse();
        assertThat(vault.rename(42, second.credential().revision(), "work")).isTrue();
        assertThat(vault.updateProfile(42, "openai", second.credential().revision(), new byte[]{3}, model)).isTrue();
        assertThat(vault.activeProfile(42).orElseThrow().credential()).isEqualTo(first.credential());
        assertThat(vault.namedProfile(43, second.id())).isEmpty();
        var selected = vault.namedProfile(42, second.id()).orElseThrow();
        assertThat(vault.openKey(42, selected.credential())).containsExactly(3);
        assertThat(vault.connections(42).getLast().label()).isEqualTo("work");
        assertThat(new AiVault(db, key(), master).rewrapStoredData().credentialsRewrapped()).isEqualTo(2);
    }

    @Test
    void invalidNamesAndDuplicateSecretsDoNotModifyConnections() {
        var model = new AiProviders.Model("fixture", 1024, null, null);
        assertThat(vault.saveConnection(42, "openai", null, FIXTURE, model)).isTrue();
        var key = vault.connections(42).getFirst();
        assertThat(vault.saveConnection(42, "openai", null, FIXTURE, model)).isFalse();
        for (String invalid : java.util.Arrays.asList(null, " ", "z".repeat(33),
                "sk-proj-" + "x".repeat(55), "two\nlines", "hidden\u200bcharacter")) {
            assertThat(vault.rename(42, key.credential().revision(), invalid)).isFalse();
        }
        assertThat(vault.connections(42)).containsExactly(key);
        assertThat(vault.rename(42, key.credential().revision(), " Personal ")).isTrue();
        assertThat(vault.connections(42).getFirst().label()).isEqualTo("Personal");
    }

    @Test
    void fullConnectionListStillAllowsRotationOfAnExistingKey() {
        var model = new AiProviders.Model("fixture", 1024, null, null);
        for (byte i = 1; i <= 19; i++) {
            assertThat(vault.saveConnection(42, "openai", null, new byte[]{i}, model)).isTrue();
        }
        assertThat(vault.saveConnection(42, "openai", null, new byte[]{20}, model)).isFalse();
        var key = vault.connections(42).getFirst();
        assertThat(vault.saveConnection(42, "openai", key.credential().revision(), new byte[]{20}, model)).isTrue();
        assertThat(vault.saveConnection(42, "openai", key.credential().revision(), new byte[]{21}, model)).isFalse();
        assertThat(vault.connections(42)).hasSize(19);
        assertThat(vault.openKey(42, vault.namedProfile(42, key.id()).orElseThrow().credential())).containsExactly(20);
    }
}
