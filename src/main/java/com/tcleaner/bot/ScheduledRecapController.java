package com.tcleaner.bot;

import com.tcleaner.ai.AiVault;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/internal/scheduled-recaps")
public class ScheduledRecapController {
    private final ScheduledResultStore store;
    private final ScheduledRecaps schedules;
    private final AiVault vault;
    private final RecapQuota quota;
    private final ObjectProvider<ScheduledRecapGenerator> generators;
    private final ScheduledRecapService service;
    private final BotI18n i18n;
    private final BotUserUpserter users;
    private final SqliteTransactionRetry transactions;
    private final OwnerAlerts alerts;

    ScheduledRecapController(ScheduledResultStore store, ScheduledRecaps schedules, AiVault vault,
                             RecapQuota quota, ObjectProvider<ScheduledRecapGenerator> generators, ScheduledRecapService service,
                             BotI18n i18n, BotUserUpserter users, SqliteTransactionRetry transactions,
                             @org.jspecify.annotations.Nullable OwnerAlerts alerts) {
        this.store = store; this.schedules = schedules; this.vault = vault; this.quota = quota; this.generators = generators; this.service = service; this.i18n = i18n; this.users = users;
        this.transactions = transactions;
        this.alerts = alerts;
    }

    @ExceptionHandler(SqliteTransactionRetry.Exhausted.class)
    public ResponseEntity<Map<String, Object>> busy() {
        return ResponseEntity.status(503).header("Retry-After", "1")
                .body(Map.of("code", "SQLITE_BUSY", "retryable", true));
    }

    public record FileOnly(long owner, long subscriptionId, String taskId) { }

    @PostMapping("/file-only")
    public ResponseEntity<Map<String, String>> fileOnly(@RequestBody FileOnly request) {
        if (request.owner() <= 0 || request.subscriptionId() <= 0 || request.taskId() == null
                || request.taskId().isBlank()) return ResponseEntity.badRequest().build();
        return transactions.prepare("file_only", this, () -> {
            var result = service.fileOnly(request.owner(), request.subscriptionId(), request.taskId());
            return response(request.owner(), result.status(), result.recapUnavailable());
        }, java.util.function.Function.identity());
    }

    private ResponseEntity<Map<String, String>> response(long owner, String status, boolean recapUnavailable) {
        if (!recapUnavailable || !status.equals("file_only")) return ResponseEntity.ok(Map.of("status", status));
        var language = users.getLanguage(owner).flatMap(BotLanguage::fromCode).orElse(BotLanguage.EN);
        return ResponseEntity.ok(Map.of("status", status, "text", i18n.msg(language, "bot.ai.scheduled_error_unknown")));
    }

    public record Prepare(long owner, long subscriptionId, String taskId, String text, boolean tooLarge) { }
    public record Ack(long owner, String deliveryId, Boolean repeatedConflict) {
        public Ack(long owner, String deliveryId) { this(owner, deliveryId, false); }
    }

    public record Completed(long owner, String taskId, long subscriptionId, long completedAt) { }

    @PostMapping("/retire")
    public ResponseEntity<List<String>> retire(@RequestBody List<Completed> batch) {
        if (batch.size() > 100) return ResponseEntity.badRequest().build();
        return ResponseEntity.ok(transactions.run("retire", new Object(), () -> batch.stream()
                .filter(item -> store.retire(item.owner(), item.taskId(), item.subscriptionId(), item.completedAt()))
                .map(Completed::taskId).toList()));
    }

    @PostMapping("/prepare")
    public ResponseEntity<Map<String, String>> prepare(@RequestBody Prepare request) {
        if (request.owner() <= 0 || request.subscriptionId() <= 0 || request.taskId() == null || request.taskId().isBlank()) return ResponseEntity.badRequest().build();
        if (!request.tooLarge() && request.text() == null) return ResponseEntity.badRequest().build();
        return transactions.prepare("prepare", this, () -> service.prepare(request.owner(), request.subscriptionId(),
                request.taskId(), request.text(), request.tooLarge()), prepared -> start(request, prepared));
    }

    private ResponseEntity<Map<String, String>> start(Prepare request, ScheduledRecapService.Prepared prepared) {
        if (prepared.exportId() != null) {
            try {
                var generator = generators.getIfAvailable();
                if (generator == null) throw new IllegalStateException("Generator unavailable");
                generator.start(request.owner(), request.subscriptionId(), request.taskId(), prepared.exportId(), prepared.size(), prepared.settings());
            } catch (RuntimeException failure) {
                store.failed(request.owner(), request.taskId(), "unavailable");
                return ResponseEntity.ok(Map.of("status", "failed"));
            }
        }
        return response(request.owner(), prepared.status(), prepared.recapUnavailable());
    }

    @GetMapping("/{taskId}/current")
    public Map<String, Boolean> current(@PathVariable String taskId, @RequestParam long owner,
                                        @RequestParam long subscriptionId) {
        return Map.of("current", schedules.validTask(owner, subscriptionId, taskId));
    }

    // Only the worker still waiting for the first result may time out. A committed
    // checkpoint wins the race and follows the normal delivery/ack protocol.
    @PostMapping("/{taskId}/timeout")
    public ResponseEntity<Map<String, String>> timeout(@PathVariable String taskId, @RequestParam long owner) {
        return transactions.run("timeout", this, () -> {
            store.find(owner, taskId).filter(row -> row.status().equals("preparing"))
                    .filter(row -> vault.pendingDelivery(owner, row.exportId()).isEmpty())
                    .filter(row -> store.failed(owner, taskId, "analysis_timeout"))
                    .ifPresent(row -> quota.releaseUnsent(owner, row.exportId()));
            return readResult(taskId, owner);
        });
    }

    @GetMapping("/{taskId}")
    public ResponseEntity<Map<String, String>> get(@PathVariable String taskId, @RequestParam long owner) {
        return transactions.run("get", this, () -> readResult(taskId, owner));
    }

    private ResponseEntity<Map<String, String>> readResult(String taskId, long owner) {
        var result = store.find(owner, taskId);
        if (result.isEmpty()) {
            return store.terminal(owner, taskId).map(value -> {
                String status = value.status();
                if (status.equals("file_only") && !schedules.validTask(owner, value.scheduleId(), taskId)) status = "cancelled";
                return response(owner, status, value.recapUnavailable());
            }).orElseGet(() -> ResponseEntity.notFound().build());
        }
        var row = result.get();
        if ((!row.status().equals("delivered"))
                && !schedules.current(owner, new ScheduledRecaps.Dispatch(row.revision(), row.run()))) {
            String delivery = row.status().equals("ready") ? row.deliveryId()
                    : row.status().equals("preparing") ? vault.pendingDelivery(owner, row.exportId()).orElse(null) : null;
            if (delivery != null) quota.discardScheduledDelivery(owner, row.exportId(), delivery);
            return ResponseEntity.ok(Map.of("status", "cancelled"));
        }
        if (row.status().equals("preparing")) {
            var pending = vault.pendingDelivery(owner, row.exportId());
            if (pending.isPresent() && store.ready(owner, taskId, pending.get())) row = store.find(owner, taskId).orElseThrow();
            else if (pending.isEmpty()) {
                var generator = generators.getIfAvailable();
                if (generator != null && !generator.active(owner, row.exportId()) && store.expireOrphan(owner, taskId))
                    row = store.find(owner, taskId).orElseThrow();
            }
        }
        if (row.status().equals("ready")) {
            var text = vault.unsentAnswer(owner, row.deliveryId());
            if (text.isEmpty()) return ResponseEntity.status(503).build();
            if (!store.offered(owner, taskId, row.deliveryId())) return ResponseEntity.status(409).build();
            BotLanguage language = users.getLanguage(owner).flatMap(BotLanguage::fromCode).orElse(BotLanguage.EN);
            return ResponseEntity.ok(Map.of("status", "ready", "text", text.get(), "deliveryId", row.deliveryId(),
                    "anotherData", "ai:another:" + row.deliveryId(), "anotherLabel", i18n.msg(language, "bot.ai.another_question")));
        }
        if (row.status().equals("failed")) {
            BotLanguage language = users.getLanguage(owner).flatMap(BotLanguage::fromCode).orElse(BotLanguage.EN);
            String code = row.errorCode();
            String key = switch (code) {
                case "analysis_timeout", "error_timeout" -> "bot.ai.scheduled_error_timeout";
                case "error_overload" -> "bot.ai.scheduled_error_overload";
                case "too_large" -> "bot.ai.scheduled_error_context";
                case "tokens_exhausted" -> "bot.ai.scheduled_error_tokens";
                default -> "bot.ai.scheduled_error_unknown";
            };
            String message = i18n.msg(language, key);
            if (ScheduledRecapErrors.retryable(code) && row.retryId() != null && vault.recovery(owner, row.retryId()).isPresent())
                return ResponseEntity.ok(Map.of("status", "failed", "text", message,
                        "retryData", "ai:retry:" + row.retryId(), "retryLabel", i18n.msg(language, "bot.ai.retry")));
            return ResponseEntity.ok(Map.of("status", "failed", "text", message));
        }
        return ResponseEntity.ok(Map.of("status", status(row.status())));
    }

    @PostMapping("/{taskId}/ack")
    public ResponseEntity<Void> ack(@PathVariable String taskId, @RequestBody Ack request) {
        var response = transactions.run("ack", this, () -> acknowledge(taskId, request));
        if (alerts != null && Boolean.TRUE.equals(request.repeatedConflict())
                && response.getStatusCode().is4xxClientError()) {
            alerts.failed(request.owner(), OwnerAlerts.Fault.DELIVERY_ACK);
        }
        return response;
    }

    private ResponseEntity<Void> acknowledge(String taskId, Ack request) {
        var result = store.find(request.owner(), taskId);
        if (result.isEmpty() || !java.util.Objects.equals(result.get().deliveryId(), request.deliveryId())) return ResponseEntity.notFound().build();
        var row = result.get();
        if (row.status().equals("delivered")) return ResponseEntity.ok().build();
        if (!row.status().equals("ready")) return ResponseEntity.status(409).build();
        if (!quota.delivered(request.owner(), row.exportId(), request.deliveryId())) return ResponseEntity.status(409).build();
        if (!store.delivered(request.owner(), taskId, request.deliveryId())) throw new IllegalStateException("Delivery state changed");
        return ResponseEntity.ok().build();
    }

    private static String status(String value) { return value.equals("preparing") ? "pending" : value; }
}
