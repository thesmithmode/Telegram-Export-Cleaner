package com.tcleaner.bot;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery;
import org.telegram.telegrambots.meta.api.methods.GetFile;
import org.telegram.telegrambots.meta.api.methods.botapimethods.BotApiMethod;
import org.telegram.telegrambots.meta.api.methods.invoices.SendInvoice;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.commands.SetMyCommands;
import org.telegram.telegrambots.meta.api.methods.groupadministration.GetChat;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageReplyMarkup;
import org.telegram.telegrambots.meta.api.objects.chat.ChatFullInfo;
import org.telegram.telegrambots.meta.api.objects.commands.BotCommand;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.commands.scope.BotCommandScopeChat;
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
import java.util.Arrays;
import java.util.List;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

@Service
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
public class BotMessenger {

    public enum EditOutcome {
        UPDATED,
        PERMANENT_FAILURE,
        RETRYABLE_FAILURE
    }

    public enum SendOutcome {
        DELIVERED,
        RETRYABLE_FAILURE,
        PERMANENT_FAILURE,
        RECIPIENT_UNREACHABLE
    }

    private static final Logger log = LoggerFactory.getLogger(BotMessenger.class);
    private static final Object[] TASK_MESSAGE_LOCKS = createTaskMessageLocks();

    private static final OkHttpClient FILE_HTTP = new OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).callTimeout(Duration.ofSeconds(30)).build();

    private static final String BOT_API_GLOBAL = "{tec-bot-api}:global";
    private static final DefaultRedisScript<Long> BOT_API_SLOT = new DefaultRedisScript<>();
    static {
        BOT_API_SLOT.setLocation(new ClassPathResource("redis/bot-api-slot.lua"));
        BOT_API_SLOT.setResultType(Long.class);
    }

    private final TelegramClient telegramClient;
    private final OkHttpClient fileHttp;
    private final String botToken;

    private final StringRedisTemplate botRateRedis;

    @Autowired
    public BotMessenger(TelegramClient telegramClient, @Value("${telegram.bot.token}") String token,
                        StringRedisTemplate botRateRedis) {
        this(telegramClient, FILE_HTTP, token, botRateRedis);
    }

    public BotMessenger(TelegramClient telegramClient, String token) {
        this(telegramClient, FILE_HTTP, token, null);
    }

    BotMessenger(TelegramClient telegramClient, OkHttpClient fileHttp, String token) {
        this(telegramClient, fileHttp, token, null);
    }

    private BotMessenger(TelegramClient telegramClient, OkHttpClient fileHttp, String token,
                         StringRedisTemplate botRateRedis) {
        this.telegramClient = telegramClient;
        this.fileHttp = fileHttp;
        this.botToken = token;
        this.botRateRedis = botRateRedis;
    }

    void awaitBotApiSlot(String chatId) throws TelegramApiException {
        awaitBotApiSlot(chatId, Duration.ofSeconds(8));
    }

    private void awaitBotApiSlot(String chatId, Duration admissionTimeout) throws TelegramApiException {
        if (botRateRedis == null) {
            return;
        }
        List<String> keys = chatId == null ? List.of(BOT_API_GLOBAL)
                : List.of(BOT_API_GLOBAL, "{tec-bot-api}:chat:" + chatId);
        long deadline = System.nanoTime() + admissionTimeout.toNanos();
        try {
            while (true) {
                Long delay = botRateRedis.execute(BOT_API_SLOT, keys);
                if (delay == null || delay <= 0) {
                    return;
                }
                if (Duration.ofMillis(delay).toNanos() > deadline - System.nanoTime()) {
                    throw new TelegramApiException("Bot API rate-limit admission timed out");
                }
                Thread.sleep(Duration.ofMillis(delay));
            }
        } catch (DataAccessException unavailable) {
            log.warn("Bot API rate limiter unavailable in Redis");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new TelegramApiException("Bot API rate-limit admission interrupted");
        }
    }

    private void admitBackgroundEdit(String chatId) throws TelegramApiException {
        if (botRateRedis == null) {
            return;
        }
        try {
            List<String> keys = List.of(BOT_API_GLOBAL, "{tec-bot-api}:chat:" + chatId,
                    "{tec-bot-api}:background");
            Long delay = botRateRedis.execute(BOT_API_SLOT, keys, "background");
            if (delay != null && delay <= 0) {
                return;
            }
        } catch (DataAccessException unavailable) {
            log.debug("Bot API background admission unavailable");
        }
        throw new TelegramApiException("Bot API background update dropped");
    }

    private static String outgoingChat(BotApiMethod<?> method) {
        return switch (method) {
            case SendMessage send -> send.getChatId();
            case SendInvoice invoice -> invoice.getChatId();
            case EditMessageText edit -> edit.getChatId();
            case EditMessageReplyMarkup edit -> edit.getChatId();
            default -> null;
        };
    }

    private SendMessage.SendMessageBuilder<?, ?> buildMessage(long chatId, String text) {
        return SendMessage.builder()
                .disableWebPagePreview(true)
                .chatId(String.valueOf(chatId))
                .text(text);
    }

    private <T extends Serializable> T executeWithRateLimitRetry(BotApiMethod<T> method)
            throws TelegramApiException {
        return executeWithRateLimitRetry(method, false);
    }

    private <T extends Serializable> T executeWithRateLimitRetry(BotApiMethod<T> method, boolean terminalMessage)
            throws TelegramApiException {
        Duration admissionTimeout = terminalMessage ? Duration.ofSeconds(30) : Duration.ofSeconds(8);
        try {
            return executeAdmitted(method, admissionTimeout);
        } catch (TelegramApiRequestException rejected) {
            var parameters = rejected.getParameters();
            Integer seconds = parameters == null ? null : parameters.getRetryAfter();
            if (!Integer.valueOf(429).equals(rejected.getErrorCode())
                    || seconds == null || seconds < 1 || seconds > (terminalMessage ? 60 : 5)
                    || method instanceof AnswerCallbackQuery) {
                throw rejected;
            }
            try {
                Thread.sleep(Duration.ofSeconds(seconds));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw rejected;
            }
            // Only a definitive 429 permits replay. Never replay a timeout
            // or another ambiguous outcome for a non-idempotent send.
            return executeAdmitted(method, admissionTimeout);
        }
    }

    private <T extends Serializable> T executeAdmitted(BotApiMethod<T> method, Duration admissionTimeout)
            throws TelegramApiException {
        awaitBotApiSlot(outgoingChat(method), admissionTimeout);
        return telegramClient.execute(method);
    }

    // Все Telegram API вызовы из этого класса — best-effort: ошибка не должна
    // ронять остальной flow (валидацию, очередь, ответ юзеру). Helper унифицирует
    // обработку TelegramApiException: один лог, один return null. Уровень
    // логирования передаётся, чтобы edit/callback (тихие фейлы) шли в debug,
    // а отправка / регистрация команд — в error.
    private <T extends Serializable> T executeQuietly(
            BotApiMethod<T> method, String errorContext, boolean errorLevel) {
        return executeQuietly(method, errorContext, errorLevel, false);
    }

    private <T extends Serializable> T executeQuietly(
            BotApiMethod<T> method, String errorContext, boolean errorLevel, boolean terminalMessage) {
        try {
            return executeWithRateLimitRetry(method, terminalMessage);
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
        Call call;
        try {
            var file = executeWithRateLimitRetry(GetFile.builder().fileId(fileId).build());
            call = fileHttp.newCall(new Request.Builder().url(file.getFileUrl(botToken)).build());
        } catch (TelegramApiException | IllegalArgumentException ex) {
            throw new com.tcleaner.ai.AiVault.Unavailable();
        }

        var download = new CompletableFuture<byte[]>();
        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call failed, IOException error) {
                download.completeExceptionally(error);
            }

            @Override
            public void onResponse(Call received, Response response) {
                byte[] content;
                try (response) {
                    var body = response.body();
                    if (!response.isSuccessful() || body == null || body.contentLength() > byteCount) {
                        received.cancel();
                        throw new com.tcleaner.ai.AiVault.Unavailable();
                    }
                    content = readApprovedBody(received, body.byteStream(), byteCount);
                } catch (IOException | RuntimeException ex) {
                    download.completeExceptionally(ex);
                    return;
                }
                if (!download.complete(content)) {
                    Arrays.fill(content, (byte) 0);
                }
            }
        });

        try {
            return download.get();
        } catch (InterruptedException ex) {
            // Interrupting the waiter alone does not stop OkHttp's asynchronous read.
            call.cancel();
            download.cancel(false);
            Thread.currentThread().interrupt();
            throw new com.tcleaner.ai.AiVault.Unavailable();
        } catch (ExecutionException ex) {
            throw new com.tcleaner.ai.AiVault.Unavailable();
        }
    }

    private static byte[] readApprovedBody(Call call, java.io.InputStream stream, int byteCount) throws IOException {
        byte[] content = new byte[byteCount];
        try {
            for (int offset = 0; offset < byteCount;) {
                int read = stream.read(content, offset, byteCount - offset);
                if (read < 0) {
                    throw new com.tcleaner.ai.AiVault.Unavailable();
                }
                offset += read;
            }
            if (stream.read() != -1) {
                throw new com.tcleaner.ai.AiVault.Unavailable();
            }
            return content;
        } catch (IOException | RuntimeException ex) {
            call.cancel();
            Arrays.fill(content, (byte) 0);
            throw ex;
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
        // The cancellation confirmation fallback needs its message ID for
        // terminal-state reconciliation. Other chat replies use send().
        Message sent = executeQuietly(buildMessage(chatId, text).build(),
                "Не удалось отправить сообщение в чат " + chatId, true, true);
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
        return trySendWithKeyboardOutcome(chatId, text, keyboard) == SendOutcome.DELIVERED;
    }

    record AnnouncementResult(String status, int retryAfter) {}

    Message sendOwnerAlert(SendMessage message) throws TelegramApiException {
        awaitBotApiSlot(outgoingChat(message));
        if (telegramClient instanceof DeadlineTelegramClient bounded) return bounded.executeOnce(message);
        return telegramClient.execute(message);
    }

    <T extends Serializable> T executeInteractive(BotApiMethod<T> method, Duration budget)
            throws TelegramApiException {
        long deadline = System.nanoTime() + Math.max(0, budget.toNanos());
        Duration margin = Duration.ofSeconds(2);
        admitInteractive(method, deadline, margin);
        try {
            return executeInteractiveRequest(method, deadline);
        } catch (TelegramApiRequestException rejected) {
            Integer status = rejected.getErrorCode();
            log.warn("Interactive Telegram request failed with status {}", status);
            var parameters = rejected.getParameters();
            Integer seconds = parameters == null ? null : parameters.getRetryAfter();
            int maxRetryAfter = method instanceof AnswerPreCheckoutQuery ? 2 : 5;
            long left = deadline - System.nanoTime();
            if (!Integer.valueOf(429).equals(status) || seconds == null || seconds < 1
                    || seconds > maxRetryAfter || left <= Duration.ofSeconds(seconds).plus(margin).toNanos()) {
                throw rejected;
            }
            try {
                Thread.sleep(Duration.ofSeconds(seconds));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw rejected;
            }
            try {
                admitInteractive(method, deadline, margin);
            } catch (TelegramApiException admissionFailure) {
                throw rejected;
            }
            try {
                return executeInteractiveRequest(method, deadline);
            } catch (TelegramApiRequestException retryFailure) {
                log.warn("Interactive Telegram retry failed with status {}", retryFailure.getErrorCode());
                throw retryFailure;
            }
        }
    }

    private <T extends Serializable> T executeInteractiveRequest(BotApiMethod<T> method, long deadline)
            throws TelegramApiException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new TelegramApiException("Interactive Bot API deadline expired");
        if (telegramClient instanceof DeadlineTelegramClient bounded) {
            return bounded.executeWithin(method, deadline);
        }
        return telegramClient.execute(method);
    }

    private void admitInteractive(BotApiMethod<?> method, long deadline, Duration margin)
            throws TelegramApiException {
        long left = deadline - System.nanoTime();
        if (left <= margin.toNanos()) throw new TelegramApiException("Interactive Bot API deadline expired");
        // Only the Redis admission runs off-thread. A late slot can never send a payment request.
        if (botRateRedis != null) {
            long admissionDeadline = deadline - margin.toNanos();
            var admission = new java.util.concurrent.FutureTask<Void>(() -> {
                awaitBotApiSlot(outgoingChat(method), Duration.ofNanos(admissionDeadline - System.nanoTime()));
                return null;
            });
            Thread.startVirtualThread(admission);
            DeadlineTelegramClient.awaitUntil(admission, admissionDeadline);
        }
        if (deadline - System.nanoTime() <= margin.toNanos()) {
            throw new TelegramApiException("Interactive Bot API deadline expired");
        }
    }

    AnnouncementResult announce(long owner, String body) {
        try {
            awaitBotApiSlot(Long.toString(owner));
            var sent = telegramClient.execute(buildMessage(owner, body).build());
            return new AnnouncementResult(sent == null ? "UNKNOWN" : "SENT", 0);
        } catch (TelegramApiRequestException rejected) {
            if (Integer.valueOf(429).equals(rejected.getErrorCode())) {
                var params = rejected.getParameters();
                Integer delay = params == null ? null : params.getRetryAfter();
                return new AnnouncementResult("QUEUED", delay == null ? 60 : Math.max(1, delay));
            }
            Integer status = rejected.getErrorCode();
            return new AnnouncementResult(status != null && status >= 400 && status < 500
                    ? "REJECTED" : "UNKNOWN", 0);
        } catch (TelegramApiException | RuntimeException uncertain) {
            return new AnnouncementResult("UNKNOWN", 0);
        }
    }

    public SendOutcome trySendWithKeyboardOutcome(long chatId, String text, InlineKeyboardMarkup keyboard) {
        SendMessage message = buildMessage(chatId, text).replyMarkup(keyboard).build();
        try {
            Message sent = executeWithRateLimitRetry(message);
            if (sent != null) {
                log.debug("trySend → ok, chat {}: {} символов", chatId, text.length());
                return SendOutcome.DELIVERED;
            }
            log.error("Telegram вернул пустой ответ при отправке в чат {}", chatId);
            return SendOutcome.RETRYABLE_FAILURE;
        } catch (TelegramApiException e) {
            if (e instanceof TelegramApiRequestException requestException) {
                Integer status = requestException.getErrorCode();
                if (Integer.valueOf(403).equals(status)) {
                    log.warn("Telegram отклонил отправку, получатель недоступен");
                    return SendOutcome.RECIPIENT_UNREACHABLE;
                }
                if (status != null && status >= 400 && status < 500 && status != 429) {
                    log.warn("Telegram отклонил отправку, статус {}", status);
                    return SendOutcome.PERMANENT_FAILURE;
                }
            }
            log.error("Не удалось отправить сообщение ({})", e.getClass().getSimpleName());
            return SendOutcome.RETRYABLE_FAILURE;
        }
    }

    /** Returns the panel ID, or zero when Telegram did not confirm delivery. */
    public Integer sendWithKeyboard(long chatId, String text, InlineKeyboardMarkup keyboard) {
        return sendWithKeyboardGetId(chatId, text, keyboard);
    }

    public int sendWithKeyboardGetId(long chatId, String text, InlineKeyboardMarkup keyboard) {
        SendMessage message = buildMessage(chatId, text)
                .replyMarkup(keyboard)
                .build();
        Message sent = executeQuietly(message,
                "Не удалось отправить сообщение с клавиатурой в чат " + chatId, true);
        return sent != null ? sent.getMessageId() : 0;
    }

    /** Returns the existing status card ID so recap progress can edit it in place. */
    public int sendAiStatusGetId(long chatId, String text, InlineKeyboardMarkup keyboard) {
        return sendSensitiveGetId(chatId, text, keyboard);
    }

    int sendSensitiveGetId(long chatId, String text, InlineKeyboardMarkup keyboard) {
        try {
            Message sent = executeWithRateLimitRetry(buildMessage(chatId, text)
                    .replyMarkup(keyboard).build());
            return sent == null ? 0 : sent.getMessageId();
        } catch (TelegramApiException | RuntimeException ex) {
            log.warn("Could not send an AI bot message");
            return 0;
        }
    }

    /** Navigation must follow the replacement card if Telegram can no longer edit the original. */
    public Integer editMessage(long chatId, int messageId, String text, InlineKeyboardMarkup keyboard) {
        if (tryEditMessage(chatId, messageId, text, keyboard)) {
            return messageId;
        }
        return keyboard != null && !keyboard.getKeyboard().isEmpty()
                ? sendWithKeyboardGetId(chatId, text, keyboard) : 0;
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
        return tryEditMessageWithOutcome(chatId, messageId, text, keyboard, false);
    }

    public void editQueuePosition(long chatId, int messageId, String text, InlineKeyboardMarkup keyboard) {
        tryEditMessageWithOutcome(chatId, messageId, text, keyboard, true);
    }

    private EditOutcome tryEditMessageWithOutcome(long chatId, int messageId, String text,
                                                  InlineKeyboardMarkup keyboard, boolean background) {
        EditMessageText.EditMessageTextBuilder<?, ?> builder = EditMessageText.builder()
                .disableWebPagePreview(true)
                .chatId(String.valueOf(chatId))
                .messageId(messageId)
                .text(text);
        if (keyboard != null) {
            builder.replyMarkup(keyboard);
        }
        try {
            if (background) {
                admitBackgroundEdit(String.valueOf(chatId));
                telegramClient.execute(builder.build());
            } else {
                executeWithRateLimitRetry(builder.build());
            }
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

    public boolean removeInlineKeyboard(long chatId, int messageId) {
        EditMessageReplyMarkup method = EditMessageReplyMarkup.builder()
                .chatId(String.valueOf(chatId))
                .messageId(messageId)
                .replyMarkup(InlineKeyboardMarkup.builder().keyboard(List.of()).build())
                .build();
        try {
            return executeWithRateLimitRetry(method) != null;
        } catch (TelegramApiException failure) {
            // A deleted or already edited message needs no more cleanup attempts.
            return isPermanentEditRejection(failure);
        }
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

    void setChatCommands(long chatId, List<BotCommand> commands) {
        executeQuietly(SetMyCommands.builder()
                .commands(commands)
                .scope(new BotCommandScopeChat(Long.toString(chatId)))
                .build(), "Could not apply selected command language", true);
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

    public boolean deleteSensitiveMessage(long chatId, int messageId) {
        if (chatId <= 0 || messageId <= 0) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(executeWithRateLimitRetry(
                    DeleteMessage.builder().chatId(String.valueOf(chatId)).messageId(messageId).build()));
        } catch (TelegramApiException | RuntimeException ex) {
            log.warn("Could not remove a sensitive Telegram message");
            return false;
        }
    }

    /** Send a ForceReply prompt; the flow must accept only a reply to this returned message id. */
    int askSensitiveReply(long chatId, String text) {
        try {
            var reply = ForceReplyKeyboard.builder().forceReply(true).build();
            Message sent = executeWithRateLimitRetry(buildMessage(chatId, text)
                    .replyMarkup(reply).build());
            return sent.getMessageId();
        } catch (TelegramApiException | RuntimeException ex) {
            log.warn("Could not send an AI reply prompt");
            return 0;
        }
    }

    boolean tryEditSensitiveText(long chatId, int messageId, String text, InlineKeyboardMarkup keyboard) {
        try {
            executeWithRateLimitRetry(EditMessageText.builder().chatId(String.valueOf(chatId))
                    .messageId(messageId).text(text).replyMarkup(keyboard).disableWebPagePreview(true).build());
            return true;
        } catch (TelegramApiException | RuntimeException ex) {
            if (ex.getMessage() != null
                    && ex.getMessage().toLowerCase(java.util.Locale.ROOT).contains("message is not modified")) {
                return true;
            }
            log.warn("Could not edit an AI bot message");
            return false;
        }
    }

    public boolean sendSensitive(long chatId, String text, InlineKeyboardMarkup keyboard) {
        try {
            return executeWithRateLimitRetry(buildMessage(chatId, text)
                    .replyMarkup(keyboard).build()) != null;
        } catch (TelegramApiException | RuntimeException ex) {
            log.warn("Could not send an AI bot message");
            return false;
        }
    }
}
