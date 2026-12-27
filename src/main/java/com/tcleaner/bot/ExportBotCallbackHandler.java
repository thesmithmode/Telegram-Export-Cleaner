package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import com.tcleaner.dashboard.service.FeedbackService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

import java.util.HashSet;
import java.util.NoSuchElementException;

@Component
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
public class ExportBotCallbackHandler {

    private static final Logger log = LoggerFactory.getLogger(ExportBotCallbackHandler.class);

    private final ExportJobProducer jobProducer;
    private final BotMessenger messenger;
    private final BotI18n i18n;
    private final BotKeyboards keyboards;
    private final BotSessionRegistry sessionRegistry;
    private final BotUserUpserter userUpserter;
    private final SubscriptionService subscriptionService;
    private final ExportBotCommandHandler commandHandler;
    private final FeedbackService feedbackService;

    public ExportBotCallbackHandler(
            ExportJobProducer jobProducer,
            BotMessenger messenger,
            BotI18n i18n,
            BotKeyboards keyboards,
            BotSessionRegistry sessionRegistry,
            BotUserUpserter userUpserter,
            SubscriptionService subscriptionService,
            ExportBotCommandHandler commandHandler,
            FeedbackService feedbackService
    ) {
        this.jobProducer = jobProducer;
        this.messenger = messenger;
        this.i18n = i18n;
        this.keyboards = keyboards;
        this.sessionRegistry = sessionRegistry;
        this.userUpserter = userUpserter;
        this.subscriptionService = subscriptionService;
        this.commandHandler = commandHandler;
        this.feedbackService = feedbackService;
    }

    public void handleCallbackSafe(CallbackQuery callback) {
        handleCallbackSafe(callback, BotWorkAdmission.IMMEDIATE);
    }

    void handleCallbackSafe(CallbackQuery callback, BotWorkAdmission admission) {
        try {
            handleCallback(callback, admission);
        } catch (Exception ex) {
            long userId = callback.getFrom().getId();
            log.error("Callback error for user {}: {}", userId, ex.getMessage(), ex);
            try {
                messenger.answerCallback(callback.getId());
            } catch (Exception ack) {
                log.warn("answerCallback failed: {}", ack.getMessage());
            }
            Object maybe = callback.getMessage();
            if (maybe instanceof Message cbMessage) {
                try {
                    BotLanguage lang = resolveLanguage(userId);
                    messenger.send(cbMessage.getChatId(), i18n.msg(lang, "bot.error.internal"));
                } catch (Exception notify) {
                    log.warn("Failed to notify user {} about callback error: {}",
                            userId, notify.getMessage());
                }
            }
        }
    }

    private void handleCallback(CallbackQuery callback, BotWorkAdmission admission) {
        Object maybe = callback.getMessage();
        if (!(maybe instanceof Message cbMessage)) {
            log.warn("Callback без доступного message от пользователя {}", callback.getFrom().getId());
            messenger.answerCallback(callback.getId());
            return;
        }

        long userId = callback.getFrom().getId();
        long chatId = cbMessage.getChatId();
        String data = callback.getData();
        int messageId = cbMessage.getMessageId();
        messenger.answerCallback(callback.getId());

        if (data == null) {
            return;
        }
        if (data.startsWith(FeedbackService.BLOCK_PREFIX) || data.startsWith(FeedbackService.UNBLOCK_PREFIX)) {
            handleFeedbackModeration(chatId, userId, data);
            return;
        }

        if (data.startsWith(ExportBot.CB_LANG_PREFIX)) {
            handleLanguageCallback(chatId, userId, messageId,
                    data.substring(ExportBot.CB_LANG_PREFIX.length()));
            return;
        }
        if (data.startsWith(ExportBot.CB_SUB_CONFIRM_PREFIX)) {
            handleSubConfirmCallback(chatId, userId, cbMessage,
                    data.substring(ExportBot.CB_SUB_CONFIRM_PREFIX.length()));
            return;
        }
        if (ExportBot.CB_SETTINGS_LANGUAGE.equals(data)) {
            commandHandler.resetSession(userId);
            BotLanguage current = resolveLanguage(userId);
            messenger.editMessage(chatId, messageId, i18n.msg(current, "bot.start.choose_language"),
                    keyboards.languageChoiceKeyboard(current));
            return;
        }
        if (BotKeyboards.SETTINGS_BACK.equals(data)) {
            commandHandler.resetSession(userId);
            BotLanguage lang = resolveLanguage(userId);
            editPanel(getSession(userId), chatId, messageId, i18n.msg(lang, "bot.start.help"),
                    keyboards.mainMenuKeyboard(lang));
            return;
        }
        boolean enableLinks = BotKeyboards.SETTINGS_LINKS_ENABLE.equals(data);
        boolean disableLinks = BotKeyboards.SETTINGS_LINKS_DISABLE.equals(data);
        if (ExportBot.CB_SETTINGS_OPEN.equals(data) || enableLinks || disableLinks) {
            commandHandler.resetSession(userId);
            BotLanguage lang = resolveLanguage(userId);
            if (enableLinks || disableLinks) {
                userUpserter.setPreserveLinks(userId, enableLinks);
            }
            messenger.editMessage(chatId, messageId, i18n.msg(lang, "bot.settings.title"),
                    keyboards.settingsKeyboard(lang, userUpserter.preservesLinks(userId)));
            return;
        }

        BotLanguage lang = resolveLanguage(userId);
        UserSession session = getSession(userId);

        if (BotKeyboards.FEEDBACK.equals(data)) {
            commandHandler.promptFeedback(chatId, userId, messageId);
            return;
        }
        if (BotKeyboards.NEW_EXPORT.equals(data)) {
            commandHandler.resetSession(userId);
            session.setState(UserSession.State.AWAITING_TARGET);
            editPanel(session, chatId, messageId, i18n.msg(lang, "bot.prompt.target"),
                    keyboards.targetKeyboard(lang, session));
            return;
        }
        if (data.startsWith(BotKeyboards.CANCEL_REMINDER)) {
            String taskId = data.substring(BotKeyboards.CANCEL_REMINDER.length());
            var cancellation = commandHandler.cancelExport(userId, taskId);
            messenger.removeInlineKeyboard(chatId, messageId);
            commandHandler.notifyExportCancellation(userId, cancellation, false);
            return;
        }

        if (data.startsWith(BotKeyboards.RANGE_AGAIN)) {
            session.restoreLast(data.substring(BotKeyboards.RANGE_AGAIN.length()), java.time.Instant.now());
            commandHandler.recoverPanel(chatId, session, lang);
            return;
        }

        String action = data.split(":", 2)[0];
        if (BotKeyboards.isRangeAction(action)) {
            if (!session.bind(action).equals(data)) {
                session.restoreLast(null, java.time.Instant.now());
                commandHandler.recoverPanel(chatId, session, lang);
                return;
            }
            data = action;
        }

        switch (data) {
            case BotKeyboards.KEEP_TARGET -> {
                if (requireState(chatId, session, lang, UserSession.State.AWAITING_TARGET)
                        && session.getChatId() != null) {
                    session.setState(UserSession.State.AWAITING_DATE_CHOICE);
                    session.rememberPanel(messageId);
                    commandHandler.recoverPanel(chatId, session, lang);
                }
            }
            case BotKeyboards.CHANGE_TARGET -> {
                if (requireState(chatId, session, lang, UserSession.State.AWAITING_DATE_CHOICE)) {
                    session.setState(UserSession.State.AWAITING_TARGET);
                    editPanel(session, chatId, messageId, i18n.msg(lang, "bot.prompt.target"),
                            keyboards.targetKeyboard(lang, session));
                }
            }
            case BotKeyboards.RETRY_EXPORT -> {
                if (requireState(chatId, session, lang, UserSession.State.AWAITING_RETRY)) {
                    commandHandler.startExport(chatId, userId, messageId, admission, session.retryPreset());
                }
            }
            case ExportBot.CB_EXPORT_ALL -> {
                if (!requireState(chatId, session, lang, UserSession.State.AWAITING_DATE_CHOICE)) {
                    return;
                }
                session.setFromDate(null);
                session.setToDate(null);
                commandHandler.startExport(chatId, userId, messageId, admission);
            }
            case ExportBot.CB_LAST_24H -> {
                if (!requireState(chatId, session, lang, UserSession.State.AWAITING_DATE_CHOICE)) {
                    return;
                }
                commandHandler.startQuickRangeExport(chatId, userId, messageId, 1, admission);
            }
            case ExportBot.CB_LAST_3D -> {
                if (!requireState(chatId, session, lang, UserSession.State.AWAITING_DATE_CHOICE)) {
                    return;
                }
                commandHandler.startQuickRangeExport(chatId, userId, messageId, 3, admission);
            }
            case ExportBot.CB_LAST_7D -> {
                if (!requireState(chatId, session, lang, UserSession.State.AWAITING_DATE_CHOICE)) {
                    return;
                }
                commandHandler.startQuickRangeExport(chatId, userId, messageId, 7, admission);
            }
            case ExportBot.CB_LAST_30D -> {
                if (!requireState(chatId, session, lang, UserSession.State.AWAITING_DATE_CHOICE)) {
                    return;
                }
                commandHandler.startQuickRangeExport(chatId, userId, messageId, 30, admission);
            }
            case ExportBot.CB_DATE_RANGE -> {
                if (!requireState(chatId, session, lang, UserSession.State.AWAITING_DATE_CHOICE)) {
                    return;
                }
                session.setState(UserSession.State.AWAITING_FROM_DATE);
                editPanel(session, chatId, messageId,
                        i18n.msg(lang, "bot.prompt.from_range_header", session.getChatDisplay())
                                + i18n.msg(lang, "bot.prompt.from_date"),
                        keyboards.rangeKeyboard(lang, session, jobProducer.historyLocked(userId)));
            }
            case BotKeyboards.KEEP_FROM -> {
                if (!requireState(chatId, session, lang, UserSession.State.AWAITING_FROM_DATE)
                        || session.getFromDate() == null) {
                    return;
                }
                if (commandHandler.offerPremiumIfLocked(userId, messageId, session, session.getFromDate())) return;
                session.setState(UserSession.State.AWAITING_TO_DATE);
                editPanel(session, chatId, messageId, commandHandler.toDatePrompt(lang, session),
                        keyboards.rangeKeyboard(lang, session, jobProducer.historyLocked(userId)));
            }
            case ExportBot.CB_FROM_START -> {
                if (!requireState(chatId, session, lang,
                        UserSession.State.AWAITING_FROM_DATE, UserSession.State.AWAITING_TO_DATE)) {
                    return;
                }
                if (commandHandler.offerPremiumIfLocked(userId, messageId, session, null)) return;
                session.setFromDate(null);
                session.setState(UserSession.State.AWAITING_TO_DATE);
                editPanel(session, chatId, messageId,
                        i18n.msg(lang, "bot.prompt.from_range_header", session.getChatDisplay())
                                + i18n.msg(lang, "bot.prompt.from_start_line")
                                + i18n.msg(lang, "bot.prompt.to_date"),
                        keyboards.rangeKeyboard(lang, session, jobProducer.historyLocked(userId)));
            }
            case ExportBot.CB_TO_TODAY -> {
                if (!requireState(chatId, session, lang, UserSession.State.AWAITING_TO_DATE)) {
                    return;
                }
                commandHandler.finishDateRange(chatId, userId, messageId, null, admission);
            }
            case ExportBot.CB_BACK_TO_MAIN -> {
                commandHandler.resetSession(userId);
                editPanel(session, chatId, messageId,
                        i18n.msg(lang, "bot.start.help"),
                        keyboards.mainMenuKeyboard(lang));
            }
            case ExportBot.CB_BACK_TO_DATE_CHOICE -> {
                if (!requireState(chatId, session, lang, UserSession.State.AWAITING_DATE_CHOICE, UserSession.State.AWAITING_RETRY,
                        UserSession.State.AWAITING_FROM_DATE, UserSession.State.AWAITING_TO_DATE)) {
                    return;
                }
                session.setFromDate(null);
                session.setToDate(null);
                session.setState(UserSession.State.AWAITING_DATE_CHOICE);
                editPanel(session, chatId, messageId,
                        i18n.msg(lang, "bot.prompt.choose_range_short", session.getChatDisplay()),
                        keyboards.rangeKeyboard(lang, session, jobProducer.historyLocked(userId)));
            }
            case ExportBot.CB_BACK_TO_FROM_DATE -> {
                if (!requireState(chatId, session, lang, UserSession.State.AWAITING_TO_DATE)) {
                    return;
                }
                session.setToDate(null);
                session.setState(UserSession.State.AWAITING_FROM_DATE);
                editPanel(session, chatId, messageId,
                        i18n.msg(lang, "bot.prompt.from_range_header", session.getChatDisplay())
                                + i18n.msg(lang, "bot.prompt.from_date"),
                        keyboards.rangeKeyboard(lang, session, jobProducer.historyLocked(userId)));
            }
            default -> {
                if (data.startsWith(ExportBot.CB_CANCEL_EXPORT + ":")) {
                    handleCancelExportCallback(chatId, userId, messageId, data, lang, session);
                    return;
                }
                log.warn("Неизвестный callback: {}", data);
            }
        }
    }

    private void handleFeedbackModeration(long chatId, long userId, String data) {
        boolean blocked = data.startsWith(FeedbackService.BLOCK_PREFIX);
        String prefix = blocked ? FeedbackService.BLOCK_PREFIX : FeedbackService.UNBLOCK_PREFIX;
        long targetId;
        try {
            targetId = Long.parseLong(data.substring(prefix.length()));
        } catch (NumberFormatException ex) {
            return;
        }
        if (feedbackService.moderate(userId, chatId, targetId, blocked)) {
            // Keep the original feedback and both explicit actions: old messages remain usable.
            messenger.send(chatId, i18n.msg(resolveLanguage(userId),
                    blocked ? "bot.feedback.admin.blocked" : "bot.feedback.admin.unblocked", Long.toString(targetId)));
        }
    }

    private void editPanel(UserSession session, long chatId, int messageId, String text,
                           InlineKeyboardMarkup keyboard) {
        session.rememberPanel(messageId);
        session.rememberPanel(messenger.editMessage(chatId, messageId, text, keyboard));
    }

    private boolean requireState(long chatId, UserSession session, BotLanguage lang,
                                 UserSession.State... expected) {
        for (UserSession.State state : expected) {
            if (session.getState() == state) {
                return true;
            }
        }
        commandHandler.recoverPanel(chatId, session, lang);
        return false;
    }

    private void handleCancelExportCallback(long chatId, long userId, int messageId, String data,
                                            BotLanguage lang, UserSession session) {
        String taskId = data.substring((ExportBot.CB_CANCEL_EXPORT + ":").length());
        if (taskId.isBlank()) {
            messenger.send(chatId, i18n.msg(lang, "bot.cancel.no_active"));
            return;
        }
        ExportJobProducer.CancelRequestResult cancelResult =
                jobProducer.requestCancelIfCurrent(userId, taskId);
        if (!cancelResult.accepted()) {
            // A late tap must not replace the completed card or its stored reference.
            messenger.send(chatId, i18n.msg(lang, cancelResult.status() == ExportJobProducer.CancelStatus.TOO_LATE
                    ? "bot.cancel.too_late" : "bot.cancel.no_active"));
            return;
        }
        boolean queueMessageRefStored = jobProducer.storeQueueMsgId(taskId, chatId, messageId);
        messenger.withTaskMessageLock(taskId, () -> messenger.editMessageWithoutKeyboard(chatId, messageId,
                i18n.msg(lang, jobProducer.isJobCancelled(taskId) ? "bot.cancel.ok" : "bot.cancel.requested", taskId)));
        jobProducer.completeCancelRequest(userId, taskId, cancelResult, !queueMessageRefStored);
        if (jobProducer.isJobCancelled(taskId)) {
            messenger.withTaskMessageLock(taskId, () -> messenger.editMessageWithoutKeyboard(
                    chatId, messageId, i18n.msg(lang, "bot.cancel.ok", taskId)));
        }
        session.reset();
    }

    private void handleLanguageCallback(long chatId, long userId, int messageId, String code) {
        BotLanguage picked = BotLanguage.fromCode(code).orElse(null);
        if (picked == null) {
            log.warn("Неизвестный код языка в callback от userId={}: {}", userId, code);
            return;
        }
        try {
            userUpserter.setLanguage(userId, picked.getCode());
        } catch (RuntimeException ex) {
            log.error("Не удалось сохранить язык userId={} code={}", userId, picked.getCode(), ex);
            messenger.send(chatId, i18n.msg(picked, "bot.error.language_save_failed"));
            return;
        }
        log.info("Пользователь {} выбрал язык: {}", userId, picked.getCode());
        commandHandler.resetSession(userId);
        if (chatId == userId) {
            messenger.setChatCommands(chatId, i18n.commands(picked));
        }
        getSession(userId).rememberPanel(messenger.editMessage(chatId, messageId,
                i18n.msg(picked, "bot.start.help"),
                keyboards.mainMenuKeyboard(picked)));
    }

    private void handleSubConfirmCallback(long chatId, long userId, Message message, String idStr) {
        int messageId = message.getMessageId();
        BotLanguage lang = resolveLanguage(userId);
        boolean archive = idStr.startsWith("a:");
        String[] parts = (archive ? idStr.substring(2) : idStr).split(":", 2);
        String token = parts.length == 2 ? parts[1] : null;
        long subscriptionId;
        try {
            subscriptionId = Long.parseLong(parts[0]);
        } catch (NumberFormatException ex) {
            log.warn("Некорректный sub_confirm id");
            messenger.editMessage(chatId, messageId,
                    i18n.msg(lang, "bot.sub.confirm.invalid"), null);
            return;
        }
        var markup = message.getReplyMarkup();
        if ((token != null && token.startsWith("g")) || (markup != null && markup.getKeyboard().size() > 1)) {
            resolveGrouped(chatId, userId, message, subscriptionId, token, lang, archive);
            return;
        }
        try {
            var subOpt = subscriptionService.findById(subscriptionId);
            if (subOpt.isEmpty() || !subOpt.get().getBotUserId().equals(userId)) {
                log.warn("User {} tried to confirm subscription {} (not owner or missing)",
                        userId, subscriptionId);
                messenger.editMessage(chatId, messageId,
                        i18n.msg(lang, "bot.sub.confirm.not_found"), null);
                return;
            }
            var subscription = subOpt.get();
            if (subscription.getConfirmSentAt() == null
                    || !java.util.Objects.equals(subscription.getConfirmToken(), token)) {
                messenger.editMessage(chatId, messageId, i18n.msg(lang, "bot.sub.confirm.invalid"), null);
                return;
            }
            // The service rechecks the pending request inside the write transaction.
            if (archive) {
                subscriptionService.archiveFromConfirmation(subscriptionId, token);
            } else if (token == null) {
                subscriptionService.confirmReceived(subscriptionId);
            } else {
                subscriptionService.confirmReceived(subscriptionId, token);
            }
            messenger.editMessage(chatId, messageId,
                    i18n.msg(lang, confirmationResult(archive)), null);
            log.info("User {} resolved confirmation for subscription {} (archive={})", userId, subscriptionId, archive);
        } catch (java.util.NoSuchElementException ex) {
            messenger.editMessage(chatId, messageId,
                    i18n.msg(lang, "bot.sub.confirm.not_found"), null);
        }
    }

    private String confirmationResult(boolean archive) {
        return archive ? "bot.sub.confirm.archived" : "bot.sub.confirm.ok";
    }

    private void resolveGrouped(long chatId, long userId, Message message, long id, String token,
                                BotLanguage lang, boolean archive) {
        var row = subscriptionService.findById(id);
        if (row.isPresent() && row.get().getBotUserId() != userId) return;
        boolean confirmed = false;
        if (row.isPresent()) {
            try {
                if (archive) {
                    subscriptionService.archiveFromConfirmation(id, token);
                } else {
                    subscriptionService.confirmReceived(id, token);
                }
                confirmed = true;
            } catch (NoSuchElementException stale) {
                // A stale button must not clear other outstanding confirmations.
            }
        }
        var pending = new HashSet<String>();
        for (var sub : subscriptionService.listForUser(userId)) {
            if (sub.getStatus() == SubscriptionStatus.ACTIVE && sub.getConfirmSentAt() != null) {
                pending.add(BotKeyboards.confirmationAction(sub.getId(), sub.getConfirmToken(), false));
                pending.add(BotKeyboards.confirmationAction(sub.getId(), sub.getConfirmToken(), true));
            }
        }
        var markup = message.getReplyMarkup();
        if (markup == null) return;
        var remaining = markup.getKeyboard().stream()
                .map(buttons -> new InlineKeyboardRow(buttons.stream()
                        .filter(button -> pending.contains(button.getCallbackData())).toList()))
                .filter(buttons -> !buttons.isEmpty()).toList();
        if (remaining.isEmpty()) {
            String key = confirmed ? confirmationResult(archive) : "bot.sub.confirm.invalid";
            messenger.tryEditMessage(chatId, message.getMessageId(), i18n.msg(lang, key), null);
        } else {
            // Keep the original numbered list. Failed edits must not send duplicate cards.
            messenger.tryEditMessage(chatId, message.getMessageId(), message.getText(),
                    InlineKeyboardMarkup.builder().keyboard(remaining).build());
        }
    }

    private BotLanguage resolveLanguage(long userId) {
        return userUpserter.resolveLanguage(userId);
    }

    private UserSession getSession(long userId) {
        return sessionRegistry.get(userId);
    }
}
