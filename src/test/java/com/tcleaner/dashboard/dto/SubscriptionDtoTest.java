package com.tcleaner.dashboard.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class SubscriptionDtoTest {
    @Test
    void exposesRevocationWithoutLosingRunAnchor() {
        Instant run = Instant.parse("2026-12-23T11:00:00Z");
        var sub = ChatSubscription.builder().status(SubscriptionStatus.ACTIVE)
                .lastRunAt(run).dispatchRevoked(true).build();
        var mapper = new ObjectMapper().findAndRegisterModules();
        var json = mapper.valueToTree(SubscriptionDto.fromEntity(sub));
        assertThat(json.path("dispatchRevoked").asBoolean()).isTrue();
        assertThat(SubscriptionDto.fromEntity(sub).lastRunAt()).isEqualTo(run);
        sub.setDispatchRevoked(false);
        var active = mapper.valueToTree(SubscriptionDto.fromEntity(sub));
        assertThat(active.path("dispatchRevoked").isBoolean()).isTrue();
        assertThat(active.path("dispatchRevoked").asBoolean()).isFalse();
    }
}
