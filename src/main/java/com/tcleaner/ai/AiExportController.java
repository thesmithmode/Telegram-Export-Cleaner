package com.tcleaner.ai;

import com.tcleaner.bot.BotI18n;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Arrays;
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

    @PostMapping(path = "/api/internal/ai/exports", consumes = "application/octet-stream")
    public ResponseEntity<Map<String, String>> register(
            @RequestHeader("X-Export-Owner") long owner, HttpServletRequest request) {
        if (!vault.enabled()) {
            return ResponseEntity.notFound().build();
        }
        if (request.getContentLengthLong() > AiVault.MAX_BYTES) {
            return ResponseEntity.status(413).build();
        }
        try {
            byte[] data = request.getInputStream().readNBytes(AiVault.MAX_BYTES + 1);
            try {
                if (data.length > AiVault.MAX_BYTES) {
                    return ResponseEntity.status(413).build();
                }
                BotLanguage language = users.getLanguage(owner).flatMap(BotLanguage::fromCode).orElse(BotLanguage.EN);
                return ResponseEntity.ok(Map.of("id", vault.register(owner, data),
                        "label", i18n.msg(language, "bot.ai.analyze")));
            } finally {
                Arrays.fill(data, (byte) 0);
            }
        } catch (IOException | RuntimeException ex) {
            return ResponseEntity.status(503).build();
        }
    }
}
