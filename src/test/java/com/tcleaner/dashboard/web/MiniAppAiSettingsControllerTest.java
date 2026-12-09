package com.tcleaner.dashboard.web;

import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiValidationAdmission;
import com.tcleaner.ai.AiVault;
import com.tcleaner.dashboard.auth.telegram.MiniAppSettingsAuth;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
    void persistsOnlyAfterTheSelectedModelProbeSucceeds() {
        controller.models(TOKEN, new MiniAppAiSettingsController.KeyRequest("openrouter", KEY));
        var response = controller.probeAndSave(TOKEN,
                new MiniAppAiSettingsController.SaveRequest("openrouter", KEY, MODEL.id()));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(adapter).probeRecap(any(), eq(MODEL));
        verify(vault).saveProfile(eq(42L), eq("openrouter"), any(), eq(MODEL));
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
}
