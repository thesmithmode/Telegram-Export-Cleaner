package com.tcleaner.dashboard.web;

import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiValidationAdmission;
import com.tcleaner.ai.AiVault;
import com.tcleaner.dashboard.auth.telegram.MiniAppSettingsAuth;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class MiniAppAiSettingsControllerTest {
    private static final String TOKEN = "A".repeat(43);
    private static final String KEY = "sk-or-v1-synthetic_openrouter_key_0123456789";
    private static final AiProviders.Model MODEL = new AiProviders.Model(
            "openrouter/free", 24_576, BigDecimal.ZERO, BigDecimal.ZERO);

    private MiniAppSettingsAuth auth;
    private AiVault vault;
    private AiProviders providers;
    private AiProviders.Adapter adapter;
    private AiValidationAdmission admission;
    private MiniAppAiSettingsController controller;

    @BeforeEach
    void setUp() {
        auth = mock(MiniAppSettingsAuth.class);
        vault = mock(AiVault.class);
        providers = mock(AiProviders.class);
        adapter = mock(AiProviders.Adapter.class);
        admission = mock(AiValidationAdmission.class);
        when(vault.enabled()).thenReturn(true);
        when(auth.owner(TOKEN)).thenReturn(42L);
        when(providers.get("openrouter")).thenReturn(adapter);
        when(adapter.id()).thenReturn("openrouter");
        when(adapter.listTextModels(any())).thenReturn(List.of(MODEL));
        when(admission.acquire(42L, "openrouter")).thenReturn(
                new AiValidationAdmission.Decision(AiValidationAdmission.Status.ADMITTED, () -> { }));
        controller = new MiniAppAiSettingsController(auth, vault, providers, admission);
    }

    @Test
    void listsCurrentKeyModelsUnderTheSignedTelegramOwnerAndAdmissionLease() {
        var models = controller.models(TOKEN, new MiniAppAiSettingsController.KeyRequest("openrouter", KEY));

        assertThat(models).containsExactly(new MiniAppAiSettingsController.ModelView(
                "openrouter/free", "0", "0", true, true));
        verify(admission).acquire(42L, "openrouter");
        verify(adapter).listTextModels(any());
    }

    @Test
    void marksUnknownModelPricingAsNotKnown() {
        var unpriced = new AiProviders.Model("openrouter/unpriced", 8_000, null, null);
        when(adapter.listTextModels(any())).thenReturn(List.of(unpriced));

        var models = controller.models(TOKEN, new MiniAppAiSettingsController.KeyRequest("openrouter", KEY));

        assertThat(models).containsExactly(new MiniAppAiSettingsController.ModelView(
                "openrouter/unpriced", null, null, false, false));
    }

    @Test
    void rendersEachCombinationOfKnownPricesAndFreeModels() {
        when(adapter.listTextModels(any())).thenReturn(List.of(
                new AiProviders.Model("free", 8000, BigDecimal.ZERO, BigDecimal.ZERO),
                new AiProviders.Model("paid", 8000, BigDecimal.ONE, BigDecimal.TEN),
                new AiProviders.Model("input-only", 8000, BigDecimal.ONE, null),
                new AiProviders.Model("output-only", 8000, null, BigDecimal.TEN)));

        assertThat(controller.models(TOKEN, new MiniAppAiSettingsController.KeyRequest("openrouter", KEY)))
                .containsExactly(
                        new MiniAppAiSettingsController.ModelView("free", "0", "0", true, true),
                        new MiniAppAiSettingsController.ModelView("paid", "1", "10", false, true),
                        new MiniAppAiSettingsController.ModelView("input-only", "1", null, false, false),
                        new MiniAppAiSettingsController.ModelView("output-only", null, "10", false, false));
    }

    @Test
    void exchangesValidInitDataAndMapsProviderStatusMetadata() {
        when(auth.exchange("signed-init-data")).thenReturn("session-token");
        assertThat(controller.exchange(new MiniAppAiSettingsController.ExchangeRequest("signed-init-data")))
                .isEqualTo(new MiniAppAiSettingsController.ExchangeResponse("session-token", 300));

        var response = controller.providerFailure(providerFailure(AiProviders.Error.QUOTA, 429, "1302"));
        assertThat(response.getStatusCode().value()).isEqualTo(429);
        assertThat(response.getBody()).containsEntry("providerStatus", "429")
                .containsEntry("providerCode", "1302");
        assertThat(controller.providerFailure(providerFailure(AiProviders.Error.RESPONSE, 502, "private secret!")).getBody())
                .containsEntry("providerStatus", "502").doesNotContainKey("providerCode");
        assertThat(controller.providerFailure(providerFailure(AiProviders.Error.RESPONSE, 502, null)).getBody())
                .containsEntry("providerStatus", "502").doesNotContainKey("providerCode");
    }

    @Test
    void persistsOnlyAfterTheSelectedModelProbeSucceeds() {
        var tiny = new AiProviders.Model("vendor/tiny", 8115, BigDecimal.ZERO, BigDecimal.ZERO, 77, false);
        when(adapter.listTextModels(any())).thenReturn(List.of(tiny));
        controller.models(TOKEN, new MiniAppAiSettingsController.KeyRequest("openrouter", KEY));
        var response = controller.probeAndSave(TOKEN,
                new MiniAppAiSettingsController.SaveRequest("openrouter", KEY, tiny.id()));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(adapter).probeRecap(any(), eq(tiny));
        verify(vault).saveProfile(eq(42L), eq("openrouter"), any(), eq(tiny));
    }

    @Test
    void keepsTheExistingCredentialUntouchedWhenProbeFails() {
        controller.models(TOKEN, new MiniAppAiSettingsController.KeyRequest("openrouter", KEY));
        doThrow(new AiProviders.Failure(AiProviders.Error.AUTH)).when(adapter).probeRecap(any(), eq(MODEL));

        assertThatThrownBy(() -> controller.probeAndSave(TOKEN,
                new MiniAppAiSettingsController.SaveRequest("openrouter", KEY, MODEL.id())))
                .isInstanceOf(AiProviders.Failure.class);
        verify(vault, never()).saveProfile(anyLong(), anyString(), any(), any());
    }

    @Test
    void doesNotReuseTheCatalogForAnotherCandidateKey() {
        controller.models(TOKEN, new MiniAppAiSettingsController.KeyRequest("openrouter", KEY));

        assertThatThrownBy(() -> controller.probeAndSave(TOKEN,
                new MiniAppAiSettingsController.SaveRequest("openrouter", KEY + "different", MODEL.id())))
                .isInstanceOf(RuntimeException.class)
                .hasMessage(null);
        verify(adapter, never()).probeRecap(any(), any());
        verify(vault, never()).saveProfile(anyLong(), anyString(), any(), any());
    }

    @Test
    void rejectsAnotherOwnerOrInvalidProviderWithoutProviderCalls() {
        when(auth.owner(TOKEN)).thenThrow(new MiniAppSettingsAuth.Unauthorized());
        assertThatThrownBy(() -> controller.models(TOKEN,
                new MiniAppAiSettingsController.KeyRequest("openrouter", KEY)))
                .isInstanceOf(MiniAppSettingsAuth.Unauthorized.class);
        verify(providers, never()).get(anyString());
    }

    @Test
    void deletesOnlyTheSignedOwnersRetiredCredentialRevision() {
        String revision = "123e4567-e89b-12d3-a456-426614174000";
        when(vault.delete(42L, "retired", revision)).thenReturn(true);

        var response = controller.delete(TOKEN,
                new MiniAppAiSettingsController.DeleteRequest("retired", revision));

        assertThat(response.getStatusCode().value()).isEqualTo(204);
        verify(vault).delete(42L, "retired", revision);
    }

    @Test
    void returnsOnlySupportedProvidersAndOwnerScopedSettings() {
        var supported = mock(AiProviders.Adapter.class);
        var unsupported = mock(AiProviders.Adapter.class);
        when(supported.id()).thenReturn("openrouter");
        when(supported.label()).thenReturn("OpenRouter");
        when(unsupported.id()).thenReturn("custom");
        when(providers.adapters()).thenReturn(List.of(supported, unsupported));

        assertThat(controller.providers(TOKEN)).containsExactly(
                new MiniAppAiSettingsController.ProviderView("openrouter", "OpenRouter"));
        controller.settings(TOKEN);
        verify(vault).activeProfile(42L);
        verify(vault).credentials(42L);
        verify(vault, never()).credentials(0L);
    }

    @Test
    void mapsMissingCatalogAndUnknownModelToSafeClientErrors() {
        var expired = controller.expiredCatalog();
        assertThat(expired.getStatusCode().value()).isEqualTo(409);
        assertThat(expired.getBody()).containsEntry("error", "catalog_expired");

        controller.models(TOKEN, new MiniAppAiSettingsController.KeyRequest("openrouter", KEY));
        assertThatThrownBy(() -> controller.probeAndSave(TOKEN,
                new MiniAppAiSettingsController.SaveRequest("openrouter", KEY, "not-in-catalog")))
                .isInstanceOf(RuntimeException.class);
        var invalid = controller.invalidRequest();
        assertThat(invalid.getStatusCode().value()).isEqualTo(400);
        assertThat(invalid.getBody()).containsEntry("error", "invalid_request");
        verify(adapter, never()).probeRecap(any(), any());
    }

    @Test
    void rejectsUnsupportedProviderMalformedKeyAndInvalidDeleteWithoutCallingVault() {
        assertThatThrownBy(() -> controller.models(TOKEN,
                new MiniAppAiSettingsController.KeyRequest("custom", KEY)))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> controller.models(TOKEN,
                new MiniAppAiSettingsController.KeyRequest("openrouter", "bad")))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> controller.delete(TOKEN,
                new MiniAppAiSettingsController.DeleteRequest("openrouter", "bad-revision")))
                .isInstanceOf(RuntimeException.class);
        verify(vault, never()).delete(anyLong(), anyString(), anyString());
        verify(providers, never()).get("custom");
    }

    @Test
    void rejectsNullRequestsAndOverlongModelIds() {
        assertThatThrownBy(() -> controller.exchange(null)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> controller.models(TOKEN, null)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> controller.probeAndSave(TOKEN, null)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> controller.probeAndSave(TOKEN,
                new MiniAppAiSettingsController.SaveRequest("openrouter", KEY, "x".repeat(201))))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> controller.delete(TOKEN, null)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void validatesModelIdAndDeleteFieldsIndependently() {
        assertThatThrownBy(() -> controller.probeAndSave(TOKEN,
                new MiniAppAiSettingsController.SaveRequest("openrouter", KEY, null)))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> controller.delete(TOKEN,
                new MiniAppAiSettingsController.DeleteRequest(null, "123e4567-e89b-12d3-a456-426614174000")))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> controller.delete(TOKEN,
                new MiniAppAiSettingsController.DeleteRequest("OPENROUTER", "123e4567-e89b-12d3-a456-426614174000")))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> controller.delete(TOKEN,
                new MiniAppAiSettingsController.DeleteRequest("openrouter", null)))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> controller.delete(TOKEN,
                new MiniAppAiSettingsController.DeleteRequest("openrouter", "123e4567-e89b-12d3-a456-42661417400Z")))
                .isInstanceOf(RuntimeException.class);
        verify(vault, never()).delete(anyLong(), anyString(), anyString());
    }

    @Test
    void enforcesKeyByteLengthProviderAndAsciiBeforeCatalogAdmission() {
        assertThatThrownBy(() -> controller.models(TOKEN,
                new MiniAppAiSettingsController.KeyRequest("openrouter", null))).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> controller.models(TOKEN,
                new MiniAppAiSettingsController.KeyRequest("openrouter", KEY + "é"))).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> controller.models(TOKEN,
                new MiniAppAiSettingsController.KeyRequest("openrouter", "a".repeat(513)))).isInstanceOf(RuntimeException.class);
        verify(admission, never()).acquire(anyLong(), anyString());
    }

    @Test
    void translatesAdmissionDecisionsAndDisabledVaultIntoSafeErrors() {
        when(admission.acquire(42L, "openrouter")).thenReturn(
                new AiValidationAdmission.Decision(AiValidationAdmission.Status.WAIT, null));
        assertThatThrownBy(() -> controller.models(TOKEN,
                new MiniAppAiSettingsController.KeyRequest("openrouter", KEY)))
                .isInstanceOf(RuntimeException.class);

        when(admission.acquire(42L, "openrouter")).thenReturn(
                new AiValidationAdmission.Decision(AiValidationAdmission.Status.UNAVAILABLE, null));
        assertThatThrownBy(() -> controller.models(TOKEN,
                new MiniAppAiSettingsController.KeyRequest("openrouter", KEY)))
                .isInstanceOf(MiniAppSettingsAuth.Unavailable.class);
        verify(adapter, never()).listTextModels(any());

        when(vault.enabled()).thenReturn(false);
        assertThatThrownBy(() -> controller.settings(TOKEN))
                .isInstanceOf(MiniAppSettingsAuth.Unavailable.class);
    }

    @Test
    void mapsProviderFailuresWithoutLeakingUnsafeProviderCodes() {
        var authError = controller.providerFailure(new AiProviders.Failure(AiProviders.Error.AUTH));
        var policy = controller.providerFailure(new AiProviders.Failure(AiProviders.Error.POLICY));
        assertThat(policy.getStatusCode().value()).isEqualTo(403);
        assertThat(policy.getBody()).containsEntry("error", "policy");
        var quota = controller.providerFailure(new AiProviders.Failure(AiProviders.Error.QUOTA));
        var model = controller.providerFailure(new AiProviders.Failure(AiProviders.Error.MODEL));
        var network = controller.providerFailure(new AiProviders.Failure(AiProviders.Error.NETWORK));
        var response = controller.providerFailure(new AiProviders.Failure(AiProviders.Error.RESPONSE));
        var context = controller.providerFailure(new AiProviders.Failure(AiProviders.Error.CONTEXT));
        assertThat(authError.getStatusCode().value()).isEqualTo(401);
        assertThat(quota.getStatusCode().value()).isEqualTo(429);
        assertThat(model.getStatusCode().value()).isEqualTo(400);
        assertThat(network.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getStatusCode().value()).isEqualTo(502);
        assertThat(context.getStatusCode().value()).isEqualTo(400);
        assertThat(authError.getBody()).containsEntry("error", "auth");
        assertThat(controller.unauthorized().getStatusCode().value()).isEqualTo(401);
        assertThat(controller.unavailable().getStatusCode().value()).isEqualTo(503);
    }

    @Test
    void returnsNotFoundWhenRequestedCredentialRevisionIsNoLongerPresent() {
        String revision = "123e4567-e89b-12d3-a456-426614174000";
        when(vault.delete(42L, "openrouter", revision)).thenReturn(false);

        var response = controller.delete(TOKEN,
                new MiniAppAiSettingsController.DeleteRequest("openrouter", revision));

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        verify(vault).delete(42L, "openrouter", revision);
    }

    @Test
    void changesSavedModelOnlyAfterProbeAndRejectsStaleOrForeignRevisions(
            @TempDir Path temp) throws Exception {
        var ds = new DriverManagerDataSource(
                "jdbc:sqlite:" + temp.resolve("saved.db"));
        new ResourceDatabasePopulator(
                new ClassPathResource("db/changelog/ai-analysis.sql")).execute(ds);
        var savedVault = new AiVault(new JdbcTemplate(ds),
                Base64.getEncoder().encodeToString(new byte[32]), "");
        var old = new AiProviders.Model("test/old", 8000, null, null);
        byte[] key = KEY.getBytes(StandardCharsets.US_ASCII);
        savedVault.saveProfile(42L, "openrouter", key, old);
        savedVault.saveProfile(43L, "openrouter", key, old);
        var revision = savedVault.activeProfile(42L).orElseThrow().credential().revision();
        var foreign = savedVault.activeProfile(43L).orElseThrow().credential().revision();
        var web = MockMvcBuilders.standaloneSetup(
                new MiniAppAiSettingsController(auth, savedVault, providers, admission)).build();

        assertThat(savedRequest(web, "models", "bad-revision", "").getStatus()).isEqualTo(400);
        assertThat(savedRequest(web, "models", foreign, "").getStatus()).isEqualTo(409);
        verify(adapter, never()).listTextModels(any());
        var models = savedRequest(web, "models", revision, "");
        assertThat(models.getStatus()).isEqualTo(200);
        assertThat(models.getContentAsString()).contains(MODEL.id()).doesNotContain(KEY);

        var modelField = ",\"modelId\":\"" + MODEL.id() + "\"";
        doThrow(new AiProviders.Failure(AiProviders.Error.MODEL)).doNothing()
                .when(adapter).probeRecap(any(), eq(MODEL));
        assertThat(savedRequest(web, "save", revision, modelField).getStatus()).isEqualTo(400);
        assertThat(savedVault.activeProfile(42L).orElseThrow().modelId()).isEqualTo(old.id());

        assertThat(savedRequest(web, "save", revision, modelField).getStatus()).isEqualTo(200);
        var updated = savedVault.activeProfile(42L).orElseThrow();
        assertThat(updated.modelId()).isEqualTo(MODEL.id());
        assertThat(updated.credential().revision()).isNotEqualTo(revision);
        assertThat(savedVault.openKey(42L, updated.credential())).isEqualTo(key);
        assertThat(savedRequest(web, "save", revision, modelField).getStatus()).isEqualTo(409);
        assertThat(savedVault.activeProfile(43L).orElseThrow().modelId()).isEqualTo(old.id());

        String updatedRevision = updated.credential().revision();
        assertThat(savedRequest(web, "models", updatedRevision, "").getStatus()).isEqualTo(200);
        doAnswer(call -> {
            savedVault.saveProfile(42L, "openrouter", key, old);
            return null;
        }).when(adapter).probeRecap(any(), eq(MODEL));
        var conflict = savedRequest(web, "save", updatedRevision, modelField);
        assertThat(conflict.getStatus()).isEqualTo(409);
        assertThat(conflict.getContentAsString()).contains("credential_changed");
        assertThat(savedVault.activeProfile(42L).orElseThrow().modelId()).isEqualTo(old.id());
    }

    private static MockHttpServletResponse savedRequest(
            MockMvc web, String path, String revision, String fields)
            throws Exception {
        return web.perform(post("/dashboard/mini-app/api/ai/" + path)
                .header("X-Mini-App-Session", TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"provider\":\"openrouter\",\"key\":\"\",\"revision\":\"" + revision + "\"" + fields + "}"))
                .andReturn().getResponse();
    }

    private static AiProviders.Failure providerFailure(AiProviders.Error error, int status, String code) {
        try {
            var constructor = AiProviders.Failure.class.getDeclaredConstructor(
                    AiProviders.Error.class, int.class, String.class);
            constructor.setAccessible(true);
            return constructor.newInstance(error, status, code);
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
    }
}
