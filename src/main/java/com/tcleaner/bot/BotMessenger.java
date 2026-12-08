package com.tcleaner.bot;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.GetFile;
import org.telegram.telegrambots.meta.api.methods.botapimethods.BotApiMethod;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.commands.SetMyCommands;
import org.telegram.telegrambots.meta.api.methods.groupadministration.GetChat;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageReplyMarkup;
import org.telegram.telegrambots.meta.api.objects.chat.ChatFullInfo;
import org.telegram.telegrambots.meta.api.objects.commands.BotCommand;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.commands.scope.BotCommandScopeDefault;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.ForceReplyKeyboard;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;
import org.telegram.telegrambots.meta.generics.TelegramClient;
import org.telegram.telegrambots.meta.api.methods.menubutton.SetChatMenuButton;
import org.telegram.telegrambots.meta.api.objects.menubutton.MenuButtonWebApp;
import org.telegram.telegrambots.meta.api.objects.menubutton.MenuButtonCommands;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.DeleteMessage;
import org.telegram.telegrambots.meta.api.objects.webapp.WebAppInfo;

import java.io.IOException;
import java.io.Serializable;
import java.util.List;

@Service
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
public class BotMessenger {

    public enum EditOutcome {
        UPDATED,
        PERMANENT_FAILURE,
        RETRYABLE_FAILURE
    }

    private static final Logger log = LoggerFactory.getLogger(BotMessenger.class);
    private static final Object[] TASK_MESSAGE_LOCKS = createTaskMessageLocks();

    private final TelegramClient telegramClient;

    public BotMessenger(TelegramClient telegramClient) {
        this.telegramClient = telegramClient;
    }

    private SendMessage.SendMessageBuilder<?, ?> buildMessage(long chatId, String text) {
        return SendMessage.builder()
                .chatId(String.valueOf(chatId))
                .text(text);
    }

    // Все Telegram API вызовы из этого класса — best-effort: ошибка не должна
    // ронять остальной flow (валидацию, очередь, ответ юзеру). Helper унифицирует
    // обработку TelegramApiException: один лог, один return null. Уровень
    // логирования передаётся, чтобы edit/callback (тихие фейлы) шли в debug,
    // а отправка / регистрация команд — в error.
    private <T extends Serializable> T executeQuietly(
            BotApiMethod<T> method, String errorContext, boolean errorLevel) {
        try {
            return telegramClient.execute(method);
        } catch (TelegramApiException e) {
            if (errorLevel) {
                log.error("{}: {}", errorContext, e.getMessage());
            } else {
                log.debug("{}: {}", errorContext, e.getMessage());
            }
            return null;
        }
    }

    byte[] readExportDocument(String fileId, int byteCount) {
        try {
            var file = telegramClient.execute(GetFile.builder().fileId(fileId).build());
            try (var stream = telegramClient.downloadFileAsStream(file)) {
                return stream.readNBytes(byteCount + 1);
            }
        } catch (TelegramApiException | IOException ex) {
            throw new com.tcleaner.ai.AiVault.Unavailable();
        }
    }

    public void send(long chatId, String text) {
        SendMessage message = buildMessage(chatId, text).build();
        if (executeQuietly(message,
                "Не удалось отправить сообщение в чат " + chatId, true) != null) {
            log.debug("Сообщение отправлено в чат {}: {} символов", chatId, text.length());
        }
    }

    public int sendGetId(long chatId, String text) {
        Message sent = executeQuietly(buildMessage(chatId, text).build(),
                "Не удалось отправить сообщение в чат " + chatId, true);
        return sent != null ? sent.getMessageId() : 0;
    }

    /**
     * В отличие от {@link #send(long, String)} возвращает статус доставки,
     * чтобы вызывающий мог отдать пользователю 503 / ретрай вместо fire-and-forget.
     */
    public boolean trySend(long chatId, String text) {
        return trySendWithKeyboard(chatId, text, null);
    }

    public boolean trySendWithKeyboard(long chatId, String text, InlineKeyboardMarkup keyboard) {
        SendMessage message = buildMessage(chatId, text).replyMarkup(keyboard).build();
        Message sent = executeQuietly(message,
                "trySend → fail, chat " + chatId, true);
        if (sent != null) {
            log.debug("trySend → ok, chat {}: {} символов", chatId, text.length());
            return true;
        }
        return false;
    }

    public void sendWithKeyboard(long chatId, String text, InlineKeyboardMarkup keyboard) {
        SendMessage message = buildMessage(chatId, text)
                .replyMarkup(keyboard)
                .build();
        executeQuietly(message,
                "Не удалось отправить сообщение с клавиатурой в чат " + chatId, true);
    }

    public int sendWithKeyboardGetId(long chatId, String text, InlineKeyboardMarkup keyboard) {
        SendMessage message = buildMessage(chatId, text)
                .replyMarkup(keyboard)
                .build();
        Message sent = executeQuietly(message,
                "Не удалось отправить сообщение с клавиатурой в чат " + chatId, true);
        return sent != null ? sent.getMessageId() : 0;
    }

    public void editMessage(long chatId, int messageId, String text, InlineKeyboardMarkup keyboard) {
        tryEditMessage(chatId, messageId, text, keyboard);
    }

    public boolean tryEditMessage(long chatId, int messageId, String text,
                                  InlineKeyboardMarkup keyboard) {
        return tryEditMessageWithOutcome(chatId, messageId, text, keyboard) == EditOutcome.UPDATED;
    }

    /**
     * Edits a message and distinguishes terminal Telegram rejections from failures
     * that can succeed on a later retry (network, rate limits, and server errors).
     */
    public EditOutcome tryEditMessageWithOutcome(long chatId, int messageId, String text,
                                                 InlineKeyboardMarkup keyboard) {
        EditMessageText.EditMessageTextBuilder<?, ?> builder = EditMessageText.builder()
                .chatId(String.valueOf(chatId))
                .messageId(messageId)
                .text(text);
        if (keyboard != null) {
            builder.replyMarkup(keyboard);
        }
        try {
            telegramClient.execute(builder.build());
            return EditOutcome.UPDATED;
        } catch (TelegramApiException e) {
            // Telegram reports an idempotent retry of the same terminal text as
            // an error. It already has the desired contents, so it is success.
            if (e.getMessage() != null
                    && e.getMessage().toLowerCase(java.util.Locale.ROOT).contains("message is not modified")) {
                return EditOutcome.UPDATED;
            }
            if (isPermanentEditRejection(e)) {
                log.warn("Telegram отклонил редактирование сообщения {} в чате {}: {}",
                        messageId, chatId, e.getMessage());
                return EditOutcome.PERMANENT_FAILURE;
            }
            log.debug("Не удалось отредактировать сообщение {} в чате {}: {}",
                    messageId, chatId, e.getMessage());
            return EditOutcome.RETRYABLE_FAILURE;
        }
    }

    private static boolean isPermanentEditRejection(TelegramApiException exception) {
        if (!(exception instanceof TelegramApiRequestException requestException)) {
            return false;
        }
        Integer errorCode = requestException.getErrorCode();
        // A 4xx response will not succeed unchanged. Telegram's 429 is the
        // explicit rate-limit response and must stay pending for a later retry.
        return errorCode != null && errorCode >= 400 && errorCode < 500 && errorCode != 429;
    }

    public void editMessageWithoutKeyboard(long chatId, int messageId, String text) {
        editMessage(chatId, messageId, text,
                InlineKeyboardMarkup.builder().keyboard(List.of()).build());
    }

    public boolean tryEditMessageWithoutKeyboard(long chatId, int messageId, String text) {
        return tryEditMessage(chatId, messageId, text,
                InlineKeyboardMarkup.builder().keyboard(List.of()).build());
    }

    public EditOutcome tryEditMessageWithoutKeyboardWithOutcome(long chatId, int messageId, String text) {
        return tryEditMessageWithOutcome(chatId, messageId, text,
                InlineKeyboardMarkup.builder().keyboard(List.of()).build());
    }

    /** Serialize progress and terminal edits for one task without retaining unbounded task keys. */
    public void withTaskMessageLock(String taskId, Runnable action) {
        if (taskId == null || taskId.isBlank()) {
            action.run();
            return;
        }
        Object lock = TASK_MESSAGE_LOCKS[Math.floorMod(taskId.hashCode(), TASK_MESSAGE_LOCKS.length)];
        synchronized (lock) {
            action.run();
        }
    }

    private static Object[] createTaskMessageLocks() {
        Object[] locks = new Object[256];
        java.util.Arrays.setAll(locks, ignored -> new Object());
        return locks;
    }

    public void removeInlineKeyboard(long chatId, int messageId) {
        EditMessageReplyMarkup method = EditMessageReplyMarkup.builder()
                .chatId(String.valueOf(chatId))
                .messageId(messageId)
                .replyMarkup(InlineKeyboardMarkup.builder().keyboard(List.of()).build())
                .build();
        executeQuietly(method,
                "Не удалось убрать клавиатуру у сообщения " + messageId + " в чате " + chatId, false);
    }

    public void answerCallback(String callbackQueryId) {
        // Stale callback (юзер закрыл диалог) — типичный debug-кейс.
        executeQuietly(
                AnswerCallbackQuery.builder().callbackQueryId(callbackQueryId).build(),
                "Не удалось подтвердить callback query " + callbackQueryId, false);
    }

    public ChatFullInfo getChatInfo(String chatIdentifier) {
        GetChat method = GetChat.builder()
                .chatId(chatIdentifier)
                .build();
        return executeQuietly(method,
                "Не удалось проверить чат " + chatIdentifier, false);
    }

    /**
     * Регистрирует slash-команды. Если {@code languageCode} задан (ISO 639-1, напр. "ru"),
     * Telegram показывает этот набор клиентам с соответствующим language_code. Если null —
     * регистрируется default-набор (используется как fallback).
     */
    public void setMyCommands(List<BotCommand> commands, String languageCode) {
        SetMyCommands.SetMyCommandsBuilder<?, ?> builder = SetMyCommands.builder()
                .commands(commands)
                .scope(new BotCommandScopeDefault());
        if (languageCode != null && !languageCode.isBlank()) {
            builder.languageCode(languageCode);
        }
        Boolean ok = executeQuietly(builder.build(),
                "Не удалось зарегистрировать slash-команды (lang=" + languageCode + ")", true);
        if (Boolean.TRUE.equals(ok)) {
            log.info("Telegram slash-команды зарегистрированы ({}): lang={}",
                    commands.size(), languageCode != null ? languageCode : "default");
        }
    }

    public void resetChatMenuButton() {
        executeQuietly(SetChatMenuButton.builder().menuButton(new MenuButtonCommands()).build(),
                "Could not reset Telegram menu", true);
    }

    public void setAdminChatMenuButton(long chatId, String url) {
        executeQuietly(SetChatMenuButton.builder().chatId(chatId)
                        .menuButton(new MenuButtonWebApp("Dashboard", new WebAppInfo(url))).build(),
                "Could not set admin menu", true);
    }

    public void deleteSensitiveMessage(long chatId, int messageId) {
        try {
            telegramClient.execute(DeleteMessage.builder().chatId(String.valueOf(chatId)).messageId(messageId).build());
        } catch (TelegramApiException | RuntimeException ex) {
            log.warn("Could not remove a sensitive Telegram message");
        }
    }

    int askSensitiveReply(long chatId, String text) {
        try {
            var reply = ForceReplyKeyboard.builder().forceReply(true).build();
            Message sent = telegramClient.execute(buildMessage(chatId, text).disableWebPagePreview(true)
                    .replyMarkup(reply).build());
            return sent.getMessageId();
        } catch (TelegramApiException | RuntimeException ex) {
            log.warn("Could not send an AI reply prompt");
            return 0;
        }
    }

    public void sendSensitive(long chatId, String text, InlineKeyboardMarkup keyboard) {
        try {
            telegramClient.execute(buildMessage(chatId, text).disableWebPagePreview(true).replyMarkup(keyboard).build());
        } catch (TelegramApiException | RuntimeException ex) {
            log.warn("Could not send an AI bot message");
        }
    }
}
