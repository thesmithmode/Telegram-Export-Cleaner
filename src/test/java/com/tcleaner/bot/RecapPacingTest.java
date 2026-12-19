package com.tcleaner.bot;

import com.tcleaner.ai.AiProviders;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecapPacingTest {
    @Test
    void customOutputIsIncludedInTokenPacing() {
        var gate = new RecapPacing(60, 60_000);
        gate.account(0, 1000, "List names");
        assertThat(gate.admit(7143)).isFalse();
        assertThat(gate.admit(7144)).isTrue();
    }

    @Test
    void pacingAccountsForCountsOutputAndSharedProviderCooldown() {
        var gate = new RecapPacing(60, 600_000);
        assertThat(gate.admit(0)).isTrue();
        assertThat(gate.admit(1999)).isFalse();
        assertThat(gate.admit(2000)).isTrue();
        gate.account(2000, 98_464, "List names");
        assertThat(gate.admit(11999)).isFalse();
        assertThat(gate.admit(12000)).isTrue();
        gate.failed(13000, AiProviders.Error.OVERLOAD);
        assertThat(gate.admit(27999)).isFalse();
        assertThat(gate.admit(28000)).isTrue();
        gate.failed(30000, AiProviders.Error.QUOTA);
        gate.failed(31000, AiProviders.Error.NETWORK);
        assertThat(gate.admit(329999)).isFalse();
        assertThat(gate.admit(330000)).isTrue();
        assertThatThrownBy(() -> new RecapPacing(0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RecapPacing(1, 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
