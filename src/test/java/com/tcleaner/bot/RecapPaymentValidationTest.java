package com.tcleaner.bot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.ai.AiProviders;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class RecapPaymentValidationTest {
    private JdbcTemplate db;
    private RecapPasses passes;

    @BeforeEach
    void init(@TempDir Path folder) {
        db = RecapPassesTest.database(folder);
        var json = new ObjectMapper();
        String config = RecapPassesTest.CONFIG.replace("[{", """
                [{"provider":"openrouter","model":"openrouter/free","key":"sk-or-v1-%s"},
                {
                """.formatted(java.util.UUID.randomUUID()));
        passes = new RecapPasses(db, RecapPassesTest.vault(db), new AiProviders(json, "", ""),
                json, config, "", true, 999L);
    }

    @Test
    void missingInvoiceCannotReserveThePendingCheckout() {
        String invoice = passes.order(42);
        assertThat(passes.approve(42, null, "missing", "XTR", 25)).isFalse();
        assertThat(passes.approve(42, invoice, "valid", "XTR", 25)).isTrue();
    }

    @Test
    void unknownSubscriptionWithoutExpirationIsIgnored() {
        assertThat(passes.settle(42, "unknown", "XTR", 100, "missing-expiry", null, true, true))
                .isEqualTo(RecapPasses.Settlement.IGNORED);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_orders", Integer.class)).isZero();
    }

    @Test
    void activeSubscriptionBlocksDailyAccessUntilRefundedOnce() {
        assertThat(passes.access(42).orElseThrow().id()).isEqualTo(RecapPasses.FREE);
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('paid',42,100,100,1000,unixepoch(),100,'receipt',unixepoch()+1000,'start')
                """.formatted(java.util.UUID.randomUUID()));
        assertThat(passes.access(42)).isEmpty();
        assertThat(passes.refundSubscription(42, "unused", "XTR", 100, "receipt")).isTrue();
        assertThat(passes.refundSubscription(42, "unused", "XTR", 100, "receipt")).isFalse();
        assertThat(db.queryForObject("SELECT refunded FROM recap_orders WHERE id='paid'", Integer.class)).isOne();
        assertThat(passes.access(42).orElseThrow().id()).isEqualTo(RecapPasses.FREE);
    }
}
