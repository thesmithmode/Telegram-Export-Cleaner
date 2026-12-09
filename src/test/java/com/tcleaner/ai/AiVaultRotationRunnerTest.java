package com.tcleaner.ai;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AiVaultRotationRunnerTest {
    private final AiVault vault = mock(AiVault.class);
    private final AiVaultRotationRunner runner = new AiVaultRotationRunner(vault);

    @Test
    void skipsRotationWhenPreviousKeyIsNotConfigured() {
        when(vault.previousKeyConfigured()).thenReturn(false);

        runner.afterSingletonsInstantiated();

        verify(vault, never()).rotationConfigured();
        verify(vault, never()).rewrapStoredData();
    }

    @Test
    void refusesPreviousKeyThatCannotBeUsedForRotation() {
        when(vault.previousKeyConfigured()).thenReturn(true);
        when(vault.rotationConfigured()).thenReturn(false);

        assertThatThrownBy(runner::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("distinct valid current and previous keys");
        verify(vault, never()).rewrapStoredData();
    }

    @Test
    void rewrapsStoredDataWhenBothKeysAreReady() {
        when(vault.previousKeyConfigured()).thenReturn(true);
        when(vault.rotationConfigured()).thenReturn(true);
        when(vault.rewrapStoredData()).thenReturn(new AiVault.RotationResult(2, 3));

        runner.afterSingletonsInstantiated();

        verify(vault).rewrapStoredData();
    }
}
