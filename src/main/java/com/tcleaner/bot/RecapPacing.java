package com.tcleaner.bot;

import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.OpenAiRecapService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Space out launches in this single-process bot. Retries stay bounded inside the HTTP adapter. */
@Component
final class RecapPacing {
    private final int rpm;
    private final int tpm;
    private long nextRequest;
    private long nextTokens;
    private long pausedUntil;

    RecapPacing(@Value("${RECAP_RPM:60}") int rpm, @Value("${RECAP_TPM:600000}") int tpm) {
        if (rpm < 1 || tpm < 1) throw new IllegalArgumentException("Invalid recap rate limits");
        this.rpm = rpm;
        this.tpm = tpm;
    }

    synchronized boolean admit(long now) {
        if (now < nextRequest || now < nextTokens || now < pausedUntil) return false;
        // Count and generation are both API calls.
        nextRequest = now + Math.ceilDiv(120_000L, rpm);
        return true;
    }

    synchronized void account(long now, int tokens, String instruction) {
        long interval = Math.ceilDiv((tokens + OpenAiRecapService.outputLimit(instruction, tokens)) * 60_000L, tpm);
        nextTokens = Math.max(now, nextTokens) + interval;
    }

    synchronized void failed(long now, AiProviders.Error error) {
        long delay = switch (error) {
            case AUTH, QUOTA -> 300_000;
            case OVERLOAD -> 15_000;
            default -> 0;
        };
        pausedUntil = Math.max(pausedUntil, now + delay);
    }
}
