package com.tcleaner.api;

import com.tcleaner.bot.BotExportStatusNotifier;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

/** Internal worker callbacks that need serialization with bot message updates. */
@RestController
@RequestMapping("/api/worker")
@Validated
public class WorkerBotController {

    private final ObjectProvider<BotExportStatusNotifier> notifierProvider;

    public WorkerBotController(ObjectProvider<BotExportStatusNotifier> notifierProvider) {
        this.notifierProvider = notifierProvider;
    }

    @PostMapping("/queue-position")
    public ResponseEntity<Void> updateQueuePosition(
            @RequestParam("taskId") @Size(max = 128) String taskId,
            @RequestParam("userId") @Positive long userId,
            @RequestParam("chatId") long chatId,
            @RequestParam("messageId") @Positive int messageId,
            @RequestParam("position") @PositiveOrZero int position,
            @RequestParam("total") @PositiveOrZero int total,
            @RequestParam(value = "cancelButtonText", required = false) @Size(max = 128) String cancelButtonText,
            @RequestParam(value = "positionBucket", required = false)
            @Pattern(regexp = "1|2-5|6-10|11-20|21-50|51\\+") String positionBucket
    ) {
        BotExportStatusNotifier notifier = notifierProvider.getIfAvailable();
        if (notifier == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Telegram bot status updates are unavailable");
        }
        notifier.updateQueuePosition(taskId, userId, chatId, messageId,
                position, total, cancelButtonText, positionBucket);
        return ResponseEntity.noContent().build();
    }
}
