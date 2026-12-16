package com.tcleaner.ai;

import com.tcleaner.bot.BotI18n;
import com.tcleaner.bot.BotI18nConfig;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.repository.BotUserRepository;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.nio.file.Path;
import java.util.Base64;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiExportControllerTest {
    @TempDir Path temp;
    private JdbcTemplate db;
    private AiVault vault;
    private BotUserUpserter users;
    private AiShorterExportService sources;
    private AiExportController controller;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("controller.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql")).execute(dataSource);
        db = new JdbcTemplate(dataSource);
        byte[] key = new byte[32];
        java.util.Arrays.fill(key, (byte) 3);
        vault = new AiVault(db, Base64.getEncoder().encodeToString(key), "");
        users = new BotUserUpserter(null) {
            @Override public Optional<String> getLanguage(long id) { return Optional.empty(); }
        };
        sources = new AiShorterExportService(db, new com.fasterxml.jackson.databind.ObjectMapper(), vault);
        controller = new AiExportController(vault, new BotI18n(new BotI18nConfig().botMessageSource()), users, sources);
    }

    @Test
    void rejectsDisabledInvalidOversizedAndInvalidShorterExportRequests() {
        var request = new AiExportController.OfferRequest(42, 9, 100);
        vault = new AiVault(db, "invalid", "");
        controller = new AiExportController(vault, new BotI18n(new BotI18nConfig().botMessageSource()), users, sources);
        assertThat(controller.offer(request).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        vault = new AiVault(db, Base64.getEncoder().encodeToString(new byte[32]), "");
        controller = new AiExportController(vault, new BotI18n(new BotI18nConfig().botMessageSource()), users, sources);
        assertThat(controller.offer(new AiExportController.OfferRequest(0, 9, 100)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(controller.offer(new AiExportController.OfferRequest(42, -1, 100)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(controller.offer(new AiExportController.OfferRequest(42, 9, 0)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(controller.offer(new AiExportController.OfferRequest(42, 9, AiVault.MAX_BYTES + 1)).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        var invalidShorter = new AiExportController.OfferRequest(42, 9, 100, "@fixture", 0, null,
                null, "7d", null, null, null, null, null, null, null);
        assertThat(controller.offer(invalidShorter).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void preparedOfferBindsOnlyToItsOwnerAndOneMessage() {
        var response = controller.offer(new AiExportController.OfferRequest(42, 0, 100));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        String id = response.getBody().get("id");
        assertThat(controller.bind(new AiExportController.BindRequest(43, id, 17)).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(controller.bind(new AiExportController.BindRequest(42, id, 17)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(controller.bind(new AiExportController.BindRequest(42, id, 17)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(controller.bind(new AiExportController.BindRequest(42, id, 18)).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(vault.offerSize(42, id, 17)).isEqualTo(100);
    }

    @Test
    void recapOfferAcceptsOnlyUtf8FilesStrictlyBelowOneMebibyte() {
        var maxAccepted = new AiExportController.OfferRequest(42, 91, AiVault.MAX_BYTES);
        var firstRejected = new AiExportController.OfferRequest(42, 92, AiVault.MAX_BYTES + 1L);

        assertThat(controller.offer(maxAccepted).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(controller.offer(firstRejected).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void createsShorterOfferAndReturnsRecoveryIdAndCallback() {
        var request = new AiExportController.OfferRequest(42, 9, 100, "@fixture", 5, 800, 91,
                null, "2026-01-01", "2026-02-01", "keywords", "excluded", true, "recovery-1", "export_0123456789abcdef");

        var response = controller.offer(request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        String offerId = response.getBody().get("callback").substring("ai:offer:".length());
        assertThat(response.getBody()).containsEntry("callback", "ai:offer:" + offerId)
                .containsEntry("recoveryId", "recovery-1");
        assertThat(controller.shorterExport(42, "offer")).isEmpty();
        assertThat(controller.shorterExport(42, offerId).orElseThrow().keywords()).isEqualTo("keywords");
    }

    @Test
    void mapsStorageFailureToUnavailableAndSupportsLegacyConstructor() {
        var invalidSources = new AiShorterExportService(db, new com.fasterxml.jackson.databind.ObjectMapper(), vault) {
            @Override public void record(long owner, String id, Metadata metadata) { throw new AiVault.Unavailable(); }
        };
        controller = new AiExportController(vault, new BotI18n(new BotI18nConfig().botMessageSource()), users, invalidSources);
        assertThat(controller.offer(new AiExportController.OfferRequest(42, 9, 100, "@fixture", null, null,
                null, null, null, null, null, null, null, null, null)).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(new AiExportController(vault, new BotI18n(new BotI18nConfig().botMessageSource()), users)
                .shorterExport(42, "offer")).isEmpty();
    }
    @Test
    void legacyControllerDoesNotPretendToStoreMetadata() {
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var legacy = new AiExportController(vault, i18n, users);
        var withSource = new AiExportController.OfferRequest(42, 9, 100, "@fixture", 5, null, null,
                null, null, null, null, null, null, null, "unrecognized-task-id");
        assertThat(legacy.offer(withSource).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        var offered = controller.offer(withSource);
        assertThat(offered.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(offered.getBody()).containsKey("recoveryId").doesNotContainValue("unrecognized-task-id");
    }


    @Test
    void scheduleMetadataIsOptionalAndOnlyForwardedForABoundDocument() {
        var flow = org.mockito.Mockito.mock(com.tcleaner.bot.BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "ai", flow);
        String id = vault.prepareOffer(42, 100);
        assertThat(controller.bind(new AiExportController.BindRequest(43, id, 17, 7L, "task", "file"))
                .getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        for (var incomplete : java.util.List.of(
                new AiExportController.BindRequest(42, id, 17),
                new AiExportController.BindRequest(42, id, 17, 7L, "task", null),
                new AiExportController.BindRequest(42, id, 17, 7L, "task", " "),
                new AiExportController.BindRequest(42, id, 17, 7L, "task", "a".repeat(1025)))) {
            assertThat(controller.bind(incomplete).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        org.mockito.Mockito.verifyNoInteractions(flow);
        assertThat(controller.bind(new AiExportController.BindRequest(42, id, 17, 7L, "task", "file"))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        org.mockito.Mockito.verify(flow).scheduleRecap(42, 7, "task", id, 17, "file");
    }
}
