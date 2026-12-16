package com.tcleaner.ai;

import com.tcleaner.bot.BotI18n;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.springframework.http.ResponseEntity;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class AiExportController {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(AiExportController.class);
    private final AiVault vault;

    private final BotI18n i18n;
    private final BotUserUpserter users;
    private final AiShorterExportService shorterExports;

    public AiExportController(AiVault vault, BotI18n i18n, BotUserUpserter users) {
        this(vault, i18n, users, null);
    }

    @Autowired
    public AiExportController(AiVault vault, BotI18n i18n, BotUserUpserter users,
                              AiShorterExportService shorterExports) {
        this.vault = vault;
        this.i18n = i18n;
        this.users = users;
        this.shorterExports = shorterExports;
    }

    public record OfferRequest(long owner, int messageId, long bytes, Object chatId, Integer topicId,
                               Integer limit, Integer offsetId, String periodPreset, String fromDate,
                               String toDate, String keywords, String excludeKeywords,
                               Boolean preserveLinks, String recoveryId, String taskId) {
        public OfferRequest(long owner, int messageId, long bytes) {
            this(owner, messageId, bytes, null, null, null, null, null, null, null, null, null, null, null, null);
        }
    }

    @PostMapping(path = "/api/internal/ai/offers", consumes = "application/json")
    public ResponseEntity<Map<String, String>> offer(@RequestBody OfferRequest request) {
        if (!vault.enabled()) {
            return ResponseEntity.notFound().build();
        }
        if (request.owner() <= 0 || request.messageId() < 0 || request.bytes() <= 0) {
            return ResponseEntity.badRequest().build();
        }
        try {
            long owner = request.owner();
            AiShorterExportService.Metadata metadata = new AiShorterExportService.Metadata(
                    request.chatId(), request.topicId(), request.limit(), request.offsetId(),
                    request.periodPreset(), request.fromDate(), request.toDate(), request.keywords(),
                    request.excludeKeywords(), request.preserveLinks(), request.recoveryId());
            if (request.bytes() > AiVault.MAX_BYTES) {
                return ResponseEntity.notFound().build();
            }
            if (request.chatId() != null && (shorterExports == null || !shorterExports.eligible(owner, metadata))) {
                return ResponseEntity.badRequest().build();
            }
            BotLanguage language = users.getLanguage(owner).flatMap(BotLanguage::fromCode).orElse(BotLanguage.EN);
            String offerId = request.messageId() == 0 ? vault.prepareOffer(owner, (int) request.bytes())
                    : vault.offer(owner, request.messageId(), (int) request.bytes());
            if (request.chatId() != null) {
                shorterExports.record(owner, offerId, metadata);
            }
            if (request.taskId() != null && request.taskId().matches("export_[a-f0-9]{16}")) {
                LOG.info("Recap offer exportTask={} snapshot={} bytes={}", request.taskId(), offerId, request.bytes());
            }
            String callback = "ai:offer:" + offerId;
            return ResponseEntity.ok(Map.of("id", offerId, "callback", callback, "label", i18n.msg(language, "bot.ai.analyze"),
                    "recoveryId", request.recoveryId() == null ? offerId : request.recoveryId()));
        } catch (RuntimeException ex) {
            return ResponseEntity.status(503).build();
        }
    }

    @Autowired(required = false)
    private com.tcleaner.bot.BotAiFlow ai;

    public record BindRequest(long owner, String id, int messageId, Long subscriptionId, String taskId, String fileId) {
        public BindRequest(long owner, String id, int messageId) {
            this(owner, id, messageId, null, null, null);
        }
    }

    @PostMapping(path = "/api/internal/ai/bind", consumes = "application/json")
    public ResponseEntity<Void> bind(@RequestBody BindRequest request) {
        try {
            vault.bindOffer(request.owner(), request.id(), request.messageId());
            if (ai != null && request.subscriptionId() != null && request.fileId() != null
                    && !request.fileId().isBlank() && request.fileId().length() <= 1024) {
                ai.scheduleRecap(request.owner(), request.subscriptionId(), request.taskId(),
                        request.id(), request.messageId(), request.fileId());
            }
            return ResponseEntity.ok().build();
        } catch (RuntimeException ex) {
            return ResponseEntity.status(503).build();
        }
    }

    /** The callback id is owner checked before this method returns its encrypted metadata. */
    public java.util.Optional<AiShorterExportService.Metadata> shorterExport(long owner, String offerId) {
        return shorterExports == null ? java.util.Optional.empty() : shorterExports.lookup(owner, offerId);
    }
}
