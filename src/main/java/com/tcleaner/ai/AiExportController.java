package com.tcleaner.ai;

import com.tcleaner.bot.BotI18n;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class AiExportController {
    private final AiVault vault;

    private final BotI18n i18n;
    private final BotUserUpserter users;

    public AiExportController(AiVault vault, BotI18n i18n, BotUserUpserter users) {
        this.vault = vault;
        this.i18n = i18n;
        this.users = users;
    }

    public record OfferRequest(long owner, int messageId, long bytes) { }

    @PostMapping(path = "/api/internal/ai/offers", consumes = "application/json")
    public ResponseEntity<Map<String, String>> offer(@RequestBody OfferRequest request) {
        if (!vault.enabled()) {
            return ResponseEntity.notFound().build();
        }
        if (request.owner() <= 0 || request.messageId() <= 0 || request.bytes() <= 0) {
            return ResponseEntity.badRequest().build();
        }
        try {
            long owner = request.owner();
            if (request.bytes() > AiVault.MAX_BYTES || vault.activeProfile(owner)
                    .filter(p -> AiProviders.supportsRecap(p.credential().provider())).isEmpty()) {
                return ResponseEntity.notFound().build();
            }
            BotLanguage language = users.getLanguage(owner).flatMap(BotLanguage::fromCode).orElse(BotLanguage.EN);
            String callback = "ai:offer:" + vault.offer(owner, request.messageId(), (int) request.bytes());
            return ResponseEntity.ok(Map.of("callback", callback, "label", i18n.msg(language, "bot.ai.analyze")));
        } catch (RuntimeException ex) {
            return ResponseEntity.status(503).build();
        }
    }
}
